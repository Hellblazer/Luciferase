#!/usr/bin/env bash
# Fixture tests for scripts/check-ci-coverage.sh (Luciferase-8znoq.5).
# Each case builds a small fake repo under a temp dir and checks the exit code
# and, for failures, that the output names the offender.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK="$HERE/check-ci-coverage.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
pass=0; bad=0
SMALL=(--min-modules 1 --min-modules-with-tests 1 --min-batches 1 --min-sim-tests 1 --min-pkg-files 1 --min-ci-gate-files 0 --min-selection-classes 0 --min-gpu-classes 0)

# edit FILE OLD NEW : literal replace, fails the run if OLD is absent.
edit() {
  python3 -I - "$1" "$2" "$3" <<'P' || { echo "fixture edit failed: $1 / $2"; exit 3; }
import sys
f, old, new = sys.argv[1:4]
s = open(f).read()
if old not in s:
    sys.exit(1)
open(f, "w").write(s.replace(old, new, 1))
P
}

# make_fixture DIR : a repo that passes the check (with SMALL floors).
make_fixture() {
  local d="$1" s="$1/simulation/src/test/java/p"
  mkdir -p "$d/.github/workflows" "$s/bubble/deep" "$s/integration/multiprocess" \
           "$d/alpha/src/test/java" "$d/beta/src/main/java"
  cat > "$d/pom.xml" <<'X'
<project xmlns="http://maven.apache.org/POM/4.0.0"><modules>
  <module>alpha</module>
  <module>beta</module>
  <module>simulation</module>
</modules>
<properties><skipTests>false</skipTests></properties>
<build><pluginManagement><plugins><plugin>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration><excludes><exclude>**/*$*</exclude></excludes></configuration>
</plugin></plugins></pluginManagement></build>
<profiles><profile><id>performance</id><build><plugins><plugin>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <includes><include>**/*Test.java</include><include>**/*Benchmark.java</include></includes>
    <groups>performance</groups>
    <excludes combine.self="override"/>
  </configuration>
</plugin></plugins></build></profile></profiles></project>
X
  echo 'class ATest {}' > "$d/alpha/src/test/java/ATest.java"
  echo 'class B {}' > "$d/beta/src/main/java/B.java"
  echo 'class FooTest {}' > "$s/bubble/FooTest.java"
  echo 'class DeepTest {}' > "$s/bubble/deep/DeepTest.java"
  echo 'class MpTest {}' > "$s/integration/multiprocess/MpTest.java"
  cat > "$d/.github/workflows/maven.yml" <<'X'
jobs:
  compile:
    steps:
      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml
  test-sim:
    steps:
      # -Pci-batch-1 sets surefire includes for this batch.
      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-1 --file pom.xml
  test-other:
    steps:
      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml
  build-status:
    needs: [test-sim, test-other, test-sim2]
    steps:
      - run: echo done
X
  cat > "$d/.github/workflows/weekly-integration.yml" <<'X'
jobs:
  failsafe-integration:
    steps:
      - run: ./mvnw -batch-mode failsafe:integration-test failsafe:verify -pl simulation --file pom.xml
X
  echo '{"files": {}}' > "$d/.github/ci-gated-tests.json"
  cat > "$d/simulation/pom.xml" <<'X'
<?xml version="1.0"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <build><plugins><plugin>
    <artifactId>maven-surefire-plugin</artifactId>
    <configuration><excludes>
      <exclude>**/integration/multiprocess/**/*Test.java</exclude>
      <exclude>**/*$*</exclude>
    </excludes></configuration>
  </plugin>
  <plugin>
    <artifactId>maven-failsafe-plugin</artifactId>
    <configuration><skipTests>${skipTests}</skipTests><includes>
      <include>**/integration/multiprocess/**/*Test.java</include>
    </includes></configuration>
  </plugin></plugins></build>
  <profiles>
    <profile>
      <id>ci-batch-1</id>
      <build><plugins><plugin>
        <artifactId>maven-surefire-plugin</artifactId>
        <configuration><includes>
          <include>**/bubble/**/*Test.java</include>
        </includes></configuration>
      </plugin></plugins></build>
    </profile>
  </profiles>
</project>
X
  cat > "$d/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unnamed": []}
X
}

# add_packages DIR : give every test source file below a subdirectory that has no package
# statement the package of its directory, so that the cases that write 'class XTest {}'
# stay about what they test. A file that declares a package, or carries the marker
# /*nopkg*/ (the package-mismatch cases), is left as written.
add_packages() {
  python3 -I - "$1" <<'P'
import re, sys
from pathlib import Path
for base in Path(sys.argv[1]).glob("*/src/*/java"):
    for f in base.rglob("*.java"):
        s = f.read_text()
        pkg = ".".join(f.relative_to(base).parent.parts)
        if pkg and "/*nopkg*/" not in s and not re.search(r"\bpackage\s+[\w.]+\s*;", s):
            f.write_text("package " + pkg + ";\n" + s)
P
}

# expect NAME WANT_EXIT DIR [OUTPUT_REGEX] [extra check args...]
expect() {
  local name="$1" want="$2" dir="$3" re="${4:-}" out got
  shift 4 2>/dev/null || shift $#
  add_packages "$dir"
  out="$(bash "$CHECK" --root "$dir" --exclusions-json "$dir/lists.json" "${SMALL[@]}" "$@" 2>&1)"; got=$?
  if [ "$got" != "$want" ]; then
    echo "not ok - $name: exit $got, wanted $want"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  if [ -n "$re" ] && ! printf '%s\n' "$out" | grep -Eq -- "$re"; then
    echo "not ok - $name: output lacks /$re/"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  echo "ok - $name"; pass=$((pass + 1))
}
# write_gates DIR : record the CI gates of the fixture tree in its inventory.
write_gates() { bash "$CHECK" --root "$1" --exclusions-json "$1/lists.json" "${SMALL[@]}" --write-ci-gates >/dev/null 2>&1; decide_gates "$1"; }
# decide_gates DIR : give every inventory entry a decision, as the owner does by hand.
decide_gates() {
  python3 -I - "$1/.github/ci-gated-tests.json" <<'PY'
import json, sys
p = sys.argv[1]
d = json.load(open(p))
for v in d["files"].values():
    v["decision"] = v.get("decision") or "proposed: the fixture gate stays out of CI on purpose"
json.dump(d, open(p, "w"), indent=1)
PY
}
new() { D="$TMP/$1"; make_fixture "$D"; S="$D/simulation/src/test/java/p"; W="$D/.github/workflows/maven.yml"; SP="$D/simulation/pom.xml"; RP="$D/pom.xml"; }

new base;      expect "baseline fixture passes" 0 "$D" "check-ci-coverage: OK"

# --- failure kind 1: module with tests in no CI test command -------------------
new mod;       edit "$W" "-pl alpha" "-pl simulation"
expect "module with tests not in any -pl list fails" 1 "$D" "module 'alpha'"
new notests;   expect "module without tests is not required" 0 "$D"
new skip;      edit "$W" "surefire:test -pl alpha" "install -DskipTests -pl alpha"
expect "-pl on a -DskipTests command does not count" 1 "$D" "module 'alpha'"
new targ;      edit "$W" "surefire:test -pl alpha" "surefire:test -pl alpha -Dtest=ATest"
expect "-pl on a -Dtest command does not count" 1 "$D" "module 'alpha'"
new cmtwf;     edit "$W" "      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml" "      # - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml"
expect "commented-out workflow command does not count" 1 "$D" "module 'alpha'"
new bs;        edit "$W" "-pl alpha --file" "-pl alpha \\
          --file"
expect "backslash-continued command still counts" 0 "$D"
new bs2;       edit "$W" "-pl simulation -Pci-batch-1" "-pl simulation \\
            -Pci-batch-1"
expect "-pl and -P split by a backslash continuation join" 0 "$D"
new q1;        edit "$W" "-pl alpha" "-pl \"alpha,beta\""
expect "double-quoted -pl value counts" 0 "$D"
new q2;        edit "$W" "-pl simulation" "-pl 'simulation'"
expect "single-quoted -pl value counts" 0 "$D"
new q3;        edit "$W" "-pl alpha" "--projects=alpha"
expect "--projects=alpha counts" 0 "$D"

# --- module list parsing --------------------------------------------------------
new ml;        edit "$RP" "<module>alpha</module>" "<module>
     alpha
  </module>"; edit "$W" "-pl alpha" "-pl simulation"
expect "multi-line <module> is not dropped" 1 "$D" "module 'alpha'"
new two;       edit "$RP" "<module>alpha</module>" "<module>alpha</module><module>gamma</module>"; edit "$W" "-pl alpha" "-pl simulation"
expect "two <module>s on one line: the first is not dropped" 1 "$D" "module 'alpha'"
new cmtmod;    mkdir -p "$D/gamma/src/test/java"; echo 'class GTest {}' > "$D/gamma/src/test/java/GTest.java"
edit "$RP" "<module>beta</module>" "<!-- <module>gamma</module> -->"
expect "commented-out <module> is not counted" 0 "$D"
new cmtmod2;   mkdir -p "$D/gamma/src/test/java"; echo 'class GTest {}' > "$D/gamma/src/test/java/GTest.java"
edit "$RP" "<module>beta</module>" "<module>gamma</module>"
expect "a real new module with tests and no CI fails" 1 "$D" "module 'gamma'"

# --- failure kind 2: simulation test in no batch --------------------------------
new unb;       mkdir -p "$S/orphan"; echo 'class OrphanTest {}' > "$S/orphan/OrphanTest.java"
expect "simulation test in no batch fails" 1 "$D" "OrphanTest.java"
new pre;       mkdir -p "$D/simulation/src/test/java/bubbleX"; echo 'class XTest {}' > "$D/simulation/src/test/java/bubbleX/XTest.java"
expect "bubbleX is not matched by **/bubble/**" 1 "$D" "XTest.java"
new zero;      mkdir -p "$D/simulation/src/test/java/bubble"; echo 'class TopTest {}' > "$D/simulation/src/test/java/bubble/TopTest.java"
expect "**/ matches zero leading directories" 0 "$D"
new helper;    echo 'class Helper {}' > "$S/Helper.java"
expect "non-test helper files are ignored" 0 "$D"
new bexc;      edit "$SP" "<include>**/bubble/**/*Test.java</include>
        </includes>" "<include>**/bubble/**/*Test.java</include>
        </includes><excludes><exclude>**/deep/*Test.java</exclude></excludes>"
expect "batch exclude un-covers a matched test" 1 "$D" "DeepTest.java"
new cmtinc;    mkdir -p "$S/orphan"; echo 'class OrphanTest {}' > "$S/orphan/OrphanTest.java"
edit "$SP" "<include>**/bubble/**/*Test.java</include>" "<include>**/bubble/**/*Test.java</include>
          <!-- <include>**/orphan/**/*Test.java</include> -->"
expect "commented-out <include> does not cover a test" 1 "$D" "OrphanTest.java"
new second;    mkdir -p "$S/other"; echo 'class OtherTest {}' > "$S/other/OtherTest.java"
edit "$SP" "</profiles>" "<profile><id>ci-batch-2</id><build><plugins><plugin>
<artifactId>maven-surefire-plugin</artifactId>
<configuration><includes><include>**/other/**/*Test.java</include></includes></configuration>
</plugin></plugins></build></profile></profiles>"
printf '  test-sim2:\n    steps:\n      - run: ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-2 --file pom.xml\n' >> "$W"
expect "test covered by a second batch passes" 0 "$D"

# --- check 17: a one-JVM batch (Luciferase-ut59r) --------------------------------
# onejvm NAME : a fixture whose ci-batch-5 holds consensus/choam and pins one surefire JVM
onejvm() {
  new "$1"; mkdir -p "$S/consensus/choam"; echo 'class CTest {}' > "$S/consensus/choam/CTest.java"
  edit "$SP" "</profiles>" "<profile><id>ci-batch-5</id><build><plugins><plugin>
<artifactId>maven-surefire-plugin</artifactId>
<configuration><forkCount>1</forkCount>
<includes><include>**/consensus/choam/**/*Test.java</include></includes></configuration>
</plugin></plugins></build></profile></profiles>"
  printf '  test-sim2:\n    steps:\n      - run: ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-5 --file pom.xml\n' >> "$W"
  cat > "$D/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unnamed": [],
 "one_jvm": [["ci-batch-5", "**/consensus/choam/**/*Test.java", "clusters share the CPUs", "Luciferase-1.2"]]}
