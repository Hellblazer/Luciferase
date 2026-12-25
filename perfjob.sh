#!/bin/sh
# Temporary driver for the hellmini run, not for commit.
T=EnhancedVolumeAnimatorTest,VolumeAnimatorGhostTest,BubbleGhostCoordinatorDeadReckoningTest,DeadReckoningIntegrationTest,GhostPhysicsIntegrationTest,GhostPhysicsPerformanceTest,GhostStateListenerTest,GhostVelocityValidationTest,VelocityValidationEnhancementTest,ViewChangeReconciliationTest,GhostLifecycleStateMachineTest,GhostStateManagerLiveBoundsRemediationWave2Test,GhostStateManagerMaxLimitRaceTest,GhostStateManagerNullBoundsTest,GhostStateManagerNullSafetyTest,GhostStateManagerTest,DeadReckoningEstimatorTest

run() { # run <tests> <excluded groups> <grep>
    ./mvnw -o test -pl simulation -am -Dtest.forks=1 "-Dtest.excluded.groups=$2" "-Dtest=$1" \
        -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.rerunFailingTestsCount=0 -Dmaven.test.failure.ignore=true 2>&1 |
        grep -E "$3|COMPILATION ERROR|^\[ERROR\].*java:"
}

samples() {
    i=1
    while [ $i -le 12 ]; do
        run 'VolumeAnimatorGhostTest#testNoPerformanceRegression' performance-long 'Ghost overhead'
        i=$((i + 1))
    done
    run GhostFrameProfileTest performance-long '^PROFILE|^SAMPLES'
}

uptime
echo "== BEFORE (fix reversed)"
git apply -R fix.patch || exit 1
samples
echo "== AFTER (fix applied)"
git apply fix.patch || exit 1
samples
echo "== COVERING TESTS"
run "$T" performance,performance-long 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$|BUILD|FAILURE'
echo "== WEEKLY"
uptime
rm simulation/src/test/java/com/hellblazer/luciferase/simulation/animation/GhostFrameProfileTest.java
rm -rf performance-reports
./mvnw -batch-mode clean test -Pperformance -Dtest.forks=4 -Dsurefire.rerunFailingTestsCount=0 -Dmaven.test.failure.ignore=true > performance.log 2>&1
echo "weekly exit $?"
uptime
mkdir -p performance-reports && for d in */target/surefire-reports; do mkdir -p "performance-reports/$d" && cp "$d"/TEST-*.xml "performance-reports/$d/"; done
grep -E "BUILD|Ghost overhead|1000 queue ops: median|Growth:|Retained heap:|Timeouts\(\) median" performance.log | cut -c1-220
