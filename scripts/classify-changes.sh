#!/usr/bin/env bash
# Does a change need a build? (Luciferase-8znoq.62)
#
# Usage: scripts/classify-changes.sh --event pull_request|push [--head REV] [--origin NAME]
#                                    [--repo OWNER/REPO] [--workflow FILE] [--run-id ID]
#
# Prints "code=true" or "code=false" on stdout, the reason on stderr. Always exits 0 once the
# arguments parse (2 for a bad argument), so a failure inside never turns a build off: anything
# that cannot be established gives code=true.
#
# code=false only when every file that differs between the BASE and HEAD is documentation:
# *.md, .beads/*, LICENSE, .markdownlintignore, .github/markdownlint-config.json and
# .github/markdown-link-check-config.json. A symlink, a submodule or a file whose type changed
# is never documentation, whatever its name. The diff runs with --no-renames, so a file renamed
# from x.java to x.md counts both the deletion of x.java and the addition of x.md.
#
# BASE
#   pull_request  HEAD^1, the tip of the base branch the merge commit was made from.
#   push          the head sha of the most recent run of the workflow on main whose `compile`
#                 and `build-status` jobs both succeeded, other than this run: the last commit that
#                 was built and passed. It is NOT
#                 the previous push. Pushes queue (only the newest pending run is kept), so the
#                 previous push may never have been built; diffing from it would let a documentation
#                 push hide the code in the commit it replaced. Documentation-only runs skip
#                 compile, so they do not move the base either. The runs and their jobs come from
#                 `gh api` (the job needs `actions: read`).
#   When there is no such run, the sha cannot be fetched, or any call fails: code=true.
set -u

EVENT=""; HEAD_REV=HEAD; ORIGIN=origin; REPO="${GITHUB_REPOSITORY:-}"; WORKFLOW=maven.yml; RUN_ID="${GITHUB_RUN_ID:-}"
while [ $# -gt 0 ]; do
  case "$1" in
    --event) EVENT=$2; shift 2 ;;
    --head) HEAD_REV=$2; shift 2 ;;
    --origin) ORIGIN=$2; shift 2 ;;
    --repo) REPO=$2; shift 2 ;;
    --workflow) WORKFLOW=$2; shift 2 ;;
    --run-id) RUN_ID=$2; shift 2 ;;
    -h|--help) sed -n '2,/^set -u/p' "$0" | sed '$d'; exit 0 ;;
    *) echo "classify-changes: unknown argument $1" >&2; exit 2 ;;
  esac
done
case "$EVENT" in pull_request|push) ;; *) echo "classify-changes: --event must be pull_request or push" >&2; exit 2 ;; esac

result() { echo "classify-changes: code=$1 ($2)" >&2; echo "code=$1"; exit 0; }

# last_built_sha: the head sha of the newest other run whose compile and build-status jobs both succeeded.
last_built_sha() {
  local runs ids id sha jobs
  [ -n "$REPO" ] || return 1
  runs=$(gh api "repos/$REPO/actions/workflows/$WORKFLOW/runs?branch=main&event=push&per_page=30") || return 1
  # newest first; every other run, with its head sha
  ids=$(printf '%s' "$runs" | jq -r --arg me "$RUN_ID" '.workflow_runs[] | select((.id | tostring) != $me) | "\(.id) \(.head_sha)"') || return 1
  while read -r id sha; do
    [ -n "$id" ] || continue
    jobs=$(gh api "repos/$REPO/actions/runs/$id/jobs?per_page=30") || return 1
    # Built AND judged green: compile succeeded and so did build-status. A red main run must not
    # become the base, or the next documentation-only push would hide its failure.
    if printf '%s' "$jobs" | jq -e '[.jobs[] | select(.conclusion == "success") | .name] | (index("compile") != null and index("build-status") != null)' > /dev/null; then
      printf '%s' "$sha"
      return 0
    fi
  done <<< "$ids"
  return 1
}

base=""
if [ "$EVENT" = pull_request ]; then
  base=$(git rev-parse --verify -q "$HEAD_REV^1") || result true "the merge commit has no first parent"
else
  base=$(last_built_sha) || result true "no earlier run of $WORKFLOW with successful compile and build-status jobs could be found"
  if ! git cat-file -e "$base^{commit}" 2> /dev/null; then
    git fetch --no-tags --depth=1 "$ORIGIN" "$base" > /dev/null 2>&1 || result true "cannot fetch the last built commit $base"
    git cat-file -e "$base^{commit}" 2> /dev/null || result true "the last built commit $base is not available"
  fi
fi

tmp=$(mktemp) || result true "no temporary file"
trap 'rm -f "$tmp"' EXIT
git diff --raw -z --no-renames --no-abbrev "$base" "$HEAD_REV" > "$tmp" 2> /dev/null || result true "git diff failed against $base"

total=0; nondoc=0; first_code=""
# -z --raw records: ":<old mode> <new mode> <old sha> <new sha> <status>" NUL path NUL
while IFS= read -r -d '' meta && IFS= read -r -d '' path; do
  total=$((total + 1))
  read -r om nm _ <<< "${meta#:}"
  doc=1
  case "$path" in
    *.md | .beads/* | LICENSE | .markdownlintignore | .github/markdownlint-config.json | .github/markdown-link-check-config.json) ;;
    *) doc=0 ;;
  esac
  # Only plain files (100644, 100755) and absence (000000) are documentation.
  for m in "$om" "$nm"; do
    case "$m" in 100644 | 100755 | 000000) ;; *) doc=0 ;; esac
  done
  if [ $doc -eq 0 ]; then
    nondoc=$((nondoc + 1))
    [ -n "$first_code" ] || first_code=$path
  fi
done < "$tmp"

if [ "$total" -eq 0 ]; then result true "empty diff against $base"; fi
if [ "$nondoc" -eq 0 ]; then result false "$total documentation file(s) since $base, no code"; fi
result true "$nondoc code file(s) of $total since $base, first: $(printf '%q' "$first_code")"