X
}
onejvm one;     expect "a pinned one-JVM batch passes" 0 "$D" "one-jvm test files=1"
onejvm nopin;   edit "$SP" "<forkCount>1</forkCount>" ""
expect "the pin removed fails" 1 "$D" "'ci-batch-5' .*must pin <forkCount>1</forkCount>.*found none"
onejvm four;    edit "$SP" "<forkCount>1</forkCount>" "<forkCount>4</forkCount>"
expect "four forks fails" 1 "$D" "must pin <forkCount>1</forkCount>.*found 4"
onejvm prop;    edit "$SP" "<forkCount>1</forkCount>" '<forkCount>${test.forks}</forkCount>'
expect "a property in place of the pin fails" 1 "$D" "must pin <forkCount>1</forkCount>"
onejvm cmt;     edit "$SP" "<forkCount>1</forkCount>" "<!-- <forkCount>1</forkCount> -->"
expect "a commented-out pin fails" 1 "$D" "found none"
onejvm renamed; edit "$SP" "<id>ci-batch-5</id>" "<id>ci-batch-6</id>"; edit "$W" "-Pci-batch-5" "-Pci-batch-6"
expect "the one-JVM profile gone fails" 1 "$D" "'ci-batch-5', which simulation/pom.xml has no profile for"
onejvm moved;   edit "$SP" "<include>**/consensus/choam/**/*Test.java</include>" "<include>**/none/**/*Test.java</include>"
edit "$SP" "<include>**/bubble/**/*Test.java</include>" "<include>**/bubble/**/*Test.java</include><include>**/consensus/choam/**/*Test.java</include>"
expect "its classes moved to another batch fails" 1 "$D" "CTest.java' must run in 'ci-batch-5'.*selected by ci-batch-1"
onejvm gone;    rm "$S/consensus/choam/CTest.java"
expect "a one-JVM glob that matches nothing fails" 1 "$D" "matches no simulation test file"

# --- batch profile invocation ---------------------------------------------------
new nopf;      edit "$W" " -Pci-batch-1 --file" " --file"
expect "batch profile never invoked fails" 1 "$D" "ci-batch-1"
new nopfc;     edit "$W" "xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-1" "xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation"
expect "profile flag removed, comment naming it left: still fails" 1 "$D" "ci-batch-1"
new difcmd;    edit "$W" "-pl alpha" "-pl alpha -Pci-batch-1"; edit "$W" "-pl simulation -Pci-batch-1" "-pl simulation"
expect "-P on a different command than -pl simulation does not count" 1 "$D" "ci-batch-1"
new skipb;     edit "$W" "-pl simulation -Pci-batch-1" "-pl simulation -Pci-batch-1 -DskipTests"
expect "-DskipTests on the batch command means not invoked" 1 "$D" "ci-batch-1"
new cmtb;      edit "$W" "      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-1 --file pom.xml" "      # - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-1 --file pom.xml"
expect "commented-out batch command does not count" 1 "$D" "ci-batch-1"

# --- exclusion list -------------------------------------------------------------
new stale;     cat > "$D/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"],
                ["p/gone/GoneTest.java", "deleted", "Luciferase-1.2"]], "unnamed": []}
X
expect "exclusion entry matching nothing fails" 1 "$D" "GoneTest.java' matches no file"
new covex;     cat > "$D/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"],
                ["p/bubble/FooTest.java", "not needed", "Luciferase-1.2"]], "unnamed": []}
X
expect "exclusion entry matching only covered files fails" 1 "$D" "FooTest.java' matches only files"
new nobead;    cat > "$D/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", ""]], "unnamed": []}
X
expect "exclusion entry without a bead id fails" 1 "$D" "needs \\(glob, reason, bead"
new mp2;       echo 'class Mp2Test {}' > "$S/integration/multiprocess/Mp2Test.java"
expect "a new multiprocess test fails until someone lists it (no blanket glob)" 1 "$D" "Mp2Test.java"

# --- unnamed @Test files --------------------------------------------------------
new un;        printf 'class ThingBenchmark {\n  @Test void t() {}\n}\n' > "$S/ThingBenchmark.java"
expect "@Test in a file no include matches fails" 1 "$D" "ThingBenchmark.java' contains @Test"
new unok;      printf 'class ThingBenchmark {\n  @Test void t() {}\n}\n' > "$S/ThingBenchmark.java"
cat > "$D/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]],
 "unnamed": [["p/ThingBenchmark.java", "benchmark harness", ["t"]]]}
X
expect "allowlisted @Test file passes" 0 "$D"
new unstale;   cat > "$D/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]],
 "unnamed": [["p/Missing.java", "x"]]}
X
expect "stale allowlist entry fails" 1 "$D" "Missing.java' is stale"
new uncmt;     printf 'class Doc {\n  // @Test is described here\n  /* @Test */\n}\n' > "$S/Doc.java"
expect "@Test only in a comment is ignored" 0 "$D"
new unbub;     printf 'class OkTest {\n  @Test void t() {}\n}\n' > "$S/bubble/OkTest.java"
expect "@Test file matched by an include is not reported" 0 "$D"

# --- workflow: only run: values are commands -----------------------------------
new namel;     edit "$W" "      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml" "      - name: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml
        run: echo nothing"
expect "a step name: that spells a mvnw command is not a command" 1 "$D" "module 'alpha'"
new envl;      edit "$W" "      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml" "      - run: echo nothing
        env:
          NOTE: ./mvnw surefire:test -pl alpha"
expect "an env: value that spells a mvnw command is not a command" 1 "$D" "module 'alpha'"
new blk;       edit "$W" "      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml" "      - name: tests
        run: |
          echo start
          xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml"
expect "a command inside a run: | block counts" 0 "$D"
new blkf;      edit "$W" "      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml" "      - run: >-
          xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml"
expect "a command in a run: >- folded block counts" 0 "$D"
new blkn;      edit "$W" "      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml" "      - run: |
          echo start
      - name: ./mvnw surefire:test -pl alpha
        uses: some/action@v1"
expect "a block ends at the next step; a later name: line is not read into it" 1 "$D" "module 'alpha'"

# --- more test annotations in unnamed files -------------------------------------
new qual;      printf 'class ThingBenchmark {\n  @org.junit.jupiter.api.Test void t() {}\n}\n' > "$S/ThingBenchmark.java"
expect "fully qualified @org.junit.jupiter.api.Test in an unnamed file fails" 1 "$D" "ThingBenchmark.java' contains @Test"
for ann in ParameterizedTest RepeatedTest TestFactory; do
  new "ann$ann"; printf 'class ThingBenchmark {\n  @%s void t() {}\n}\n' "$ann" > "$S/ThingBenchmark.java"
  expect "@$ann in an unnamed file fails" 1 "$D" "ThingBenchmark.java' contains @Test"
done
new annother;  printf 'class Thing {\n  @TestOnly void t() {}\n}\n' > "$S/Thing.java"
expect "@TestOnly is not a test annotation" 0 "$D"

# --- unparseable inputs exit 2, not 1 -------------------------------------------
new trunc;     printf '<project xmlns="http://maven.apache.org/POM/4.0.0"><modules><module>alpha' > "$RP"
expect "truncated root pom is exit 2" 2 "$D" "cannot parse .*pom.xml"
new truncs;    printf '<project><profiles><profile>' > "$SP"
expect "truncated simulation pom is exit 2" 2 "$D" "cannot parse .*simulation/pom.xml"

# --- the script itself ----------------------------------------------------------
PY="$HERE/check_ci_coverage.py"
if python3 -I -OO "$PY" --help >/dev/null 2>&1; then echo "ok - --help works without docstrings (python -OO)"; pass=$((pass + 1)); else echo "not ok - --help under python -OO"; bad=$((bad + 1)); fi
if python3 -I - "$PY" <<'P'
import ast, sys
doc = " ".join(ast.get_docstring(ast.parse(open(sys.argv[1]).read())).split())
sys.exit(0 if "Only .github/workflows/maven.yml is read" in doc else 1)
P
then echo "ok - docstring says only maven.yml is read"; pass=$((pass + 1)); else echo "not ok - docstring does not say only maven.yml is read"; bad=$((bad + 1)); fi
stamp="$(sed -n "s/.*today's counts, \([0-9-]*\)).*/\1/p" "$PY" | head -1)"
if [ -n "$stamp" ] && [ ! "$stamp" \> "$(date -u +%F)" ]; then echo "ok - FLOORS comment date $stamp is not in the future"; pass=$((pass + 1)); else echo "not ok - FLOORS comment date '$stamp' missing or after $(date -u +%F)"; bad=$((bad + 1)); fi

# --- skipped-in-CI list ---------------------------------------------------------
GATED='import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;
class GatedTest {
  @DisabledIfEnvironmentVariable(named = "CI", matches = "true", disabledReason = "flaky (see x(y))")
  @Test void t() {}
}'
skip_lists() {  # skip_lists DIR ENTRY_JSON
  cat > "$1/lists.json" <<X
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unnamed": [],
 "skipped_in_ci": [$2]}
X
}
new ski;       printf '%s\n' "$GATED" > "$S/bubble/GatedTest.java"; skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", "Luciferase-1.3"]'; add_packages "$D"; write_gates "$D"
expect "batch-covered class with the CI gate, listed as skipped in CI, passes" 0 "$D" "skipped-in-CI entries checked=1"
new skirev;    printf 'import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;\nclass GatedTest {\n  @DisabledIfEnvironmentVariable(disabledReason = "flaky (see x(y))", named = "CI", matches = "true")\n  @Test void t() {}\n}\n' > "$S/bubble/GatedTest.java"
skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", "Luciferase-1.3"]'; add_packages "$D"; write_gates "$D"
expect "gate with disabledReason before named is recognised" 0 "$D" "skipped-in-CI entries checked=1"
new skino;     printf 'class GatedTest {\n  @Test void t() {}\n}\n' > "$S/bubble/GatedTest.java"; skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", "Luciferase-1.3"]'
expect "listed class that lost the CI gate fails" 1 "$D" "GatedTest.java' no longer carries"
new skicm;     printf 'class GatedTest {\n  // @DisabledIfEnvironmentVariable(named = "CI")\n  @Test void t() {}\n}\n' > "$S/bubble/GatedTest.java"; skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", "Luciferase-1.3"]'
expect "CI gate only in a comment does not count" 1 "$D" "no longer carries"
new skienv;    printf 'import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;\nclass GatedTest {\n  @DisabledIfEnvironmentVariable(named = "HOME", matches = "x")\n  @Test void t() {}\n}\n' > "$S/bubble/GatedTest.java"; skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", "Luciferase-1.3"]'
expect "a gate on another variable than CI does not count" 1 "$D" "no longer carries"
new skiun;     mkdir -p "$S/orphan"; printf '%s\n' "$GATED" > "$S/orphan/GatedTest.java"; skip_lists "$D" '["p/orphan/GatedTest.java", "skips under CI", "Luciferase-1.3"]'
expect "listed class that no batch covers fails as stale" 1 "$D" "no ci-batch-N covers"
new skigone;   skip_lists "$D" '["p/bubble/NoSuchTest.java", "skips under CI", "Luciferase-1.3"]'
expect "skipped-in-CI entry matching nothing fails" 1 "$D" "NoSuchTest.java' matches no file"
new skibead;   printf '%s\n' "$GATED" > "$S/bubble/GatedTest.java"; skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", ""]'
expect "skipped-in-CI entry without a bead id fails" 1 "$D" "SKIPPED_IN_CI entry .* needs"

