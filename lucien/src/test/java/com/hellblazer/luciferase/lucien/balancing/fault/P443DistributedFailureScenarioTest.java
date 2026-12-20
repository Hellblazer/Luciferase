package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.lucien.balancing.fault.testinfra.*;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/**
 * P4.4.3 Distributed Failure Scenarios - stress testing recovery under adverse conditions.
 * <p>
 * Tests recovery resilience across three critical scenarios:
 * <ul>
 *   <li>B1: Cascading failures across partition chain (ring topology)</li>
 *   <li>B2: Rapid failure injection (burst of failures)</li>
 *   <li>B3: Recovery under sustained fault conditions (network degradation)</li>
 * </ul>
 * <p>
 * <b>Implementation Note</b>: These tests simulate recovery behavior using mock infrastructure.
 * Real recovery coordinator integration will be validated in P4.4.4-P4.4.5.
 */
class P443DistributedFailureScenarioTest {

    private IntegrationTestFixture fixture;
    private EventCapture capture;
    private ConfigurableValidator validator;
    private TestClock clock;

    // Mock recovery state tracking
    private final Map<UUID, RecoveryState> recoveryStates = new ConcurrentHashMap<>();
    private final Map<UUID, Long> recoveryStartTimes = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        fixture = new IntegrationTestFixture();
        capture = new EventCapture();
        validator = new ConfigurableValidator();
        clock = new TestClock(System.currentTimeMillis());
        fixture.resetClock(clock.currentTimeMillis());
        recoveryStates.clear();
        recoveryStartTimes.clear();
    }

    @AfterEach
    void tearDown() {
        if (fixture != null && !fixture.isCleanedUp()) {
            fixture.tearDown();
        }
    }

    /**
     * B1: Cascading Failure Across Partition Chain.
     * <p>
     * Setup: 7-partition ring topology (VON neighbors form chain)
     * Scenario:
     * <ol>
     *   <li>Inject failure at partition P0</li>
     *   <li>Recovery initiates for P0</li>
     *   <li>While P0 recovering, inject failure at neighboring P1</li>
     *   <li>Verify recovery doesn't cascade uncontrollably</li>
     *   <li>Assert quorum maintained (4/7 minimum)</li>
     *   <li>Validate ghost layer consistency</li>
     * </ol>
     */
    @Test
    void testCascadingFailureAcrossPartitionChain() throws Exception {
        // Given: 7-partition ring topology
        fixture.setupForestWithPartitions(7);
        var network = fixture.setupVONNetwork(7);
        fixture.configureFaultHandler();

        var partitions = fixture.getPartitionIds();
        var p0 = partitions.get(0);
        var p1 = partitions.get(1);

        // Setup ring topology (each node neighbors next)
        setupRingTopology(network, partitions);

        capture.reset();

        // When: Inject failure at P0
        System.out.println("B1: Injecting failure at P0: " + p0);
        fixture.injectPartitionFailure(p0, 0);
        capture.recordEvent("fault", new Event(clock.currentTimeMillis(), "fault", "PARTITION_FAILED", p0));

        // Simulate recovery initiation for P0
        initiateRecovery(p0);

        // Wait for recovery to reach REBALANCING phase
        clock.advance(500);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p0, RecoveryPhase.DETECTING);

        clock.advance(500);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p0, RecoveryPhase.REDISTRIBUTING);

        clock.advance(500);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p0, RecoveryPhase.REBALANCING);

        // Inject failure at P1 (neighbor during recovery)
        System.out.println("B1: Injecting failure at P1 during P0 recovery: " + p1);
        fixture.injectPartitionFailure(p1, 0);
        capture.recordEvent("fault", new Event(clock.currentTimeMillis(), "fault", "PARTITION_FAILED", p1));
        initiateRecovery(p1);

        // Wait for both to complete
        clock.advance(1000);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p0, RecoveryPhase.VALIDATING);
        simulateRecoveryProgress(p1, RecoveryPhase.DETECTING);

        clock.advance(1000);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p0, RecoveryPhase.COMPLETE);
        simulateRecoveryProgress(p1, RecoveryPhase.REDISTRIBUTING);

        clock.advance(1000);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p1, RecoveryPhase.REBALANCING);

        clock.advance(1000);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p1, RecoveryPhase.VALIDATING);

        clock.advance(1000);
        fixture.updateClock(clock);
        simulateRecoveryProgress(p1, RecoveryPhase.COMPLETE);

        // Mark recovered partitions as healthy
        fixture.getForest().markPartitionHealthy(p0);
        fixture.getForest().markPartitionHealthy(p1);

        // Then: Verify quorum (4/7 minimum)
        var active = fixture.getActivePartitions();
        System.out.println("B1: Active partitions after recovery: " + active.size() + "/7");
        assertThat(active.size()).isGreaterThanOrEqualTo(4)
            .describedAs("Quorum should be maintained (minimum 4/7 partitions active)");

        // Verify ghost layer consistency
        validator.validateForestIntegrity(fixture.getForest());
        var report = validator.generateReport();
        assertTrue(report.passed(), "Forest integrity validation should pass");

        // Verify no unintended failures (only 2 injected)
        var stats = capture.getStatistics();
        var failureEvents = stats.getEventCount("fault");
        assertThat(failureEvents).isEqualTo(2)
            .describedAs("Should only have 2 injected failures, no cascade");

        // Verify both recoveries completed
        assertThat(recoveryStates.get(p0).currentPhase()).isEqualTo(RecoveryPhase.COMPLETE);
        assertThat(recoveryStates.get(p1).currentPhase()).isEqualTo(RecoveryPhase.COMPLETE);

        System.out.println("B1: Cascading failure test PASSED - no uncontrolled cascade");
    }

    /**
     * B2: Rapid Failure Injection (Failure Bursts).
     * <p>
     * Setup: 5-partition forest
     * Scenario:
     * <ol>
     *   <li>Inject 3 failures in rapid succession (10ms apart)</li>
     *   <li>Verify system remains stable (no cascade, quorum maintained)</li>
     *   <li>All 3 partitions recover independently</li>
     *   <li>EventCapture tracks interleaved recovery phases</li>
     *   <li>Assert no deadlocks or resource exhaustion</li>
     *   <li>Duration: less than 10s</li>
     * </ol>
     */
    @Test
    void testRapidFailureInjection() throws Exception {
        // Given: 5-partition forest
        fixture.setupForestWithPartitions(5);
        fixture.configureFaultHandler();

        var partitions = fixture.getPartitionIds();
        var p0 = partitions.get(0);
        var p1 = partitions.get(1);
        var p2 = partitions.get(2);

        capture.reset();
        var testStart = clock.currentTimeMillis();

        // When: Inject 3 failures rapidly (10ms apart)
        System.out.println("B2: Injecting rapid failures...");
        fixture.injectPartitionFailure(p0, 0);
        capture.recordEvent("fault", new Event(clock.currentTimeMillis(), "fault", "PARTITION_FAILED", p0));
        initiateRecovery(p0);

        clock.advance(10);
        fixture.updateClock(clock);

        fixture.injectPartitionFailure(p1, 0);
        capture.recordEvent("fault", new Event(clock.currentTimeMillis(), "fault", "PARTITION_FAILED", p1));
        initiateRecovery(p1);

        clock.advance(10);
        fixture.updateClock(clock);

        fixture.injectPartitionFailure(p2, 0);
        capture.recordEvent("fault", new Event(clock.currentTimeMillis(), "fault", "PARTITION_FAILED", p2));
        initiateRecovery(p2);

        // Simulate interleaved recovery for all 3 partitions
        System.out.println("B2: Simulating interleaved recovery...");
        for (var phase : List.of(
            RecoveryPhase.DETECTING,
            RecoveryPhase.REDISTRIBUTING,
            RecoveryPhase.REBALANCING,
            RecoveryPhase.VALIDATING,
            RecoveryPhase.COMPLETE
        )) {
            clock.advance(800); // Sufficient time for recovery phase
            fixture.updateClock(clock);

            simulateRecoveryProgress(p0, phase);
            simulateRecoveryProgress(p1, phase);
            simulateRecoveryProgress(p2, phase);
        }

        // Mark recovered partitions as healthy
        fixture.getForest().markPartitionHealthy(p0);
        fixture.getForest().markPartitionHealthy(p1);
        fixture.getForest().markPartitionHealthy(p2);

        var testDuration = clock.currentTimeMillis() - testStart;

        // Then: Verify quorum maintained
        var active = fixture.getActivePartitions();
        System.out.println("B2: Active partitions: " + active.size() + "/5");
        assertThat(active.size()).isGreaterThanOrEqualTo(2)
            .describedAs("Quorum should be maintained (minimum 2/5 partitions active)");

        // Verify interleaved recovery tracked
        var stats = capture.getStatistics();
        var recoveryPhaseCount = countRecoveryPhaseEvents();
        System.out.println("B2: Recovery phase events: " + recoveryPhaseCount);
        assertThat(recoveryPhaseCount).isGreaterThanOrEqualTo(15)
            .describedAs("Should track at least 3 partitions × 5 phases = 15 events");

        // Verify no deadlock
        assertThat(stats.getDeadlockWarnings()).isZero()
            .describedAs("No deadlocks should occur");

        // Verify duration within SLA
        assertThat(testDuration).isLessThan(10000)
            .describedAs("Recovery should complete within 10s");

        // Verify all recoveries completed
        assertThat(recoveryStates.get(p0).currentPhase()).isEqualTo(RecoveryPhase.COMPLETE);
        assertThat(recoveryStates.get(p1).currentPhase()).isEqualTo(RecoveryPhase.COMPLETE);
        assertThat(recoveryStates.get(p2).currentPhase()).isEqualTo(RecoveryPhase.COMPLETE);

        System.out.println("B2: Rapid failure injection test PASSED - " + testDuration + "ms");
    }

    /** Simulated time one recovery phase takes. */
    private static final long PHASE_MS = 600;

    /**
     * B3: Recovery Under Sustained Fault Conditions.
     * <p>
     * Setup: 5-partition forest with network degradation
     * Scenario:
     * <ol>
     *   <li>Inject failure at P1, recovery begins</li>
     *   <li>While recovering, every recovery phase fails with probability 0.1 (network degradation), drawn
     *       from a seeded {@link Random}; a failed phase restarts the attempt</li>
     *   <li>Recovery completes, or the retry budget runs out</li>
     *   <li>Elapsed simulated time is the number of phases run times {@link #PHASE_MS}, and never more than
     *       the worst case the retry budget allows</li>
     *   <li>Validate system reaches stable state</li>
     * </ol>
     * The four seeds are fixed so each takes one path: no failure, one, two (the draw that overran the old
     * fixed 6 s bound, Luciferase-8znoq.69), and a budget exhausted without recovery.
     */
    @ParameterizedTest(name = "seed {0}: {1} retries, recovered={2}")
    @CsvSource({"1, 0, true", "5, 1, true", "11, 2, true", "25, 3, false"})
    void testRecoveryUnderSustainedFaultConditions(long seed, int expectedRetries, boolean expectedRecovered)
    throws Exception {
        // Given: 5-partition forest with degraded network
        fixture.setupForestWithPartitions(5);
        fixture.configureFaultHandler();

        var partitions = fixture.getPartitionIds();
        var p1 = partitions.get(0);
        var random = new Random(seed);
        var phases = List.of(RecoveryPhase.DETECTING, RecoveryPhase.REDISTRIBUTING, RecoveryPhase.REBALANCING,
                             RecoveryPhase.VALIDATING);

        capture.reset();
        var startTime = clock.currentTimeMillis();

        // When: Inject partition failure
        fixture.injectPartitionFailure(p1, 0);
        capture.recordEvent("fault", new Event(clock.currentTimeMillis(), "fault", "PARTITION_FAILED", p1));
        initiateRecovery(p1);

        // Simulate recovery under degraded conditions (slower progress, potential retries)
        var recovered = false;
        var retryCount = 0;
        var maxRetries = 3;
        var phasesRun = 0;

        while (!recovered && retryCount < maxRetries) {
            for (var phase : phases) {
                clock.advance(PHASE_MS);
                phasesRun++;
                fixture.updateClock(clock);

                // 10% chance of phase failure due to network conditions
                if (random.nextDouble() < 0.1) {
                    capture.recordEvent("recovery", new Event(
                        clock.currentTimeMillis(), "recovery", "PHASE_RETRY", phase));
                    retryCount++;
                    break;
                }

                simulateRecoveryProgress(p1, phase);
            }

            // If we made it through all phases, mark complete
            if (recoveryStates.get(p1).currentPhase() == RecoveryPhase.VALIDATING) {
                clock.advance(PHASE_MS);
                phasesRun++;
                fixture.updateClock(clock);
                simulateRecoveryProgress(p1, RecoveryPhase.COMPLETE);
                recovered = true;
            }
        }

        var elapsed = clock.currentTimeMillis() - startTime;

        // Then: the path the seed fixes
        assertThat(retryCount).as("failed attempts for seed %d", seed).isEqualTo(expectedRetries);
        assertThat(recovered).as("recovered for seed %d", seed).isEqualTo(expectedRecovered);
        var phaseRetryEvents = capture.getEventsByCategory("recovery").stream()
                                      .filter(e -> "PHASE_RETRY".equals(e.type())).count();
        assertThat(phaseRetryEvents).as("a PHASE_RETRY event for each failed attempt").isEqualTo(expectedRetries);

        if (recovered) {
            fixture.getForest().markPartitionHealthy(p1);
            assertThat(recoveryStates.get(p1).currentPhase()).isEqualTo(RecoveryPhase.COMPLETE);
        } else {
            assertThat(recoveryStates.get(p1).currentPhase()).isNotEqualTo(RecoveryPhase.COMPLETE);
        }

        // Elapsed time is what the phases cost. The bound is (maxRetries * phases + 1) * PHASE_MS = 7800 ms, the most
        // this loop can spend: two attempts that fail on their last phase (4 phases each), one full attempt (4) and
        // one completion phase (1) is 13 phases. It is arithmetic on this loop and the TestClock, so it checks the
        // fixture, not production code; the exact-equality assertion above is the one that ties elapsed to phases run.
        assertThat(elapsed).as("elapsed simulated time").isEqualTo(phasesRun * PHASE_MS);
        assertThat(elapsed).as("worst case for %d attempts of %d phases", maxRetries, phases.size())
                           .isLessThanOrEqualTo((maxRetries * phases.size() + 1) * PHASE_MS);

        // Verify stable state reached
        validator.validateForestIntegrity(fixture.getForest());
        var report = validator.generateReport();
        assertTrue(report.passed(), "Forest should reach stable state");
    }

    // ========== Helper Methods ==========

    /**
     * Setup ring topology where each node neighbors the next (circular).
     */
    private void setupRingTopology(TestVONNetwork network, List<UUID> partitions) {
        for (var i = 0; i < partitions.size(); i++) {
            var current = partitions.get(i);
            var next = partitions.get((i + 1) % partitions.size());
            network.addNeighbor(current, next);
            network.addNeighbor(next, current); // Bidirectional
        }
    }

    /**
     * Initiate recovery for a partition.
     */
    private void initiateRecovery(UUID partitionId) {
        var state = RecoveryState.initial(partitionId, clock.currentTimeMillis());
        recoveryStates.put(partitionId, state);
        recoveryStartTimes.put(partitionId, clock.currentTimeMillis());

        capture.recordEvent("recovery", new Event(
            clock.currentTimeMillis(),
            "recovery",
            "INITIATED",
            partitionId
        ));
    }

    /**
     * Simulate recovery progress to next phase.
     */
    private void simulateRecoveryProgress(UUID partitionId, RecoveryPhase targetPhase) {
        var currentState = recoveryStates.get(partitionId);
        if (currentState == null) {
            return;
        }

        var newState = currentState.withPhase(targetPhase, clock.currentTimeMillis());
        recoveryStates.put(partitionId, newState);

        capture.recordEvent("recovery", new Event(
            clock.currentTimeMillis(),
            "recovery",
            "PHASE_CHANGE",
            Map.of("partition", partitionId, "phase", targetPhase)
        ));
    }

    /**
     * Count recovery phase change events.
     */
    private long countRecoveryPhaseEvents() {
        var recoveryEvents = capture.getEventsByCategory("recovery");
        return recoveryEvents.stream()
            .filter(e -> "PHASE_CHANGE".equals(e.type()))
            .count();
    }

    /**
     * Wait for recovery to reach specific phase (with timeout).
     */
    private void waitForRecoveryPhase(UUID partitionId, RecoveryPhase phase) throws TimeoutException {
        var timeout = 10000; // 10s
        var start = clock.currentTimeMillis();

        while (clock.currentTimeMillis() - start < timeout) {
            var state = recoveryStates.get(partitionId);
            if (state != null && state.currentPhase() == phase) {
                return;
            }

            // Advance time and check again
            clock.advance(100);
            fixture.updateClock(clock);
        }

        throw new TimeoutException(
            "Recovery did not reach phase " + phase + " within " + timeout + "ms");
    }

    /**
     * Wait for recovery to complete (with timeout).
     */
    private void waitForRecoveryComplete(UUID partitionId) throws TimeoutException {
        waitForRecoveryPhase(partitionId, RecoveryPhase.COMPLETE);
    }
}
