#!/usr/bin/env bash
# Fixture tests for scripts/check-test-floors.sh (Luciferase-8znoq.52).
# Each case writes synthetic surefire reports under a temp dir, runs `summarize`
# per job, builds the toJSON(needs) document the workflow passes to `check`, and
# asserts the exit code and the output.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOOL="$HERE/check-test-floors.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
pass=0; bad=0

# report ROOT MODULE CLASS TESTS SKIPPED : one surefire report file.
report() {
  local d="$1/$2/target/surefire-reports"; mkdir -p "$d"
  cat > "$d/TEST-$3.xml" <<X
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="$3" tests="$4" errors="0" skipped="$5" failures="0"><testcase name="t" classname="$3"/></testsuite>
X
}

# summ ROOT JOB : the summary JSON of the reports under ROOT.
summ() { bash "$TOOL" summarize --root "$1" --job "$2" 2>/dev/null; }

# needs FILE job=summaryjson[=result] ... : toJSON(needs) shape.
needs() {
  local f="$1"; shift
  python3 -I - "$f" "$@" <<'P'
import json, sys
out = {}
for arg in sys.argv[2:]:
    job, _, rest = arg.partition("=")
    raw, _, result = rest.rpartition("=")
    if not raw or result not in ("success", "failure", "cancelled", "skipped"):
        raw, result = rest, "success"
    outs = {} if raw == "NONE" else {"summary": raw}
    out[job] = {"result": result, "outputs": outs}
open(sys.argv[1], "w").write(json.dumps(out))
P
}

floors() {  # floors FILE module=n ...
  local f="$1"; shift
  python3 -I - "$f" "$@" <<'P'
import json, sys
open(sys.argv[1], "w").write(json.dumps({"modules": {a.split("=")[0]: int(a.split("=")[1]) for a in sys.argv[2:]}}))
P
}

# expect NAME WANT_EXIT OUTPUT_REGEX FLOORS NEEDS
expect() {
  local name="$1" want="$2" re="$3" out got
  out="$(bash "$TOOL" check --floors "$4" --needs "$5" --src-root "$TMP/nosrc" 2>&1)"; got=$?
  if [ "$got" != "$want" ]; then
    echo "not ok - $name: exit $got, wanted $want"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  if [ -n "$re" ] && ! printf '%s\n' "$out" | grep -Eq -- "$re"; then
    echo "not ok - $name: output lacks /$re/"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  echo "ok - $name"; pass=$((pass + 1))
}

# expectx NAME WANT_EXIT REGEX ARGS... : like expect, any `check` or `lowered` arguments;
# a REGEX starting with ! must NOT match the output.
expectx() {
  local name="$1" want="$2" re="$3" out got neg=0; shift 3
  case "$re" in '!'*) neg=1; re="${re#!}";; esac
  out="$(bash "$TOOL" "$@" 2>&1)"; got=$?
  if [ "$got" != "$want" ]; then
    echo "not ok - $name: exit $got, wanted $want"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  if [ "$neg" = 1 ]; then
    if printf '%s\n' "$out" | grep -Eq -- "$re"; then
      echo "not ok - $name: output has /$re/"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
    fi
  elif ! printf '%s\n' "$out" | grep -Eq -- "$re"; then
    echo "not ok - $name: output lacks /$re/"; echo "$out" | sed 's/^/    /'; bad=$((bad + 1)); return
  fi
  echo "ok - $name"; pass=$((pass + 1))
}

# src ROOT MODULE CLASS [with-tests] : a test source file src/test/java/<CLASS as path>.java
src() {
  local f="$1/$2/src/test/java/$(echo "$3" | tr . /).java" cls="${3##*.}"; mkdir -p "$(dirname "$f")"
  if [ "${4:-}" = with-tests ]; then printf 'class %s { @Test void t() {} }\n' "$cls" > "$f"; else printf 'class %s { void helper() {} }\n' "$cls" > "$f"; fi
}

# srcc ROOT MODULE CLASS CONTENT : a test source file with the given text
srcc() {
  local f="$1/$2/src/test/java/$(echo "$3" | tr . /).java"; mkdir -p "$(dirname "$f")"; printf '%s\n' "$4" > "$f"
}

# modpom ROOT MODULE EXCLUDE... : ROOT/MODULE/pom.xml with a surefire <excludes> of its own
# (which replaces the root pom's list, as in Maven); "-" instead of excludes writes none.
modpom() {
  local r="$1" m="$2" x=""; shift 2
  mkdir -p "$r/$m"
  for e in "$@"; do [ "$e" = - ] || x="$x<exclude>$e</exclude>"; done
  { echo '<project><artifactId>m</artifactId><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration>';
    [ -n "${MODGROUPS:-}" ] && echo "<excludedGroups>$MODGROUPS</excludedGroups>"
    [ -n "$x" ] && echo "<excludes>$x</excludes>"
    echo '</configuration></plugin></plugins></build></project>'; } > "$r/$m/pom.xml"
}
# rootpom ROOT EXCLUDEDGROUPS EXCLUDE... : ROOT/pom.xml with a pluginManagement surefire entry.
rootpom() {
  local r="$1" g="$2" x=""; shift 2
  for e in "$@"; do x="$x<exclude>$e</exclude>"; done
  mkdir -p "$r"
  cat > "$r/pom.xml" <<X
<project><properties><test.excluded.groups>performance</test.excluded.groups></properties><build><pluginManagement><plugins><plugin>
<artifactId>maven-surefire-plugin</artifactId><configuration><excludedGroups>$g</excludedGroups><excludes>$x</excludes></configuration>
</plugin></plugins></pluginManagement></build></project>
X
}

