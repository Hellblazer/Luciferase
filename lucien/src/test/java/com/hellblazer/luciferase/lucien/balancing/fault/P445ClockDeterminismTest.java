package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.lucien.balancing.fault.testinfra.TestFaultHandler;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/**
 * P4.4.5 Clock Determinism Tests (D1-D2).
 * <p>
 * Validates deterministic time control and reproducibility in recovery scenarios.
 * Tests clock advance through recovery phases and handling of clock irregularities.
 * <p>
 * <b>Test Coverage</b>:
 * <ul>
 *   <li>D1: Full Cycle Clock Control - TestClock.advance() through all phases</li>
 *   <li>D2: Boundary Conditions - Clock skew, drift, and time jump handling</li>
 * </ul>
 * <p>
 * <b>Quality Criteria</b>:
 * <ul>
 *   <li>Deterministic clock advance correctly tracks time progression</li>
 *   <li>Multiple runs with identical clock sequence produce identical results</li>
 *   <li>Clock irregularities handled gracefully (no crash)</li>
 *   <li>Positive clock jumps handled correctly</li>
 *   <li>Recovery completes despite clock irregularities</li>
 *   <li>Recovery duration calculated correctly</li>
 * </ul>
 */
class P445ClockDeterminismTest {

    private UUID partitionId;
    private InMemoryPartitionTopology topology;
    private TestFaultHandler handler;
    private TestClock testClock;

    @BeforeEach
    void setUp() {
        partitionId = UUID.randomUUID();
        topology = new InMemoryPartitionTopology();
        topology.register(partitionId, 0);
        handler = new TestFaultHandler();
        handler.start();
        testClock = new TestClock(0); // Start at t=0
    }

    @AfterEach
    void tearDown() {
        if (handler != null && handler.isRunning()) {
            handler.stop();
        }
    }

    /**
     * D1: Full Cycle Clock Control - TestClock.advance().
     * <p>
     * Validates that deterministic clock advancement correctly tracks time
     * progression through all recovery phases, and that multiple runs with
     * identical clock sequences produce identical results (reproducibility).
     * <p>
     * <b>Scenario</b>:
     * <ol>
     *   <li>Setup recovery with TestClock at t=0</li>
     *   <li>Execute recovery through all phases</li>
     *   <li>Verify state transition timestamps reflect clock state</li>
     *   <li>Assert recovery completes within projected time</li>
     *   <li>Reproduce identical recovery with same clock sequence</li>
     *   <li>Validate deterministic behavior (same clock → same sequence)</li>
     * </ol>
     * <p>
     * <b>Expected</b>: the duration and phase times are exactly what the injected clock was advanced by, and a
     * second run gives the same ones. The wall-clock bound is {@link #recoveryCompletesWithinOneSecond()}.
     */
    @Test
    void testFullCycleClockControlAdvance() throws Exception {
        // Given: Recovery with TestClock at t=0 (simulation opted-in)
        var recovery = new DefaultPartitionRecovery(partitionId, topology);
        recovery.enableSimulatedRecovery();
        recovery.setClock(testClock);

        var phaseTransitionTimes = new CopyOnWriteArrayList<Long>();
        var phaseSequence = new CopyOnWriteArrayList<RecoveryPhase>();

        // Subscribe to track phases and timestamps; each transition moves the injected clock on by 100 ms
        recovery.subscribe(phase -> {
            phaseSequence.add(phase);
            phaseTransitionTimes.add(testClock.currentTimeMillis());
            testClock.advance(100);
        });

        // Record initial time
        var t0 = testClock.currentTimeMillis();
        assertThat(t0).isZero();

        // When: Execute recovery (runs asynchronously)
        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        // Then: Should succeed
        assertThat(result.success()).isTrue();

        // And: Should have transitioned through all phases
        var expectedPhases = List.of(
            RecoveryPhase.DETECTING,
            RecoveryPhase.REDISTRIBUTING,
            RecoveryPhase.REBALANCING,
            RecoveryPhase.VALIDATING,
            RecoveryPhase.COMPLETE
        );

        assertThat(phaseSequence).containsExactlyElementsOf(expectedPhases);

        // And: Every time the recovery reports comes from the injected clock, not from the wall
        assertThat(phaseTransitionTimes).containsExactly(0L, 100L, 200L, 300L, 400L);
        assertThat(result.durationMs()).isEqualTo(500L);

        // ===== Reproducibility Test =====

        // Given: Fresh recovery with new TestClock at t=0 (simulation opted-in)
        var testClock2 = new TestClock(0);
        var recovery2 = new DefaultPartitionRecovery(partitionId, topology);
        recovery2.enableSimulatedRecovery();
        recovery2.setClock(testClock2);

        var phaseSequence2 = new CopyOnWriteArrayList<RecoveryPhase>();
        recovery2.subscribe(phase -> {
            phaseSequence2.add(phase);
            testClock2.advance(100);
        });

        // When: Execute recovery with identical clock sequence
        var result2 = recovery2.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        // Then: Should produce identical phase sequence and duration
        assertThat(result2.success()).isTrue();
        assertThat(phaseSequence2).containsExactlyElementsOf(phaseSequence);
        assertThat(result2.durationMs()).isEqualTo(result.durationMs());

        // And: Final phase should be COMPLETE
        assertThat(recovery.getCurrentPhase()).isEqualTo(RecoveryPhase.COMPLETE);
        assertThat(recovery2.getCurrentPhase()).isEqualTo(RecoveryPhase.COMPLETE);

        // And: Both should report success
        assertThat(result.success()).isEqualTo(result2.success());
    }

