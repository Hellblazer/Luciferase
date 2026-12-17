#!/usr/bin/env bash
# Fixture tests for scripts/check-ci-coverage.sh (Luciferase-8znoq.5).
# Each case builds a small fake repo under a temp dir and checks the exit code
# (and, for failures, that the output names the offender).
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK="$HERE/check-ci-coverage.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
pass=0; bad=0

# make_fixture DIR : a repo that passes the check.
make_fixture() {
  local d="$1"
  mkdir -p "$d/.github/workflows" "$d/simulation/src/test/java/p/bubble/deep" \
           "$d/simulation/src/test/java/p/integration/multiprocess" \
           "$d/alpha/src/test/java" "$d/beta/src/main/java"
  cat > "$d/pom.xml" <<'X'
<project><modules>
  <module>alpha</module>
  <module>beta</module>
  <module>simulation</module>
</modules></project>
X
  echo 'class ATest {}' > "$d/alpha/src/test/java/ATest.java"
  echo 'class B {}' > "$d/beta/src/main/java/B.java"
  echo 'class FooTest {}' > "$d/simulation/src/test/java/p/bubble/FooTest.java"
  echo 'class DeepTest {}' > "$d/simulation/src/test/java/p/bubble/deep/DeepTest.java"
  echo 'class MpTest {}' > "$d/simulation/src/test/java/p/integration/multiprocess/MpTest.java"
  cat > "$d/.github/workflows/maven.yml" <<'X'
jobs:
  compile:
    steps:
      - run: ./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml
  test-sim:
    steps:
      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-1 --file pom.xml
  test-other:
    steps:
      - run: xvfb-run -a ./mvnw -batch-mode surefire:test -pl alpha --file pom.xml
X
  cat > "$d/simulation/pom.xml" <<'X'
<project>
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
}

# expect NAME WANT_EXIT DIR [OUTPUT_REGEX]
expect() {
  local name="$1" want="$2" dir="$3" re="${4:-}" out got
  out="$(bash "$CHECK" --root "$dir" 2>&1)"; got=$?
  if [ "$got" != "$want" ]; then
    echo "not ok - $name: exit $got, wanted $want"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  if [ -n "$re" ] && ! printf '%s\n' "$out" | grep -Eq "$re"; then
    echo "not ok - $name: output lacks /$re/"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  echo "ok - $name"; pass=$((pass + 1))
}

D="$TMP/base"; make_fixture "$D"
# The base fixture has MpTest, which is on the real script's exclusion list only
# when it matches the multiprocess glob, and that glob is in the script: so it
# passes without any fixture-specific entry.
expect "baseline fixture passes" 0 "$D" "check-ci-coverage: OK"

# Failure kind 1: module with tests absent from every CI test job.
D="$TMP/mod"; make_fixture "$D"
sed -i.bak 's/-pl alpha/-pl simulation/' "$D/.github/workflows/maven.yml"
expect "module with tests not in any -pl list fails" 1 "$D" "module 'alpha'"

# A module without tests need not be in CI.
D="$TMP/notests"; make_fixture "$D"
expect "module without tests is not required" 0 "$D"

# -DskipTests lines do not count as a test job.
D="$TMP/skip"; make_fixture "$D"
sed -i.bak 's/surefire:test -pl alpha/install -DskipTests -pl alpha/' "$D/.github/workflows/maven.yml"
expect "-pl on a -DskipTests command does not count" 1 "$D" "module 'alpha'"

# Failure kind 2: simulation test matching no batch include.
D="$TMP/unbatched"; make_fixture "$D"
mkdir -p "$D/simulation/src/test/java/p/orphan"
echo 'class OrphanTest {}' > "$D/simulation/src/test/java/p/orphan/OrphanTest.java"
expect "simulation test in no batch fails" 1 "$D" "OrphanTest.java"

# Glob semantics: **/bubble/** must not match a directory named bubbleX, and
# must match bubble/ at the top of the package path (zero leading dirs).
D="$TMP/prefix"; make_fixture "$D"
mkdir -p "$D/simulation/src/test/java/bubbleX"
echo 'class XTest {}' > "$D/simulation/src/test/java/bubbleX/XTest.java"
expect "bubbleX is not matched by **/bubble/**" 1 "$D" "XTest.java"
D="$TMP/zerodir"; make_fixture "$D"
mkdir -p "$D/simulation/src/test/java/bubble"
echo 'class TopTest {}' > "$D/simulation/src/test/java/bubble/TopTest.java"
expect "**/ matches zero leading directories" 0 "$D"

# Glob semantics: file name must end in Test.java.
D="$TMP/helper"; make_fixture "$D"
echo 'class Helper {}' > "$D/simulation/src/test/java/p/orphan.java" 
expect "non-*Test.java files are ignored" 0 "$D"

# A batch-level <exclude> removes a test the include would otherwise match.
D="$TMP/batchexc"; make_fixture "$D"
sed -i.bak 's#<include>\*\*/bubble/\*\*/\*Test.java</include>#<include>**/bubble/**/*Test.java</include></includes><excludes><exclude>**/deep/*Test.java</exclude></excludes><includes>#' "$D/simulation/pom.xml"
expect "batch exclude un-covers a matched test" 1 "$D" "DeepTest.java"

# A test matched only by a second batch is covered.
D="$TMP/second"; make_fixture "$D"
mkdir -p "$D/simulation/src/test/java/p/other"
echo 'class OtherTest {}' > "$D/simulation/src/test/java/p/other/OtherTest.java"
python3 - "$D" <<'P'
import sys
d=sys.argv[1]
p=d+"/simulation/pom.xml"; s=open(p).read()
s=s.replace("</profiles>","""<profile><id>ci-batch-2</id><build><plugins><plugin>
<artifactId>maven-surefire-plugin</artifactId>
<configuration><includes><include>**/other/**/*Test.java</include></includes></configuration>
</plugin></plugins></build></profile></profiles>""")
open(p,"w").write(s)
w=d+"/.github/workflows/maven.yml"; t=open(w).read()
t+="  test-sim2:\n    steps:\n      - run: ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-2 --file pom.xml\n"
open(w,"w").write(t)
P
expect "test covered by a second batch passes" 0 "$D"

# A ci-batch profile the workflow never invokes is a gap.
D="$TMP/uninvoked"; make_fixture "$D"
sed -i.bak 's/ -Pci-batch-1//' "$D/.github/workflows/maven.yml"
expect "batch profile never invoked by the workflow fails" 1 "$D" "ci-batch-1"

# Non-vacuity: nothing to examine is exit 2, not a pass.
D="$TMP/nobatch"; make_fixture "$D"
sed -i.bak 's/ci-batch-1/other-profile/' "$D/simulation/pom.xml"
expect "no ci-batch profiles is a parse error (exit 2)" 2 "$D" "no ci-batch-N includes"
D="$TMP/nomods"; make_fixture "$D"
echo '<project/>' > "$D/pom.xml"
expect "no modules is a parse error (exit 2)" 2 "$D" "no <module>"
D="$TMP/nosim"; make_fixture "$D"
rm -rf "$D/simulation/src"
expect "no simulation tests is a parse error (exit 2)" 2 "$D" "no simulation"

echo "$pass passed, $bad failed"
[ "$bad" = 0 ]