# ---- summarize --------------------------------------------------------------
S="$TMP/s"; report "$S" alpha ATest 10 3; report "$S" alpha BTest 5 0; report "$S" beta CTest 4 0
mkdir -p "$S/alpha/target/failsafe-reports"; cp "$S/alpha/target/surefire-reports/TEST-ATest.xml" "$S/alpha/target/failsafe-reports/TEST-ITest.xml"
mkdir -p "$S/alpha/src/test/resources"; cp "$S/alpha/target/surefire-reports/TEST-ATest.xml" "$S/alpha/src/test/resources/TEST-Fixture.xml"
out="$(summ "$S" j1)"
if python3 -I -c '
import json, sys
s = json.loads(sys.argv[1]); a, b = s["modules"]["alpha"], s["modules"]["beta"]
assert a["tests"] == 15 and a["skipped"] == 3 and a["files"] == 2, a
assert b["tests"] == 4 and b["files"] == 1, b
assert set(s["modules"]) == {"alpha", "beta"} and s["unreadable"] == [] and s["job"] == "j1"
' "$out"; then echo "ok - summarize sums files per module and ignores failsafe and non-report dirs"; pass=$((pass + 1)); else echo "not ok - summarize sums: $out"; bad=$((bad + 1)); fi
gh_out="$(bash "$TOOL" summarize --root "$S" --job j1 --github-output 2>/dev/null)"
case "$gh_out" in summary=\{*) echo "ok - --github-output prints summary=<json>"; pass=$((pass + 1));; *) echo "not ok - github-output: $gh_out"; bad=$((bad + 1));; esac
E="$TMP/empty"; mkdir -p "$E"
out="$(summ "$E" j2)"
case "$out" in *'"modules":{}'*) echo "ok - no reports gives an empty module map, exit 0"; pass=$((pass + 1));; *) echo "not ok - empty: $out"; bad=$((bad + 1));; esac
U="$TMP/u"; report "$U" alpha ATest 2 0; echo '<testsuite tests=' > "$U/alpha/target/surefire-reports/TEST-Broken.xml"
out="$(summ "$U" j3)"
case "$out" in *'"unreadable":["alpha/target/surefire-reports/TEST-Broken.xml'*) echo "ok - truncated report is listed as unreadable"; pass=$((pass + 1));; *) echo "not ok - unreadable: $out"; bad=$((bad + 1));; esac

# @Nested/parameterised reports repeat <testcase> elements: counts come from the tests attribute.
N="$TMP/nested"; mkdir -p "$N/alpha/target/surefire-reports"
cat > "$N/alpha/target/surefire-reports/TEST-ANestedTest.xml" <<'X'
<testsuite name="ANestedTest" tests="2" errors="0" skipped="0" failures="0">
<testcase name="a" classname="ANestedTest"/><testcase name="a" classname="ANestedTest"/>
<testcase name="a" classname="ANestedTest"/><testcase name="a" classname="ANestedTest"/>
</testsuite>
X
out="$(summ "$N" jn)"
if python3 -I -c '
import json, sys
a = json.loads(sys.argv[1])["modules"]["alpha"]
assert a["tests"] == 2, a
' "$out"; then echo "ok - counts come from the tests attribute, not from the testcase elements"; pass=$((pass + 1)); else echo "not ok - nested testcase count: $out"; bad=$((bad + 1)); fi

# ---- check ------------------------------------------------------------------
# Three jobs: simulation spans two of them (6 + 4 = 10), other holds alpha and beta.
mk() {  # mk DIR : reports for a healthy run
  report "$1/j1" simulation S1Test 6 0; report "$1/j2" simulation S2Test 5 1
  report "$1/j3" alpha ATest 8 0;       report "$1/j3" beta BTest 3 0
}
build() {  # build NAME : D/needs.json from D/j1..j3 plus floors.json
  D="$TMP/$1"; rm -rf "$D"; mkdir -p "$D"; mk "$D"
  floors "$D/f.json" simulation=10 alpha=8 beta=3
}
rebuild_needs() { needs "$D/n.json" "j1=$(summ "$D/j1" j1)" "j2=$(summ "$D/j2" j2)" "j3=$(summ "$D/j3" j3)"; }

build base; rebuild_needs
expect "healthy run passes and prints the table" 0 'simulation +10 +1 +10 +0 +0 +ok' "$D/f.json" "$D/n.json"
expect "table header names module, executed, floor" 0 'module +executed +skipped +floor' "$D/f.json" "$D/n.json"

build rise; report "$D/j3" alpha XTest 40 0; rebuild_needs
src "$D/src" alpha XTest with-tests; src "$D/src" alpha ATest with-tests
CF="$TMP/cf"; mkdir -p "$CF"
printf 'A\talpha/src/test/java/NewTest.java\n' > "$CF/test.txt"
printf 'D\talpha/src/test/java/GoneTest.java\n' > "$CF/deleted.txt"
printf 'R100\talpha/src/test/java/OldTest.java\talpha/src/test/java/NewName.java\n' > "$CF/renamed.txt"
printf 'M\talpha/pom.xml\n' > "$CF/pom.txt"
printf 'M\tpom.xml\n' > "$CF/rootpom.txt"
printf 'M\t.github/workflows/maven.yml\n' > "$CF/workflow.txt"
printf 'M\tREADME.md\nM\talpha/src/main/java/A.java\nM\t.github/test-floors.json\nM\t.github/workflows/other.yml\nM\talpha/src/main/resources/pom.xml.txt\n' > "$CF/other.txt"
: > "$CF/empty.txt"
AB=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
expectx "above the floor, no changed-files list (a push): exit 0 with a warning annotation" 0 "^::warning::module 'alpha' executed 48 tests, floor is 8" "${AB[@]}"
expectx "above the floor: the table says ABOVE with the headroom" 0 'alpha +48 +0 +8 +40 +0 +ABOVE' "${AB[@]}"
expectx "above the floor: the warning says which line to change to which number" 0 'change "alpha": 8 to "alpha": 48 in .*f\.json' "${AB[@]}"
expectx "above the floor: the warning says why it may be above and to rebase" 0 'tests were added, a skip no longer applies, or main.s floor moved since this branch was cut; rebase and take the count from this run' "${AB[@]}"
expectx "above the floor: other modules at their floor stay ok" 0 'simulation +10 +1 +10 +0 +0 +ok' "${AB[@]}"
expectx "above the floor: no class listing and no below-floor causes are printed" 0 '!no report in any job|newly tagged performance' "${AB[@]}"
expectx "above the floor, PR with no relevant file: warning only (exit 0)" 0 '^::warning::module .alpha. executed 48' "${AB[@]}" --changed "$CF/other.txt"
expectx "above the floor, PR with an empty changed list: warning only" 0 '^::warning::module .alpha. executed 48' "${AB[@]}" --changed "$CF/empty.txt"
expectx "above the floor, PR that adds a test source: fails" 1 "^FAIL: module 'alpha' executed 48 tests, floor is 8: change \"alpha\": 8 to \"alpha\": 48" "${AB[@]}" --changed "$CF/test.txt"
expectx "above the floor, PR that deletes a test source: fails" 1 "^FAIL: module 'alpha' executed 48" "${AB[@]}" --changed "$CF/deleted.txt"
expectx "above the floor, PR that renames a test source: fails" 1 "^FAIL: module 'alpha' executed 48" "${AB[@]}" --changed "$CF/renamed.txt"
expectx "above the floor, PR that changes a module pom.xml: fails" 1 "^FAIL: module 'alpha' executed 48" "${AB[@]}" --changed "$CF/pom.txt"
expectx "above the floor, PR that changes the root pom.xml: fails" 1 "^FAIL: module 'alpha' executed 48" "${AB[@]}" --changed "$CF/rootpom.txt"
expectx "above the floor, PR that changes maven.yml: fails" 1 "^FAIL: module 'alpha' executed 48" "${AB[@]}" --changed "$CF/workflow.txt"
expectx "above the floor, failing: help says a PR that adds tests raises the floor" 1 'Added tests: raise the floor' "${AB[@]}" --changed "$CF/test.txt"
expectx "above the floor, failing: no ::warning:: line, no below-floor causes, no class listing" 1 '!::warning::|newly tagged performance|no report in any job' "${AB[@]}" --changed "$CF/test.txt"
expectx "above the floor, warning only: no FAIL line and no help text" 0 '!FAIL|Added tests: raise' "${AB[@]}" --changed "$CF/other.txt"
expectx "above the floor, warning only: ends with OK and the warning count" 0 'check-test-floors: OK \(1 warning' "${AB[@]}" --changed "$CF/other.txt"