    /**
     * Wall-clock bound on one simulated recovery: its phase delays add up to 225 ms.
     */
    @Test
    @Tag("performance")
    void recoveryCompletesWithinOneSecond() throws Exception {
        var recovery = new DefaultPartitionRecovery(partitionId, topology);
        recovery.enableSimulatedRecovery();
        recovery.setClock(testClock);

        var start = System.nanoTime();
        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);
        var wallClockMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(result.success()).isTrue();
        assertThat(wallClockMs).as("Recovery should complete within 1s").isLessThan(1000);
    }

    /**
     * D2: Boundary Conditions - Clock Skew & Drift.
     * <p>
     * Validates that recovery handles clock irregularities gracefully including:
     * backward time after recovery, positive clock jumps, and multiple recoveries
     * with different clock states.
     * <p>
     * <b>Scenario</b>:
     * <ol>
     *   <li>Setup with TestClock</li>
     *   <li>Test clock backward after recovery completes (no active recovery affected)</li>
     *   <li>Verify recovery handles gracefully (no crashes, valid state)</li>
     *   <li>Test positive clock jump before recovery</li>
     *   <li>Verify recovery completes despite time anomaly</li>
     *   <li>Test multiple recoveries with stable clocks</li>
     *   <li>Assert recovery completes correctly in all scenarios</li>
     *   <li>Validate recovery duration always non-negative</li>
     * </ol>
     * <p>
     * <b>Expected</b>: No crashes, recovery completes successfully.
     */
    @Test
    void testBoundaryConditionsClockSkewDrift() throws Exception {
        // ===== Test 1: Clock Backward After Recovery Completes =====

        // Given: Recovery with TestClock (simulation opted-in)
        var recovery1 = new DefaultPartitionRecovery(partitionId, topology);
        recovery1.enableSimulatedRecovery();
        testClock.setTime(1000); // Start at t=1000
        recovery1.setClock(testClock);

        var phaseHistory1 = new CopyOnWriteArrayList<RecoveryPhase>();
        recovery1.subscribe(phaseHistory1::add);

        // When: Complete recovery normally
        var result1 = recovery1.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        // Then: Should complete successfully
        assertThat(result1.success())
            .as("Recovery should complete successfully")
            .isTrue();

        // When: Clock goes backward after recovery completes
        testClock.setTime(500); // Go backward 500ms
        assertThat(testClock.currentTimeMillis()).isEqualTo(500);

        // Then: Recovery should remain in COMPLETE state (doesn't crash)
        assertThat(recovery1.getCurrentPhase()).isEqualTo(RecoveryPhase.COMPLETE);

        // And: Should have reached COMPLETE phase during recovery
        assertThat(phaseHistory1).contains(RecoveryPhase.COMPLETE);

        // ===== Test 2: Positive Clock Jump Before Recovery =====

        // Given: Fresh recovery with new partition (simulation opted-in)
        var partition2 = UUID.randomUUID();
        topology.register(partition2, 1);
        var recovery2 = new DefaultPartitionRecovery(partition2, topology);
        recovery2.enableSimulatedRecovery();
        var testClock2 = new TestClock(1000);
        recovery2.setClock(testClock2);

        var phaseHistory2 = new CopyOnWriteArrayList<RecoveryPhase>();
        recovery2.subscribe(phaseHistory2::add);

        // When: Jump clock forward significantly before recovery
        testClock2.setTime(11000); // Jump forward 10s
        assertThat(testClock2.currentTimeMillis()).isEqualTo(11000);

        // And: Start recovery with jumped clock
        var result2 = recovery2.recover(partition2, handler).get(60, TimeUnit.SECONDS);

        // Then: Should complete successfully despite clock jump
        assertThat(result2.success())
            .as("Recovery should handle positive clock skew gracefully")
            .isTrue();

        // And: Should have reached COMPLETE phase
        assertThat(recovery2.getCurrentPhase()).isEqualTo(RecoveryPhase.COMPLETE);

        // And: Should not crash
        assertThat(phaseHistory2).contains(RecoveryPhase.COMPLETE);

        // ===== Test 3: Multiple Recoveries with Stable Clock =====

        // Given: Fresh recovery with new partition (simulation opted-in)
        var partition3 = UUID.randomUUID();
        topology.register(partition3, 2);
        var recovery3 = new DefaultPartitionRecovery(partition3, topology);
        recovery3.enableSimulatedRecovery();
        var testClock3 = new TestClock(1000);
        recovery3.setClock(testClock3);

        var phaseHistory3 = new CopyOnWriteArrayList<RecoveryPhase>();
        recovery3.subscribe(phaseHistory3::add);

        // When: Execute recovery with stable clock
        var result3 = recovery3.recover(partition3, handler).get(60, TimeUnit.SECONDS);

        // Then: Should complete successfully
        assertThat(result3.success())
            .as("Recovery should complete with stable clock")
            .isTrue();

        // And: Should reach COMPLETE phase
        assertThat(recovery3.getCurrentPhase()).isEqualTo(RecoveryPhase.COMPLETE);

        // And: Should not crash or enter FAILED state
        assertThat(phaseHistory3).contains(RecoveryPhase.COMPLETE);
        assertThat(phaseHistory3).doesNotContain(RecoveryPhase.FAILED);

        // ===== Test 4: Clock Jump Between Recoveries =====

        // Given: New partition with clock at t=2000 (simulation opted-in)
        var partition4 = UUID.randomUUID();
        topology.register(partition4, 3);
        var testClock4 = new TestClock(2000);
        var recovery4 = new DefaultPartitionRecovery(partition4, topology);
        recovery4.enableSimulatedRecovery();
        recovery4.setClock(testClock4);

        // When: Jump clock forward
        testClock4.setTime(12000); // Jump 10s forward
        var result4 = recovery4.recover(partition4, handler).get(60, TimeUnit.SECONDS);

        // Then: Should complete successfully
        assertThat(result4.success()).isTrue();

        // ===== Validate Duration Calculation =====

        // The injected clock stood still during every recovery, so each took no time by it, whatever it jumped before
        assertThat(result1.durationMs()).as("stable clock").isZero();
        assertThat(result2.durationMs()).as("positive skew before the start").isZero();
        assertThat(result3.durationMs()).as("stable clock").isZero();
        assertThat(result4.durationMs()).as("clock jump before the start").isZero();
    }

    // ==================== Test Helper Classes ====================

    /**
     * Simple in-memory partition topology for testing.
     * <p>
     * Provides thread-safe registration and lookup of partition-to-rank mappings.
     */
    private static class InMemoryPartitionTopology implements PartitionTopology {
        private final Map<UUID, Integer> uuidToRank = new ConcurrentHashMap<>();
        private final Map<Integer, UUID> rankToUuid = new ConcurrentHashMap<>();
        private volatile long version = 0;

        @Override
        public Optional<Integer> rankFor(UUID partitionId) {
            return Optional.ofNullable(uuidToRank.get(partitionId));
        }

        @Override
        public Optional<UUID> partitionFor(int rank) {
            return Optional.ofNullable(rankToUuid.get(rank));
        }

        @Override
        public void register(UUID partitionId, int rank) {
            if (rankToUuid.containsKey(rank) && !rankToUuid.get(rank).equals(partitionId)) {
                throw new IllegalStateException("Rank " + rank + " already mapped to different partition");
            }
            uuidToRank.put(partitionId, rank);
            rankToUuid.put(rank, partitionId);
            version++;
        }

        @Override
        public void unregister(UUID partitionId) {
            var rank = uuidToRank.remove(partitionId);
            if (rank != null) {
                rankToUuid.remove(rank);
                version++;
            }
        }

        @Override
        public int totalPartitions() {
            return uuidToRank.size();
        }

        @Override
        public Set<Integer> activeRanks() {
            return Set.copyOf(rankToUuid.keySet());
        }

        @Override
        public long topologyVersion() {
            return version;
        }
    }
}
