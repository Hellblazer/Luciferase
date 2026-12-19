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
SMALL=(--min-modules 1 --min-modules-with-tests 1 --min-batches 1 --min-sim-tests 1 --min-pkg-files 1)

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
</modules></project>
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
X
  cat > "$d/simulation/pom.xml" <<'X'
<?xml version="1.0"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <build><plugins><plugin>
    <artifactId>maven-surefire-plugin</artifactId>
    <configuration><excludes>
      <exclude>**/integration/multiprocess/**/*Test.java</exclude>
    </excludes></configuration>
  </plugin>
  <plugin>
    <artifactId>maven-failsafe-plugin</artifactId>
    <configuration><includes>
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
 "unnamed": [["p/ThingBenchmark.java", "benchmark harness"]]}
X
expect "allowlisted @Test file passes" 0 "$D"
new unstale;   cat > "$D/lists.json" <<'X'
{"exclusions": [["p/integration/multiprocess/MpTest.java", "failsafe only", "Luciferase-1.1"]],
 "unnamed": [["p/Missing.java", "x"]]}
X
expect "stale allowlist entry fails" 1 "$D" "Missing.java' is stale"
new uncmt;     printf 'class Doc {\n  // @Test is described here\n  /* @Test */\n}\n' > "$S/Doc.java"
expect "@Test only in a comment is ignored" 0 "$D"
new unbub;     printf 'class Ok {\n  @Test void t() {}\n}\n' > "$S/bubble/OkTest.java"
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
new ski;       printf '%s\n' "$GATED" > "$S/bubble/GatedTest.java"; skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", "Luciferase-1.3"]'
expect "batch-covered class with the CI gate, listed as skipped in CI, passes" 0 "$D" "skipped-in-CI entries checked=1"
new skirev;    printf 'import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;\nclass GatedTest {\n  @DisabledIfEnvironmentVariable(disabledReason = "flaky (see x(y))", named = "CI", matches = "true")\n  @Test void t() {}\n}\n' > "$S/bubble/GatedTest.java"
skip_lists "$D" '["p/bubble/GatedTest.java", "skips under CI", "Luciferase-1.3"]'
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
new floors;    out="$(bash "$CHECK" --root "$D" --exclusions-json "$D/lists.json" 2>&1)"; got=$?
if [ "$got" = 2 ] && printf '%s' "$out" | grep -q 'floor is'; then echo "ok - default floors reject a small tree"; pass=$((pass + 1)); else echo "not ok - default floors: exit $got"; echo "$out"; bad=$((bad + 1)); fi

echo "$pass passed, $bad failed"
[ "$bad" = 0 ]
