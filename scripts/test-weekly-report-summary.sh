#!/usr/bin/env bash
# Fixture test for scripts/weekly_report_summary.py (Luciferase-pc7wn): each case builds
# JUnit XML reports in a temp directory and checks the script's exit code.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
fails=0

report() {  # report <dir> <passing> <failing> <skipped>
    mkdir -p "$1"
    {
        echo '<testsuite>'
        for ((i = 0; i < $2; i++)); do echo "<testcase classname=\"x.T\" name=\"p$i\" time=\"1\"/>"; done
        for ((i = 0; i < $3; i++)); do echo "<testcase classname=\"x.T\" name=\"f$i\" time=\"1\"><failure message=\"boom\"/></testcase>"; done
        for ((i = 0; i < $4; i++)); do echo "<testcase classname=\"x.T\" name=\"s$i\" time=\"0\"><skipped/></testcase>"; done
        echo '</testsuite>'
    } > "$1/TEST-x.T.xml"
}

check() {  # check <name> <expected exit> <dir> <step outcome>
    env -u GITHUB_STEP_SUMMARY REPORT_GLOB="$3/TEST-*.xml" MIN_EXECUTED_TESTS=8 MIN_REPORT_FILES=1 \
        STEP_OUTCOME="$4" FAIL_ON_TEST_FAILURE=true python3 "$here/weekly_report_summary.py" > "$tmp/out.txt" 2>&1
    local got=$?
    if [ "$got" -ne "$2" ]; then
        echo "FAIL: $1: exit $got, expected $2"; cat "$tmp/out.txt"; fails=$((fails + 1))
    else
        echo "ok: $1"
    fi
}

report "$tmp/pass" 8 0 0;    check "eight pass" 0 "$tmp/pass" success
report "$tmp/nine" 9 0 0;    check "nine pass" 0 "$tmp/nine" success
report "$tmp/seven" 7 0 0;   check "seven executed is under the floor" 1 "$tmp/seven" success
report "$tmp/failed" 7 1 0;  check "a failing test" 1 "$tmp/failed" failure
report "$tmp/skip" 8 0 1;    check "a skipped test" 1 "$tmp/skip" success
mkdir -p "$tmp/none";        check "no report file" 1 "$tmp/none" success
check "step skipped" 1 "$tmp/pass" skipped
check "step cancelled" 1 "$tmp/pass" cancelled
check "step failed with clean reports" 1 "$tmp/pass" failure
mkdir -p "$tmp/bad"; echo '<testsuite' > "$tmp/bad/TEST-x.T.xml"; check "unparseable report" 1 "$tmp/bad" success

# EXACT_EXECUTED_TESTS: the executed count must equal it, above the floor or below.
exact() {  # exact <name> <expected exit> <dir> <exact count>
    env -u GITHUB_STEP_SUMMARY REPORT_GLOB="$3/TEST-*.xml" MIN_EXECUTED_TESTS=1 MIN_REPORT_FILES=1 \
        EXACT_EXECUTED_TESTS="$4" STEP_OUTCOME=success FAIL_ON_TEST_FAILURE=true \
        python3 "$here/weekly_report_summary.py" > "$tmp/out.txt" 2>&1
    local got=$?
    if [ "$got" -ne "$2" ]; then
        echo "FAIL: $1: exit $got, expected $2"; cat "$tmp/out.txt"; fails=$((fails + 1))
    else
        echo "ok: $1"
    fi
}
exact "exact count met" 0 "$tmp/pass" 8
exact "one more than the exact count" 1 "$tmp/nine" 8
exact "one fewer than the exact count" 1 "$tmp/seven" 8

if [ "$fails" -ne 0 ]; then echo "$fails case(s) failed"; exit 1; fi
echo "all cases passed"
