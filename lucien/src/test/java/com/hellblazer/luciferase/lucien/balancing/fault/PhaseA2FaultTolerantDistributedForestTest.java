package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.lucien.balancing.BalanceConfiguration;
import com.hellblazer.luciferase.lucien.balancing.DefaultParallelBalancer;
import com.hellblazer.luciferase.lucien.balancing.ParallelBalancer;
import com.hellblazer.luciferase.lucien.entity.UUIDEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Phase A.2: FaultTolerantDistributedForest TDD tests.
 *
 * <p>Tests verify:
 * <ul>
 *   <li>Health state tracking</li>
 *   <li>Fault detection integration</li>
 *   <li>Quorum enforcement</li>
 *   <li>Synchronous pause barrier (CRITICAL 2)</li>
 *   <li>Atomic recovery lock (CRITICAL 1)</li>
 *   <li>Atomic quorum check (CRITICAL 3)</li>
 *   <li>DefaultParallelBalancer integration (CRITICAL 4)</li>
 * </ul>
 */
class PhaseA2FaultTolerantDistributedForestTest {

    private Forest<MortonKey, UUIDEntityID, byte[]> mockForest;
    private DistributedGhostManager<MortonKey, UUIDEntityID, byte[]> mockGhostManager;
    private ParallelBalancer.PartitionRegistry mockRegistry;
    private GhostLayer<MortonKey, UUIDEntityID, byte[]> mockGhostLayer;

    private SimpleFaultHandler faultHandler;
    private RecoveryCoordinatorLock recoveryLock;
    private InFlightOperationTracker tracker;
    private FaultTolerantDistributedForest<MortonKey, UUIDEntityID, byte[]> ftForest;

    @BeforeEach
    void setUp() {
        // Initialize mocks manually
        mockForest = org.mockito.Mockito.mock(Forest.class);
        mockGhostManager = org.mockito.Mockito.mock(DistributedGhostManager.class);
        mockRegistry = org.mockito.Mockito.mock(ParallelBalancer.PartitionRegistry.class);
        mockGhostLayer = org.mockito.Mockito.mock(GhostLayer.class);

        faultHandler = new SimpleFaultHandler(FaultConfiguration.defaultConfig());
        recoveryLock = new RecoveryCoordinatorLock(3);
        tracker = new InFlightOperationTracker();

        org.mockito.Mockito.when(mockGhostManager.getGhostLayer()).thenReturn(mockGhostLayer);
        org.mockito.Mockito.when(mockGhostManager.synchronizeWithAllProcesses(
            org.mockito.ArgumentMatchers.any(java.time.Duration.class)))
                           .thenReturn(DistributedGhostManager.SyncOutcome.COMPLETE);
    }

    @AfterEach
    void tearDown() {
        if (ftForest != null) {
            ftForest.stop();
        }
    }

    // === Test 6: Pause/Resume Coordination (CRITICAL 2: Synchronous Barrier) ===

    /**
     * Test 6: Verify pause barrier waits for in-flight operations to complete.
     *
     * <p>This test validates CRITICAL 2 fix: InFlightOperationTracker provides
     * synchronous pause that blocks until all in-flight operations complete.
     */
    @Test
    void testPauseBarrierWaitsForInFlightOperations() throws Exception {
        // Given: Tracker with a slow operation in progress
        var operationStarted = new CountDownLatch(1);
        var operationCanFinish = new CountDownLatch(1);

        // Start a slow operation in background
        var operationFuture = CompletableFuture.runAsync(() -> {
            try (var token = tracker.beginOperation()) {
                operationStarted.countDown();
                assertTrue(operationCanFinish.await(5, TimeUnit.SECONDS), "Operation timed out waiting for signal");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Operation interrupted");
            }
        });

        // Wait for operation to start
        assertTrue(operationStarted.await(1, TimeUnit.SECONDS), "Operation failed to start");
        assertEquals(1, tracker.getActiveCount(), "Should have 1 active operation");

        // When: Pause is called (in background, will block)
        var pauseComplete = new AtomicBoolean(false);
        var pauseFuture = CompletableFuture.runAsync(() -> {
            try {
                tracker.pauseAndWait(5, TimeUnit.SECONDS);
                pauseComplete.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Pause interrupted");
            }
        });

        // Verify pause is blocking
        Thread.sleep(100);
        assertFalse(pauseComplete.get(), "Pause should be blocked waiting for operation");
        assertTrue(tracker.isPaused(), "Tracker should be paused");

        // When: Operation completes
        operationCanFinish.countDown();
        operationFuture.get(1, TimeUnit.SECONDS);

        // Then: Pause should complete
        pauseFuture.get(1, TimeUnit.SECONDS);
        assertTrue(pauseComplete.get(), "Pause should complete after operation finishes");
        assertTrue(tracker.isPaused());
        assertEquals(0, tracker.getActiveCount());

        // Cleanup
        tracker.resume();
    }

    /**
     * Test 6b: Verify new operations are rejected when paused.
     */
    @Test
    void testBeginOperationRejectedWhenPaused() throws Exception {
        // Given: Paused tracker
        tracker.pauseAndWait(1, TimeUnit.SECONDS);
        assertTrue(tracker.isPaused());

        // When: Try to begin operation
        // Then: Should throw IllegalStateException
        assertThrows(IllegalStateException.class, () -> tracker.beginOperation());
    }

    /**
     * Test 6c: Verify tryBeginOperation returns empty when paused.
     */
    @Test
    void testTryBeginOperationReturnsEmptyWhenPaused() throws Exception {
        // Given: Paused tracker
        tracker.pauseAndWait(1, TimeUnit.SECONDS);
        assertTrue(tracker.isPaused());

        // When: Try to begin operation
        var result = tracker.tryBeginOperation();

        // Then: Should return empty
        assertTrue(result.isEmpty(), "tryBeginOperation should return empty when paused");

        // Cleanup
        tracker.resume();
    }

    /**
     * Test 6d: Verify resume allows new operations.
     */
    @Test
    void testResumeAllowsNewOperations() throws Exception {
        // Given: Paused tracker
        tracker.pauseAndWait(1, TimeUnit.SECONDS);
        assertTrue(tracker.isPaused());

        // When: Resume
        tracker.resume();

        // Then: Should allow new operations
        assertFalse(tracker.isPaused());
        try (var token = tracker.beginOperation()) {
            assertEquals(1, tracker.getActiveCount());
        }
        assertEquals(0, tracker.getActiveCount());
    }

    /**
     * Test 6e: Verify pause with no in-flight operations returns immediately.
     */
    @Test
    void testPauseWithNoInFlightOperationsReturnsImmediately() throws Exception {
        // Given: No active operations
        assertEquals(0, tracker.getActiveCount());

        // When: Pause
        boolean result = tracker.pauseAndWait(5, TimeUnit.SECONDS);

        // Then: pause reports success and the tracker is paused (the 100 ms bound is in the performance test below)
        assertTrue(result, "Pause should succeed");
        assertTrue(tracker.isPaused());

        // Cleanup
        tracker.resume();
    }

    /**
     * Wall-clock bound on the same call. Tagged performance (Luciferase-8znoq.56): the 100 ms bound depends on host
     * load, so it runs under -Pperformance. The default cycle checks that the pause succeeds.
     */
    @Test
    @Tag("performance")
    void testPauseWithNoInFlightOperationsReturnsWithin100ms() throws Exception {
        assertEquals(0, tracker.getActiveCount());

        var startTime = System.currentTimeMillis();
        tracker.pauseAndWait(5, TimeUnit.SECONDS);
        var duration = System.currentTimeMillis() - startTime;

        assertTrue(duration < 100, "Pause should return immediately, took " + duration + "ms");

        tracker.resume();
    }