# --- a class in two batches -------------------------------------------------------
# second_batch DIR INCLUDE [EXCLUDE] : add a ci-batch-2 profile and a workflow command that runs it.
second_batch() {
  local d="$1" exc=""
  [ -n "${3:-}" ] && exc="<excludes><exclude>$3</exclude></excludes>"
  edit "$d/simulation/pom.xml" "  </profiles>" "    <profile>
      <id>ci-batch-2</id>
      <build><plugins><plugin>
        <artifactId>maven-surefire-plugin</artifactId>
        <configuration><includes>
          <include>$2</include>
        </includes>$exc</configuration>
      </plugin></plugins></build>
    </profile>
  </profiles>"
  edit "$d/.github/workflows/maven.yml" "  test-other:" "  test-sim2:
    steps:
      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-2 --file pom.xml
  test-other:"
}
new dup;       second_batch "$D" '**/bubble/deep/*Test.java'
expect "a class that two batches include fails" 1 "$D" "DeepTest.java' matches 2 batches \\(ci-batch-1, ci-batch-2\\)"
new dupmany;   second_batch "$D" '**/bubble/**/*Test.java'
expect "every class that two batches include is named" 1 "$D" "FooTest.java' matches 2 batches"
new disjoint;  mkdir -p "$S/other"; echo 'class OtherTest {}' > "$S/other/OtherTest.java"; second_batch "$D" '**/other/*Test.java'
expect "two batches with disjoint includes pass" 0 "$D" "in-two-batches=0"
new dupexc;    second_batch "$D" '**/bubble/**/*Test.java' '**/bubble/*Test.java'
expect "a batch <exclude> that removes only part of an overlap leaves the rest failing" 1 "$D" "DeepTest.java' matches 2 batches"
new dupexc2;   second_batch "$D" '**/bubble/**/*Test.java' '**/bubble/**/*Test.java'
expect "a batch <exclude> that removes the whole overlap passes" 0 "$D" "in-two-batches=0"

# --- a package statement that disagrees with the directory (Luciferase-8znoq.84) ----
new pkgok;     printf 'package p.bubble;\nclass WrongTest {}\n' > "$S/bubble/WrongTest.java"
expect "package matching its directory passes" 0 "$D" "package-mismatches=0"
new pkgwrong;  printf 'package p;\nclass WrongTest {}\n' > "$S/bubble/WrongTest.java"
expect "package shorter than the directory fails and the output names both" 1 "$D" "bubble/WrongTest.java' declares package 'p' but sits in the directory for 'p.bubble'"
new pkgother;  printf 'package q.bubble;\nclass WrongTest {}\n' > "$S/bubble/WrongTest.java"
expect "a different package root fails" 1 "$D" "WrongTest.java' declares package 'q.bubble'"
new pkgnone;   printf '/*nopkg*/\nclass WrongTest {}\n' > "$S/bubble/WrongTest.java"
expect "no package statement in a subdirectory fails" 1 "$D" "declares package '\(none\)'"
new pkgroot;   printf 'package p;\nclass RootTest {}\n' > "$D/alpha/src/test/java/RootTest.java"
expect "a package statement in the source root fails" 1 "$D" "alpha/src/test/java/RootTest.java' declares package 'p' but sits in the directory for '\(the source root\)'"
new pkgalpha;  mkdir -p "$D/alpha/src/test/java/x"; printf 'package y;\nclass XTest {}\n' > "$D/alpha/src/test/java/x/XTest.java"
expect "a mismatch in a non-simulation module fails" 1 "$D" "alpha/src/test/java/x/XTest.java' declares package 'y'"
new pkgit;     mkdir -p "$D/simulation/src/integration-test/java/z"; printf 'package w;\nclass ZTest {}\n' > "$D/simulation/src/integration-test/java/z/ZTest.java"
expect "a mismatch under src/integration-test fails" 1 "$D" "integration-test/java/z/ZTest.java' declares package 'w'"
new pkgcmt;    printf '// package nope;\n/* package nope2; */\npackage p.bubble;\nclass WrongTest {}\n' > "$S/bubble/WrongTest.java"
expect "package statements inside comments are ignored" 0 "$D"
new pkgmain;   printf '/*nopkg*/\nclass C {}\n' > "$D/beta/src/main/java/B.java"; mkdir -p "$D/beta/src/main/java/m"; printf 'package other;\nclass M {}\n' > "$D/beta/src/main/java/m/M.java"
expect "main sources are not checked" 0 "$D"


# --- a test file's top-level class carries the file's name (Luciferase-vhgu7) ---------
new nmok;      printf 'class HelperA {}\nclass NmTest {\n  @Test void t() { Object o = Foo.class; String s = "class Q {"; }\n}\n' > "$S/bubble/NmTest.java"
expect "a file that declares a class of its own name (and a helper) passes" 0 "$D" "name-mismatches=0"
new nmbad;     printf 'class OtherTest {\n  @Test void t() {}\n}\n' > "$S/bubble/NmTest.java"
expect "a test file whose class has another name fails and names both" 1 "$D" "bubble/NmTest.java' has test methods but declares no top-level type named like the file \\(declares OtherTest\\)"
new nmnest;    printf 'class Outer {\n  static class NmTest {\n    @Test void t() {}\n  }\n}\n' > "$S/bubble/NmTest.java"
expect "a class of the file's name nested in another does not count" 1 "$D" "declares Outer"
new nmhelp;    printf 'class Whatever {\n  void helper() {}\n}\n' > "$S/bubble/NmHelper.java"
expect "a helper file with no test methods is not name-checked" 0 "$D"
new nmcmt;     printf '// @Test class NmTest\n/* @Test */\nclass Plain {}\n' > "$S/bubble/NmTest.java"
expect "@Test only in a comment does not make the file a test file" 0 "$D"
new nmrec;     printf 'record NmTest(int x) {\n  @Test void t() {}\n}\n' > "$S/bubble/NmTest.java"
expect "a record named like the file passes" 0 "$D"

# --- the effective surefire excludes keep the nested-class exclusion (Luciferase-8znoq.70) ---
new exsim;     edit "$SP" "      <exclude>**/*\$*</exclude>
" ""
expect "a module whose own <excludes> replace the root list and lack **/*\$* fails" 1 "$D" "module 'simulation': the effective surefire <excludes> \\(\\*\\*/integration/multiprocess/\\*\\*/\\*Test.java; module list\\) lack"
new exroot;    edit "$RP" "<exclude>**/*\$*</exclude>" "<exclude>**/*Benchmark*.java</exclude>"
expect "the inherited root list without **/*\$* fails the modules that use it" 1 "$D" "module 'alpha': the effective surefire <excludes> .*root list\\) lack"
new exalpha;   printf '<project><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><excludes><exclude>${slow}</exclude><exclude>**/*$*</exclude></excludes></configuration></plugin></plugins></build></project>' > "$D/alpha/pom.xml"
expect "a module that restates **/*\$* in its own <excludes> passes" 0 "$D" "surefire configurations checked=2"
new exalpha2;  printf '<project><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><excludes><exclude>**/*Slow*.java</exclude></excludes></configuration></plugin></plugins></build></project>' > "$D/alpha/pom.xml"
expect "a module <excludes> without **/*\$* fails even when the root list has it" 1 "$D" "module 'alpha': .*module list\\) lack"

