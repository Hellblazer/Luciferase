#!/usr/bin/env bash
# Fixture test for scripts/check_selfhosted_workflows.py (Luciferase-8znoq.71): each case writes a
# workflow into a temp directory and checks the exit code and a line of the output.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
py="$here/check_selfhosted_workflows.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0; bad=0

# wf <name> <on-block> <job-block>: write $tmp/<name>/w.yml
wf() {
    mkdir -p "$tmp/$1"
    printf 'name: t\non:\n%s\njobs:\n  j:\n%s\n' "$2" "$3" > "$tmp/$1/w.yml"
}
check() {  # check <name> <expected exit> <needle> <args...>
    local name=$1 want=$2 needle=$3; shift 3
    local out got
    out=$(python3 -I "$py" "$@" 2>&1); got=$?
    if [ "$got" -eq "$want" ] && printf '%s' "$out" | grep -qF -- "$needle"; then pass=$((pass + 1)); echo "ok - $name"
    else bad=$((bad + 1)); echo "not ok - $name: exit $got (wanted $want), needle '$needle'"; echo "$out"; fi
}

SCHED='  schedule:
    - cron: "0 12 * * 0"
  workflow_dispatch:'
GOOD_JOB='    if: github.repository == '"'"'Hellblazer/Luciferase'"'"'
    runs-on: lab-mac-m
    permissions:
      contents: read
    steps:
      - run: echo hi'

wf good "$SCHED" "$GOOD_JOB"
check "a schedule and dispatch workflow with the guards passes" 0 "1 self-hosted job(s), 0 problem(s)" --dir "$tmp/good" --expect-selfhosted 1

wf pr '  pull_request:
  workflow_dispatch:' "$GOOD_JOB"
check "pull_request on a self-hosted job fails" 1 "also triggered by ['pull_request']" --dir "$tmp/pr"
wf prt '  pull_request_target:' "$GOOD_JOB"
check "pull_request_target fails" 1 "pull_request_target" --dir "$tmp/prt"
wf push '  push:
    branches: [main]
  schedule:
    - cron: "0 12 * * 0"' "$GOOD_JOB"
check "push fails" 1 "'push'" --dir "$tmp/push"
wf wr '  workflow_run:
    workflows: [x]' "$GOOD_JOB"
check "workflow_run fails" 1 "workflow_run" --dir "$tmp/wr"
wf listform '  [schedule, push]' "$GOOD_JOB"
check "the list form of on: is read" 1 "'push'" --dir "$tmp/listform"

NOIF='    runs-on: lab-mac-m
    permissions:
      contents: read
    steps:
      - run: echo hi'
wf noif "$SCHED" "$NOIF"
check "no repository condition fails" 1 "no \`if: github.repository ==" --dir "$tmp/noif"
wf wrongif "$SCHED" "    if: github.event_name == 'schedule'
$NOIF"
check "a condition that is not on the repository fails" 1 "no \`if: github.repository ==" --dir "$tmp/wrongif"

NOPERM='    if: github.repository == '"'"'Hellblazer/Luciferase'"'"'
    runs-on: lab-mac-m
    steps:
      - run: echo hi'
wf noperm "$SCHED" "$NOPERM"
check "no permissions fails" 1 "permissions are None" --dir "$tmp/noperm"
wf wperm "$SCHED" "$GOOD_JOB
    env: {}" 
sed -i.bak 's/contents: read/contents: write/' "$tmp/wperm/w.yml"
check "contents: write fails" 1 "they must be exactly" --dir "$tmp/wperm"
wf extraperm "$SCHED" "$GOOD_JOB"
sed -i.bak 's/      contents: read/      contents: read\n      actions: write/' "$tmp/extraperm/w.yml"
check "an extra permission fails" 1 "they must be exactly" --dir "$tmp/extraperm"

# what is self-hosted
wf selfhosted "$SCHED" "    if: github.repository == 'a/b'
    runs-on: [self-hosted, linux]
    permissions:
      contents: read
    steps:
      - run: echo hi"
check "runs-on: [self-hosted, linux] is self-hosted" 0 "1 self-hosted job(s), 0 problem(s)" --dir "$tmp/selfhosted"
wf hosted '  pull_request:
  push:' '    runs-on: ubuntu-latest
    steps:
      - run: echo hi'
check "a GitHub-hosted job may have any trigger" 0 "0 self-hosted job(s), 0 problem(s)" --dir "$tmp/hosted"
wf mac '  pull_request:' '    runs-on: macos-15
    steps:
      - run: echo hi'
check "macos-15 is GitHub-hosted" 0 "0 self-hosted job(s)" --dir "$tmp/mac"
# shellcheck disable=SC2016
wf matrix '  pull_request:' '    runs-on: ${{ matrix.os }}
    steps:
      - run: echo hi'
check "a matrix expression is not judged" 0 "0 self-hosted job(s)" --dir "$tmp/matrix"
wf group '  pull_request:' '    runs-on:
      group: pool
    steps:
      - run: echo hi'
check "a runner group is self-hosted" 1 "pull_request" --dir "$tmp/group"

# non-vacuity and inputs
check "none found but one expected fails" 1 "expected at least 1" --dir "$tmp/hosted" --expect-selfhosted 1
mkdir -p "$tmp/empty"
check "an empty directory fails the expectation" 1 "0 workflow(s) examined" --dir "$tmp/empty" --expect-selfhosted 1
mkdir -p "$tmp/broken"; printf 'jobs: [\n' > "$tmp/broken/w.yml"
check "unparseable workflow" 2 "cannot read" --dir "$tmp/broken"
mkdir -p "$tmp/nojobs"; printf 'name: x\non: push\n' > "$tmp/nojobs/w.yml"
check "a workflow without jobs" 2 "no jobs mapping" --dir "$tmp/nojobs"

# the repository's own workflows
check "this repository's workflows pass" 0 "0 problem(s)" --dir "$here/../.github/workflows" --expect-selfhosted 1

echo "$pass passed, $bad failed"
[ "$bad" -eq 0 ] && [ "$pass" -ge 20 ]
