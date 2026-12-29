#!/usr/bin/env bash
# The verdict of the build-status job in .github/workflows/maven.yml (Luciferase-8znoq.62).
#
# Input, all from the environment:
#   CHANGES  result of the `changes` job
#   CODE     its output, "true" or "false" (does the change need a build)
#   BATCH1 .. BATCH5, OTHER   results of the six test jobs
# Exit 0 when the change is judged: every test job succeeded, or the change is documentation
# only and every test job was skipped. Exit 1 otherwise, with the reason on stdout.
#
# The documentation-only branch asserts that every test job was skipped. A test job that
# ran, or failed, on a change classified as documentation means the skip logic and this check
# disagree, and that must not pass quietly.
set -u

fail() { echo "Build FAILED: $*"; exit 1; }

[ "${CHANGES:-}" = success ] || fail "the changes job did not report success (${CHANGES:-unset}), so nothing says whether tests were due"

jobs=("batch1:${BATCH1:-unset}" "batch2:${BATCH2:-unset}" "batch3:${BATCH3:-unset}" "batch4:${BATCH4:-unset}" "batch5:${BATCH5:-unset}" "other-modules:${OTHER:-unset}")

case "${CODE:-}" in
  false)
    for j in "${jobs[@]}"; do
      [ "${j#*:}" = skipped ] || fail "a documentation-only change but ${j%%:*} is '${j#*:}', not 'skipped'"
    done
    echo "Documentation-only change: no test job was due and none ran."
    [ -z "${GITHUB_STEP_SUMMARY:-}" ] || echo "build-status: documentation-only change, tests skipped" >> "$GITHUB_STEP_SUMMARY"
    exit 0
    ;;
  true) ;;
  *) fail "the changes job output is '${CODE:-}', expected true or false" ;;
esac

bad=0
for j in "${jobs[@]}"; do
  if [ "${j#*:}" != success ]; then bad=1; fi
done
if [ $bad -ne 0 ]; then
  echo "Build FAILED: one or more test jobs did not succeed"
  for j in "${jobs[@]}"; do echo "  ${j%%:*}: ${j#*:}"; done
  exit 1
fi
echo "Build GREEN: all test jobs passed"
for j in "${jobs[@]}"; do echo "  ${j%%:*}: success"; done