    // === Placeholder Tests (will implement after InFlightOperationTracker works) ===

    /**
     * Test 1: Verify health state tracking.
     *
     * <p>Validates that partition states are correctly initialized and tracked.
     */
    @Test
    void testHealthStateTracking() {
        // Given: Forest with 3 partitions
        var partitions = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var topology = createTestTopology(3, partitions.toArray(UUID[]::new));

        // Create test forest
        var testForest = createTestDistributedForest();
        ftForest = new FaultTolerantDistributedForest<>(
            testForest,
            faultHandler,
            recoveryLock,
            new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager,
            topology,
            partitions.get(0),
            FaultConfiguration.defaultConfig(),
            tracker
        );

        // When: Start forest
        ftForest.start();

        // Then: All partitions should be in HEALTHY state
        var stats = ftForest.getStats();
        assertEquals(3, stats.totalPartitions(), "Should have 3 total partitions");
        assertEquals(3, stats.healthyPartitions(), "Should have 3 healthy partitions");
        assertEquals(0, stats.suspectedPartitions(), "Should have 0 suspected partitions");
        assertEquals(0, stats.failedPartitions(), "Should have 0 failed partitions");

        // Verify individual partition status
        for (var partitionId : partitions) {
            assertEquals(PartitionStatus.HEALTHY, ftForest.getPartitionStatus(partitionId),
                "Partition " + partitionId + " should be HEALTHY");
        }
    }

