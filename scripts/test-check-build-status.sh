#!/usr/bin/env bash
# Fixture test for scripts/check-build-status.sh (Luciferase-8znoq.62): every combination of
# the changes result, the changes output and the six test job results that matters.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
pass=0; bad=0

run() {  # run <expected exit> <name> CHANGES CODE b1 b2 b3 b4 b5 other
    local want=$1 name=$2; shift 2
    local out
    out=$(env -u GITHUB_STEP_SUMMARY CHANGES="$1" CODE="$2" BATCH1="$3" BATCH2="$4" BATCH3="$5" BATCH4="$6" BATCH5="$7" OTHER="$8" "$here/check-build-status.sh" 2>&1)
    local got=$?
    if [ "$got" -eq "$want" ]; then pass=$((pass + 1)); echo "ok - $name"
    else bad=$((bad + 1)); echo "not ok - $name: exit $got, wanted $want"; echo "$out"; fi
}

S=success; K=skipped; F=failure; C=cancelled

# code=true: all six must succeed
run 0 "code: all six succeed"                         $S true $S $S $S $S $S $S
run 1 "code: batch 1 skipped"                         $S true $K $S $S $S $S $S
run 1 "code: batch 3 skipped"                         $S true $S $S $K $S $S $S
run 1 "code: other-modules skipped"                   $S true $S $S $S $S $S $K
run 1 "code: every test job skipped (compile did not run)" $S true $K $K $K $K $K $K
run 1 "code: batch 2 failed"                          $S true $S $F $S $S $S $S
run 1 "code: other-modules failed"                    $S true $S $S $S $S $S $F
run 1 "code: batch 4 cancelled"                       $S true $S $S $S $C $S $S

run 1 "code: batch 5 failed"                          $S true $S $S $S $S $F $S
run 1 "code: batch 5 skipped"                         $S true $S $S $S $S $K $S

# code=false: all six must be skipped
run 0 "docs: all six skipped"                         $S false $K $K $K $K $K $K
run 1 "docs: batch 1 ran and succeeded"               $S false $S $K $K $K $K $K
run 1 "docs: other-modules ran and succeeded"         $S false $K $K $K $K $K $S
run 1 "docs: batch 4 failed"                          $S false $K $K $K $F $K $K
run 1 "docs: all six succeeded"                       $S false $S $S $S $S $S $S
run 1 "docs: batch 3 cancelled"                       $S false $K $K $C $K $K $K

run 1 "docs: batch 5 ran and succeeded"               $S false $K $K $K $K $S $K

# the changes job itself
run 1 "changes failed, code true"                     $F true $S $S $S $S $S $S
run 1 "changes failed, code false"                    $F false $K $K $K $K $K $K
run 1 "changes skipped"                               $K true $S $S $S $S $S $S
run 1 "changes cancelled"                             $C false $K $K $K $K $K $K

# the output
run 1 "empty code output"                             $S "" $S $S $S $S $S $S
run 1 "empty code output, all skipped"                $S "" $K $K $K $K $K $K
run 1 "code output is not a boolean"                  $S yes $S $S $S $S $S $S
run 1 "code output has a different case"              $S True $S $S $S $S $S $S

# unset variables must fail, not pass
if env -i PATH="$PATH" "$here/check-build-status.sh" > /dev/null 2>&1; then bad=$((bad + 1)); echo "not ok - nothing set"; else pass=$((pass + 1)); echo "ok - nothing set"; fi
if env -i PATH="$PATH" CHANGES=success CODE=true BATCH1=success "$here/check-build-status.sh" > /dev/null 2>&1; then bad=$((bad + 1)); echo "not ok - a test job result is unset"; else pass=$((pass + 1)); echo "ok - a test job result is unset"; fi
if env -i PATH="$PATH" CHANGES=success CODE=true BATCH1=success BATCH2=success BATCH3=success BATCH4=success OTHER=success "$here/check-build-status.sh" > /dev/null 2>&1; then bad=$((bad + 1)); echo "not ok - only the batch 5 result is unset"; else pass=$((pass + 1)); echo "ok - only the batch 5 result is unset"; fi

echo "$pass passed, $bad failed"
[ "$bad" -eq 0 ] && [ "$pass" -ge 23 ]