new exnone;    edit "$RP" "<configuration><excludes><exclude>**/*\$*</exclude></excludes></configuration>" ""
edit "$SP" "    <configuration><excludes>
      <exclude>**/integration/multiprocess/**/*Test.java</exclude>
      <exclude>**/*\$*</exclude>
    </excludes></configuration>
" ""
expect "a module with no <excludes> anywhere keeps surefire's default, which excludes nested classes: no failure" 0 "$D" "surefire configurations checked=2"

# --- failsafe (Luciferase-8znoq.70, Luciferase-8znoq.61) -------------------------------
new fsskip;    edit "$SP" '<skipTests>${skipTests}</skipTests>' ''
expect "failsafe without the skipTests binding fails" 1 "$D" "module 'simulation' configures maven-failsafe-plugin without <skipTests>"
new fsprop;    edit "$RP" "<properties><skipTests>false</skipTests></properties>" ""
expect "the binding without a root skipTests property fails" 1 "$D" "root pom defines no skipTests property"
new fsweek;    rm "$D/.github/workflows/weekly-integration.yml"
expect "no weekly failsafe workflow while a test only failsafe runs fails" 1 "$D" "weekly-integration.yml does not exist"
new fsweek2;   edit "$D/.github/workflows/weekly-integration.yml" "failsafe:verify -pl simulation" "failsafe:verify -pl simulation -DskipTests"
expect "a weekly failsafe command with -DskipTests does not count" 1 "$D" "weekly-integration.yml has no command that runs a failsafe goal"
new fsweek3;   edit "$D/.github/workflows/weekly-integration.yml" "failsafe:integration-test failsafe:verify -pl simulation" "surefire:test -pl simulation"
expect "a weekly surefire command is not a failsafe run" 1 "$D" "has no command that runs a failsafe goal"
new fsother;   mkdir -p "$D/alpha/src/integration-test/java/x"; printf 'package x;\nclass ItTest {\n  @Test void t() {}\n}\n' > "$D/alpha/src/integration-test/java/x/ItTest.java"
expect "integration-test sources in a module the weekly run does not run fail" 1 "$D" "module 'alpha' has sources under src/integration-test/java"

# --- every test job gates build-status; a targeted run leaves no report -----------------
new nbs;       edit "$W" "needs: [test-sim, test-other, test-sim2]" "needs: [test-sim, test-sim2]"
expect "a test job missing from the needs of build-status fails" 1 "$D" "job 'test-other' runs tests but is not in the needs of build-status"
new nbs2;      edit "$W" "needs: [test-sim, test-other, test-sim2]" "needs:
      - test-sim
      - test-other
      - test-sim2"
expect "a block-list needs is read" 0 "$D" "test jobs=2"
new nbs3;      edit "$W" "  build-status:" "  gate:"
expect "no build-status job fails" 1 "$D" "no build-status job"
new warm;      edit "$W" "      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml" "      - run: |
          ./mvnw -batch-mode surefire:test -pl alpha -Dtest=ATest --file pom.xml"
expect "a targeted test run in a job that is not summarized, with no rm of its report, fails" 1 "$D" "job 'compile' runs a targeted test of module 'alpha' \\(-Dtest\\) without a later .rm -rf alpha/target/surefire-reports"
new warm2;     edit "$W" "      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml" "      - run: |
          ./mvnw -batch-mode surefire:test -pl alpha -Dtest=ATest --file pom.xml
          rm -rf alpha/target/surefire-reports"
expect "the same run followed by the rm of that module's reports passes" 0 "$D" "targeted runs checked=1"
new warm3;     edit "$W" "      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml" "      - run: |
          ./mvnw -batch-mode surefire:test -pl alpha -Dtest=ATest --file pom.xml
          rm -rf beta/target/surefire-reports"
expect "the rm of another module's reports does not count" 1 "$D" "targeted test of module 'alpha'"
new warm4;     edit "$W" "      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml" "      - run: |
          rm -rf alpha/target/surefire-reports
          ./mvnw -batch-mode surefire:test -pl alpha -Dtest=ATest --file pom.xml"
expect "an rm before the run does not count" 1 "$D" "targeted test of module 'alpha'"

# --- the CI gates are recorded with their reasons (Luciferase-8znoq.61, Luciferase-8znoq.85) ---
GATE_A='import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;
class GateTest {
  @DisabledIfEnvironmentVariable(named = "CI", matches = "true",
      disabledReason = "flaky: " + "packet loss")
  @Test void t() {}
}'
new gnone;     printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"
expect "a gated test file missing from the inventory fails" 1 "$D" "bubble/GateTest.java' has a test that does not execute in CI \\(1 CI gate annotation\\(s\\), 0 CI read\\(s\\), 0 @Disabled, 0 @EnabledIfEnvironmentVariable, 0 @RequiresJavaFX, 0 hardware assumption\\(s\\), 0 platform or version condition\\(s\\)\\) but is not in .github/ci-gated-tests.json: run .scripts/check-ci-coverage.sh --write-ci-gates."
new grec;      printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
expect "after the inventory is written the gate passes" 0 "$D" "CI gates: files=1 annotations=1 CI reads=0"
if grep -q '"flaky: packet loss"' "$D/.github/ci-gated-tests.json"; then echo "ok - the inventory holds the joined disabledReason"; pass=$((pass + 1)); else echo "not ok - inventory reason"; cat "$D/.github/ci-gated-tests.json"; bad=$((bad + 1)); fi
new gchg;      printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
edit "$S/bubble/GateTest.java" "packet loss" "heap growth"
expect "a changed reason fails until the inventory is regenerated" 1 "$D" "GateTest.java': the gate changed"
new gstale;    printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
printf 'class GateTest {\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "a recorded file that lost its gate is stale" 1 "$D" "GateTest.java' is in .github/ci-gated-tests.json but no test in it skips itself any more \\(stale\\): run .scripts/check-ci-coverage.sh --write-ci-gates."
new gnoreason; printf 'class GateTest {\n  @DisabledIfEnvironmentVariable(named = "CI", matches = "true")\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
expect "a CI gate without a disabledReason fails even when recorded" 1 "$D" "1 @DisabledIfEnvironmentVariable\\(named = \"CI\"\\) without a disabledReason"
new gread;     printf 'class ReadTest {\n  @Test void t() { org.junit.jupiter.api.Assumptions.assumeFalse("true".equals(System.getenv("CI"))); }\n}\n' > "$S/bubble/ReadTest.java"
expect "a read of the CI environment variable is a gate that has to be recorded" 1 "$D" "ReadTest.java' has a test that does not execute in CI \\(0 CI gate annotation\\(s\\), 1 CI read"
new gcmt;      printf 'class CmtTest {\n  // System.getenv("CI")\n  @Test void t() {}\n}\n' > "$S/bubble/CmtTest.java"
expect "a CI read inside a comment is not a gate" 0 "$D" "CI reads=0"
new gmiss;     rm "$D/.github/ci-gated-tests.json"
expect "a missing inventory file is exit 2" 2 "$D" "cannot read the CI gate inventory"
new gother;    printf 'class GateTest {\n  @DisabledIfEnvironmentVariable(named = "HOME", matches = "x", disabledReason = "r")\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "a gate on another variable than CI is not an inventory entry" 0 "$D" "CI gates: files=0"
new gfloor;    out="$(bash "$CHECK" --root "$D" --exclusions-json "$D/lists.json" --min-modules 1 --min-modules-with-tests 1 --min-batches 1 --min-sim-tests 1 --min-pkg-files 1 --min-ci-gate-files 5 2>&1)"; got=$?
if [ "$got" = 2 ] && printf '%s' "$out" | grep -q 'ci gate files, floor is 5'; then echo "ok - the CI gate floor is a non-vacuity floor"; pass=$((pass + 1)); else echo "not ok - ci gate floor: exit $got"; echo "$out"; bad=$((bad + 1)); fi

new gdec;      printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
python3 -I - "$D/.github/ci-gated-tests.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
for v in d["files"].values():
    v["decision"] = ""
json.dump(d, open(sys.argv[1], "w"), indent=1)
PY
expect "an inventory entry without a decision fails" 1 "$D" "GateTest.java' has no decision in .github/ci-gated-tests.json"
new gdec2;     printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
edit "$S/bubble/GateTest.java" "packet loss" "heap growth"
bash "$CHECK" --root "$D" --exclusions-json "$D/lists.json" "${SMALL[@]}" --write-ci-gates >/dev/null 2>&1
if grep -q 'the fixture gate stays out of CI on purpose' "$D/.github/ci-gated-tests.json" && grep -q 'heap growth' "$D/.github/ci-gated-tests.json"; then echo "ok - regenerating keeps the decision and takes the new reason"; pass=$((pass + 1)); else echo "not ok - decision lost on regenerate"; cat "$D/.github/ci-gated-tests.json"; bad=$((bad + 1)); fi
# An owner-accepted decision passes like a proposal, must also say why, and is a proposal again once its gate changes.
set_decision() { python3 -I - "$1/.github/ci-gated-tests.json" "$2" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
for v in d["files"].values():
    v["decision"] = sys.argv[2]
json.dump(d, open(sys.argv[1], "w"), indent=1)
PY
}
new gdec4;     printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
set_decision "$D" "accepted: the fixture gate stays out of CI on purpose (owner, 2026-12-22)"
expect "an owner-accepted decision passes" 0 "$D"
set_decision "$D" "accepted: x"
expect "an accepted decision that says nothing fails" 1 "$D" "GateTest.java' has no decision in .github/ci-gated-tests.json"
set_decision "$D" "accepted: the fixture gate stays out of CI on purpose (owner, 2026-12-22)"
bash "$CHECK" --root "$D" --exclusions-json "$D/lists.json" "${SMALL[@]}" --write-ci-gates >/dev/null 2>&1
if grep -q '"accepted: the fixture gate' "$D/.github/ci-gated-tests.json"; then echo "ok - regenerating an unchanged gate keeps its accepted decision"; pass=$((pass + 1)); else echo "not ok - regenerating an unchanged gate keeps its accepted decision"; bad=$((bad + 1)); fi
edit "$S/bubble/GateTest.java" "packet loss" "heap growth"
bash "$CHECK" --root "$D" --exclusions-json "$D/lists.json" "${SMALL[@]}" --write-ci-gates >/dev/null 2>&1
if grep -q '"proposed: the fixture gate stays out of CI on purpose"' "$D/.github/ci-gated-tests.json"; then echo "ok - an accepted decision is a proposal again when its gate changes"; pass=$((pass + 1)); else echo "not ok - an accepted decision is a proposal again when its gate changes"; bad=$((bad + 1)); fi
new gdec3;     printf 'class GateTest {\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"; add_packages "$D"
python3 -I - "$D/.github/ci-gated-tests.json" <<'PY'
import json, sys
json.dump({"files": {"simulation/src/test/java/p/bubble/Gone.java": {"decision": "proposed: it was there once"}}}, open(sys.argv[1], "w"))
PY
bash "$CHECK" --root "$D" --exclusions-json "$D/lists.json" "${SMALL[@]}" --write-ci-gates >/dev/null 2>&1
if grep -q 'Gone.java' "$D/.github/ci-gated-tests.json"; then echo "not ok - a stale entry survived regeneration"; bad=$((bad + 1)); else echo "ok - regenerating drops an entry whose test no longer skips"; pass=$((pass + 1)); fi
new gchg2;     printf '%s\n' "$GATE_A" > "$S/bubble/GateTest.java"; add_packages "$D"; write_gates "$D"
edit "$S/bubble/GateTest.java" "packet loss" "heap growth"
expect "the changed-gate message names the regenerate command and what changed" 1 "$D" "reasons: \\['flaky: packet loss'\\] recorded, \\['flaky: heap growth'\\] in the source\\): run .scripts/check-ci-coverage.sh --write-ci-gates. and commit the file"
new gdis;      printf 'import org.junit.jupiter.api.Disabled;\nclass GateTest {\n  @org.junit.jupiter.api.Disabled("not built yet")\n  @Test void t() {}\n  @Disabled\n  @Test void u() {}\n}\n' > "$S/bubble/GateTest.java"
expect "a @Disabled test (qualified or not) is an inventory entry" 1 "$D" "GateTest.java' has a test that does not execute in CI \\(0 CI gate annotation\\(s\\), 0 CI read\\(s\\), 2 @Disabled"
add_packages "$D"; write_gates "$D"
expect "the recorded @Disabled passes, with the reason text" 0 "$D" "@Disabled=2"
if grep -q '"not built yet"' "$D/.github/ci-gated-tests.json"; then echo "ok - the @Disabled reason is recorded"; pass=$((pass + 1)); else echo "not ok - @Disabled reason"; bad=$((bad + 1)); fi
new gdisc;     printf 'class GateTest {\n  // @Disabled("x")\n  String s = "@Disabled";\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "@Disabled in a comment or a string is not a gate" 0 "$D" "@Disabled=0"
new gen;       printf 'class GateTest {\n  @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs a GPU")\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "an @EnabledIfEnvironmentVariable test is an inventory entry" 1 "$D" "1 @EnabledIfEnvironmentVariable, 0 @RequiresJavaFX, 0 hardware"
new gfx;       printf 'class GateTest {\n  @RequiresJavaFX\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "a @RequiresJavaFX test is an inventory entry" 1 "$D" "0 @EnabledIfEnvironmentVariable, 1 @RequiresJavaFX, 0 hardware"
new gqual;     printf 'class GateTest {\n  @org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable(named = "CI", matches = "true", disabledReason = "r")\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "a fully qualified CI gate is recognised" 1 "$D" "GateTest.java' has a test that does not execute in CI \\(1 CI gate annotation"

# --- assumptions on a hardware probe, CIEnvironmentCheck reads, and the policy-read marker (Luciferase-8znoq.61) ---
new gasm;      printf 'class GateTest {\n  @Test void t() { Assumptions.assumeTrue(AbstractOpenCLRenderer.isOpenCLAvailable(), "no OpenCL device"); }\n}\n' > "$S/bubble/GateTest.java"
expect "an assumption on an OpenCL probe is an inventory entry" 1 "$D" "GateTest.java' has a test that does not execute in CI \\(0 CI gate annotation\\(s\\), 0 CI read\\(s\\), 0 @Disabled, 0 @EnabledIfEnvironmentVariable, 0 @RequiresJavaFX, 1 hardware assumption"
add_packages "$D"; write_gates "$D"
expect "the recorded hardware assumption passes" 0 "$D" "hardware assumptions=1"
if grep -q '"no OpenCL device"' "$D/.github/ci-gated-tests.json"; then echo "ok - the assumption message is recorded"; pass=$((pass + 1)); else echo "not ok - assumption message"; bad=$((bad + 1)); fi
new gasm2;     printf 'class GateTest {\n  @Test void t() { Assumptions.assumeFalse(false, "x"); assumeTrue(Files.exists(DATASET), "dataset missing"); assumeTrue(underSurefire || path != null, "property"); }\n}\n' > "$S/bubble/GateTest.java"
expect "assumptions on a file or a property are not gates" 0 "$D" "hardware assumptions=0"
new gasm3;     printf 'class GateTest {\n  @Test void t() { Assumptions.assumeTrue(false, "GPU not available"); }\n}\n' > "$S/bubble/GateTest.java"
expect "assumeTrue(false, a GPU message) is an inventory entry" 1 "$D" "1 hardware assumption"
new gasm4;     printf 'class GateTest {\n  // assumeTrue(isOpenCLAvailable())\n  String s = "assumeTrue(openclAvailable)";\n  @Test void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "an assumption in a comment or a string is not a gate" 0 "$D" "hardware assumptions=0"
new gcie;      printf 'class GateTest {\n  @Test void t() { if (CIEnvironmentCheck.isRunningInCI()) { return; } }\n}\n' > "$S/bubble/GateTest.java"
expect "a call of CIEnvironmentCheck.isRunningInCI() is a CI read" 1 "$D" "0 CI gate annotation\\(s\\), 1 CI read\\(s\\)"
new gcie2;     printf 'class CIEnvironmentCheck {\n  public static boolean isRunningInCI() { return true; }\n}\n' > "$S/bubble/CIEnvironmentCheck.java"
expect "the declaration of isRunningInCI is not a read" 0 "$D" "CI reads=0"
POLICY_A='class PolicyTest {
  static Outcome outcome() {
    // ci-policy-read: outcome picks fail or skip for a GLFW failure; on a Linux runner it fails the test
    return decide(System.getenv("CI"));
  }
  @Test void t() {}
}'
new gpol;      printf '%s\n' "$POLICY_A" > "$S/bubble/PolicyTest.java"
expect "a marked CI read in a method that names it decides a policy and is not a gate" 0 "$D" "CI gates: files=0 .* CI policy reads=1"
new gpol2;     printf '%s\n' "$POLICY_A" | grep -v "ci-policy-read" > "$S/bubble/PolicyTest.java"
expect "the same read without the marker is a gate" 1 "$D" "PolicyTest.java' has a test that does not execute in CI \\(0 CI gate annotation\\(s\\), 1 CI read"
new gpol3;     printf 'class PolicyTest {\n  // ci-policy-read: nothing to see here at all\n  int x = 1;\n  @Test void t() {}\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker with no CI read next to it fails" 1 "$D" "ci-policy-read marker with no read of CI on its line or the next"
new gpol4;     printf 'class PolicyTest {\n  @Test void t() {\n    // ci-policy-read: t looks like a policy but skips\n    Assumptions.assumeFalse("true".equals(System.getenv("CI")));\n  }\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker on a read in a method that assumes fails" 1 "$D" "method 't' assumes, aborts or returns early"
new gpol5;     printf 'class PolicyTest {\n  // ci-policy-read:\n  boolean ci = System.getenv("CI") != null;\n  @Test void t() {}\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker without a reason fails" 1 "$D" "ci-policy-read marker without a reason"
new gpol6;     printf 'class PolicyTest {\n  boolean ci = System.getenv("CI") != null; // ci-policy-read: a field keeps the value for later\n  @Test void t() {}\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker on a read in a field fails" 1 "$D" "the read is outside a method"
new gpol7;     printf 'class PolicyTest {\n  boolean m() {\n    // ci-policy-read: m marks the first read only, not the second\n    boolean a = System.getenv("CI") != null;\n    boolean b = System.getenv("CI") == null;\n    return a;\n  }\n  @Test void t() {}\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker covers the read next to it only: the other read is a gate" 1 "$D" "1 CI read"
new gpol8;     printf 'class PolicyTest {\n  boolean m() {\n    // ci-policy-read: picks fail or skip\n    return System.getenv("CI") != null;\n  }\n  @Test void t() {}\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker whose reason does not name the method fails" 1 "$D" "the reason does not name the method 'm'"
# the three ways the marker hid a skip (code review of 1efa4bfc): a stored value, a string, a block comment
new gzza;      printf 'class PolicyTest {\n  @Test void t() {\n    // ci-policy-read: t keeps the value\n    boolean ci = System.getenv("CI") != null;\n    int x = 1;\n    Assumptions.assumeFalse(ci);\n  }\n}\n' > "$S/bubble/PolicyTest.java"
expect "a read whose value is assumed two lines later fails (ZzA)" 1 "$D" "method 't' assumes, aborts or returns early"
new gzzb;      printf 'class PolicyTest {\n  @Test void t() {\n    String s = "// ci-policy-read: t is a policy";\n    if (System.getenv("CI") != null) return;\n  }\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker inside a string literal is not a marker: the read is a gate (ZzB)" 1 "$D" "PolicyTest.java' has a test that does not execute in CI \\(0 CI gate annotation\\(s\\), 1 CI read"
new gzzc;      printf 'class PolicyTest {\n  @Test void t() {\n    /* // ci-policy-read: t is a policy */\n    boolean ci = System.getenv("CI") != null;\n    if (ci) { Assumptions.assumeTrue(false, "x"); }\n  }\n}\n' > "$S/bubble/PolicyTest.java"
expect "a marker inside a block comment is not a marker: the read is a gate (ZzC)" 1 "$D" "PolicyTest.java' has a test that does not execute in CI \\(0 CI gate annotation\\(s\\), 1 CI read"
new gzzd;      printf 'class PolicyTest {\n  static boolean skipHere() {\n    // ci-policy-read: skipHere answers whether this is CI\n    return System.getenv("CI") != null;\n  }\n  @Test void t() { Assumptions.assumeFalse(skipHere()); }\n}\n' > "$S/bubble/PolicyTest.java"
expect "a read returned from a method whose caller assumes fails" 1 "$D" "method 't' calls 'skipHere' and assumes, aborts or returns early"
new gzze;      printf 'class PolicyTest {\n  static boolean skipHere() {\n    // ci-policy-read: skipHere answers whether this is CI\n    return System.getenv("CI") != null;\n  }\n  @Test void t() { if (skipHere()) { return; } }\n}\n' > "$S/bubble/PolicyTest.java"
expect "a read returned from a method whose caller returns early fails" 1 "$D" "method 't' calls 'skipHere' and assumes, aborts or returns early"
new gzzf;      printf 'class PolicyTest {\n  static Outcome outcome() {\n    // ci-policy-read: outcome picks fail or skip\n    return decide(System.getenv("CI"));\n  }\n  @Test void t() { assertEquals(Outcome.FAIL, outcome()); }\n}\n' > "$S/bubble/PolicyTest.java"
expect "a read whose caller only asserts is a policy" 0 "$D" "CI policy reads=1"
# platform and version conditions, assumingThat and abort
new gcond;     printf 'class GateTest {\n  @Test @DisabledOnOs(value = OS.MAC, disabledReason = "needs the first thread") void t() {}\n}\n' > "$S/bubble/GateTest.java"
expect "a @DisabledOnOs test is an inventory entry" 1 "$D" "0 hardware assumption\\(s\\), 1 platform or version condition\\(s\\)\\) but is not in"
new gcond2;    printf 'class GateTest {\n  @Test @EnabledOnJre(JRE.JAVA_25) void a() {}\n  @Test @EnabledIf("probe") void b() {}\n}\n' > "$S/bubble/GateTest.java"
expect "@EnabledOnJre and @EnabledIf count as conditions" 1 "$D" "2 platform or version condition\\(s\\)"
new gcond3;    printf 'class GateTest {\n  @Test @EnabledIfEnvironmentVariable(named = "X", matches = "y", disabledReason = "r") void a() {}\n}\n' > "$S/bubble/GateTest.java"
expect "@EnabledIfEnvironmentVariable is not also a condition" 1 "$D" "1 @EnabledIfEnvironmentVariable, 0 @RequiresJavaFX, 0 hardware assumption\\(s\\), 0 platform or version condition"
new gabort;    printf 'class GateTest {\n  @Test void t() { Assumptions.abort("no device"); }\n}\n' > "$S/bubble/GateTest.java"
expect "Assumptions.abort is an inventory entry" 1 "$D" "1 hardware assumption"
new gthat;     printf 'class GateTest {\n  @Test void t() { Assumptions.assumingThat(isOpenCLAvailable(), () -> run()); }\n}\n' > "$S/bubble/GateTest.java"
expect "assumingThat on a hardware probe is an inventory entry" 1 "$D" "1 hardware assumption"
new gthat2;    printf 'class GateTest {\n  @Test void t() { Assumptions.assumingThat(Files.exists(P), () -> run()); }\n}\n' > "$S/bubble/GateTest.java"
expect "assumingThat on a file is not scanned (documented limit)" 0 "$D" "hardware assumptions=0"