build mixed; report "$D/j3" alpha XTest 2 0; floors "$D/f.json" simulation=11 alpha=8 beta=3; rebuild_needs
expect "one module above and one below are both reported (the above one as a warning)" 1 "module 'alpha' executed 10 tests, floor is 8" "$D/f.json" "$D/n.json"
expect "a module below its floor fails even where an above one only warns" 1 '^::warning::module .alpha.' "$D/f.json" "$D/n.json"
expect "below floor with one module above: the below-floor causes are printed" 1 'a test newly tagged performance' "$D/f.json" "$D/n.json"
expect "one module above and one below: the below one too" 1 "module 'simulation' executed 10 tests, floor is 11" "$D/f.json" "$D/n.json"

build hdr; rebuild_needs
expect "table has a headroom column (executed minus floor)" 0 'floor +headroom' "$D/f.json" "$D/n.json"
expect "table says the figure is executions summed over jobs" 0 'executions per module, summed over the test jobs' "$D/f.json" "$D/n.json"

build below; floors "$D/f.json" simulation=11 alpha=8 beta=3; rebuild_needs
expect "module below its floor fails, naming module, count and floor" 1 "module 'simulation' executed 10 tests, floor is 11" "$D/f.json" "$D/n.json"
expect "failure message says how to change a floor and to name a bead" 1 'test-floors.json.*bead' "$D/f.json" "$D/n.json"

build causes; floors "$D/f.json" simulation=11 alpha=8 beta=3; rebuild_needs
expect "failure text lists the usual causes" 1 'a test newly tagged performance \(or another excluded group\)' "$D/f.json" "$D/n.json"

build skipped; report "$D/j3" alpha YTest 4 4; floors "$D/f.json" simulation=10 alpha=13 beta=3; rebuild_needs
expect "@Disabled tests (skipped) do not count as executed" 1 "module 'alpha' executed 8 tests, floor is 13" "$D/f.json" "$D/n.json"

build sum; floors "$D/f.json" simulation=10 alpha=8 beta=3; rebuild_needs
expect "a module spanning two jobs is summed" 0 'simulation +10' "$D/f.json" "$D/n.json"

build nosum; needs "$D/n.json" "j1=$(summ "$D/j1" j1)" "j2=NONE" "j3=$(summ "$D/j3" j3)"
expect "a job with no summary output fails loudly" 1 "job 'j2' published no test summary" "$D/f.json" "$D/n.json"

build zero; rm -rf "$D/j2"; mkdir -p "$D/j2"; rebuild_needs
expect "a job whose report set is empty fails (zero executed)" 1 "job 'j2' executed 0 tests" "$D/f.json" "$D/n.json"

build allskip; rm -rf "$D/j2"; report "$D/j2" simulation S2Test 5 5; rebuild_needs
expect "a job whose tests are all skipped fails" 1 "job 'j2' executed 0 tests" "$D/f.json" "$D/n.json"

build nomod; rm -rf "$D/j3/beta"; rebuild_needs
expect "a floored module with no reports at all fails" 1 "module 'beta' executed 0 tests, floor is 3 \(no reports found" "$D/f.json" "$D/n.json"
src "$D/src" beta BTest with-tests; src "$D/src" beta sub.BOtherTest with-tests; src "$D/src" beta BHelper
expectx "a floored module with no report at all: says all N of its test classes have no report" 1 'all 2 of its test classes have no report' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"
expectx "a floored module with no report at all: its classes are named" 1 'no report in any job \(2\): BTest, sub\.BOtherTest' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"
expectx "a floored module with no report at all: does not claim no class is missing" 1 '!no test class is missing' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"

build nofloorskip; report "$D/j3" gamma GTest 3 3; rebuild_needs
expect "a new module whose tests are all skipped and has no floor fails" 1 "module 'gamma' has reports \\(0 executed, 3 skipped\\) but no floor" "$D/f.json" "$D/n.json"

build mislabel; needs "$D/n.json" "j1=$(summ "$D/j1" j1)" "j2=$(summ "$D/j1" j1)" "j3=$(summ "$D/j3" j3)"
expect "a summary labelled for another job's slot fails" 1 "job 'j2' published a summary labelled 'j1'" "$D/f.json" "$D/n.json"

# A class two jobs both run (a class matched by two ci-batch profiles).
build dup; report "$D/j1" simulation SharedTest 4 0; report "$D/j2" simulation SharedTest 4 0
floors "$D/f.json" simulation=18 alpha=8 beta=3; rebuild_needs
expect "a class run by two jobs is counted twice and shown in the dup column" 0 'simulation +18 +1 +18 +0 +1/\+4 +ok' "$D/f.json" "$D/n.json"

build nofloor; report "$D/j3" gamma GTest 2 0; rebuild_needs
expect "a module with tests but no floor fails" 1 "module 'gamma' has reports \(2 executed, 0 skipped\) but no floor" "$D/f.json" "$D/n.json"

build jobfail; needs "$D/n.json" "j1=$(summ "$D/j1" j1)" "j2=$(summ "$D/j2" j2)=failure" "j3=$(summ "$D/j3" j3)"
expect "a job that did not succeed fails" 1 "job 'j2' result is 'failure'" "$D/f.json" "$D/n.json"

build garbled; needs "$D/n.json" "j1=$(summ "$D/j1" j1)" "j2={not json" "j3=$(summ "$D/j3" j3)"
expect "an unparseable summary fails" 1 "job 'j2' test summary is not parseable" "$D/f.json" "$D/n.json"

