#!/usr/bin/env bash
# Fixture test for scripts/gpu_test_floors.py (Luciferase-8znoq.71): each case builds a floor
# file and surefire reports in a temp directory and checks the script's exit code and output.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
fails=0

report() {  # report <root> <module> <classname> <passing> <skipped> [failing] [erroring]
    local dir="$1/$2/target/surefire-reports"
    mkdir -p "$dir"
    {
        echo '<testsuite>'
        for ((i = 0; i < $4; i++)); do echo "<testcase classname=\"$3\" name=\"p$i\"/>"; done
        for ((i = 0; i < $5; i++)); do echo "<testcase classname=\"$3\" name=\"s$i\"><skipped/></testcase>"; done
        for ((i = 0; i < ${6:-0}; i++)); do echo "<testcase classname=\"$3\" name=\"f$i\"><failure message=\"boom\"/></testcase>"; done
        for ((i = 0; i < ${7:-0}; i++)); do echo "<testcase classname=\"$3\" name=\"e$i\"><error message=\"bang\"/></testcase>"; done
        echo '</testsuite>'
    } > "$dir/TEST-$3.xml"
}

floors() {  # floors <file> <json of the classes object>
    printf '{"about": "fixture", "classes": %s}\n' "$2" > "$1"
}

check() {  # check <name> <expected exit> <expected output substring> <args...>
    local name="$1" want="$2" text="$3"
    shift 3
    env -u GITHUB_STEP_SUMMARY python3 -I "$here/gpu_test_floors.py" "$@" > "$tmp/out.txt" 2>&1
    local got=$?
    if [ "$got" -ne "$want" ] || ! grep -qF -- "$text" "$tmp/out.txt"; then
        echo "FAIL: $name: exit $got, expected $want with '$text'"; cat "$tmp/out.txt"; fails=$((fails + 1))
    else
        echo "ok: $name"
    fi
}

two="$tmp/two.json"
floors "$two" '{"x.A": 3, "x.B": 2}'

r="$tmp/pass";    report "$r" render x.A 3 1; report "$r" portal x.B 2 0
check "both classes at their floor, skips allowed" 0 "5 executed" check --floors "$two" --root "$r"

r="$tmp/below";   report "$r" render x.A 2 1; report "$r" portal x.B 2 0
check "a class below its floor fails, though the total could be made up" 1 "x.A executed 2, floor 3" check --floors "$two" --root "$r"

r="$tmp/masked";  report "$r" render x.A 2 1; report "$r" portal x.B 9 0
check "a surplus in one class does not cover another" 1 "x.A executed 2, floor 3" check --floors "$two" --root "$r"

r="$tmp/missing"; report "$r" render x.A 3 0
check "a class with no report fails" 1 "x.B executed 0, floor 2" check --floors "$two" --root "$r"

r="$tmp/none";    mkdir -p "$r"
check "no report at all fails" 1 "no surefire report" check --floors "$two" --root "$r"

r="$tmp/failed";  report "$r" render x.A 3 0 1; report "$r" portal x.B 2 0
check "a failing test fails above the floor" 1 "x.A.f0" check --floors "$two" --root "$r"

r="$tmp/error";   report "$r" render x.A 3 0 0 1; report "$r" portal x.B 2 0
check "an erroring test fails" 1 "x.A.e0" check --floors "$two" --root "$r"

r="$tmp/other";   report "$r" render x.A 3 0; report "$r" portal x.B 2 0; report "$r" render x.C 0 0 1
check "a failure in a class with no floor still fails" 1 "x.C.f0" check --floors "$two" --root "$r"

r="$tmp/nested";  report "$r" render 'x.A$Inner' 2 0; report "$r" render x.A 1 0; report "$r" portal x.B 2 0
check "a nested class counts for its outer class" 0 "5 executed" check --floors "$two" --root "$r"

r="$tmp/above";   report "$r" render x.A 4 0; report "$r" portal x.B 2 0
check "above the floor passes and says to raise it" 0 "raise the floor of x.A from 3 to 4" check --floors "$two" --root "$r"

r="$tmp/bad";     report "$r" render x.A 3 0; report "$r" portal x.B 2 0; echo '<testsuite' > "$r/render/target/surefire-reports/TEST-x.Z.xml"
check "an unparseable report fails" 1 "does not parse" check --floors "$two" --root "$r"

floors "$tmp/empty.json" '{}'
check "an empty floor file is an error" 2 "at least one class" check --floors "$tmp/empty.json" --root "$tmp/pass"
floors "$tmp/zero.json" '{"x.A": 0}'
check "a floor of zero is an error" 2 "integer >= 1" check --floors "$tmp/zero.json" --root "$tmp/pass"
check "a missing floor file is an error" 2 "cannot read" check --floors "$tmp/absent.json" --root "$tmp/pass"

check "list prints the classes for -Dtest" 0 "x.A,x.B" list --floors "$two"

if [ "$fails" -ne 0 ]; then echo "$fails case(s) failed"; exit 1; fi
echo "all cases passed"