# --- the default run selects every test class of a module (check 15, Luciferase-8znoq.70) ---
A="alpha/src/test/java"
# alpha_excludes GLOB... : give alpha its own surefire <excludes> (with the nested-class exclusion).
alpha_excludes() {
  local x="" g
  for g in "$@"; do x="$x<exclude>$g</exclude>"; done
  printf '<project><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><excludes>%s<exclude>**/*$*</exclude></excludes></configuration></plugin></plugins></build></project>' "$x" > "$D/alpha/pom.xml"
}
new selok;    echo 'class DropTest { @Test void t() {} }' > "$D/$A/DropTest.java"
expect "a test class the default run selects passes" 0 "$D" "selection-checked=1 outside-default-run: performance-tagged=0 listed=0"
new seldrop;  echo 'class DropTest { @Test void t() {} }' > "$D/$A/DropTest.java"; alpha_excludes '**/Drop*.java'
expect "a test class dropped by a new module <exclude> fails" 1 "$D" "test class 'alpha/src/test/java/DropTest.java' is outside the default test run of module 'alpha': the effective surefire <excludes> pattern \\*\\*/Drop\\*\\.java"
new seldroproot; echo 'class DropTest { @Test void t() {} }' > "$D/$A/DropTest.java"
edit "$RP" "<exclude>**/*\$*</exclude>" "<exclude>**/*\$*</exclude><exclude>**/DropTest.java</exclude>"
expect "a test class dropped by a new root <exclude> fails" 1 "$D" "test class 'alpha/src/test/java/DropTest.java' is outside"
new selname;  echo 'class Drop { @Test void t() {} }' > "$D/$A/Drop.java"
expect "a test class whose name no include matches fails" 1 "$D" "Drop.java' is outside .*its name matches no surefire <includes>"
new selinc;   echo 'class DropTest { @Test void t() {} }' > "$D/$A/DropTest.java"
printf '<project><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><includes><include>**/A*.java</include></includes></configuration></plugin></plugins></build></project>' > "$D/alpha/pom.xml"
expect "a test class a module <includes> leaves out fails" 1 "$D" "DropTest.java' is outside"
new selinh;   echo 'abstract class BaseContract { @Test void t() {} }' > "$D/$A/BaseContract.java"
echo 'class ImplTest extends BaseContract {}' > "$D/$A/ImplTest.java"; alpha_excludes '**/ImplTest.java'
expect "a dropped class that only inherits its tests fails; its abstract base is not selected" 1 "$D" "1 problem"
new selinh2;  echo 'interface Contract<T> { @Test default void t() {} }' > "$D/$A/Contract.java"
echo 'class ImplTest implements Contract<java.util.List<String>> {}' > "$D/$A/ImplTest.java"; alpha_excludes '**/ImplTest.java'
expect "a dropped class that gets its tests from an interface fails" 1 "$D" "ImplTest.java' is outside"
new selgen;   echo 'class Helper { @Test void t() {} }' > "$D/$A/Helper.java"
echo 'class DropTest extends java.util.ArrayList<Helper> {}' > "$D/$A/DropTest.java"
alpha_excludes '**/DropTest.java' '**/Helper.java'
expect "a type argument is not a supertype" 1 "$D" "selection-checked=1 "
new selperf;  printf '@Tag("performance")\nclass DropTest { @Test void t() {} }\n' > "$D/$A/DropTest.java"; edit "$RP" "<exclude>**/*\$*</exclude>" "<exclude>**/*\$*</exclude><exclude>**/DropTest.java</exclude>"
expect "an excluded class that is tagged performance as a whole passes" 0 "$D" "performance-tagged=1"
new selperfn; printf '@Tag("performance")\nclass Runner { @Test void t() {} }\n' > "$D/$A/Runner.java"
expect "a performance tag does not excuse a name -Pperformance cannot select" 1 "$D" "Runner.java' is outside"
new selperfb; printf '@Tag("performance")\nclass FooBenchmark { @Test void t() {} }\n' > "$D/$A/FooBenchmark.java"
expect "a tagged *Benchmark class outside the default run passes" 0 "$D" "performance-tagged=1"
new selperfm; printf 'class DropTest {\n  @Tag("performance") @Test void slow() {}\n  @Test void t() {}\n}\n' > "$D/$A/DropTest.java"; alpha_excludes '**/DropTest.java'
expect "a method-level performance tag does not excuse the class" 1 "$D" "DropTest.java' is outside"
new sellist;  echo 'class Drop { @Test void t() {} }' > "$D/$A/Drop.java"
echo '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unselected": [["alpha/src/test/java/Drop.java", "why", ["t"]]]}' > "$D/lists.json"
expect "a listed class outside the default run passes" 0 "$D" "listed=1"
new selstale
echo '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unselected": [["alpha/src/test/java/Gone.java", "why"]]}' > "$D/lists.json"
expect "a stale unselected entry fails" 1 "$D" "UNSELECTED_ALLOWLIST entry 'alpha/src/test/java/Gone.java' is stale"
new selbad
echo '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unselected": [["alpha/src/test/java/Gone.java"]]}' > "$D/lists.json"
expect "an unselected entry without a reason fails" 1 "$D" "needs \\(path, reason\\)"
# tests in types that selecting a class by its file cannot reach
new selabs;   echo 'abstract class Contract { @Test void t() {} }' > "$D/$A/Contract.java"
expect "an abstract test class with no subclass fails" 1 "$D" "tests of 'Contract' in 'alpha/src/test/java/Contract.java' never run: it is abstract"
new selabsok; echo 'abstract class Contract { @Test void t() {} }' > "$D/$A/Contract.java"
echo 'class ImplTest extends Contract {}' > "$D/$A/ImplTest.java"
expect "an abstract test class with a concrete subclass passes" 0 "$D" "abstract test types=1"
new selabs2;  echo 'abstract class Root { @Test void t() {} }' > "$D/$A/Root.java"
echo 'abstract class Middle extends Root {}' > "$D/$A/Middle.java"
expect "an abstract chain that ends in no concrete class fails at each link" 1 "$D" "2 problem"
new selifc;   echo 'interface Contract { @Test default void t() {} }' > "$D/$A/Contract.java"
expect "a test interface nothing implements fails" 1 "$D" "tests of 'Contract' in .* never run: it is abstract"
new selxmod;  echo 'abstract class Contract { @Test void t() {} }' > "$D/$A/Contract.java"
echo 'class ImplTest extends Contract {}' > "$S/bubble/ImplTest.java"
expect "a concrete subclass in another module (a test-jar base) counts" 0 "$D" "abstract test types=1"
new selstat;  printf 'class ATest {\n  static class Inner { @Test void t() {} }\n}\n' > "$D/$A/ATest.java"
expect "a static nested class with a test fails" 1 "$D" "tests of 'ATest.Inner' .* never run: it is a member class"
new selns;    printf 'class ATest {\n  @Nested static class Inner { @Test void t() {} }\n}\n' > "$D/$A/ATest.java"
expect "a @Nested static class with a test fails" 1 "$D" "tests of 'ATest.Inner' .* never run"
new selin;    printf 'class ATest {\n  class Inner { @Test void t() {} }\n}\n' > "$D/$A/ATest.java"
expect "an inner class without @Nested fails" 1 "$D" "tests of 'ATest.Inner' .* never run"
new selrec;   printf 'class ATest {\n  record Probe(int a) { @Test void t() {} }\n}\n' > "$D/$A/ATest.java"
expect "a member record with a test fails" 1 "$D" "tests of 'ATest.Probe' .* never run"
new selnif;   printf 'class ATest {\n  interface Group { @Nested class Inner { @Test void t() {} } }\n}\n' > "$D/$A/ATest.java"
expect "a @Nested class inside an interface is static and fails" 1 "$D" "tests of 'ATest.Group.Inner' .* never run"
new selnest;  printf 'class DropTest {\n  @Nested class Outer {\n    @Nested @DisplayName("a {b}") class Inner { @Test void t() {} }\n  }\n}\n' > "$D/$A/DropTest.java"
expect "@Nested inner classes at any depth pass and make the outer class a test class" 0 "$D" "selection-checked=1 .*member classes with tests=2"
new selnestx; printf 'class DropTest {\n  @Nested class Inner { @Test void t() {} }\n}\n' > "$D/$A/DropTest.java"; alpha_excludes '**/DropTest.java'
expect "a dropped class whose tests are all @Nested fails" 1 "$D" "DropTest.java' is outside"
new selnstab; printf 'class DropTest {\n  abstract static class Base { @Test void t() {} }\n  @Nested class Inner extends Base {}\n}\n' > "$D/$A/DropTest.java"
expect "an abstract member base with a @Nested subclass passes" 0 "$D" "abstract test types=1"
new selmlist; printf 'class ATest {\n  static class Inner { @Test void t() {} }\n}\n' > "$D/$A/ATest.java"
echo '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unselected": [["alpha/src/test/java/ATest.java::ATest$Inner", "run by a launcher", ["t"]]]}' > "$D/lists.json"
expect "a listed member class passes" 0 "$D" "listed=1"
# an annotation argument with braces between the class tag and the class must not hide the tag
new selperfa; printf '@Tag("performance") @SuppressWarnings({"unused"})\nclass FooBenchmark { @Test void t() {} }\n' > "$D/$A/FooBenchmark.java"
expect "an annotation with braces after the performance tag keeps the tag" 0 "$D" "performance-tagged=1"
# --- every way of dropping a class that the review of check 15 planted (Luciferase-8znoq.70) ---
S1='<plugin><artifactId>maven-surefire-plugin</artifactId>'
# alpha_pom BUILD_PLUGINS [PROFILES]
alpha_pom() { printf '<project><build><plugins>%s</plugins></build><profiles>%s</profiles></project>' "$1" "${2:-}" > "$D/alpha/pom.xml"; }
ex() { printf '%s<configuration><excludes><exclude>%s</exclude><exclude>**/*$*</exclude></excludes></configuration></plugin>' "$S1" "$1"; }
drop() { echo 'class DropTest { @Test void t() {} }' > "$D/$A/DropTest.java"; }
CIB='<profile><id>ci-build</id><activation><property><name>env.CI</name><value>true</value></property></activation><properties><ci.slow.test.excludes>**/DropTest.java</ci.slow.test.excludes></properties></profile>'
new p1; drop; alpha_pom "$(ex '${ci.slow.test.excludes}')" "$CIB"
expect "plant: a ci-build property that excludes a class fails" 1 "$D" "DropTest.java' is outside .*a property makes it a surefire exclude in CI"
new p1g; printf 'class DropTest {\n  @Test void t() {}\n  @Test @Disabled("why") void off() {}\n}\n' > "$D/$A/DropTest.java"; alpha_pom "$(ex '${ci.slow.test.excludes}')" "$CIB"; write_gates "$D"
expect "the same class passes once ci-gated-tests.json lists it" 0 "$D" "ci-gated-by-property=1"
new p2; drop; alpha_pom "$(ex '**/DropTest.class')"
expect "plant: a .class exclude fails" 1 "$D" "DropTest.java' is outside"
new p3; drop; alpha_pom "$(ex '**/DropTest')"
expect "plant: an exclude with no extension fails" 1 "$D" "DropTest.java' is outside"
new p3b; mkdir -p "$D/$A/a/b"; echo 'class DropTest { @Test void t() {} }' > "$D/$A/a/b/DropTest.java"; alpha_pom "$(ex 'b/DropTest')"
expect "plant: an exclude without a leading **/ matches in any directory, as surefire reads it" 1 "$D" "a/b/DropTest.java' is outside"
new p4; drop; alpha_pom "$(ex '%regex[.*Drop.*]')"
expect "plant: a %regex exclude fails as unmodelled" 1 "$D" "pattern '%regex\[\.\*Drop\.\*\]' is a form these guards do not model"
new p5; drop; alpha_pom "$(ex '**/Other.java, **/DropTest.java')"
expect "plant: a comma-separated exclude fails" 1 "$D" "DropTest.java' is outside"
new p6; drop; alpha_pom "$S1<configuration><excludesFile>skip.txt</excludesFile></configuration></plugin>"
expect "plant: <excludesFile> fails" 1 "$D" "<excludesFile> in the surefire configuration is not modelled"
new p7; drop; alpha_pom "<plugin><artifactId>maven-compiler-plugin</artifactId><configuration><testExcludes><testExclude>**/DropTest.java</testExclude></testExcludes></configuration></plugin>"
expect "plant: compiler <testExcludes> fails" 1 "$D" "<testExcludes> in the main build keeps test sources from being compiled"
new p8; drop; alpha_pom "$S1<executions><execution><id>default-test</id><configuration><excludes><exclude>**/DropTest.java</exclude></excludes></configuration></execution></executions></plugin>"
expect "plant: excludes in the default-test execution fail" 1 "$D" "<excludes> in a surefire <execution> is not modelled"
new p9; drop; edit "$RP" "<profiles>" "<profiles><profile><id>quick</id><build><plugins>$(ex '**/DropTest.java')</plugins></build></profile>"
edit "$W" "-pl alpha --file" "-pl alpha -Pquick --file"
expect "plant: a new root profile on the CI command fails" 1 "$D" "activates the profile 'quick'"
new p9b; drop; edit "$W" "-pl alpha --file" "-pl alpha --activate-profiles=performance --file"
expect "plant: a performance profile on a CI test command fails" 1 "$D" "activates the profile 'performance'"
new p10; drop; alpha_pom "" "<profile><id>onci</id><activation><property><name>env.CI</name></property></activation><build><plugins>$(ex '**/DropTest.java')</plugins></build></profile>"
expect "plant: an env.CI profile with <excludes> fails" 1 "$D" "<excludes> in profile 'onci': surefire selection in a profile that is not modelled"
new p10b; drop; alpha_pom "$(ex '${ci.slow.test.excludes}')" "<profile><id>onci</id><activation><property><name>env.CI</name></property></activation><properties><ci.slow.test.excludes>**/DropTest.java</ci.slow.test.excludes></properties></profile>"
expect "plant: an env.CI profile that sets a referenced property fails" 1 "$D" "profile 'onci' gives ci.slow.test.excludes"
new p10c; drop; alpha_pom "" "<profile><id>performance-ci</id><activation><property><name>env.CI</name></property></activation><build><plugins>$(ex '**/DropTest.java')</plugins></build></profile>"
expect "plant: a performance profile that env.CI activates fails" 1 "$D" "profile 'performance-ci' has an <activation>"
new p10d; alpha_pom "" "<profile><id>explicit-test-selection</id><activation><property><name>test</name></property></activation></profile>"
expect "explicit-test-selection activated by -Dtest passes" 0 "$D"
new p11; drop; edit "$W" "-pl alpha --file" "-pl alpha -Dsurefire.excludesFile=skip.txt --file"
expect "plant: -Dsurefire.excludesFile on a CI command fails" 1 "$D" "maven.yml:[0-9]*: -Dsurefire.excludesFile selects tests"
new p11b; drop; edit "$W" "-pl alpha --file" "-pl alpha -Dgroups=fast --file"
expect "plant: -Dgroups on a CI command fails" 1 "$D" "-Dgroups selects tests"
new p11c; drop; edit "$W" "-pl alpha --file" "-pl alpha \"-Dsurefire.excludes=**/DropTest.java\" --file"
expect "plant: a quoted -Dsurefire.excludes fails" 1 "$D" "-Dsurefire.excludes selects tests"
new p12; drop; mkdir -p "$D/.mvn"; echo '-Dsurefire.excludesFile=skip.txt' > "$D/.mvn/maven.config"
expect "plant: -Dsurefire.excludesFile in .mvn/maven.config fails" 1 "$D" "maven.config:1: -Dsurefire.excludesFile applies to every Maven run"
new p12b; drop; mkdir -p "$D/.mvn"; echo '-Pquick' > "$D/.mvn/maven.config"
expect "plant: a profile activated in .mvn/maven.config fails" 1 "$D" "maven.config:1: -Pquick applies"
new p12c; drop; printf '<settings>\n<profiles>\n<profile><id>q</id></profile>\n</profiles>\n</settings>\n' > "$D/.github/settings.xml"
expect "plant: a profile in .github/settings.xml fails" 1 "$D" "settings.xml:3: <profile> in Maven settings"
new p12d; drop; printf '          <activeProfile>q</activeProfile>\n' >> "$W"
expect "plant: an active profile in settings a workflow writes fails" 1 "$D" "<activeProfile> in Maven settings"
new p13; drop; alpha_pom "" ""; edit "$D/alpha/pom.xml" "<project>" "<project><properties><surefire.excludesFile>skip.txt</surefire.excludesFile></properties>"
expect "plant: a surefire user property in a pom fails" 1 "$D" "property surefire.excludesFile=skip.txt is read by surefire itself"
new p14; drop; alpha_pom "$S1<configuration><groups>fast</groups></configuration></plugin>"
expect "plant: <groups> in the default run fails" 1 "$D" "<groups> in the surefire configuration is not modelled"
new p15; drop; alpha_pom "$S1<configuration><excludes combine.children=\"append\"><exclude>**/*\$*</exclude></excludes></configuration></plugin>"
expect "plant: a combine attribute fails" 1 "$D" "combine.children> in the main build changes how configurations merge"
new p16; drop; edit "$SP" "<include>**/bubble/**/*Test.java</include>" "<include>**/bubble/**/*Test.java</include></includes><excludes><exclude>**/DeepTest.class</exclude></excludes><includes>"
expect "plant: a batch exclude that the batch checks cannot read fails" 1 "$D" "the batch checks read only"
new p17; drop; alpha_pom "$S1<configuration><excludedGroups>nightly</excludedGroups></configuration></plugin>"
expect "plant: a new excluded tag that no profile runs fails" 1 "$D" "tag 'nightly' is excluded in module 'alpha'"
new p17b; drop; alpha_pom "$S1<configuration><excludedGroups>performance</excludedGroups></configuration></plugin>"
expect "a tag the performance profile runs passes" 0 "$D"
new p17c; drop; alpha_pom "$S1<configuration><excludedGroups>!fast</excludedGroups></configuration></plugin>"
expect "plant: a negated excluded tag expression fails" 1 "$D" "is a tag expression these guards do not model"
new p17d; drop; echo '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unrun_groups": [["alpha", "nightly", "why", []]]}' > "$D/lists.json"
expect "a stale unrun-groups entry fails" 1 "$D" "UNRUN_GROUPS entry \(alpha, nightly\) is stale"
new p18; printf '@Tag("performance")\nclass FooBenchmark { @Test void t() {} }\n' > "$D/$A/FooBenchmark.java"; alpha_pom "$(ex '**/*Benchmark.java')"
expect "plant: an exclude that survives -Pperformance removes the performance excuse" 1 "$D" "FooBenchmark.java' is outside"
new p19; printf '@Tag("performance")\nclass FooBenchmark { @Test void t() {} }\n' > "$D/$A/FooBenchmark.java"; edit "$RP" "<include>**/*Benchmark.java</include>" ""
expect "plant: the performance excuse follows the performance profile's includes" 1 "$D" "FooBenchmark.java' is outside"
LIST='{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unselected": [["alpha/src/test/java/Drop.java", "why"]]}'
new p20; printf 'class Drop {\n  @Test @Disabled("manual") void run() {}\n  @Test void fails() { fail(); }\n}\n' > "$D/$A/Drop.java"; echo "$LIST" > "$D/lists.json"; write_gates "$D"
expect "plant: an enabled test added to a listed class fails" 1 "$D" "listed test class 'alpha/src/test/java/Drop.java' has the test method 'fails'"
new p20b; printf 'class Drop {\n  @Test @Disabled("manual") void run() {}\n}\n' > "$D/$A/Drop.java"; echo "$LIST" > "$D/lists.json"; write_gates "$D"
expect "a listed class whose tests are all @Disabled passes" 0 "$D" "listed=1"
new p20c; printf 'class Drop {\n  @Test void serve() {}\n}\n' > "$D/$A/Drop.java"; echo '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unselected": [["alpha/src/test/java/Drop.java", "launcher", ["serve"]]]}' > "$D/lists.json"
expect "a launcher method the entry names passes" 0 "$D" "listed=1"

