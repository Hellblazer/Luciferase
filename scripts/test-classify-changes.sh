#!/usr/bin/env bash
# Fixture test for scripts/classify-changes.sh (Luciferase-8znoq.62). Each case builds a
# throwaway git repository and, for push events, a stub `gh` that answers the two API calls
# the script makes, then checks the code=true|false line the script prints.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/classify-changes.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0; bad=0
git_() { git -C "$repo" -c user.email=t@t -c user.name=t -c commit.gpgsign=false "$@"; }

# A stub gh: `gh api repos/R/actions/workflows/W/runs?...` prints $stub/runs.json and
# `gh api repos/R/actions/runs/<id>/jobs?...` prints $stub/jobs-<id>.json. $stub/FAIL makes
# every call fail; a missing file fails that call.
mkdir -p "$tmp/bin"
cat > "$tmp/bin/gh" <<'STUB'
#!/usr/bin/env bash
[ "$1" = api ] || exit 2
[ -e "$STUB/FAIL" ] && exit 1
case "$2" in
  */actions/workflows/*/runs\?*) f="$STUB/runs.json" ;;
  */actions/runs/*/jobs\?*) id="${2#*/actions/runs/}"; id="${id%%/*}"; f="$STUB/jobs-$id.json" ;;
  *) exit 2 ;;
esac
[ -f "$f" ] || exit 1
cat "$f"
STUB
chmod +x "$tmp/bin/gh"

new_repo() {  # new_repo <name>: an empty repository with one commit of code
    repo="$tmp/$1"; stub="$tmp/$1.stub"; mkdir -p "$repo" "$stub"
    git init -q "$repo"
    echo 'class A {}' > "$repo/A.java"; echo '<project/>' > "$repo/pom.xml"; echo 'doc' > "$repo/README.md"
    git_ add A.java pom.xml README.md && git_ commit -q -m base
}
commit() {  # commit <message>: commit everything staged
    git_ commit -q --allow-empty -m "$1"
}
sha() { git_ rev-parse "$1"; }

# runs <id:sha>...: the stubbed runs list, newest first.
runs() {
    local out='{"workflow_runs":[' sep='' e
    for e in "$@"; do out+="$sep{\"id\":${e%%:*},\"head_sha\":\"${e#*:}\"}"; sep=','; done
    echo "$out]}" > "$stub/runs.json"
}
# the stubbed jobs of a run.
# jobs_of <id> <compile conclusion> [build-status conclusion, default success; "absent" leaves the job out]
jobs_of() {
    local bs=${3:-success} extra=''
    [ "$bs" = absent ] || extra=",{\"name\":\"build-status\",\"conclusion\":\"$bs\"}"
    echo "{\"jobs\":[{\"name\":\"changes\",\"conclusion\":\"success\"},{\"name\":\"compile\",\"conclusion\":\"$2\"}$extra]}" > "$stub/jobs-$1.json"
}

expect() {  # expect <case name> <wanted> <args...>: runs the script in $repo
    local name=$1 want=$2; shift 2
    local out
    out=$(cd "$repo" && PATH="$tmp/bin:$PATH" STUB="$stub" "$script" "$@" 2> "$tmp/err")
    if [ "$out" = "code=$want" ]; then pass=$((pass + 1)); echo "ok - $name"
    else bad=$((bad + 1)); echo "not ok - $name: wanted code=$want, got '$out' ($(cat "$tmp/err"))"; fi
}
pr() { expect "$1" "$2" --event pull_request; }
push() { expect "$1" "$2" --event push --repo o/r --run-id 999; }

# --- pull_request: HEAD^1 is the base -----------------------------------------------------
new_repo pr1; echo 'more' >> "$repo/README.md"; mkdir "$repo/.beads"; echo y > "$repo/.beads/issues"
git_ add README.md .beads/issues; commit docs
pr "markdown and .beads only" false

new_repo pr2; echo 'class B {}' > "$repo/B.java"; git_ add B.java; commit code
pr "a java file" true

new_repo pr3; git_ mv A.java A.md; commit rename
pr "java renamed to md" true

new_repo pr4; git_ rm -q A.java; commit del
pr "a java file deleted" true

new_repo pr5; git_ rm -q README.md; commit del
pr "a markdown file deleted" false

new_repo pr6; git_ mv pom.xml pom.md; commit rename
pr "pom.xml renamed to pom.md" true

new_repo pr7; commit empty
pr "empty diff" true

new_repo pr8; echo 'x' > "$repo/my notes.md"; git_ add "my notes.md"; commit space
pr "a markdown name with a space" false
new_repo pr9; echo 'x' > "$repo/my code.java"; git_ add "my code.java"; commit space
pr "a java name with a space" true

new_repo pr10; nl=$'\n'; echo x > "$repo/a${nl}b.md"; git_ add "a${nl}b.md"; commit newline
pr "a markdown name with a newline" false
new_repo pr11; nl=$'\n'; echo x > "$repo/doc.md${nl}Evil.java"; git_ add "doc.md${nl}Evil.java"; commit newline
pr "a java name that contains .md and a newline" true

new_repo pr12; ln -s README.md "$repo/link.md"; git_ add link.md; commit symlink
pr "a symlink named *.md" true

new_repo pr13; rm "$repo/README.md"; ln -s A.java "$repo/README.md"; git_ add README.md; commit typechange
pr "a markdown file turned into a symlink" true

new_repo pr14; echo '{}' > "$repo/floors.json"; mkdir -p "$repo/.github"; echo '{}' > "$repo/.github/test-floors.json"
git_ add .github/test-floors.json; commit floors
pr "test-floors.json is code" true
new_repo pr15; mkdir -p "$repo/.github"; echo '{}' > "$repo/.github/markdownlint-config.json"; echo x > "$repo/.markdownlintignore"; echo L > "$repo/LICENSE"
git_ add .github/markdownlint-config.json .markdownlintignore LICENSE; commit lint
pr "markdown lint configs and LICENSE" false
new_repo pr16; mkdir -p "$repo/docs"; echo png > "$repo/docs/x.png"; git_ add docs/x.png; commit png
pr "a non-markdown file under docs/" true
new_repo pr17; echo x > "$repo/src.md.java"; git_ add src.md.java; commit tricky
pr "a name that merely contains .md" true

new_repo pr18; git_ switch -q --detach "$(git_ commit-tree -m root "$(git_ write-tree)")"
pr "a commit with no parent" true

# --- push: the base is the last run whose compile and build-status jobs both succeeded ------
# History A (code), B (code), C (docs only); the base is chosen by the stubbed runs.
new_repo p1; A=$(sha HEAD)
echo 'class B {}' > "$repo/B.java"; git_ add B.java; commit B; B=$(sha HEAD)
echo m >> "$repo/README.md"; git_ add README.md; commit C; C=$(sha HEAD)

runs "999:$C" "30:$B" "20:$A"; jobs_of 30 cancelled; jobs_of 20 success
push "A built, B never built (replaced while pending), C is documentation: B's code is not hidden" true
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 success; jobs_of 20 success
push "B built too: C alone is documentation" false
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 skipped; jobs_of 20 success
push "B's run skipped compile as a documentation run: the base stays A and B's code shows" true
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 failure; jobs_of 20 success
push "B's compile failed: the base stays A" true
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 success failure; jobs_of 20 success
push "B compiled but its build-status failed (a red run): the base stays A and B's code shows" true
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 success cancelled; jobs_of 20 success
push "B compiled but its build-status was cancelled: the base stays A" true
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 success absent; jobs_of 20 success
push "B compiled but has no build-status job (still running): the base stays A" true
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 success skipped; jobs_of 20 success
push "B compiled but its build-status was skipped: the base stays A" true
runs "999:$C" "30:$B"; jobs_of 30 success failure
push "the only earlier run is red: no base, so code" true
runs "999:$C" "30:$B" "20:$A"; jobs_of 30 success failure; jobs_of 20 failure success
push "a red run, behind it a run whose compile failed: no base" true
runs "999:$C" "20:$A"; jobs_of 20 success
push "this run is skipped even if its compile succeeded, and the base is A" true
runs "999:$C"; jobs_of 999 success
push "this run is the only run" true
runs "30:$B" "999:$C"; jobs_of 30 success; jobs_of 999 success
push "this run is skipped wherever it is in the list" false
echo '{"workflow_runs":[]}' > "$stub/runs.json"
push "no runs at all" true
runs "40:$B" "30:$A"; jobs_of 40 skipped; jobs_of 30 skipped
push "no run has a successful compile job" true
runs "40:0000000000000000000000000000000000000000"; jobs_of 40 success
push "all-zero base sha is unfetchable" true
runs "40:1111111111111111111111111111111111111111"; jobs_of 40 success
push "unknown base sha" true
runs "999:$C" "20:$A"; rm -f "$stub/jobs-20.json"
push "the jobs call for a run fails" true
runs "999:$C" "20:$A"; jobs_of 20 success; touch "$stub/FAIL"
push "every gh call fails" true
rm -f "$stub/FAIL" "$stub/runs.json"
push "the runs call fails" true
echo 'not json' > "$stub/runs.json"
push "the runs answer is not JSON" true

# docs after a code commit and its revert
new_repo p2; A=$(sha HEAD)
echo 'class B {}' > "$repo/B.java"; git_ add B.java; commit code; X=$(sha HEAD)
git_ rm -q B.java; commit revert
echo m >> "$repo/README.md"; git_ add README.md; commit docs; D=$(sha HEAD)
runs "999:$D" "20:$A"; jobs_of 20 success
push "docs after a code commit and its revert, from before the code: net change is documentation" false
runs "999:$D" "20:$X"; jobs_of 20 success
push "the same history from the code commit: the revert is a code change" true

# the base is fetched from origin when it is not in the clone
new_repo p3; A=$(sha HEAD)
echo 'class B {}' > "$repo/B.java"; git_ add B.java; commit B
echo m >> "$repo/README.md"; git_ add README.md; commit C
git_ config uploadpack.allowAnySHA1InWant true
src=$repo; stub_src=$stub
repo="$tmp/p3clone"; stub="$stub_src"; git clone -q --depth=1 "file://$src" "$repo"
C=$(sha HEAD); runs "999:$C" "20:$A"; jobs_of 20 success
push "the base commit is fetched from origin (code in between)" true
repo="$tmp/p3clone2"; git clone -q --depth=1 "file://$src" "$repo"
Cc=$(sha HEAD); runs "999:$Cc" "20:$(git -C "$src" rev-parse HEAD~1)"; jobs_of 20 success
push "the base commit is fetched from origin (documentation only)" false
repo="$tmp/p3clone2"; runs "999:$Cc" "20:$A"; jobs_of 20 success
(cd "$repo" && git remote remove origin)
push "no origin to fetch the base from" true

# arguments
repo="$tmp/p1"
if (cd "$repo" && "$script" --event nonsense > /dev/null 2>&1); then bad=$((bad + 1)); echo "not ok - a bad event is rejected"; else pass=$((pass + 1)); echo "ok - a bad event is rejected"; fi
if (cd "$repo" && "$script" --bogus > /dev/null 2>&1); then bad=$((bad + 1)); echo "not ok - an unknown argument is rejected"; else pass=$((pass + 1)); echo "ok - an unknown argument is rejected"; fi

echo "$pass passed, $bad failed"
[ "$bad" -eq 0 ] && [ "$pass" -ge 40 ]