build unread; echo '<testsuite tests=' > "$D/j3/alpha/target/surefire-reports/TEST-Broken.xml"; rebuild_needs
expect "an unreadable report fails (a lost report must not lower a count silently)" 1 "unreadable surefire report" "$D/f.json" "$D/n.json"

build dropjob; needs "$D/n.json" "j1=$(summ "$D/j1" j1)" "j3=$(summ "$D/j3" j3)"
expect "dropping a job from needs trips the floor of the module it carried" 1 "module 'simulation' executed 6 tests, floor is 10" "$D/f.json" "$D/n.json"


# ---- help text names the usual causes (item: failure message) ----------------
build causes2; floors "$D/f.json" simulation=11 alpha=8 beta=3; rebuild_needs
expect "help names a test newly skipped in CI (assumption or environment condition)" 1 'newly skipped in CI.*(assumption|@EnabledIf)' "$D/f.json" "$D/n.json"
expect "help names a module removed from a CI job" 1 'module removed from a CI job|dropped from a job' "$D/f.json" "$D/n.json"
expect "help names a test newly tagged performance" 1 'newly tagged performance' "$D/f.json" "$D/n.json"
expect "help names a deleted or renamed test" 1 'deleted or renamed' "$D/f.json" "$D/n.json"

# ---- per-class counts and named classes (item: which classes disappeared) ---
build named; floors "$D/f.json" simulation=10 alpha=9 beta=3
src "$D/src" alpha ATest with-tests                    # ran: 8 tests in j3
src "$D/src" alpha MissingTest with-tests              # has @Test, no report in any job
src "$D/src" alpha p.q.PkgTest with-tests              # report below: every test skipped
src "$D/src" alpha Helper                               # no @Test: never listed
report "$D/j3" alpha p.q.PkgTest 3 3; rebuild_needs
printf 'D\talpha/src/test/java/GoneTest.java\nR100\talpha/src/test/java/OldTest.java\talpha/src/test/java/p/NewTest.java\nD\tbeta/src/test/java/BGone.java\nM\talpha/src/test/java/ATest.java\n' > "$D/changed.txt"
NA=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
expectx "below floor: a test class in the source with no report is named" 1 'no report in any job \(1\): MissingTest' "${NA[@]}"
expectx "below floor: a class whose reports executed nothing is named with its package" 1 'executed 0 tests \(1\): p\.q\.PkgTest' "${NA[@]}"
expectx "below floor: a class that ran is not listed as missing" 1 '!no report in any job[^:]*: .*ATest' "${NA[@]}"
expectx "below floor: a source file with no test annotation is not listed" 1 '!Helper' "${NA[@]}"
expectx "below floor: test sources deleted by the change are named" 1 'removed or renamed by this change \(2\): .*GoneTest\.java' "${NA[@]}" --changed "$D/changed.txt"
expectx "below floor: a renamed test source is named by its old path" 1 'removed or renamed by this change .*OldTest\.java' "${NA[@]}" --changed "$D/changed.txt"
expectx "below floor: only the failing module's deletions are listed" 1 '!BGone' "${NA[@]}" --changed "$D/changed.txt"
expectx "below floor: a modified file is not reported as removed" 1 '!removed or renamed[^:]*: .*ATest' "${NA[@]}" --changed "$D/changed.txt"
expectx "an unreadable --changed file is exit 2" 2 'cannot read changed-files file' "${NA[@]}" --changed "$D/none.txt"

build clsok; src "$D/src" alpha ATest with-tests; rebuild_needs
expectx "a passing run prints per-class counts with resolved names" 0 'alpha +ATest +8' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"
expectx "per-class counts are in a collapsed log group" 0 '::group::.*per-class' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"
expectx "a class with no source in the tree is printed by its hash" 0 'alpha +#[0-9a-f]{8} +8' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/nowhere"
expectx "a passing run lists no failure details" 0 '!no report in any job' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"

# ---- lowered: a PR that lowers a floor must name a bead ----------------------
LB="$TMP/lb"; mkdir -p "$LB"
floors "$LB/base.json" simulation=10 alpha=8 beta=3
floors "$LB/same.json" simulation=10 alpha=8 beta=3
floors "$LB/raised.json" simulation=12 alpha=8 beta=3
floors "$LB/lowered.json" simulation=10 alpha=7 beta=3
floors "$LB/removed.json" simulation=10 alpha=8
floors "$LB/added.json" simulation=10 alpha=8 beta=3 gamma=5
lowered() {  # lowered NAME WANT RE TITLE BODY FLOORS
  PR_TITLE="$4" PR_BODY="$5" expectx "$1" "$2" "$3" lowered --floors "$LB/$6" --base "$LB/base.json"
}
lowered "unchanged floors pass without a bead" 0 'no floor lowered' "Fix typo" "" same.json
lowered "a raised floor passes without a bead" 0 'no floor lowered' "Add tests" "" raised.json
lowered "a new module floor passes without a bead" 0 'no floor lowered' "Add module" "" added.json
lowered "a lowered floor with no bead fails and names the module and numbers" 1 "floor of 'alpha' lowered from 8 to 7" "Delete tests" "cleanup" lowered.json
lowered "the failure says to name a Luciferase- bead in the PR" 1 'Luciferase-<id>' "Delete tests" "cleanup" lowered.json
lowered "an empty PR body (null in the payload) does not satisfy it" 1 "floor of 'alpha' lowered" "Delete tests" "" lowered.json
lowered "a lowered floor with a bead in the body passes" 0 'names Luciferase-8znoq\.58' "Delete tests" "Removes dead tests. Bead Luciferase-8znoq.58." lowered.json
lowered "a lowered floor with a bead in the title passes" 0 'names Luciferase-qv0vf' "Luciferase-qv0vf: drop tests" "" lowered.json
lowered "a bead of another project does not satisfy it" 1 "floor of 'alpha' lowered" "Delete tests" "see nexus-5fx and bd-123abc" lowered.json
lowered "the bare prefix does not satisfy it" 1 "floor of 'alpha' lowered" "Delete tests" "Luciferase- and Luciferase-x" lowered.json
lowered "a removed module floor counts as lowered" 1 "floor of 'beta' lowered from 3 to none \\(removed\\)" "Remove beta" "" removed.json
lowered "a removed module floor passes with a bead" 0 'names Luciferase-abc12' "Remove beta" "Luciferase-abc12" removed.json
expectx "a missing base file is exit 2" 2 'cannot read base floors file' lowered --floors "$LB/same.json" --base "$LB/none.json"
echo '{"modules": {}}' > "$LB/bad.json"
expectx "an invalid base file is exit 2" 2 'must be' lowered --floors "$LB/same.json" --base "$LB/bad.json"