# --- the second round of planted forms (Luciferase-8znoq.70 confirmation) ---
# a: a ci-batch profile outside simulation/pom.xml
batch9() { printf '<profile><id>%s</id><build><plugins>%s</plugins></build></profile>' "$1" "$2"; }
on_ci() { edit "$W" "-pl alpha --file" "-pl alpha $1 --file"; }
NARROW="$S1<configuration><includes><include>**/A*Test.java</include></includes></configuration></plugin>"
new a1; drop; alpha_pom "" "$(batch9 ci-batch-9 "$(ex '**/DropTest.java')")"; on_ci -Pci-batch-9
expect "plant: a ci-batch exclude outside simulation fails" 1 "$D" "alpha/pom.xml: <excludes> in profile 'ci-batch-9': only simulation/pom.xml"
expect "plant: and the class that -P leaves out is named" 1 "$D" "DropTest.java' is run by no CI test command of module 'alpha'"
new a2; drop; edit "$RP" "<profiles>" "<profiles>$(batch9 ci-batch-9 "$(ex '**/DropTest.java')")"; on_ci -Pci-batch-9
expect "plant: a ci-batch exclude in the root pom fails" 1 "$D" "pom.xml: <excludes> in profile 'ci-batch-9': only simulation/pom.xml"
new a3; drop; alpha_pom "" "$(batch9 ci-batch-9 "$NARROW")"; on_ci -Pci-batch-9
expect "plant: a ci-batch narrowed include outside simulation fails" 1 "$D" "<includes> in profile 'ci-batch-9': only simulation/pom.xml"
expect "plant: check 15 applies the narrowed include to the command's module" 1 "$D" "DropTest.java' is run by no CI test command"
new a4; drop; alpha_pom "" "$(batch9 ci-batch-1 "$(ex '**/DropTest.java')")"; edit "$W" "-pl alpha --file" "-pl alpha -Pci-batch-1 --file"
expect "plant: the id of a real batch does not excuse another pom" 1 "$D" "alpha/pom.xml: <excludes> in profile 'ci-batch-1': only simulation/pom.xml"

