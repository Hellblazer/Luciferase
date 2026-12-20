#!/usr/bin/env bash
# Fixture test for scripts/perf_baseline_check.py (Luciferase-8znoq.71): each case writes surefire
# XML under a temp tree and checks the exit code and a line of the output.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
py="$here/perf_baseline_check.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0; bad=0

# report <root> <module> <testcase xml>...: one TEST-x.xml under <root>/<module>/target/surefire-reports
report() {
    local d="$1/$2/target/surefire-reports"; mkdir -p "$d"; shift 2
    { echo '<testsuite>'; printf '%s\n' "$@"; echo '</testsuite>'; } > "$d/TEST-x.xml"
}
ok_t()   { echo "<testcase classname=\"x.T\" name=\"$1\" time=\"$2\"/>"; }
fail_t() { echo "<testcase classname=\"x.T\" name=\"$1\" time=\"$2\"><failure message=\"bound\"/></testcase>"; }
skip_t() { echo "<testcase classname=\"x.T\" name=\"$1\" time=\"0\"><skipped/></testcase>"; }

check() {  # check <name> <expected exit> <expected output substring> <args...>
    local name=$1 want=$2 needle=$3; shift 3
    local out got
    out=$(python3 -I "$py" "$@" 2>&1); got=$?
    if [ "$got" -eq "$want" ] && printf '%s' "$out" | grep -qF -- "$needle"; then pass=$((pass + 1)); echo "ok - $name"
    else bad=$((bad + 1)); echo "not ok - $name: exit $got (wanted $want), needle '$needle'"; echo "$out"; fi
}

# a baseline from a first run, through --write-baseline
r1="$tmp/r1"; report "$r1" m "$(ok_t a 1.0)" "$(ok_t b 2.0)" "$(ok_t c 0.01)" "$(fail_t d 0.5)" "$(skip_t e)"
check "write-baseline" 0 "wrote $tmp/base.json: 4 tests, 1 failing" --root "$r1" --write-baseline "$tmp/base.json"
if grep -q '"x.T.a": 1.0' "$tmp/base.json" && grep -q '"x.T.d"' "$tmp/base.json"; then pass=$((pass + 1)); echo "ok - the baseline lists the executed and the failing tests"
else bad=$((bad + 1)); echo "not ok - the baseline lacks an executed or failing test"; cat "$tmp/base.json"; fi
if grep -q '"x.T.e"' "$tmp/base.json"; then bad=$((bad + 1)); echo "not ok - a skipped test is in the baseline"; else pass=$((pass + 1)); echo "ok - a skipped test is not in the baseline"; fi

check "same run: nothing found" 0 "findings: none" --root "$r1" --baseline "$tmp/base.json" --min-executed 4
check "known failing test is not new" 0 "failing (also in the baseline): x.T.d" --root "$r1" --baseline "$tmp/base.json"

r2="$tmp/r2"; report "$r2" m "$(ok_t a 1.2)" "$(ok_t b 2.0)" "$(ok_t c 0.03)" "$(fail_t d 0.5)"
check "within tolerance, and a tiny test tripling is under min-delta" 0 "findings: none" --root "$r2" --baseline "$tmp/base.json"

r3="$tmp/r3"; report "$r3" m "$(ok_t a 1.0)" "$(ok_t b 4.5)" "$(ok_t c 0.01)" "$(fail_t d 0.5)"
check "a slower test is reported, exit 0 by default" 0 "SLOWER: x.T.b: 2.000 s -> 4.500 s" --root "$r3" --baseline "$tmp/base.json"
check "a slower test fails with --fail" 1 "SLOWER: x.T.b" --root "$r3" --baseline "$tmp/base.json" --fail
check "a wider tolerance accepts it" 0 "findings: none" --root "$r3" --baseline "$tmp/base.json" --tolerance 1.5 --fail

r4="$tmp/r4"; report "$r4" m "$(ok_t a 1.0)" "$(ok_t b 2.0)" "$(ok_t c 0.01)" "$(fail_t d 0.5)" "$(fail_t f 0.1)"
check "a new failing test is reported, exit 0 by default" 0 "NEW FAILING: x.T.f" --root "$r4" --baseline "$tmp/base.json"
check "a new failing test fails with --fail" 1 "NEW FAILING: x.T.f" --root "$r4" --baseline "$tmp/base.json" --fail

r5="$tmp/r5"; report "$r5" m "$(ok_t a 1.0)" "$(ok_t g 1.0)"
check "new and missing tests are counted" 0 "1 test(s) not in the baseline, 3 baseline test(s) not run" --root "$r5" --baseline "$tmp/base.json" --min-executed 1

# the executed minimum
r6="$tmp/r6"; report "$r6" m "$(skip_t a)" "$(skip_t b)"
check "everything skipped fails the minimum even without --fail" 1 "the run verified nothing" --root "$r6" --baseline "$tmp/base.json"
check "fewer than the baseline's count fails the minimum" 1 "fewer than the minimum 4" --root "$r5" --baseline "$tmp/base.json" --min-executed 4
mkdir -p "$tmp/empty"
check "no reports at all fails the minimum" 1 "0 report file(s)" --root "$tmp/empty" --baseline "$tmp/base.json"
check "no reports at all cannot write a baseline" 1 "the run verified nothing" --root "$tmp/empty" --write-baseline "$tmp/never.json"
if [ -e "$tmp/never.json" ]; then bad=$((bad + 1)); echo "not ok - a baseline was written for an empty run"; else pass=$((pass + 1)); echo "ok - no baseline file was written for an empty run"; fi