# ---- classes CI is expected not to run are filtered; the rest is actionable ---
build filt; floors "$D/f.json" simulation=10 alpha=99 beta=3
MODGROUPS='performance | memory-intensive | javafx' modpom "$D/src" alpha '**/*Benchmark*.java' '**/*PerformanceTest.java' '**/integration/multiprocess/**/*Test.java'
src "$D/src" alpha RealMissingTest with-tests
srcc "$D/src" alpha AbstractBaseTest 'abstract class AbstractBaseTest { @Test void t() {} }'
srcc "$D/src" alpha PerfCaseTest '@Tag("performance")
public class PerfCaseTest { @Test void t() {} }'
srcc "$D/src" alpha MemCaseTest '@Tag("memory-intensive") class MemCaseTest { @Test void t() {} }'
srcc "$D/src" alpha DisabledCaseTest '@Disabled("x")
class DisabledCaseTest { @Test void t() {} }'
srcc "$D/src" alpha MyBenchmarkTest 'class MyBenchmarkTest { @Test void t() {} }'
srcc "$D/src" alpha SomeChecks 'class SomeChecks { @Test void t() {} }'
srcc "$D/src" alpha p.integration.multiprocess.ProcTest 'package p.integration.multiprocess;
class ProcTest { @Test void t() {} }'
srcc "$D/src" alpha BaseTagged '@Tag("javafx")
abstract class BaseTagged { }'
srcc "$D/src" alpha InheritsTagTest 'class InheritsTagTest extends BaseTagged { @Test void t() {} }'
srcc "$D/src" alpha MethodTagTest 'class MethodTagTest { @Tag("performance") @Test void a() {} @Test void b() {} }'
srcc "$D/src" alpha AllTaggedTest 'class AllTaggedTest { @Test @Tag("performance") void a() {}
  @Tag("performance")
  @ParameterizedTest void b() {} }'
srcc "$D/src" alpha SkipsItselfTest '@EnabledIfEnvironmentVariable(named = "X", matches = "1")
class SkipsItselfTest { @Test void t() {} }'
srcc "$D/src" alpha AssumingTest 'class AssumingTest { @Test void t() { assumeTrue(false); } }'
report "$D/j3" alpha SkipsItselfTest 2 2; report "$D/j3" alpha AssumingTest 2 2; report "$D/j3" alpha p.q.PkgTest 3 3
src "$D/src" alpha p.q.PkgTest with-tests
rebuild_needs
FA=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
expectx "a real missing class is listed" 1 'no report in any job \(2\): MethodTagTest, RealMissingTest' "${FA[@]}"
expectx "abstract, class-level performance, memory-intensive, @Disabled, Benchmark, non-matching name, multiprocess and an inherited tag are not listed" 1 '!no report in any job[^:]*: .*(AbstractBase|PerfCase|MemCase|DisabledCase|MyBenchmark|SomeChecks|ProcTest|InheritsTag)' "${FA[@]}"
expectx "a method-level tag does not hide the class" 1 'no report in any job \(2\): MethodTagTest' "${FA[@]}"
expectx "the output says how many expected-absent classes were filtered, with the reasons" 1 'left out as not expected to run in CI \(11\): 1 @Disabled, 1 abstract' "${FA[@]}"
expectx "executed-nothing list skips classes that skip themselves by condition or assumption" 1 'executed 0 tests \(1\): p\.q\.PkgTest' "${FA[@]}"
expectx "classes that skip themselves are counted among the filtered ones" 1 '2 skips itself by condition' "${FA[@]}"

# changed classes first, under the cap
build cap; floors "$D/f.json" simulation=10 alpha=99 beta=3
for i in $(seq -w 1 25); do src "$D/src" alpha "AMissing${i}Test" with-tests; done
src "$D/src" alpha ZChangedTest with-tests
rebuild_needs
printf 'M\talpha/src/test/java/ZChangedTest.java\n' > "$D/chg.txt"
CA=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
expectx "a list longer than the cap says how many more" 1 'no report in any job \(26\): .*, \.\.\. and 6 more' "${CA[@]}"
expectx "without a changed list the cap cuts alphabetically" 1 '!no report in any job[^:]*: .*ZChangedTest' "${CA[@]}"
expectx "classes changed by the PR are listed first, within the cap" 1 'no report in any job \(26\): ZChangedTest \[changed\], AMissing01Test' "${CA[@]}" --changed "$D/chg.txt"

# a file whose declared class has another name
build decl; floors "$D/f.json" simulation=10 alpha=10 beta=3
srcc "$D/src" alpha von.RecoveryFileTest 'package von;
class RecoveryDeclTest { @Test void t() {} }'
report "$D/j3" alpha von.RecoveryDeclTest 1 0; rebuild_needs
DA=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
expectx "a class declared under another name than its file is named in the per-class group" 1 'alpha +von\.RecoveryDeclTest +1' "${DA[@]}"
expectx "a class declared under another name than its file is not reported missing" 1 '!no report in any job[^:]*: .*Recovery' "${DA[@]}"
build decl2; floors "$D/f.json" simulation=10 alpha=9 beta=3
srcc "$D/src" alpha von.RecoveryFileTest 'package von;
class RecoveryDeclTest { @Test void t() {} }'
rebuild_needs
expectx "a declared class with no report is named by its declared name" 1 'no report in any job \(1\): von\.RecoveryDeclTest' check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"


# ---- a class that stopped running fails the run at any total (Luciferase-8y5eb) ----
# alpha is exactly at its floor (3 + 5 = 8) and the source has a third class with no report.
build lost; floors "$D/f.json" simulation=10 alpha=8 beta=3
report "$D/j3" alpha ATest 3 0; report "$D/j3" alpha XTest 5 0; rebuild_needs
# rebuild: mk wrote ATest 8; replace it by the two classes above
rm -f "$D/j3/alpha/target/surefire-reports/TEST-ATest.xml"; report "$D/j3" alpha ATest 3 0; rebuild_needs
src "$D/src" alpha ATest with-tests; src "$D/src" alpha XTest with-tests; src "$D/src" alpha BTest with-tests
LO=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
expectx "at the floor, a class with no report fails the run and is named" 1 "^FAIL: module 'alpha': 1 test class.*have no surefire report in any job.*: BTest" "${LO[@]}"
expectx "at the floor: the table still says ok (the totals hide the lost class)" 1 'alpha +8 +0 +8 +0 +0 +ok' "${LO[@]}"
expectx "at the floor: the run counts the classes it examined" 1 'test classes in the sources .*alpha=3/2/0/1' "${LO[@]}"
expectx "at the floor: other modules are not blamed" 1 "!module 'beta': 1 test class|module 'simulation': 1 test class" "${LO[@]}"
rm -f "$D/src/alpha/src/test/java/BTest.java"
expectx "at the floor, with every source class run, the run passes" 0 'check-test-floors: OK' "${LO[@]}"
srcc "$D/src" alpha AbsBaseTest 'abstract class AbsBaseTest { @Test void t() {} }'
srcc "$D/src" alpha ContractTest 'interface ContractTest { @Test default void t() {} }'
srcc "$D/src" alpha OuterOnlyTest 'class OuterOnlyTest { @Nested class Inner { @Test void t() {} } }'
report "$D/j3" alpha 'OuterOnlyTest$Inner' 0 0; rebuild_needs
expectx "abstract classes, interfaces and a class run only through its @Nested class need no report" 0 'check-test-floors: OK' "${LO[@]}"
srcc "$D/src" alpha CommentedOutTest '// @Test void t() {}
/* @Test */ class CommentedOutTest { }'
expectx "a @Test inside a comment does not make a test class" 0 'check-test-floors: OK' "${LO[@]}"