    /**
     * Test 2: Verify barrier timeout detection with state transitions.
     *
     * <p>Validates HEALTHY → SUSPECTED → FAILED transition flow.
     */
    @Test
    void testBarrierTimeoutDetection() {
        // Given: Partition registered as healthy
        var partitionId = UUID.randomUUID();
        faultHandler.markHealthy(partitionId);
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));

        // When: First barrier timeout
        faultHandler.reportBarrierTimeout(partitionId);

        // Then: Should transition to SUSPECTED
        assertEquals(PartitionStatus.SUSPECTED, faultHandler.checkHealth(partitionId));

        // Verify metrics
        var metrics1 = faultHandler.getMetrics(partitionId);
        assertEquals(1, metrics1.failureCount(), "Should have 1 failure after first timeout");

        // When: Second barrier timeout
        faultHandler.reportBarrierTimeout(partitionId);

        // Then: Should transition to FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Verify metrics
        var metrics2 = faultHandler.getMetrics(partitionId);
        assertEquals(2, metrics2.failureCount(), "Should have 2 failures after second timeout");
    }

    /**
     * Test 2a: Verify barrier timeout from SUSPECTED state transitions to FAILED.
     */
    @Test
    void testBarrierTimeoutFromSuspectedState() {
        // Given: Partition in SUSPECTED state
        var partitionId = UUID.randomUUID();
        faultHandler.markHealthy(partitionId);
        faultHandler.reportBarrierTimeout(partitionId);  // HEALTHY -> SUSPECTED
        assertEquals(PartitionStatus.SUSPECTED, faultHandler.checkHealth(partitionId));

        // When: Second barrier timeout
        faultHandler.reportBarrierTimeout(partitionId);

        // Then: Should transition to FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Verify metrics show 2 failures
        var metrics = faultHandler.getMetrics(partitionId);
        assertEquals(2, metrics.failureCount(), "Should have 2 failures detected");
    }

    /**
     * Test 2b: Verify barrier timeout triggers recovery when registered.
     */
    @Test
    void testBarrierTimeoutTriggerRecovery() throws Exception {
        // Given: Partition with registered recovery
        var partitionId = UUID.randomUUID();
        var recovery = TestRecoveryStrategy.success("barrier-recovery");
        faultHandler.registerRecovery(partitionId, recovery);
        faultHandler.markHealthy(partitionId);

        // When: Trigger failure via barrier timeout
        faultHandler.reportBarrierTimeout(partitionId);  // HEALTHY -> SUSPECTED
        faultHandler.reportBarrierTimeout(partitionId);  // SUSPECTED -> FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Initiate recovery
        var recoveryFuture = faultHandler.initiateRecovery(partitionId);
        var success = recoveryFuture.get(2, TimeUnit.SECONDS);

        // Then: Recovery should succeed
        assertTrue(success, "Recovery should succeed");
        assertEquals(1, recovery.getAttemptCount(), "Recovery should be attempted");

        // Notify complete
        faultHandler.notifyRecoveryComplete(partitionId, true);
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));
    }

    /**
     * Test 3: Verify ghost sync failure detection with state transitions.
     *
     * <p>Validates HEALTHY → SUSPECTED → FAILED transition flow for sync failures.
     */
    @Test
    void testGhostSyncFailureDetection() {
        // Given: Partition registered as healthy
        var partitionId = UUID.randomUUID();
        faultHandler.markHealthy(partitionId);
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));

        // When: First ghost sync failure
        faultHandler.reportSyncFailure(partitionId);

        // Then: Should transition to SUSPECTED
        assertEquals(PartitionStatus.SUSPECTED, faultHandler.checkHealth(partitionId));

        // Verify metrics
        var metrics1 = faultHandler.getMetrics(partitionId);
        assertEquals(1, metrics1.failureCount(), "Should have 1 failure after first sync failure");

        // When: Second ghost sync failure
        faultHandler.reportSyncFailure(partitionId);

        // Then: Should transition to FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Verify metrics
        var metrics2 = faultHandler.getMetrics(partitionId);
        assertEquals(2, metrics2.failureCount(), "Should have 2 failures after second sync failure");
    }

    /**
     * Test 3a: Verify single ghost sync failure transitions to SUSPECTED.
     */
    @Test
    void testGhostSyncFailureFromHealthyState() {
        // Given: Partition in HEALTHY state
        var partitionId = UUID.randomUUID();
        faultHandler.markHealthy(partitionId);
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));

        // When: Single ghost sync failure
        faultHandler.reportSyncFailure(partitionId);

        // Then: Should transition to SUSPECTED (not immediately FAILED)
        assertEquals(PartitionStatus.SUSPECTED, faultHandler.checkHealth(partitionId));

        // Verify metrics
        var metrics = faultHandler.getMetrics(partitionId);
        assertEquals(1, metrics.failureCount(), "Should have 1 failure detected");
    }

    /**
     * Test 3b: Verify ghost sync can recover after failure.
     */
    @Test
    void testGhostSyncRecoveryAfterFailure() throws Exception {
        // Given: Partition with registered recovery
        var partitionId = UUID.randomUUID();
        var recovery = TestRecoveryStrategy.success("ghost-sync-recovery");
        faultHandler.registerRecovery(partitionId, recovery);
        faultHandler.markHealthy(partitionId);

        // When: Trigger failure via ghost sync
        faultHandler.reportSyncFailure(partitionId);  // HEALTHY -> SUSPECTED
        faultHandler.reportSyncFailure(partitionId);  // SUSPECTED -> FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Initiate recovery
        var recoveryFuture = faultHandler.initiateRecovery(partitionId);
        var success = recoveryFuture.get(2, TimeUnit.SECONDS);

        // Then: Recovery should succeed
        assertTrue(success, "Recovery should succeed");
        assertEquals(1, recovery.getAttemptCount(), "Recovery should be attempted");

        // Notify complete
        faultHandler.notifyRecoveryComplete(partitionId, true);
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));
    }

    /**
     * Test E2E: Comprehensive end-to-end fault tolerance workflow.
     *
     * <p>Validates complete flow: quorum validation → failure detection →
     * recovery coordination → resume cycle.
     */
    @Test
    void testEndToEndFaultToleranceFlow() throws Exception {
        // Given: 5-partition forest with recovery strategies
        var partitions = new ArrayList<UUID>();
        var recoveries = new ArrayList<TestRecoveryStrategy>();
        for (int i = 0; i < 5; i++) {
            var partitionId = UUID.randomUUID();
            partitions.add(partitionId);

            // Register recovery for all partitions
            var recovery = TestRecoveryStrategy.success("e2e-recovery-" + i);
            recoveries.add(recovery);
            faultHandler.registerRecovery(partitionId, recovery);
            faultHandler.markHealthy(partitionId);
        }

        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        var testForest = createTestDistributedForest();
        ftForest = new FaultTolerantDistributedForest<>(
            testForest,
            faultHandler,
            recoveryLock,
            new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager,
            topology,
            partitions.get(0),
            FaultConfiguration.defaultConfig(),
            tracker
        );

        ftForest.start();

        // Phase 1: Verify initial quorum
        assertTrue(ftForest.hasQuorum(), "Should have quorum with 5/5 healthy");
        var initialStats = ftForest.getStats();
        assertEquals(5, initialStats.totalPartitions());
        assertEquals(5, initialStats.healthyPartitions());

        // Phase 2: Trigger failure on one partition
        var failedPartition = partitions.get(2);
        faultHandler.reportBarrierTimeout(failedPartition);  // HEALTHY -> SUSPECTED
        Thread.sleep(50); // Allow event propagation

        var afterSuspectedStats = ftForest.getStats();
        assertEquals(4, afterSuspectedStats.healthyPartitions());
        assertEquals(1, afterSuspectedStats.suspectedPartitions());

        // Phase 3: Confirm failure (automatic recovery will be triggered by FaultTolerantDistributedForest)
        faultHandler.reportBarrierTimeout(failedPartition);  // SUSPECTED -> FAILED
        Thread.sleep(200); // Allow event propagation and automatic recovery

        // Quorum should still be maintained (4/5 > 50%)
        assertTrue(ftForest.hasQuorum(), "Should maintain quorum with 4/5 healthy");

        // Phase 4: Wait for automatic recovery to complete
        // FaultTolerantDistributedForest triggers recovery automatically when partition fails
        Thread.sleep(300); // Allow time for automatic recovery

        // Phase 5: Verify final state - partition should be recovered or in recovery
        var finalStats = ftForest.getStats();
        assertEquals(5, finalStats.totalPartitions(), "Should have 5 total partitions");

        // Recovery happens automatically, so partition may be HEALTHY or still recovering
        // The key is that recovery was triggered and quorum was maintained
        assertTrue(finalStats.healthyPartitions() >= 4, "Should have at least 4 healthy partitions");
        assertTrue(finalStats.totalFailuresDetected() > 0, "Should have detected failures");

        // Verify recovery metrics - automatic recovery may trigger multiple times
        // The success is recorded on the recovery thread once the strategy has returned
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (faultHandler.getMetrics(failedPartition).successfulRecoveries() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        var recoveryMetrics = faultHandler.getMetrics(failedPartition);
        assertTrue(recoveryMetrics.recoveryAttempts() >= 1, "Should have at least 1 recovery attempt");
        assertTrue(recoveryMetrics.successfulRecoveries() >= 1, "The successful strategy should be recorded");
        assertEquals(0, recoveryMetrics.failedRecoveries(), "No recovery should have failed");

        // Verify quorum was maintained throughout
        assertTrue(ftForest.hasQuorum(), "Should maintain quorum at end");
    }

    /**
     * Regression for Luciferase-0z68i: triggerRecovery() (invoked automatically when a partition
     * fails) ran the recovery strategy but never called faultHandler.notifyRecoveryComplete(), so a
     * successfully-recovered partition stayed FAILED forever and its success metric was never
     * recorded. This asserts the FAILED -> HEALTHY transition actually happens (event-driven, so it
     * is deterministic: under the bug the HEALTHY event never fires and the latch times out).
     */
    @Test
    void testAutomaticRecoveryRestoresPartitionToHealthy() throws Exception {
        var partitions = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            var partitionId = UUID.randomUUID();
            partitions.add(partitionId);
            faultHandler.registerRecovery(partitionId, TestRecoveryStrategy.success("recovery-" + i));
            faultHandler.markHealthy(partitionId);
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        var testForest = createTestDistributedForest();
        ftForest = new FaultTolerantDistributedForest<>(
            testForest,
            faultHandler,
            recoveryLock,
            new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager,
            topology,
            partitions.get(0),
            FaultConfiguration.defaultConfig(),
            tracker
        );
        ftForest.start();

        var failed = partitions.get(2);
        var recoveredLatch = new CountDownLatch(1);
        faultHandler.subscribeToChanges(event -> {
            if (event.partitionId().equals(failed)
                && event.newStatus() == PartitionStatus.HEALTHY
                && event.oldStatus() == PartitionStatus.FAILED) {
                recoveredLatch.countDown();
            }
        });

        // Fail the partition; quorum stays (4/5), so the forest auto-triggers recovery.
        faultHandler.reportBarrierTimeout(failed); // HEALTHY -> SUSPECTED
        faultHandler.reportBarrierTimeout(failed); // SUSPECTED -> FAILED (auto-triggers recovery)

        assertTrue(recoveredLatch.await(5, TimeUnit.SECONDS),
            "successful recovery must restore the failed partition to HEALTHY (Luciferase-0z68i)");
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(failed),
            "partition status must be HEALTHY after recovery completes");
        assertTrue(faultHandler.getMetrics(failed).successfulRecoveries() >= 1,
            "a successful recovery must be recorded in the partition metrics");
    }

    /**
     * Regression (Luciferase-0z68i follow-up): a permanently-failing recovery must NOT spin forever.
     * The fix that wires notifyRecoveryComplete also guards SimpleFaultHandler against emitting a
     * FAILED -> FAILED no-op event; without that guard, a failed recovery re-enters
     * handlePartitionFailure -> scheduleRecoveryAsync and loops unbounded.
     */
    @Test
    void testFailedRecoveryDoesNotLoop() throws Exception {
        var partitions = new ArrayList<UUID>();
        TestRecoveryStrategy failingRecovery = null;
        for (int i = 0; i < 5; i++) {
            var partitionId = UUID.randomUUID();
            partitions.add(partitionId);
            var recovery = (i == 2) ? TestRecoveryStrategy.failure("always-fails")
                                    : TestRecoveryStrategy.success("ok-" + i);
            if (i == 2) {
                failingRecovery = recovery;
            }
            faultHandler.registerRecovery(partitionId, recovery);
            faultHandler.markHealthy(partitionId);
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        var testForest = createTestDistributedForest();
        ftForest = new FaultTolerantDistributedForest<>(
            testForest,
            faultHandler,
            recoveryLock,
            new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager,
            topology,
            partitions.get(0),
            FaultConfiguration.defaultConfig(),
            tracker
        );
        ftForest.start();

        var failed = partitions.get(2);

        faultHandler.reportBarrierTimeout(failed); // HEALTHY -> SUSPECTED
        faultHandler.reportBarrierTimeout(failed); // SUSPECTED -> FAILED (auto-triggers recovery once)

        // Poll until the first recovery attempt has run.
        var start = System.nanoTime();
        while (failingRecovery.getAttemptCount() < 1 && (System.nanoTime() - start) < 5_000_000_000L) {
            Thread.sleep(10);
        }
        assertTrue(failingRecovery.getAttemptCount() >= 1, "recovery should be attempted at least once");

        // Give any re-trigger loop ample time to manifest (a loop on the single-thread recovery
        // executor with 0ms delay would rack up hundreds of attempts). The assertion is an upper
        // bound, so it is robust to scheduling speed.
        Thread.sleep(500);

        assertEquals(1, failingRecovery.getAttemptCount(),
            "a permanently-failing recovery must be attempted exactly once, not loop (Luciferase-0z68i)");
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(failed),
            "partition remains FAILED after a failed recovery");
    }

    /**
     * Luciferase-ca07y: when autoRecoveryEnabled=false the forest must NOT auto-invoke recovery on
     * a partition failure (recovery is then caller-driven via triggerRecovery()).
     */
    @Test
    void testAutoRecoveryDisabledDoesNotScheduleRecovery() throws Exception {
        var config = FaultConfiguration.defaultConfig().withAutoRecovery(false);
        var partitions = new ArrayList<UUID>();
        var recovery = TestRecoveryStrategy.success("should-not-run");
        for (int i = 0; i < 5; i++) {
            var p = UUID.randomUUID();
            partitions.add(p);
            faultHandler.registerRecovery(p, i == 2 ? recovery : TestRecoveryStrategy.success("ok-" + i));
            faultHandler.markHealthy(p);
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        ftForest = new FaultTolerantDistributedForest<>(createTestDistributedForest(), faultHandler,
            recoveryLock, new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager, topology, partitions.get(0), config, tracker);
        ftForest.start();

        var failed = partitions.get(2);
        faultHandler.reportBarrierTimeout(failed); // HEALTHY -> SUSPECTED
        faultHandler.reportBarrierTimeout(failed); // SUSPECTED -> FAILED

        Thread.sleep(400); // generous window for any (incorrect) async recovery to have run
        // Non-vacuity guard: confirm the failure events were actually processed (so a 0 attempt count
        // reflects the gate, not undelivered events).
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(failed),
            "partition must actually be FAILED (events delivered)");
        assertEquals(0, recovery.getAttemptCount(),
            "autoRecoveryEnabled=false must not auto-invoke recovery (Luciferase-ca07y)");
    }

    /**
     * Luciferase-ca07y: a permanently-failing recovery must be retried at most maxRecoveryRetries
     * times (then give up), not retried forever. Retries are drained opportunistically when another
     * partition recovers, so we pump a healthy partition's failure+recovery to drive them.
     */
    @Test
    void testRecoveryRetriesBoundedByMaxRecoveryRetries() throws Exception {
        int maxRetries = 2;
        var config = FaultConfiguration.defaultConfig().withMaxRetries(maxRetries);
        var partitions = new ArrayList<UUID>();
        var failing = TestRecoveryStrategy.failure("always-fails");
        for (int i = 0; i < 5; i++) {
            var p = UUID.randomUUID();
            partitions.add(p);
            faultHandler.registerRecovery(p, i == 2 ? failing : TestRecoveryStrategy.success("ok-" + i));
            faultHandler.markHealthy(p);
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        ftForest = new FaultTolerantDistributedForest<>(createTestDistributedForest(), faultHandler,
            recoveryLock, new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager, topology, partitions.get(0), config, tracker);
        ftForest.start();

        var failed = partitions.get(2);
        var pump = partitions.get(3);

        // Initial failure -> attempt 1 (fails), queued for retry.
        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        awaitAtLeast(() -> failing.getAttemptCount(), 1);

        // Pump healthy-partition failures+recoveries; each successful recovery drains the queue and
        // retries the failing partition. With <= semantics, maxRetries=2 means initial + 2 retries =
        // 3 total attempts, then give up and dequeue. Pump more than enough times.
        for (int i = 0; i < maxRetries + 4; i++) {
            faultHandler.markHealthy(pump);
            faultHandler.reportBarrierTimeout(pump);
            faultHandler.reportBarrierTimeout(pump);
            Thread.sleep(120);
        }

        int expectedTotal = maxRetries + 1; // initial attempt + maxRetries retries
        awaitAtLeast(failing::getAttemptCount, expectedTotal);
        assertEquals(expectedTotal, failing.getAttemptCount(),
            "failing recovery must be attempted initial + maxRecoveryRetries times then give up "
                + "(Luciferase-ca07y)");
    }

    /**
     * A recovery fails and is queued for retry, the partition is then marked healthy, and another partition's recovery
     * succeeds and drains the queue. The healthy partition is neither recovered again nor failed.
     */
    @Test
    void aQueuedRetryOfAPartitionThatIsHealthyAgainIsDropped() throws Exception {
        var partitions = new ArrayList<UUID>();
        var failing = TestRecoveryStrategy.failure("fails");
        for (int i = 0; i < 5; i++) {
            var p = UUID.randomUUID();
            partitions.add(p);
            faultHandler.registerRecovery(p, i == 2 ? failing : TestRecoveryStrategy.success("ok-" + i));
            faultHandler.markHealthy(p);
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        ftForest = new FaultTolerantDistributedForest<>(createTestDistributedForest(), faultHandler,
            recoveryLock, new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager, topology, partitions.get(0), FaultConfiguration.defaultConfig(), tracker);
        ftForest.start();

        var failed = partitions.get(2);
        var pump = partitions.get(3);
        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        awaitAtLeast(() -> faultHandler.getMetrics(failed).failedRecoveries(), 1);
        faultHandler.markHealthy(failed);

        // The recovery executor has one thread: once the third of these has succeeded, a retry that the first one's
        // success scheduled has run
        for (int cycle = 1; cycle <= 3; cycle++) {
            faultHandler.reportBarrierTimeout(pump);
            faultHandler.reportBarrierTimeout(pump);
            var done = cycle;
            awaitAtLeast(() -> faultHandler.getMetrics(pump).successfulRecoveries(), done);
        }

        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(failed));
        assertEquals(1, failing.getAttemptCount());
        assertEquals(1, faultHandler.getMetrics(failed).failedRecoveries());
    }

    /**
     * A strategy that declines has attempted nothing: it is not counted, it uses none of the retries, here none at all,
     * and it is asked again when another partition's recovery succeeds.
     */
    @Test
    void aDeclinedRecoveryIsNeitherCountedNorFailedAndIsAskedAgain() throws Exception {
        var partitions = new ArrayList<UUID>();
        var accepts = new java.util.concurrent.atomic.AtomicBoolean();
        var declined = new java.util.concurrent.CountDownLatch(1);
        var pumpReported = new java.util.concurrent.CountDownLatch(1);
        var inner = TestRecoveryStrategy.success("declines-first");
        var strategy = new PartitionRecovery() {
            @Override
            public CompletableFuture<RecoveryResult> recover(UUID partitionId, FaultHandler handler) {
                return inner.recover(partitionId, handler);
            }

            @Override
            public boolean canRecover(UUID partitionId, FaultHandler handler) {
                if (accepts.get()) {
                    return true;
                }
                declined.countDown();
                // held until the recovery that will ask this one again is scheduled
                awaitQuietly(pumpReported);
                return false;
            }

            @Override
            public String getStrategyName() {
                return inner.getStrategyName();
            }

            @Override
            public FaultConfiguration getConfiguration() {
                return inner.getConfiguration();
            }
        };
        for (int i = 0; i < 5; i++) {
            var p = UUID.randomUUID();
            partitions.add(p);
            faultHandler.registerRecovery(p, i == 2 ? strategy : TestRecoveryStrategy.success("ok-" + i));
            faultHandler.markHealthy(p);
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        ftForest = new FaultTolerantDistributedForest<>(createTestDistributedForest(), faultHandler,
            recoveryLock, new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager, topology, partitions.get(0), FaultConfiguration.defaultConfig().withMaxRetries(0),
            tracker);
        ftForest.start();
        var failed = partitions.get(2);
        var pump = partitions.get(3);

        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        assertTrue(declined.await(10, TimeUnit.SECONDS));
        faultHandler.reportBarrierTimeout(pump);
        faultHandler.reportBarrierTimeout(pump);
        accepts.set(true);
        pumpReported.countDown();
        awaitAtLeast(() -> faultHandler.getMetrics(failed).successfulRecoveries(), 1);

        // Stopping waits for the executor, so both recoveries are in the statistics
        ftForest.stop();
        assertEquals(1, inner.getAttemptCount());
        assertEquals(1, faultHandler.getMetrics(failed).recoveryAttempts());
        assertEquals(0, faultHandler.getMetrics(failed).failedRecoveries());
        assertEquals(2, ftForest.getStats().totalRecoveriesAttempted(), "the pump's and the one that started");
        assertEquals(2, ftForest.getStats().totalRecoveriesSucceeded());
    }

    /**
     * A declined recovery is asked again only when another succeeds. With none in flight nothing will ask it, so it is
     * given up at once: what {@link DefaultPartitionRecovery} comes to, which declines once it has completed.
     */
    @Test
    void aDeclinedRecoveryThatNothingElseWillAskAgainIsGivenUp() throws Exception {
        var asked = new AtomicInteger();
        var partitions = partitionsWith(declining(() -> asked.incrementAndGet()));
        var failed = partitions.get(2);

        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        awaitAtLeast(() -> (int) ftForest.recoveriesGivenUp(), 1);
        ftForest.stop();

        assertEquals(1, asked.get());
        assertEquals(1, ftForest.recoveriesGivenUp());
        assertEquals(0, faultHandler.getMetrics(failed).recoveryAttempts());
        assertEquals(0, faultHandler.getMetrics(failed).failedRecoveries());
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(failed));
    }

    /** A handler with its own way of recovering overrides attemptRecovery: the forest runs that, and believes it. */
    @Test
    void anOverrideOfTheHandlersRecoveryIsWhatTheForestRuns() throws Exception {
        var attempts = new AtomicInteger();
        var strategyAsked = new AtomicInteger();
        faultHandler = new SimpleFaultHandler(FaultConfiguration.defaultConfig()) {
            @Override
            public CompletableFuture<RecoveryOutcome> attemptRecovery(UUID partitionId) {
                attempts.incrementAndGet();
                return CompletableFuture.completedFuture(RecoveryOutcome.DECLINED);
            }
        };
        var partitions = partitionsWith(declining(strategyAsked::incrementAndGet));
        var failed = partitions.get(2);

        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        awaitAtLeast(() -> (int) ftForest.recoveriesGivenUp(), 1);
        ftForest.stop();

        assertEquals(1, attempts.get());
        assertEquals(0, strategyAsked.get(), "the override answered without the strategy");
        assertEquals(0, faultHandler.getMetrics(failed).failedRecoveries(), "a decline is not a failure");
    }

    /** The boolean is not what the forest calls: a handler that overrides only it recovers as if it had not. */
    @Test
    void anOverrideOfTheBooleanAloneIsNotWhatTheForestRuns() throws Exception {
        var booleans = new AtomicInteger();
        var strategyAsked = new AtomicInteger();
        faultHandler = new SimpleFaultHandler(FaultConfiguration.defaultConfig()) {
            @Override
            public CompletableFuture<Boolean> initiateRecovery(UUID partitionId) {
                booleans.incrementAndGet();
                return CompletableFuture.completedFuture(true);
            }
        };
        var partitions = partitionsWith(declining(strategyAsked::incrementAndGet));
        var failed = partitions.get(2);

        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        awaitAtLeast(() -> (int) ftForest.recoveriesGivenUp(), 1);
        ftForest.stop();

        assertEquals(0, booleans.get());
        assertEquals(1, strategyAsked.get(), "the handler's own recovery was attempted, and the strategy declined it");
    }

    /** While other recoveries keep asking it again, a declining one is given up after maxRecoveryDeclines. */
    @Test
    void aRecoveryThatKeepsDecliningIsGivenUpAfterTheConfiguredDeclines() throws Exception {
        var asked = new AtomicInteger();
        var holds = List.of(new java.util.concurrent.CountDownLatch(1), new java.util.concurrent.CountDownLatch(1));
        var reached = List.of(new java.util.concurrent.CountDownLatch(1), new java.util.concurrent.CountDownLatch(1));
        var partitions = partitionsWith(declining(() -> {
            var call = asked.getAndIncrement();
            if (call < 2) {
                reached.get(call).countDown();
                awaitQuietly(holds.get(call));
            }
        }), FaultConfiguration.defaultConfig().withMaxDeclines(1));
        var failed = partitions.get(2);

        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        for (var round = 0; round < 2; round++) {
            assertTrue(reached.get(round).await(10, TimeUnit.SECONDS), "asked " + (round + 1) + " times");
            var other = partitions.get(3 + round);
            faultHandler.reportBarrierTimeout(other); // a recovery in flight while the declining one is
            faultHandler.reportBarrierTimeout(other);
            holds.get(round).countDown();
        }
        awaitAtLeast(() -> faultHandler.getMetrics(partitions.get(4)).successfulRecoveries(), 1);
        ftForest.stop();

        assertEquals(2, asked.get(), "asked once, again after the first recovery, and no more after the second");
        assertEquals(1, ftForest.recoveriesGivenUp());
    }

    /** A recovery whose lock another holds does not start: it waits, uncounted, for the next success. */
    @Test
    void aRecoveryWhoseLockIsNotHadIsQueuedAndRunLater() throws Exception {
        var partitions = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            partitions.add(UUID.randomUUID());
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        var failed = partitions.get(2);
        var pump = partitions.get(3);
        var inner = TestRecoveryStrategy.success("releases");
        for (var p : partitions) {
            faultHandler.registerRecovery(p, p.equals(pump) ? new PartitionRecovery() {
                @Override
                public CompletableFuture<RecoveryResult> recover(UUID partitionId, FaultHandler handler) {
                    recoveryLock.releaseRecoveryLock(failed); // after the failed partition's try, which came first
                    return inner.recover(partitionId, handler);
                }

                @Override
                public boolean canRecover(UUID partitionId, FaultHandler handler) {
                    return true;
                }

                @Override
                public String getStrategyName() {
                    return inner.getStrategyName();
                }

                @Override
                public FaultConfiguration getConfiguration() {
                    return inner.getConfiguration();
                }
            } : TestRecoveryStrategy.success("ok"));
            faultHandler.markHealthy(p);
        }
        ftForest = forestOf(topology, partitions.get(0), FaultConfiguration.defaultConfig());
        assertTrue(recoveryLock.acquireRecoveryLock(failed, topology, 1, TimeUnit.SECONDS));

        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(failed);
        faultHandler.reportBarrierTimeout(pump);
        faultHandler.reportBarrierTimeout(pump);
        awaitAtLeast(() -> faultHandler.getMetrics(failed).successfulRecoveries(), 1);
        ftForest.stop();

        assertEquals(1, faultHandler.getMetrics(failed).recoveryAttempts(), "the try without the lock is not one");
        assertEquals(0, faultHandler.getMetrics(failed).failedRecoveries());
        assertEquals(0, ftForest.recoveriesGivenUp());
        assertEquals(2, ftForest.getStats().totalRecoveriesAttempted());
    }

    /** A drain hands over what is queued as it begins: one queued again while it runs is for the next. */
    @Test
    void aDrainHandsOverOnlyWhatWasQueuedWhenItBegan() {
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        java.util.Queue<UUID> queue = new java.util.concurrent.ConcurrentLinkedQueue<>(List.of(first, second));
        var handed = new ArrayList<UUID>();

        FaultTolerantDistributedForest.drain(queue, partition -> {
            handed.add(partition);
            assertTrue(handed.size() <= 2, "a drain must end though every retry queues itself again");
            queue.offer(partition);
        });

        assertEquals(List.of(first, second), handed);
        assertEquals(List.of(first, second), List.copyOf(queue));
    }

    /** Five healthy partitions, the third recovered by {@code strategy}, and a started forest over them. */
    private List<UUID> partitionsWith(PartitionRecovery strategy) throws Exception {
        return partitionsWith(strategy, FaultConfiguration.defaultConfig());
    }

    private List<UUID> partitionsWith(PartitionRecovery strategy, FaultConfiguration configuration) throws Exception {
        var partitions = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            var p = UUID.randomUUID();
            partitions.add(p);
            faultHandler.registerRecovery(p, i == 2 ? strategy : TestRecoveryStrategy.success("ok-" + i));
            faultHandler.markHealthy(p);
        }
        ftForest = forestOf(createTestTopology(5, partitions.toArray(UUID[]::new)), partitions.get(0), configuration);
        return partitions;
    }

    private FaultTolerantDistributedForest<MortonKey, UUIDEntityID, byte[]> forestOf(
    PartitionTopology topology, UUID local, FaultConfiguration configuration) {
        var forest = new FaultTolerantDistributedForest<>(createTestDistributedForest(), faultHandler, recoveryLock,
                                                          new DefaultParallelBalancer<MortonKey, UUIDEntityID, byte[]>(
                                                          BalanceConfiguration.defaultConfig()), mockGhostManager,
                                                          topology, local, configuration, tracker);
        forest.start();
        return forest;
    }

    /** A strategy that declines every time, running {@code onAsked} as it does. */
    private static PartitionRecovery declining(Runnable onAsked) {
        var inner = TestRecoveryStrategy.success("declines");
        return new PartitionRecovery() {
            @Override
            public CompletableFuture<RecoveryResult> recover(UUID partitionId, FaultHandler handler) {
                return inner.recover(partitionId, handler);
            }

            @Override
            public boolean canRecover(UUID partitionId, FaultHandler handler) {
                onAsked.run();
                return false;
            }

            @Override
            public String getStrategyName() {
                return inner.getStrategyName();
            }

            @Override
            public FaultConfiguration getConfiguration() {
                return inner.getConfiguration();
            }
        };
    }

    private static void awaitQuietly(java.util.concurrent.CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Asked to recover a partition that is healthy, the forest does nothing and reports no outcome. */
    @Test
    void triggeringRecoveryOfAHealthyPartitionChangesNothing() throws Exception {
        var partitions = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            var p = UUID.randomUUID();
            partitions.add(p);
            faultHandler.registerRecovery(p, TestRecoveryStrategy.success("ok-" + i));
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));
        ftForest = new FaultTolerantDistributedForest<>(createTestDistributedForest(), faultHandler,
            recoveryLock, new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager, topology, partitions.get(0), FaultConfiguration.defaultConfig(), tracker);
        ftForest.start();
        var recoveries = new AtomicInteger();
        ftForest.setRecoveryCallback(id -> recoveries.incrementAndGet());

        assertFalse(ftForest.triggerRecovery(partitions.get(2)).get(60, TimeUnit.SECONDS));

        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitions.get(2)));
        assertEquals(0, recoveries.get());
        assertEquals(0, ftForest.getStats().totalRecoveriesAttempted());
    }

    private static void awaitAtLeast(java.util.function.IntSupplier value, int target) throws Exception {
        var start = System.nanoTime();
        while (value.getAsInt() < target && (System.nanoTime() - start) < 5_000_000_000L) {
            Thread.sleep(10);
        }
        assertTrue(value.getAsInt() >= target, "expected at least " + target + " but was " + value.getAsInt());
    }

    /**
     * Test 4: Verify quorum calculation.
     *
     * <p>Validates that quorum is correctly calculated as majority (> 50%).
     */
    @Test
    void testQuorumCalculation() {
        // Test cases: (total, active, expectedQuorum)
        var testCases = List.of(
            new Object[]{3, 2, true},   // 2/3 = 66% > 50%
            new Object[]{3, 1, false},  // 1/3 = 33% <= 50%
            new Object[]{5, 3, true},   // 3/5 = 60% > 50%
            new Object[]{5, 2, false},  // 2/5 = 40% <= 50%
            new Object[]{4, 3, true},   // 3/4 = 75% > 50%
            new Object[]{4, 2, false}   // 2/4 = 50% not > 50%
        );

        for (var testCase : testCases) {
            int total = (int) testCase[0];
            int active = (int) testCase[1];
            boolean expectedQuorum = (boolean) testCase[2];

            boolean actualQuorum = recoveryLock.hasQuorum(active, total);

            assertEquals(expectedQuorum, actualQuorum,
                String.format("Quorum check failed for %d/%d partitions", active, total));
        }
    }

    /**
     * Test 5: Verify recovery is blocked when quorum is lost.
     *
     * <p>Validates CRITICAL 3 fix: quorum check is atomic with recovery trigger.
     */
    @Test
    void testRecoveryBlockedWhenQuorumLost() throws Exception {
        // Given: 5 partitions (quorum requires 3 healthy)
        var partitions = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            partitions.add(UUID.randomUUID());
        }
        var topology = createTestTopology(5, partitions.toArray(UUID[]::new));

        var testForest = createTestDistributedForest();
        ftForest = new FaultTolerantDistributedForest<>(
            testForest,
            faultHandler,
            recoveryLock,
            new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager,
            topology,
            partitions.get(0),
            FaultConfiguration.defaultConfig(),
            tracker
        );

        ftForest.start();

        // Track recovery attempts
        var recoveriesTriggered = new AtomicInteger(0);
        ftForest.setRecoveryCallback(id -> recoveriesTriggered.incrementAndGet());

        // Initial state: all 5 healthy, has quorum
        assertTrue(ftForest.hasQuorum(), "Should have quorum with 5/5 healthy");

        // When: Fail 3 partitions (leaving only 2 healthy - quorum lost)
        for (int i = 0; i < 3; i++) {
            faultHandler.reportBarrierTimeout(partitions.get(i));
            faultHandler.reportBarrierTimeout(partitions.get(i));  // SUSPECTED -> FAILED
        }

        // Allow events to propagate
        Thread.sleep(200);

        // Then: Quorum should be lost
        assertFalse(ftForest.hasQuorum(), "Should have lost quorum with 2/5 healthy");

        // Recovery should have been blocked for third failure due to quorum loss
        // First two failures had quorum, third did not
        var stats = ftForest.getStats();
        assertTrue(stats.failedPartitions() >= 3, "Should have at least 3 failed partitions");

        // Verify that at least one recovery was blocked
        assertTrue(recoveriesTriggered.get() < 3,
            "Third recovery should have been blocked due to quorum loss");
    }

    /**
     * Test 7: Verify atomic recovery lock acquisition for same partition.
     *
     * <p>This test validates CRITICAL 1 fix: RecoveryCoordinatorLock.acquireRecoveryLock()
     * is synchronized to prevent race conditions where two threads could acquire lock
     * for the same partition simultaneously.
     */
    @Test
    void testConcurrentRecoveryLockAcquisition() throws Exception {
        // Given: Lock with max 2 concurrent recoveries
        var lock = new RecoveryCoordinatorLock(2);
        var partitionId = UUID.randomUUID();

        // Create topology with 5 total, 4 active (has quorum)
        var topology = createTestTopology(5, partitionId);

        // When: 10 threads try to acquire lock for SAME partition simultaneously
        var executor = Executors.newFixedThreadPool(10);
        var startLatch = new CountDownLatch(1);
        var successCount = new AtomicInteger(0);

        var futures = new ArrayList<Future<Boolean>>();
        for (int i = 0; i < 10; i++) {
            futures.add(executor.submit(() -> {
                try {
                    startLatch.await();  // Synchronized start
                    if (lock.acquireRecoveryLock(partitionId, topology, 100, TimeUnit.MILLISECONDS)) {
                        successCount.incrementAndGet();
                        return true;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }));
        }

        startLatch.countDown();  // Release all threads

        // Wait for all to complete
        for (var future : futures) {
            future.get(2, TimeUnit.SECONDS);
        }

        // Then: EXACTLY one thread should have succeeded (not 2, not 0)
        assertEquals(1, successCount.get(),
            "Only one thread should acquire lock for same partition");
        assertEquals(1, lock.activeRecoveryCount(),
            "Active recovery count should be 1");

        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }

    // === Test Recovery Strategy ===

    /**
     * Test implementation of PartitionRecovery for testing recovery wiring.
     */
    private static class TestRecoveryStrategy implements PartitionRecovery {
        private final String name;
        private final FaultConfiguration config;
        private final boolean shouldSucceed;
        private final long delayMs;
        private final AtomicInteger attemptCount;

        TestRecoveryStrategy(String name, FaultConfiguration config, boolean shouldSucceed, long delayMs) {
            this.name = name;
            this.config = config;
            this.shouldSucceed = shouldSucceed;
            this.delayMs = delayMs;
            this.attemptCount = new AtomicInteger(0);
        }

        static TestRecoveryStrategy success(String name) {
            return new TestRecoveryStrategy(name, FaultConfiguration.defaultConfig(), true, 0);
        }

        static TestRecoveryStrategy failure(String name) {
            return new TestRecoveryStrategy(name, FaultConfiguration.defaultConfig(), false, 0);
        }

        static TestRecoveryStrategy delayed(String name, long delayMs) {
            return new TestRecoveryStrategy(name, FaultConfiguration.defaultConfig(), true, delayMs);
        }

        @Override
        public CompletableFuture<RecoveryResult> recover(UUID partitionId, FaultHandler handler) {
            var startTime = System.currentTimeMillis();
            var attempt = attemptCount.incrementAndGet();

            return CompletableFuture.supplyAsync(() -> {
                if (delayMs > 0) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return RecoveryResult.failure(
                            partitionId,
                            System.currentTimeMillis() - startTime,
                            name,
                            attempt,
                            "Recovery interrupted",
                            e
                        );
                    }
                }

                var duration = System.currentTimeMillis() - startTime;

                if (shouldSucceed) {
                    return RecoveryResult.success(partitionId, duration, name, attempt);
                } else {
                    return RecoveryResult.failure(
                        partitionId,
                        duration,
                        name,
                        attempt,
                        "Test recovery configured to fail",
                        null
                    );
                }
            });
        }

        @Override
        public boolean canRecover(UUID partitionId, FaultHandler handler) {
            var status = handler.checkHealth(partitionId);
            return status == PartitionStatus.FAILED || status == PartitionStatus.SUSPECTED;
        }

        @Override
        public String getStrategyName() {
            return name;
        }

        @Override
        public FaultConfiguration getConfiguration() {
            return config;
        }

        @Override
        public CompletableFuture<Boolean> initiateRecovery(UUID failedPartitionId) {
            // Support legacy method by calling recover() and converting result
            return recover(failedPartitionId, null)
                .thenApply(RecoveryResult::success)
                .exceptionally(ex -> false);
        }

        int getAttemptCount() {
            return attemptCount.get();
        }
    }

    // === PHASE 1: Recovery Wiring Tests ===

    /**
     * Test: Successful recovery restores partition to HEALTHY.
     */
    @Test
    void testRecoverySuccessRestoresHealthy() throws Exception {
        // Given: Partition with registered recovery strategy
        var partitionId = UUID.randomUUID();
        var recovery = TestRecoveryStrategy.success("test-recovery");
        faultHandler.registerRecovery(partitionId, recovery);

        // Register partition
        faultHandler.markHealthy(partitionId);
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));

        // When: Partition fails
        faultHandler.reportBarrierTimeout(partitionId);  // HEALTHY -> SUSPECTED
        faultHandler.reportBarrierTimeout(partitionId);  // SUSPECTED -> FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Initiate recovery
        var recoveryFuture = faultHandler.initiateRecovery(partitionId);
        var success = recoveryFuture.get(2, TimeUnit.SECONDS);

        // Then: Recovery should succeed
        assertTrue(success, "Recovery should succeed");

        // Verify recovery was called
        assertEquals(1, recovery.getAttemptCount(), "Recovery should have been attempted once");

        // Notify recovery complete
        faultHandler.notifyRecoveryComplete(partitionId, true);

        // Verify partition is HEALTHY
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));

        // Verify metrics
        var metrics = faultHandler.getMetrics(partitionId);
        assertNotNull(metrics);
        assertEquals(1, metrics.recoveryAttempts(), "Should have 1 recovery attempt");
        assertEquals(1, metrics.successfulRecoveries(), "Should have 1 successful recovery");
        assertEquals(0, metrics.failedRecoveries(), "Should have 0 failed recoveries");
    }

    /**
     * Test: Failed recovery leaves partition in FAILED state.
     */
    @Test
    void testRecoveryFailureLeavesPartitionFailed() throws Exception {
        // Given: Partition with recovery strategy that fails
        var partitionId = UUID.randomUUID();
        var recovery = TestRecoveryStrategy.failure("test-recovery-fail");
        faultHandler.registerRecovery(partitionId, recovery);

        // Register partition
        faultHandler.markHealthy(partitionId);
        assertEquals(PartitionStatus.HEALTHY, faultHandler.checkHealth(partitionId));

        // When: Partition fails
        faultHandler.reportBarrierTimeout(partitionId);  // HEALTHY -> SUSPECTED
        faultHandler.reportBarrierTimeout(partitionId);  // SUSPECTED -> FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Initiate recovery
        var recoveryFuture = faultHandler.initiateRecovery(partitionId);
        var success = recoveryFuture.get(2, TimeUnit.SECONDS);

        // Then: Recovery should fail
        assertFalse(success, "Recovery should fail");

        // Verify recovery was attempted
        assertEquals(1, recovery.getAttemptCount(), "Recovery should have been attempted once");

        // Notify recovery failed
        faultHandler.notifyRecoveryComplete(partitionId, false);

        // Verify partition remains FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Verify metrics
        var metrics = faultHandler.getMetrics(partitionId);
        assertNotNull(metrics);
        assertEquals(1, metrics.recoveryAttempts(), "Should have 1 recovery attempt");
        assertEquals(0, metrics.successfulRecoveries(), "Should have 0 successful recoveries");
        assertEquals(1, metrics.failedRecoveries(), "Should have 1 failed recovery");
    }

    /**
     * Test: Recovery timeout handled gracefully without crashes.
     */
    @Test
    void testRecoveryTimeoutHandledGracefully() throws Exception {
        // Given: Partition with slow recovery strategy
        var partitionId = UUID.randomUUID();
        var recovery = TestRecoveryStrategy.delayed("test-recovery-slow", 5000); // 5 second delay
        faultHandler.registerRecovery(partitionId, recovery);

        // Register partition
        faultHandler.markHealthy(partitionId);

        // When: Partition fails
        faultHandler.reportBarrierTimeout(partitionId);  // HEALTHY -> SUSPECTED
        faultHandler.reportBarrierTimeout(partitionId);  // SUSPECTED -> FAILED
        assertEquals(PartitionStatus.FAILED, faultHandler.checkHealth(partitionId));

        // Initiate recovery (will timeout in background)
        var recoveryFuture = faultHandler.initiateRecovery(partitionId);

        // Then: Should handle timeout gracefully
        // Don't wait for completion, just verify no crash
        Thread.sleep(100); // Brief wait to ensure recovery started

        // Verify recovery was initiated
        assertTrue(recovery.getAttemptCount() > 0, "Recovery should have been initiated");

        // Verify partition state is consistent (still FAILED while recovery in progress)
        var currentStatus = faultHandler.checkHealth(partitionId);
        assertNotNull(currentStatus, "Partition status should not be null");
        assertEquals(PartitionStatus.FAILED, currentStatus, "Partition should remain FAILED during recovery");

        // Verify metrics are consistent
        var metrics = faultHandler.getMetrics(partitionId);
        assertNotNull(metrics);
        assertEquals(1, metrics.recoveryAttempts(), "Should have 1 recovery attempt");
    }

    // === Helper Methods ===

    /**
     * Create test topology with specified partition count and active partitions.
     */
    private PartitionTopology createTestTopology(int totalPartitions, UUID... activePartitionIds) {
        var topology = new InMemoryPartitionTopology();

        for (int i = 0; i < totalPartitions; i++) {
            UUID partitionId = i < activePartitionIds.length ? activePartitionIds[i] : UUID.randomUUID();

            // Register the partition
            topology.register(partitionId, i);
        }

        return topology;
    }

    /**
     * Create minimal test distributed forest with mocks.
     */
    private ParallelBalancer.DistributedForest<MortonKey, UUIDEntityID, byte[]> createTestDistributedForest() {
        // Note: getCurrentPartitionId() may return UUID or Integer depending on PartitionRegistry
        // For now, just set up getPartitionCount() which is definitely needed
        org.mockito.Mockito.when(mockRegistry.getPartitionCount()).thenReturn(3);

        return new ParallelBalancer.DistributedForest<MortonKey, UUIDEntityID, byte[]>() {
            @Override
            public Forest<MortonKey, UUIDEntityID, byte[]> getLocalForest() {
                return mockForest;
            }

            @Override
            public DistributedGhostManager<MortonKey, UUIDEntityID, byte[]> getGhostManager() {
                return mockGhostManager;
            }

            @Override
            public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
                return mockRegistry;
            }
        };
    }

    /**
     * Test 9: Verify stats and metrics collection.
     *
     * <p>Validates HIGH 5 fix: getStats() computes real partition counts from live state.
     */
    @Test
    void testStatsAndMetricsCollection() throws Exception {
        // Given: Forest with 3 partitions
        var partitions = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var topology = createTestTopology(3, partitions.toArray(UUID[]::new));

        var testForest = createTestDistributedForest();
        ftForest = new FaultTolerantDistributedForest<>(
            testForest,
            faultHandler,
            recoveryLock,
            new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig()),
            mockGhostManager,
            topology,
            partitions.get(0),
            FaultConfiguration.defaultConfig(),
            tracker
        );

        ftForest.start();

        // When: Check initial stats
        var initialStats = ftForest.getStats();

        // Then: Stats should show accurate counts
        assertEquals(3, initialStats.totalPartitions(), "Should have 3 total partitions");
        assertEquals(3, initialStats.healthyPartitions(), "Should have 3 healthy partitions");
        assertEquals(0, initialStats.suspectedPartitions(), "Should have 0 suspected");
        assertEquals(0, initialStats.failedPartitions(), "Should have 0 failed");

        // When: Fail one partition
        faultHandler.reportBarrierTimeout(partitions.get(0));  // HEALTHY -> SUSPECTED
        Thread.sleep(50);

        var afterSuspectedStats = ftForest.getStats();

        // Then: Stats should reflect the change
        assertEquals(3, afterSuspectedStats.totalPartitions());
        assertEquals(2, afterSuspectedStats.healthyPartitions(), "Should have 2 healthy");
        assertEquals(1, afterSuspectedStats.suspectedPartitions(), "Should have 1 suspected");
        assertEquals(0, afterSuspectedStats.failedPartitions());

        // When: Confirm failure
        faultHandler.reportBarrierTimeout(partitions.get(0));  // SUSPECTED -> FAILED
        Thread.sleep(50);

        var afterFailedStats = ftForest.getStats();

        // Then: Stats should show failed partition
        assertEquals(3, afterFailedStats.totalPartitions());
        assertEquals(2, afterFailedStats.healthyPartitions());
        assertEquals(0, afterFailedStats.suspectedPartitions());
        assertEquals(1, afterFailedStats.failedPartitions(), "Should have 1 failed");

        // Verify counter metrics
        assertTrue(afterFailedStats.totalFailuresDetected() > 0,
            "Should have detected at least one failure");
    }

    /**
     * Test 10: Verify integration with DefaultParallelBalancer.
     *
     * <p>Validates CRITICAL 4 fix: DefaultParallelBalancer integrates with
     * InFlightOperationTracker to respect pause/resume operations.
     */
    @Test
    void testIntegrationWithDefaultParallelBalancer() throws Exception {
        // Given: Shared tracker and real balancer
        var sharedTracker = new InFlightOperationTracker();
        var balancer = new DefaultParallelBalancer<MortonKey, UUIDEntityID, byte[]>(
            BalanceConfiguration.defaultConfig(),
            sharedTracker
        );

        // Create test distributed forest
        var testForest = createTestDistributedForest();

        // When: Start a balance operation in background
        var balanceStarted = new CountDownLatch(1);
        var balanceFuture = CompletableFuture.runAsync(() -> {
            balanceStarted.countDown();
            balancer.balance(testForest);
        });

        // Wait for balance to start
        assertTrue(balanceStarted.await(1, TimeUnit.SECONDS), "Balance should start");
        Thread.sleep(50);  // Let balance get into operation

        // Then: Verify balancer is not paused initially
        assertFalse(balancer.isPaused(), "Balancer should not be paused initially");

        // When: Trigger pause (mimics recovery mode)
        sharedTracker.pauseAndWait(2, TimeUnit.SECONDS);

        // Then: Verify balancer shows paused
        assertTrue(balancer.isPaused(), "Balancer should be paused");

        // Wait for balance to complete
        balanceFuture.get(5, TimeUnit.SECONDS);

        // When: Try to start new balance while paused
        var result = balancer.balance(testForest);

        // Then: Balance should be skipped
        assertTrue(result.successful(), "Skipped balance should report success");
        assertEquals(0, result.refinementsApplied(),
            "Skipped balance should have 0 refinements");

        // When: Resume operations
        sharedTracker.resume();

        // Then: Balancer should not be paused
        assertFalse(balancer.isPaused(), "Balancer should not be paused after resume");

        // Verify balance can run again
        // It runs, and says so: three partitions and no refinement exchange is a failure, where a skipped balance
        // is a success. (It used to report success here without comparing anything across a partition boundary.)
        var result2 = balancer.balance(testForest);
        assertFalse(result2.successful(), "a balance that runs after resume is not a skipped one");
        assertTrue(result2.message().contains("no refinement exchange is configured"), result2.message());
    }
}