# several modules are summed into one run
r7="$tmp/r7"; report "$r7" m1 "$(ok_t a 1.0)"; report "$r7" m2 "$(ok_t b 2.0)" "$(ok_t c 0.01)" "$(fail_t d 0.5)"
check "reports from several modules" 0 "2 report file(s), 4 executed" --root "$r7" --baseline "$tmp/base.json" --min-executed 4

# inputs
check "no baseline file given: failing tests only" 0 "no baseline given" --root "$r4"
check "--fail without a baseline" 2 "--fail needs --baseline" --root "$r4" --fail
check "baseline file missing" 2 "cannot read baseline" --root "$r1" --baseline "$tmp/nope.json"
echo 'not json' > "$tmp/bad.json"
check "baseline not JSON" 2 "cannot read baseline" --root "$r1" --baseline "$tmp/bad.json"
echo '{"x": 1}' > "$tmp/nokeys.json"
check "baseline without a tests object" 2 "cannot read baseline" --root "$r1" --baseline "$tmp/nokeys.json"
r8="$tmp/r8"; mkdir -p "$r8/m/target/surefire-reports"; echo '<testsuite' > "$r8/m/target/surefire-reports/TEST-x.xml"
check "unparseable report" 2 "cannot read" --root "$r8" --baseline "$tmp/base.json"
check "--help works" 0 "--min-executed" --help

# the executed minimum defaults from the baseline: ceil(0.9 * its test count)
big="$tmp/big"; mkdir -p "$big"
{ echo '{"about": "x", "tests": {'; for i in $(seq 1 499); do echo "\"x.T.t$i\": 1.0,"; done; echo '"x.T.t500": 1.0}, "failing": []}'; } > "$tmp/big-base.json"
r9="$tmp/r9"; report "$r9" m "$(ok_t t1 1.0)"
check "1 test against a baseline of 500 fails by default" 1 "fewer than the minimum 450 (90 percent of the baseline's 500)" --root "$r9" --baseline "$tmp/big-base.json"
check "1 test against a baseline of 500 fails with --fail too" 1 "fewer than the minimum 450" --root "$r9" --baseline "$tmp/big-base.json" --fail
check "an explicit --min-executed overrides the default" 0 "findings: none" --root "$r9" --baseline "$tmp/big-base.json" --min-executed 1 --fail
ten="$tmp/ten-base.json"; { echo '{"tests": {'; for i in $(seq 1 9); do echo "\"x.T.t$i\": 1.0,"; done; echo '"x.T.t10": 1.0}}'; } > "$ten"
r10="$tmp/r10"; report "$r10" m "$(ok_t t1 1.0)" "$(ok_t t2 1.0)" "$(ok_t t3 1.0)" "$(ok_t t4 1.0)" "$(ok_t t5 1.0)" "$(ok_t t6 1.0)" "$(ok_t t7 1.0)" "$(ok_t t8 1.0)" "$(ok_t t9 1.0)"
check "9 of 10 is exactly 90 percent and passes" 0 "findings: none" --root "$r10" --baseline "$ten" --fail
r11="$tmp/r11"; report "$r11" m "$(ok_t t1 1.0)" "$(ok_t t2 1.0)" "$(ok_t t3 1.0)" "$(ok_t t4 1.0)" "$(ok_t t5 1.0)" "$(ok_t t6 1.0)" "$(ok_t t7 1.0)" "$(ok_t t8 1.0)"
check "8 of 10 fails" 1 "fewer than the minimum 9" --root "$r11" --baseline "$ten"

# surefire writes a time of 1000 s or more with a thousands separator
r12="$tmp/r12"; report "$r12" m "$(ok_t slow '1,234.5')"
check "a time with a thousands separator is read" 0 "wrote $tmp/base12.json: 1 tests" --root "$r12" --write-baseline "$tmp/base12.json"
if grep -q '"x.T.slow": 1234.5' "$tmp/base12.json"; then pass=$((pass + 1)); echo "ok - 1,234.5 is stored as 1234.5"; else bad=$((bad + 1)); echo "not ok - 1,234.5 not stored as 1234.5"; cat "$tmp/base12.json"; fi
r13="$tmp/r13"; report "$r13" m "$(ok_t slow '2,500.0')"
check "a thousands-separator time against a baseline is compared" 0 "SLOWER: x.T.slow: 1234.500 s -> 2500.000 s" --root "$r13" --baseline "$tmp/base12.json"

# several runs combined: the largest time, the union of the failing tests
ra="$tmp/ra"; report "$ra" m "$(ok_t a 1.0)" "$(ok_t b 2.0)" "$(fail_t d 0.5)"
rb="$tmp/rb"; report "$rb" m "$(ok_t a 3.0)" "$(ok_t b 1.0)" "$(fail_t e 0.5)"
check "two runs: the baseline is written from both" 0 "wrote $tmp/two.json: 4 tests, 2 failing" --root "$ra" --root "$rb" --write-baseline "$tmp/two.json"
if grep -q '"x.T.a": 3.0' "$tmp/two.json" && grep -q '"x.T.b": 2.0' "$tmp/two.json"; then pass=$((pass + 1)); echo "ok - the combined time is the largest of the runs"; else bad=$((bad + 1)); echo "not ok - combined times are not the largest"; cat "$tmp/two.json"; fi
check "a test that failed in either run is known failing" 0 "failing (also in the baseline): x.T.e" --root "$rb" --baseline "$tmp/two.json" --min-executed 1

echo "$pass passed, $bad failed"
[ "$bad" -eq 0 ] && [ "$pass" -ge 20 ]