# comments before the class do not hide it (F2)
build cmt; floors "$D/f.json" simulation=10 alpha=8 beta=3; rebuild_needs
src "$D/src" alpha ATest with-tests
srcc "$D/src" alpha DocTagTest '/**
 * Not tagged: @Tag("performance") is only mentioned here. @Disabled("also only mentioned")
 */
// @Tag("performance")
class DocTagTest { @Test void t() {} }'
expectx "a @Tag or @Disabled in a comment before the class does not hide a class that runs" 1 "module 'alpha': 1 test class.*: DocTagTest" check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"

# the effective surefire configuration is read per module (F1, F3)
build scope; floors "$D/f.json" simulation=10 alpha=8 beta=3
rm -rf "$D/j1" "$D/j2" "$D/j3"; report "$D/j1" sim OKTest 5 0; report "$D/j1" lib OKTest 5 0; report "$D/j1" render OKTest 5 0
needs "$D/n.json" "j1=$(summ "$D/j1" j1)"; floors "$D/f.json" sim=5 lib=5 render=5
rootpom "$D/src" '${test.excluded.groups}' '**/*PerformanceTest.java' '**/*$*'
modpom "$D/src" sim '**/integration/multiprocess/**/*Test.java' '**/*$*'
mkdir -p "$D/src/render"
cat > "$D/src/render/pom.xml" <<'X'
<project><properties><render.excludedGroups></render.excludedGroups></properties><build><plugins><plugin>
<artifactId>maven-surefire-plugin</artifactId><configuration>
<excludedGroups>${test.excluded.groups}${render.excludedGroups}</excludedGroups></configuration></plugin></plugins></build></project>
X
mkdir -p "$D/src/.github/workflows"
printf 'jobs:\n  t:\n    steps:\n      - run: ./mvnw surefire:test -pl lib,render "-Drender.excludedGroups= | memory-intensive" --file pom.xml\n' > "$D/src/.github/workflows/maven.yml"
for m in sim lib render; do
  src "$D/src" $m OKTest with-tests
  srcc "$D/src" $m FooPerformanceTest 'class FooPerformanceTest { @Test void t() {} }'
  srcc "$D/src" $m MemTest '@Tag("memory-intensive") class MemTest { @Test void t() {} }'
done
SC=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
expectx "a filename exclude of the root pom is not applied to a module whose own <excludes> replace it" 1 "module 'sim': .*FooPerformanceTest" "${SC[@]}"
expectx "a module that inherits the root excludes does not report its *PerformanceTest" 1 "!module 'lib': .*FooPerformanceTest|module 'render': .*FooPerformanceTest" "${SC[@]}"
expectx "a tag excluded only by one module's command-line group is reported in the others" 1 "module 'sim': .*MemTest" "${SC[@]}"
expectx "the same tag is not reported in the module the workflow excludes it for" 1 "!module 'render': .*MemTest" "${SC[@]}"
expectx "and a module on the root groups reports it" 1 "module 'lib': 1 test class.*MemTest" "${SC[@]}"

# a base class's tag is looked up by its fully qualified name (two bases of one simple name)
build base2; floors "$D/f.json" simulation=10 alpha=8 beta=3; rebuild_needs
src "$D/src" alpha ATest with-tests
rootpom "$D/src" '${test.excluded.groups}' '**/*$*'
srcc "$D/src" alpha p1.Base 'package p1;
@Tag("performance")
public abstract class Base { }'
srcc "$D/src" alpha p2.Base 'package p2;
public abstract class Base { }'
srcc "$D/src" alpha p1.TaggedChildTest 'package p1;
class TaggedChildTest extends Base { @Test void t() {} }'
srcc "$D/src" alpha p2.PlainChildTest 'package p2;
class PlainChildTest extends Base { @Test void t() {} }'
srcc "$D/src" alpha p3.ImportChildTest 'package p3;
import p1.Base;
class ImportChildTest extends Base { @Test void t() {} }'
expectx "an inherited tag is found through the package and the import of the base class" 1 "module 'alpha': 1 test class.*: p2\.PlainChildTest\." check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"