# b: --define, the long form of -D
new b1; drop; on_ci "--define surefire.excludesFile=skip.txt"
expect "plant: --define x on a CI command fails" 1 "$D" "maven.yml:[0-9]*: -Dsurefire.excludesFile selects tests"
new b2; drop; on_ci "--define=surefire.excludesFile=skip.txt"
expect "plant: --define=x on a CI command fails" 1 "$D" "maven.yml:[0-9]*: -Dsurefire.excludesFile selects tests"
new b3; drop; on_ci "--define \\
          surefire.excludesFile=skip.txt"
expect "plant: --define split over a continued line fails" 1 "$D" "-Dsurefire.excludesFile selects tests"
new b4; drop; mkdir -p "$D/.mvn"; printf -- '--define\nsurefire.excludesFile=skip.txt\n' > "$D/.mvn/maven.config"
expect "plant: --define and its property on two lines of maven.config fail" 1 "$D" "maven.config:1: -Dsurefire.excludesFile applies"
new b5; drop; mkdir -p "$D/.mvn"; printf -- '-D\nsurefire.excludesFile=skip.txt\n' > "$D/.mvn/maven.config"
expect "plant: -D and its property on two lines of maven.config fail" 1 "$D" "maven.config:1: -Dsurefire.excludesFile applies"
new b6; drop; on_ci "--define skipTests"
expect "--define skipTests makes the command run no tests" 1 "$D" "module 'alpha' has test sources but is in no -pl list"

new b7; drop; on_ci "--define=skipTests"
expect "--define=skipTests makes the command run no tests" 1 "$D" "module 'alpha' has test sources but is in no -pl list"

# c: engine and tag filters, and a settings file the guards cannot read
conf() { alpha_pom "$S1<configuration>$1</configuration></plugin>"; }
new c1; drop; conf '<excludeJUnit5Engines><engine>junit-jupiter</engine></excludeJUnit5Engines>'
expect "plant: <excludeJUnit5Engines> fails" 1 "$D" "<excludeJUnit5Engines> in the surefire configuration is not modelled"
new c2; drop; conf '<properties><excludeTags>slow</excludeTags></properties>'
expect "plant: a surefire excludeTags property fails" 1 "$D" "<properties> \(excludeTags\) in the surefire configuration"
new c3; drop; conf '<properties><includeTags>fast</includeTags></properties>'
expect "plant: a surefire includeTags property fails" 1 "$D" "<properties> \(includeTags\) in the surefire configuration"
new c4; drop; conf '<properties><configurationParameters>junit.platform.execution.dryRun.enabled=true</configurationParameters></properties>'
expect "plant: surefire configurationParameters fail" 1 "$D" "<properties> \(configurationParameters\) in the surefire configuration"
new c5; drop; edit "$RP" "<groups>performance</groups>" "<groups>performance</groups><properties><excludeTags>x</excludeTags></properties>"
expect "plant: a tag filter in the performance profile fails" 1 "$D" "<properties> in profile 'performance' filters tests"
new c6; drop; on_ci "-s /tmp/other.xml"
expect "plant: -s with a settings file outside .github fails" 1 "$D" "takes the settings file '/tmp/other.xml', outside .github"
new c7; drop; on_ci "--settings=ci/settings.xml"
expect "plant: --settings= with a settings file outside .github fails" 1 "$D" "takes the settings file 'ci/settings.xml'"
new c8; drop; on_ci "-gs .github/../other.xml"
expect "plant: -gs that walks out of .github fails" 1 "$D" "takes the settings file '.github/../other.xml'"
new c9; on_ci "-s .github/settings.xml"
expect "-s .github/settings.xml passes" 0 "$D"
new c10; drop; printf '<settings>\n<profiles><profile><id>q</id></profile></profiles>\n</settings>\n' > "$D/.github/other.xml"; on_ci "-s .github/other.xml"
expect "plant: a profile in another .github settings file fails" 1 "$D" ".github/other.xml:2: <profile> in Maven settings"
new c11; drop; mkdir -p "$D/.mvn"; printf -- '-s\nother.xml\n' > "$D/.mvn/maven.config"
expect "plant: -s in maven.config fails" 1 "$D" "maven.config:1: -s applies to every Maven run"

new c12; drop; edit "$W" "-pl alpha --file pom.xml" "-pl alpha -f ci-pom.xml"
expect "plant: -f another pom fails" 1 "$D" "a Maven command builds 'ci-pom.xml'"
new c13; drop; edit "$W" "-pl alpha --file pom.xml" "-pl alpha --file=alpha/pom.xml"
expect "plant: --file= another pom fails" 1 "$D" "a Maven command builds 'alpha/pom.xml'"

# d: excluded tags that no profile runs are listed by module and class
JFX="$S1<configuration><excludedGroups>javafx</excludedGroups></configuration></plugin>"
ui() { alpha_pom "$JFX"; printf '@Tag("javafx")\nclass UiTest { @Test void t() {} }\n' > "$D/$A/UiTest.java"
       printf '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]], "unrun_groups": [["alpha", "javafx", "no toolkit", ["alpha/src/test/java/UiTest.java"]]]}' > "$D/lists.json"; }
new d1; ui; expect "a listed tagged class passes" 0 "$D" "unrun-tagged=1"
new d2; ui; printf '@Tag("javafx")\nclass NewTest { @Test void t() {} }\n' > "$D/$A/NewTest.java"
expect "plant: a new class with a listed excluded tag fails" 1 "$D" "NewTest.java' carries the tag 'javafx'"
new d3; ui; printf 'class NewTest {\n  @Test @Tag("javafx") void t() {}\n}\n' > "$D/$A/NewTest.java"
expect "plant: a method-level excluded tag fails" 1 "$D" "NewTest.java' carries the tag 'javafx'"
new d4; ui; printf '@Tag("javafx")\nabstract class UiBase {}\n' > "$D/$A/UiBase.java"; printf 'class NewTest extends UiBase { @Test void t() {} }\n' > "$D/$A/NewTest.java"
expect "plant: an excluded tag inherited from a base class fails" 1 "$D" "NewTest.java' carries the tag 'javafx'"
new d5; ui; printf '@Tag("javafx")\n@interface Gui {}\n' > "$D/$A/Gui.java"; printf '@Gui\nclass NewTest { @Test void t() {} }\n' > "$D/$A/NewTest.java"
expect "plant: an excluded tag on a meta-annotation fails" 1 "$D" "NewTest.java' carries the tag 'javafx'"
new d6; ui; printf 'class UiTest { @Test void t() {} }\n' > "$D/$A/UiTest.java"
expect "plant: a listed class that lost the tag is stale" 1 "$D" "lists 'alpha/src/test/java/UiTest.java', which has no test with that tag"
new d7; ui; echo '{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]]}' > "$D/lists.json"
expect "plant: an excluded tag with no entry names its classes" 1 "$D" "tag 'javafx' is excluded in module 'alpha'.*UiTest.java"
new d8; drop; printf '@Tag(Tags.UI)\nclass NewTest { @Test void t() {} }\n' > "$D/$A/NewTest.java"
expect "plant: a @Tag that is not a literal fails" 1 "$D" "NewTest.java:1: a @Tag whose value is not a string literal"

# e: comments are not configuration
new e1; printf '      # a <profile> or <activeProfile> here would be refused; so would -Dgroups=x\n' >> "$W"
expect "a YAML comment that mentions <profile> passes" 0 "$D"
new e2; edit "$W" "-pl alpha --file pom.xml" "-pl alpha --file pom.xml  # no <profile>, no --define groups=x"
expect "a trailing YAML comment passes" 0 "$D"
new e3; printf '<settings>\n<!-- no\n<profile> here -->\n</settings>\n' > "$D/.github/settings.xml"
expect "an XML comment in settings.xml passes" 0 "$D"

new selnone;  expect "no selected test classes is exit 2 when a floor is set" 2 "$D" "selection classes" --min-selection-classes 1

# --- surefire settings set outside a run: line are refused (Luciferase-8znoq.61) ---
new envargs;   edit "$W" "      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml" "      - env:
          MAVEN_ARGS: -DexcludedGroups=performance,flaky
        run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml"
expect "MAVEN_ARGS in an env: entry fails" 1 "$D" "sets MAVEN_ARGS or an excludedGroups argument outside a .run:. command line"
new envargs2;  edit "$W" "      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml" "      - with:
          args: -DexcludedGroups=x
        run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml"