# ---- how a class's tests and tags are read (Luciferase-8y5eb, review round 2) ------------------
# One healthy run (ATest, S1Test, S2Test, BTest ran); each case adds one source class that has no
# report and expects it hidden (it is excluded for a reason the script reads) or named.
build scan; rootpom "$D/src" '${test.excluded.groups}' '**/*$*'
src "$D/src" alpha ATest with-tests; src "$D/src" simulation S1Test with-tests
src "$D/src" simulation S2Test with-tests; src "$D/src" beta BTest with-tests; rebuild_needs
SCAN=(check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src")
hidden_case() {  # hidden_case NAME CLASS CONTENT : CLASS has no report and must not be reported
  srcc "$D/src" alpha "$2" "$3"
  expectx "$1" 0 'check-test-floors: OK' "${SCAN[@]}"
  rm -f "$D/src/alpha/src/test/java/$(echo "$2" | tr . /).java"
}
named_case() {  # named_case NAME CLASS CONTENT [REGEX] : CLASS has no report and must be named
  srcc "$D/src" alpha "$2" "$3"
  expectx "$1" 1 "module 'alpha': 1 test class.*: ${4:-$2}" "${SCAN[@]}"
  rm -f "$D/src/alpha/src/test/java/$(echo "$2" | tr . /).java"
}
hidden_case "@Tag(value = \"performance\") hides the class" ValueTagTest \
  '@Tag(value = "performance") class ValueTagTest { @Test void t() {} }'
hidden_case "a qualified @org.junit.jupiter.api.Tag hides the class" QualTagTest \
  '@org.junit.jupiter.api.Tag("performance") public class QualTagTest { @Test void t() {} }'
hidden_case "a qualified @Test with a qualified @Tag on the method hides the class" QualMethodTest \
  'class QualMethodTest { @org.junit.jupiter.api.Test @org.junit.jupiter.api.Tag("performance") void t() {} }'
named_case "a qualified @Test with no tag is a test: the class with no report is named" QualPlainTest \
  'class QualPlainTest { @org.junit.jupiter.api.Test void t() {} }'
srcc "$D/src" alpha Slow 'import java.lang.annotation.*;
@Tag("performance") @Retention(RetentionPolicy.RUNTIME) @interface Slow { }'
hidden_case "an annotation of the module that carries the tag hides the class it is on" MetaTest \
  '@Slow class MetaTest { @Test void t() {} }'
hidden_case "the same annotation on every test method hides the class" MetaMethodTest \
  'class MetaMethodTest { @Test @Slow void a() {} @Test @Slow void b() {} }'
named_case "the annotation on one of two test methods does not hide the class" MetaOneTest \
  'class MetaOneTest { @Test @Slow void a() {} @Test void b() {} }'
srcc "$D/src" alpha Quick '@Tag("fast") @interface Quick { }'
named_case "an annotation that carries another tag does not hide the class" QuickTest '@Quick class QuickTest { @Test void t() {} }'
rm -f "$D/src/alpha/src/test/java/Slow.java" "$D/src/alpha/src/test/java/Quick.java"
hidden_case "a tagged @Nested class that holds every test hides the outer class" NestedTagTest \
  'class NestedTagTest { @Nested @Tag("performance") class In { @Test void t() {} } }'
named_case "an untagged @Nested class beside a tagged one does not hide the outer class" NestedMixTest \
  'class NestedMixTest { @Nested @Tag("performance") class A { @Test void t() {} } @Nested class B { @Test void t() {} } }'
hidden_case "a @Tag after @CsvSource({...}) on a parameterised method hides the class" CsvTagTest \
  'class CsvTagTest { @ParameterizedTest @CsvSource({"a,b", "c,d"}) @Tag("performance") void t(String a, String b) {} }'
named_case "a @CsvSource({...}) method with no tag leaves the class named" CsvPlainTest \
  'class CsvPlainTest { @ParameterizedTest @CsvSource({"a,b", "c,d"}) void t(String a, String b) {} }'
hidden_case "an enum named like a test class is not a test class" KindTest \
  'enum KindTest { A, B; @Test void t() {} }'
hidden_case "a \"@Test\" inside a string literal does not make a test class" StringTest \
  'class StringTest { static final String S = "@Test void t() {}"; }'
hidden_case "a brace inside a string literal does not end the method's annotations" BraceStringTest \
  'class BraceStringTest { String s = "{"; @Test @Tag("performance") void t() {} }'
named_case "a class with only a @ParameterizedTest method is a test class" ParamOnlyTest \
  'class ParamOnlyTest { @ParameterizedTest @ValueSource(ints = {1}) void t(int i) {} }'
named_case "a class with only a @RepeatedTest method is a test class" RepeatOnlyTest \
  'class RepeatOnlyTest { @RepeatedTest(3) void t() {} }'
named_case "a class with only a @TestFactory method is a test class" FactoryOnlyTest \
  'class FactoryOnlyTest { @TestFactory Object t() { return null; } }'
named_case "a class with only a @TestTemplate method is a test class" TemplateOnlyTest \
  'class TemplateOnlyTest { @TestTemplate void t() {} }'
hidden_case "the verdict comes from the type named after the file: a tagged class named after the file" HelperFirstTest \
  'class Helper { }
@Tag("performance") class HelperFirstTest { @Test void t() {} }'
named_case "the verdict comes from the type named after the file: a tagged helper declared first does not hide it" RealTest \
  '@Tag("performance") class Aux { }
class RealTest { @Test void t() {} }'
named_case "an annotation the module does not define: the class is named and the line says the script cannot tell" UnknownMetaTest \
  '@Elsewhere class UnknownMetaTest { @Test void t() {} }' 'UnknownMetaTest \[cannot tell: @Elsewhere is not defined in this module'
named_case "a @Tag with a constant argument: the line says the script cannot tell" ConstTagTest \
  '@Tag(Tags.PERF) class ConstTagTest { @Test void t() {} }' 'ConstTagTest \[cannot tell: a @Tag argument is not a string literal'
named_case "a base class outside the module: the line says the script cannot tell" OutsideBaseTest \
  'class OutsideBaseTest extends ExternalBase { @Test void t() {} }' 'OutsideBaseTest \[cannot tell: extends ExternalBase'
expectx "the failure text does not offer an allowlist that does not exist" 0 '!EXPECTED_ABSENT' "${SCAN[@]}"
srcc "$D/src" alpha CannotTellTest 'class CannotTellTest extends ExternalBase { @Test void t() {} }'
expectx "the failure text lists the reasons a class may have no report" 1 'a surefire exclude, a name the default includes do not select, abstract, interface, enum' "${SCAN[@]}"
rm -f "$D/src/alpha/src/test/java/CannotTellTest.java"

# non-ASCII path in `git diff --name-status` (quoted by git) is still a pom.xml (strict)
build quoted; floors "$D/f.json" simulation=10 alpha=8 beta=3; report "$D/j3" alpha XTest 40 0; rebuild_needs
printf 'M\t"alpha/b\\303\\244/pom.xml"\n' > "$D/chg.txt"
expectx "a quoted non-ASCII pom.xml path counts as a pom change: an above-floor count fails" 1 "^FAIL: module 'alpha' executed 48" check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/nosrc" --changed "$D/chg.txt"

# a floored module that has reports but no test source in the tree examined nothing
build vac; floors "$D/f.json" simulation=10 alpha=8 beta=3; rebuild_needs
rootpom "$D/src" '${test.excluded.groups}' '**/*$*'; src "$D/src" alpha ATest with-tests
expectx "with a root pom, a module with executed tests and no test source fails (the class check saw nothing)" 1 "module 'beta' has 3 executed tests but the scan found no test class" check --floors "$D/f.json" --needs "$D/n.json" --src-root "$D/src"


# ---- the shell guards of the build-status steps in maven.yml, run for real ----------------------
# step_script NAME EVENT : the `run:` text of the named step of .github/workflows/maven.yml, with
# ${{ github.event_name }} replaced by EVENT. Fails when the step is not there, so a renamed
# step cannot leave these cases examining nothing.
step_script() {
  python3 -I - "$HERE/../.github/workflows/maven.yml" "$1" "$2" <<'P'
import re, sys
lines = open(sys.argv[1]).read().splitlines()
for i, l in enumerate(lines):
    if l.strip() == "- name: " + sys.argv[2]:
        break
else:
    sys.exit(f"step not found: {sys.argv[2]}")
j = next(k for k in range(i, len(lines)) if lines[k].strip() == "run: |")
col = len(lines[j]) - len(lines[j].lstrip())
body = []
for l in lines[j + 1:]:
    if l.strip() and len(l) - len(l.lstrip()) <= col:
        break
    body.append(l)
ind = min(len(l) - len(l.lstrip()) for l in body if l.strip())
print(re.sub(r"\$\{\{\s*github\.event_name\s*\}\}", sys.argv[3], "\n".join(l[ind:] for l in body)))
P
}
# gitrepo DIR : a repo with this checkout's scripts, a floor file (alpha=8) and one commit.
gitrepo() {
  rm -rf "$1"; mkdir -p "$1/.github" "$1/alpha/src/test/java"
  ln -s "$HERE" "$1/scripts"
  git -C "$1" init -q . && git -C "$1" config user.email t@t && git -C "$1" config user.name t && git -C "$1" config commit.gpgsign false
  floors "$1/.github/test-floors.json" alpha=8
  printf 'class ATest { @Test void t() {} }\n' > "$1/alpha/src/test/java/ATest.java"
  git -C "$1" add -A && git -C "$1" commit -q -m base
}
# runstep DIR NAME EVENT [VAR=value ...] : run a step's script in DIR; sets OUT and RC.
runstep() {
  local d="$1" name="$2" ev="$3"; shift 3
  step_script "$name" "$ev" > "$d/step.sh" || { OUT="step not found"; RC=99; return; }
  OUT="$(cd "$d" && env RUNNER_TEMP="$d" "$@" bash -e "$d/step.sh" 2>&1)"; RC=$?
}
gexpect() {  # gexpect NAME WANT_RC REGEX
  if [ "$RC" != "$2" ]; then echo "not ok - $1: exit $RC, wanted $2"; echo "$OUT" | sed 's/^/    /'; bad=$((bad + 1)); return; fi
  if ! printf '%s\n' "$OUT" | grep -Eq -- "$3"; then echo "not ok - $1: output lacks /$3/"; echo "$OUT" | sed 's/^/    /'; bad=$((bad + 1)); return; fi
  echo "ok - $1"; pass=$((pass + 1))
}
STEP_FLOORS="Check per-module test floors"; STEP_LOWER="Check a lowered floor names a bead"
G="$TMP/git1"; gitrepo "$G"
# second commit: the floor lowered to 7
floors "$G/.github/test-floors.json" alpha=7
git -C "$G" -c user.email=t@t -c user.name=t commit -q -am lowered
runstep "$G" "$STEP_LOWER" pull_request PR_TITLE="Delete tests" PR_BODY=""
gexpect "lowered-floor step: a floor lowered against the first parent fails without a bead" 1 "floor of 'alpha' lowered from 8 to 7"
runstep "$G" "$STEP_LOWER" pull_request PR_TITLE="Delete tests Luciferase-8znoq.58" PR_BODY=""
gexpect "lowered-floor step: the same change passes with a bead in the title" 0 'names Luciferase-8znoq\.58'
H="$TMP/git2"; gitrepo "$H"
runstep "$H" "$STEP_LOWER" pull_request PR_TITLE="x" PR_BODY=""
gexpect "lowered-floor step: a checkout with no first parent fails with the fetch-depth message" 1 'cannot compare floors: the merge commit has no first parent'
H2="$TMP/git3"; gitrepo "$H2"; git -C "$H2" rm -q .github/test-floors.json; git -C "$H2" -c user.email=t@t -c user.name=t commit -q -m nofloors
printf 'x\n' > "$H2/f.txt"; git -C "$H2" add -A; git -C "$H2" -c user.email=t@t -c user.name=t commit -q -m next
runstep "$H2" "$STEP_LOWER" pull_request PR_TITLE="x" PR_BODY=""
gexpect "lowered-floor step: a base branch with no floor file passes with a notice" 0 'nothing to compare'
# the floors step: a pull request passes --changed, so a count above the floor fails; a push only warns
F="$TMP/git4"; gitrepo "$F"
printf 'class BTest { @Test void t() {} }\n' > "$F/alpha/src/test/java/BTest.java"; git -C "$F" add -A
git -C "$F" -c user.email=t@t -c user.name=t commit -q -m addtest
python3 -I - "$F/needs.json" <<'P'
import hashlib, json, sys
k = lambda n: hashlib.sha1(n.encode()).hexdigest()[:8]
open(sys.argv[1], "w").write(json.dumps({"j": {"result": "success", "outputs": {"summary": json.dumps(
    {"job": "j", "unreadable": [], "modules": {"alpha": {"tests": 10, "skipped": 0, "failures": 0, "errors": 0, "files": 2,
     "classes": {k("ATest"): 5, k("BTest"): 5}}}})}}}))
P
runstep "$F" "$STEP_FLOORS" pull_request NEEDS_JSON="$(cat "$F/needs.json")"
gexpect "floors step, pull_request: a count above the floor on a PR that adds a test source fails" 1 "FAIL: module 'alpha' executed 10 tests, floor is 8"
runstep "$F" "$STEP_FLOORS" push NEEDS_JSON="$(cat "$F/needs.json")"
gexpect "floors step, push: the same count only warns" 0 "::warning::module 'alpha' executed 10"

# ---- inputs -----------------------------------------------------------------
build badf; rebuild_needs; echo '{"modules": {}}' > "$D/f.json"
expect "empty floor file is exit 2" 2 'at least one module' "$D/f.json" "$D/n.json"
build zerof; rebuild_needs; floors "$D/f.json" simulation=0
expect "a floor of 0 is exit 2" 2 'integer >= 1' "$D/f.json" "$D/n.json"
build nof; rebuild_needs; rm "$D/f.json"
expect "missing floor file is exit 2" 2 'cannot read floor file' "$D/f.json" "$D/n.json"
build nonf; echo '{}' > "$D/n.json"
expect "empty needs is exit 2 (examined no jobs)" 2 'examined no jobs' "$D/f.json" "$D/n.json"
build badn; echo 'not json' > "$D/n.json"
expect "unparseable needs file is exit 2" 2 'cannot read needs file' "$D/f.json" "$D/n.json"

echo "$pass passed, $bad failed"
[ "$bad" = 0 ]