expect "-DexcludedGroups in a with: input fails" 1 "$D" "outside a .run:. command line"
new runargs;   edit "$W" "      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml" "      - run: MAVEN_ARGS=-Dx=y ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml"
expect "MAVEN_ARGS on a run: line is read by the guards and passes" 0 "$D" "MAVEN_ARGS outside run:=0"

# --- the weekly javafx job's figure matches the javafx-tagged tests ---
# add_portal N: a module "portal" with a javafx-tagged base class, two tests that inherit the tag, one tagged
# method in an untagged class, and three that the job does not execute; weekly-javafx.yml expects N tests
# in two report files (FxTest and MixedTest).
add_portal() {
  local t="$D/portal/src/test/java"
  mkdir -p "$t"
  edit "$RP" "<module>simulation</module>" "<module>simulation</module><module>portal</module>"
  edit "$W" "-pl alpha" "-pl alpha,portal"
  echo '@Tag("javafx") abstract class FxBase {}' > "$t/FxBase.java"
  echo 'class FxTest extends FxBase { @Test void a() {} @Test void b() {} @Disabled @Test void off() {}
    @Tag("performance") @Test void slow() {} }' > "$t/FxTest.java"
  echo 'class MixedTest { @Tag("javafx") @Test void fx() {} @Test void plain() {} }' > "$t/MixedTest.java"
  write_gates "$D"   # FxTest's @Disabled method is a recorded gate
  cat > "$D/.github/workflows/weekly-javafx.yml" <<X
jobs:
  javafx:
    steps:
      # EXACT_EXECUTED_TESTS: '999' in a comment is not the figure
      - env:
          EXACT_EXECUTED_TESTS: '$1'
          MIN_EXECUTED_TESTS: '$1'
          MIN_REPORT_FILES: '2'
        run: python3 -I scripts/weekly_report_summary.py
X
}
new fxok;    add_portal 3; expect "the weekly figure equals the javafx-tagged tests" 0 "$D" "javafx tests=3"
new fxadded; add_portal 3; edit "$D/portal/src/test/java/FxTest.java" "@Test void a() {}" "@Test void a() {} @Test void c() {}"
expect "a javafx test added without the figure fails" 1 "$D" "EXACT_EXECUTED_TESTS is 3.* 4 "
new fxgone;  add_portal 3; edit "$D/portal/src/test/java/MixedTest.java" '@Tag("javafx") @Test void fx() {}' ""
expect "a javafx test removed without the figure fails" 1 "$D" "EXACT_EXECUTED_TESTS is 3.* 2 "
new fxmin;   add_portal 3; edit "$D/.github/workflows/weekly-javafx.yml" "MIN_EXECUTED_TESTS: '3'" "MIN_EXECUTED_TESTS: '2'"
expect "a stale minimum fails" 1 "$D" "MIN_EXECUTED_TESTS is 2"
new fxnofig; add_portal 3; edit "$D/.github/workflows/weekly-javafx.yml" "          EXACT_EXECUTED_TESTS: '3'
" ""
expect "a workflow without the figure fails" 1 "$D" "no EXACT_EXECUTED_TESTS"
new fxnowf;  add_portal 3; rm "$D/.github/workflows/weekly-javafx.yml"
expect "javafx tests with no weekly workflow fail" 1 "$D" "weekly-javafx.yml is missing"
new fxparam; add_portal 3; edit "$D/portal/src/test/java/MixedTest.java" '@Test void fx()' '@ParameterizedTest void fx()'
expect "a javafx test whose count is not known statically fails" 1 "$D" "MixedTest.java.*fx.*cannot be counted"
new fxother; add_portal 3; echo 'class ATest { @Tag("javafx") @Test void x() {} }' > "$D/alpha/src/test/java/ATest.java"
expect "a javafx test of another module is not in portal's figure" 0 "$D" "javafx tests=3"

# a test a subclass overrides runs once; one it overrides without the annotation does not run
new fxover;  add_portal 4; edit "$D/portal/src/test/java/FxBase.java" 'class FxBase {}' 'class FxBase { @Test void inherited() {} }'
edit "$D/portal/src/test/java/FxTest.java" '@Test void a() {}' '@Test void a() {} @Override @Test void inherited() {}'
edit "$D/portal/src/test/java/MixedTest.java" '@Test void plain() {}' '@Test void plain() {}'
expect "an overridden inherited test counts once" 0 "$D" "javafx tests=4"
new fxhid;   add_portal 3; edit "$D/portal/src/test/java/FxBase.java" 'class FxBase {}' 'class FxBase { @Test void inherited() {} }'
edit "$D/portal/src/test/java/FxTest.java" '@Test void a() {}' '@Test void a() {} @Override void inherited() {}'
expect "an inherited test overridden without @Test does not count" 0 "$D" "javafx tests=3"
new fxfiles; add_portal 3; edit "$D/portal/src/test/java/MixedTest.java" '@Tag("javafx") @Test void fx() {}' ""
edit "$D/.github/workflows/weekly-javafx.yml" "EXACT_EXECUTED_TESTS: '3'" "EXACT_EXECUTED_TESTS: '2'"
edit "$D/.github/workflows/weekly-javafx.yml" "MIN_EXECUTED_TESTS: '3'" "MIN_EXECUTED_TESTS: '2'"
expect "a javafx class removed without the report-file figure fails" 1 "$D" "MIN_REPORT_FILES is 2.* 1 test class"
new fxmore;  add_portal 4; echo '@Tag("javafx") class NewFxTest { @Test void n() {} }' > "$D/portal/src/test/java/NewFxTest.java"
expect "a javafx class added without the report-file figure fails" 1 "$D" "MIN_REPORT_FILES is 2.* 3 test class"

# --- non-vacuity ----------------------------------------------------------------
new nobatch;   edit "$SP" "ci-batch-1" "other-profile"
expect "no ci-batch profiles is exit 2" 2 "$D" "batches"
new nomods;    echo '<project/>' > "$RP"
expect "no modules is exit 2" 2 "$D" "modules"
new notestmod; rm -rf "$D/alpha/src/test" "$D/simulation/src"
expect "zero modules with tests is exit 2" 2 "$D" "modules with tests"
new nosim;     rm -rf "$D/simulation/src"
expect "no simulation tests is exit 2" 2 "$D" "sim tests"
new nopkgfiles; rm -rf "$D/alpha/src" "$D/simulation/src"
expect "no test files to package-check is exit 2" 2 "$D" "pkg files"
# --- failure kind 18: a GPU-gated test class the weekly GPU job neither runs nor names (Luciferase-8znoq.71) ---
# gpu_module DIR: a render module, in the -pl list, with one plain test.
gpu_module() {
  edit "$1/pom.xml" "<module>beta</module>" "<module>beta</module>
  <module>render</module>"
  edit "$1/.github/workflows/maven.yml" "surefire:test -pl alpha " "surefire:test -pl alpha,render "
  mkdir -p "$1/render/src/test/java/p"
  echo 'class PlainTest { @Test void a() {} }' > "$1/render/src/test/java/p/PlainTest.java"
}
# gpu_floors DIR CLASSES NOT_RUN: the floor file, each a JSON object
gpu_floors() { printf '{"classes": %s, "not_run": %s}\n' "$2" "$3" > "$1/.github/gpu-test-floors.json"; }
ONE='{"executed": 1, "skipped": 0}'
ENV_GATE='@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true") class GpuTest { @Test void a() {} }'
# gpu_case NAME SOURCE: a tree whose render module holds GpuTest with that source
gpu_case() { new "$1"; gpu_module "$D"; echo "$2" > "$D/render/src/test/java/p/GpuTest.java"; }

gpu_case gpulisted "$ENV_GATE"; gpu_floors "$D" "{\"p.GpuTest\": $ONE}" '{}'; write_gates "$D"
expect "a GPU-gated class in the floor file passes" 0 "$D" "GPU-gated classes=1 "
gpu_case gpunotrun "$ENV_GATE"; gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{"p.GpuTest": "needs GL 4.3"}'; write_gates "$D"
expect "a GPU-gated class in not_run passes" 0 "$D" "check-ci-coverage: OK"
gpu_case gpuneither "$ENV_GATE"; gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "a GPU-gated class in neither list fails" 1 "$D" "'p.GpuTest' is gated on a GPU .*RUN_GPU_TESTS"
gpu_case gpunofile "$ENV_GATE"; write_gates "$D"
expect "a GPU-gated class with no floor file fails" 1 "$D" "'p.GpuTest' is gated on a GPU"
gpu_case gpuvendor 'class GpuTest { @Test void a() { if (!"Apple".equals(System.getenv("GPU_VENDOR"))) { log(); } } }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "a read of GPU_VENDOR is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU"
gpu_case gpurunvendor 'class GpuTest { @Test @EnabledIfEnvironmentVariable(named = "RUN_GPU_VENDOR", matches = "AMD") void a() {} }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "a RUN_GPU_VENDOR annotation is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU"
gpu_case gpuassume 'class GpuTest { @Test void a() { Assumptions.assumeTrue(available, "OpenCL not available"); } }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "an assumption on an OpenCL device is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU"
gpu_case gpucondition '@EnabledIf("p.GpuTest#isGPUThere") class GpuTest { @Test void a() {} static boolean isGPUThere() { return false; } }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "an @EnabledIf GPU probe is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU"
gpu_case gpuprobe 'class GpuTest { @Test void a() { if (CL10.clGetDeviceIDs(p, t, d, n) != 0) { log(); } } }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "a test that queries the OpenCL devices itself is gated" 1 "$D" "'p.GpuTest' is gated on a GPU"
gpu_case gpuannot 'class GpuTest { @Test @GPUTest void a() {} }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "the repo's @GPUTest annotation is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU .*GPUTest"
gpu_case gpuannotq '@p.gpu.GPUTest(vendor = GPUVendor.NVIDIA) class GpuTest { @Test void a() {} }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "a qualified class-level @GPUTest with arguments is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU .*GPUTest"
gpu_case gpuext '@ExtendWith(GPUTestExtension.class) class GpuTest { @Test void a() {} }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "the extension behind @GPUTest is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU .*GPUTestExtension"
for base in OpenCLHeadlessTest GPUComputeHeadlessTest CICompatibleGPUTest GLComputeHeadlessTest; do
  gpu_case "gpubase$base" "class GpuTest extends $base { @Test void a() {} }"
  gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
  expect "extending the framework's $base is a gate" 1 "$D" "'p.GpuTest' is gated on a GPU .*$base"
done
gpu_case gpuother 'class GpuTest extends GLComputeTestSupport { @Test @GPUTestimony void a() {} }'
gpu_floors "$D" "{\"p.PlainTest\": $ONE}" '{}'; write_gates "$D"
expect "a longer annotation name and the repo's Mesa base class are no gate" 0 "$D" "GPU-gated classes=0 "
gpu_case gputext '// needs RUN_GPU_TESTS and clGetDeviceIDs
class GpuTest { @Test void a() { assertTrue(x, "OpenCL GPU_VENDOR isGPUAvailable"); } }'
expect "the names in a comment or a message are no gate" 0 "$D" "GPU-gated classes=0 "
gpu_case gpugone "$ENV_GATE"; gpu_floors "$D" "{\"p.GpuTest\": $ONE, \"p.GoneTest\": $ONE}" '{}'; write_gates "$D"
expect "a listed class with no source file fails" 1 "$D" "'p.GoneTest' .*no source file"
gpu_case gpugonenr "$ENV_GATE"; gpu_floors "$D" "{\"p.GpuTest\": $ONE}" '{"p.GoneTest": "gone"}'; write_gates "$D"
expect "a not_run class with no source file fails" 1 "$D" "'p.GoneTest' .*no source file"
gpu_case gpufloor "class GpuTest { @Test void a() {} }"
expect "too few GPU-gated classes is exit 2" 2 "$D" "gpu classes" --min-gpu-classes 1

new floors;    out="$(bash "$CHECK" --root "$D" --exclusions-json "$D/lists.json" 2>&1)"; got=$?
if [ "$got" = 2 ] && printf '%s' "$out" | grep -q 'floor is'; then echo "ok - default floors reject a small tree"; pass=$((pass + 1)); else echo "not ok - default floors: exit $got"; echo "$out"; bad=$((bad + 1)); fi

echo "$pass passed, $bad failed"
[ "$bad" = 0 ]
