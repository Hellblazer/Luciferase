/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager.SyncOutcome;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * TDD tests for ParallelBalancer interface and implementations.
 *
 * <p>These tests are written FIRST (red phase) to define the expected behavior
 * before implementation. They should FAIL initially until the implementation
 * is complete.
 *
 * @author hal.hildebrand
 */
public class ParallelBalancerTest {

    private Forest<MortonKey, LongEntityID, String> mockForest;
    private DistributedGhostManager<MortonKey, LongEntityID, String> mockGhostManager;
    private ParallelBalancer.PartitionRegistry mockRegistry;
    private ParallelBalancer<MortonKey, LongEntityID, String> balancer;

    @BeforeEach
    public void setUp() {
        // Create mock dependencies
        mockForest = new Forest<>(ForestConfig.defaultConfig());
        mockGhostManager = new MockGhostManager();
        mockRegistry = new MockPartitionRegistry();

        // Create balancer instance - TDD GREEN PHASE enabled
        balancer = new DefaultParallelBalancer<>(BalanceConfiguration.defaultConfig());
    }

    @Test
    public void testLocalBalanceWithEmptyForest() {
        // Test Phase 1: Local balance on empty forest should succeed with no refinements

        // This will fail until implementation exists
        assertNotNull(balancer, "Balancer should be created");

        var result = balancer.localBalance(mockForest);

        assertTrue(result.successful(), "Local balance should succeed on empty forest");
        assertEquals(0, result.refinementsApplied(), "No refinements needed for empty forest");
        assertTrue(result.noWorkNeeded(), "Should indicate no work was needed");
    }

    @Test
    public void testLocalBalanceNullForestThrows() {
        // Test that null forest argument throws IllegalArgumentException

        assertNotNull(balancer, "Balancer should be created");

        assertThrows(IllegalArgumentException.class,
                    () -> balancer.localBalance(null),
                    "Should throw on null forest");
    }

    @Test
    public void testExchangeGhostsCompletes() {
        // Test Phase 2: Ghost exchange should complete without error

        assertNotNull(balancer, "Balancer should be created");
        assertNotNull(mockGhostManager, "Ghost manager should be available");

        var outcome = assertDoesNotThrow(() -> balancer.exchangeGhosts(mockGhostManager),
                                         "Ghost exchange should not throw");
        assertEquals(DistributedGhostManager.SyncOutcome.COMPLETE, outcome);
    }

    @Test
    public void testExchangeGhostsNullManagerThrows() {
        // Test that null ghost manager throws IllegalArgumentException

        assertNotNull(balancer, "Balancer should be created");

        assertThrows(IllegalArgumentException.class,
                    () -> balancer.exchangeGhosts(null),
                    "Should throw on null ghost manager");
    }

    // These two asserted success over four partitions with no refinement exchange. Nothing was compared across a
    // partition boundary, so that success checked nothing; it is a failure now.

    @Test
    public void testCrossPartitionBalanceWithoutAnExchangeFails() {
        var result = balancer.crossPartitionBalance(mockRegistry);

        assertNotConfigured(result);
        assertEquals(0, result.finalMetrics().roundCount(), "no round ran");
    }

    @Test
    public void testCrossPartitionBalanceOfOnePartitionSucceeds() {
        var result = balancer.crossPartitionBalance(new MockPartitionRegistry(1));

        assertTrue(result.successful(), result.message());
    }

    private static void assertNotConfigured(BalanceResult result) {
        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("Cross-partition refinement did not run: no refinement exchange is "
                                             + "configured"), result.message());
    }

    @Test
    public void testCrossPartitionBalanceNullRegistryThrows() {
        // Test that null partition registry throws IllegalArgumentException

        assertNotNull(balancer, "Balancer should be created");

        assertThrows(IllegalArgumentException.class,
                    () -> balancer.crossPartitionBalance(null),
                    "Should throw on null partition registry");
    }

    @Test
    public void testFullBalanceCycleCompletes() {
        // Test full balance cycle executes all three phases

        assertNotNull(balancer, "Balancer should be created");

        var distributedForest = new MockDistributedForest(mockForest, mockGhostManager, mockRegistry);

        var result = balancer.balance(distributedForest);

        // Four partitions and no exchange: the first two phases run, and the third says it did not
        assertNotConfigured(result);
        assertNotNull(result.finalMetrics(), "Should have final metrics");
    }

    @Test
    public void testFullBalanceCycleOfOnePartitionSucceeds() {
        var result = balancer.balance(new MockDistributedForest(mockForest, mockGhostManager,
                                                                new MockPartitionRegistry(1)));

        assertTrue(result.successful(), result.message());
        assertTrue(result.finalMetrics().roundCount() > 0, "Should have completed rounds");
    }

    /** An exchange is not enough: a direct call has no forest whose boundary it could compare. */
    @Test
    public void testDirectCrossPartitionBalanceWithoutAForestIsNotASuccess() {
        var refining = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(
        BalanceConfiguration.defaultConfig()) {
            @Override
            RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(PartitionRegistry registry) {
                return (rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(
                RefinementResponse.empty());
            }
        };

        var two = refining.crossPartitionBalance(new MockPartitionRegistry(2));
        var one = refining.crossPartitionBalance(new MockPartitionRegistry(1));

        assertFalse(two.successful(), two.message());
        assertTrue(two.message().contains("no forest to look at"), two.message());
        assertTrue(one.successful(), one.message());
    }

    @Test
    public void testMetricsTrackRoundCount() {
        // Test that metrics correctly track the number of balancing rounds

        assertNotNull(balancer, "Balancer should be created");

        var metrics = balancer.getMetrics();
        assertNotNull(metrics, "Should have metrics");

        var initialRounds = metrics.roundCount();

        // Perform a balance operation
        balancer.crossPartitionBalance(new MockPartitionRegistry(1));

        var finalRounds = metrics.roundCount();
        assertTrue(finalRounds > initialRounds, "Round count should increase after balancing");
    }

    @Test
    public void testMetricsTrackTiming() {
        // Test that metrics track timing information per round

        assertNotNull(balancer, "Balancer should be created");

        var metrics = balancer.getMetrics();

        // Perform a balance operation
        balancer.crossPartitionBalance(new MockPartitionRegistry(1));

        var snapshot = metrics.snapshot();
        assertTrue(snapshot.totalTime().toNanos() > 0, "Should have non-zero total time");
        assertTrue(snapshot.averageRoundTime().toNanos() > 0, "Should have non-zero average time");
        assertTrue(snapshot.minRoundTime().toNanos() > 0, "Should have non-zero min time");
        assertTrue(snapshot.maxRoundTime().toNanos() > 0, "Should have non-zero max time");
    }

    @Test
    public void testMetricsTrackRefinements() {
        // Test that metrics track refinement requests and applications

        assertNotNull(balancer, "Balancer should be created");

        var metrics = balancer.getMetrics();

        // One partition has no other to ask and no boundary to refine at
        var result = balancer.crossPartitionBalance(new MockPartitionRegistry(1));

        assertTrue(result.successful(), result.message());
        var snapshot = result.finalMetrics();
        assertEquals(0, snapshot.refinementsRequested(), "nothing was requested");
        assertEquals(0, snapshot.refinementsApplied(), "nothing was applied");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void testConfigurationMaxRoundsRespected() {
        // Test that balancing respects max rounds configuration

        var config = BalanceConfiguration.defaultConfig().withMaxRounds(3);

        // Create balancer with limited rounds - THIS WILL FAIL until implementation exists
        // var balancer = new DefaultParallelBalancer<>(config);

        assertNotNull(balancer, "Balancer should be created");

        var result = balancer.crossPartitionBalance(new MockPartitionRegistry(1));

        assertTrue(result.finalMetrics().roundCount() <= 3,
                  "Should not exceed max rounds (3)");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void testConfigurationTimeoutPerRound() {
        // Test that rounds respect timeout configuration

        var config = BalanceConfiguration.defaultConfig()
                                        .withTimeoutPerRound(Duration.ofMillis(100));

        // Create balancer with short timeout
        // var balancer = new DefaultParallelBalancer<>(config);

        assertNotNull(balancer, "Balancer should be created");

        var result = balancer.crossPartitionBalance(new MockPartitionRegistry(1));

        // Each round should complete within timeout
        var snapshot = result.finalMetrics();
        if (snapshot.roundCount() > 0) {
            assertTrue(snapshot.maxRoundTime().toMillis() <= 150,
                      "Round time should respect timeout (with 50% tolerance)");
        }
    }

    @Test
    public void testTwoToOneInvariantMaintained() {
        // Test that balancing maintains 2:1 balance invariant (max height difference = 1)

        assertNotNull(balancer, "Balancer should be created");

        // Create forest with imbalanced trees
        // TODO: Add trees with different heights once implementation exists

        var result = balancer.localBalance(mockForest);

        // After balancing, verify 2:1 invariant holds
        // This requires querying tree heights across boundaries
        // TODO: Implement invariant check once Forest supports height queries

        assertTrue(result.successful(), "Should maintain 2:1 invariant");
    }

    @Test
    public void testConcurrentBalanceOperations() throws InterruptedException {
        // Test thread safety under concurrent balance attempts

        assertNotNull(balancer, "Balancer should be created");

        var threadCount = 4;
        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(threadCount);
        var successCount = new AtomicInteger(0);

        // Submit concurrent balance operations
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    var result = balancer.crossPartitionBalance(new MockPartitionRegistry(1));
                    if (result.successful()) {
                        successCount.incrementAndGet();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        // Wait for completion
        assertTrue(latch.await(30, TimeUnit.SECONDS), "All threads should complete");

        // At least some operations should succeed
        assertTrue(successCount.get() > 0, "At least one balance operation should succeed");

        executor.shutdown();
    }

    // Mock implementations for testing

    private static class MockPartitionRegistry implements ParallelBalancer.PartitionRegistry {
        private final AtomicInteger refinementRequests = new AtomicInteger(0);
        private final int           partitions;

        MockPartitionRegistry() {
            this(4);
        }

        MockPartitionRegistry(int partitions) {
            this.partitions = partitions;
        }

        @Override
        public int getCurrentPartitionId() {
            return 0;
        }

        @Override
        public int getPartitionCount() {
            return partitions;
        }

        @Override
        public void barrier(int round) throws InterruptedException {
            // Simulate barrier synchronization with small delay
            Thread.sleep(10);
        }

        @Override
        public void requestRefinement(Object elementKey) {
            refinementRequests.incrementAndGet();
        }

        @Override
        public int getPendingRefinements() {
            return refinementRequests.get();
        }
    }

    private static class MockGhostManager extends DistributedGhostManager<MortonKey, LongEntityID, String> {

        public MockGhostManager() {
            super(createMockSpatialIndex(), createMockGhostChannel(), createMockGhostBoundaryDetector());
        }

        private static com.hellblazer.luciferase.lucien.octree.Octree<LongEntityID, String> createMockSpatialIndex() {
            return new com.hellblazer.luciferase.lucien.octree.Octree<>(
                new com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator()
            );
        }

        @SuppressWarnings("unchecked")
        private static com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel<MortonKey, LongEntityID, String> createMockGhostChannel() {
            // De-grpc'd (RDR-007 P1-prep): mock the GhostChannel interface instead of building a
            // concrete GrpcGhostChannel, so this fixture keeps its dependency when GrpcGhostChannel
            // moves to lucien-distributed. Getters stubbed to the prior concrete values
            // (rank 0, treeId 0L, GhostType.NONE) so DistributedGhostManager construction is identical.
            var channel = (com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel<MortonKey, LongEntityID, String>)
                mock(com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel.class);
            when(channel.getCurrentRank()).thenReturn(0);
            when(channel.getTreeId()).thenReturn(0L);
            when(channel.getGhostType()).thenReturn(com.hellblazer.luciferase.lucien.forest.ghost.GhostType.NONE);
            // DistributedGhostManager.createDistributedGhostLayer() calls flushToTarget(...).join()
            // unconditionally; stub it so the mock channel does not NPE on a null future.
            when(channel.flushToTarget(org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(java.util.concurrent.CompletableFuture.<Void>completedFuture(null));
            when(channel.getTotalPendingCount()).thenReturn(0);
            return channel;
        }

        private static com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector<MortonKey, LongEntityID, String> createMockGhostBoundaryDetector() {
            // Minimal element-level stub (the forest/tree-level constructor was removed in Luciferase-1q7u);
            // this mock only needs a valid detector instance for the DistributedGhostManager stub.
            return new com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector<>(
                null, null,
                com.hellblazer.luciferase.lucien.forest.ghost.GhostType.FACES,
                com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm.MINIMAL
            );
        }

        @Override
        public SyncOutcome synchronizeWithAllProcesses(java.time.Duration timeout) {
            // Mock implementation - no-op for testing
            return SyncOutcome.COMPLETE;
        }
    }

    private static class MockDistributedForest<Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>,
                                                ID extends com.hellblazer.luciferase.lucien.entity.EntityID,
                                                Content>
        implements ParallelBalancer.DistributedForest<Key, ID, Content> {

        private final Forest<Key, ID, Content> localForest;
        private final DistributedGhostManager<Key, ID, Content> ghostManager;
        private final ParallelBalancer.PartitionRegistry registry;

        public MockDistributedForest(Forest<Key, ID, Content> localForest,
                                    DistributedGhostManager<Key, ID, Content> ghostManager,
                                    ParallelBalancer.PartitionRegistry registry) {
            this.localForest = localForest;
            this.ghostManager = ghostManager;
            this.registry = registry;
        }

        @Override
        public Forest<Key, ID, Content> getLocalForest() {
            return localForest;
        }

        @Override
        public DistributedGhostManager<Key, ID, Content> getGhostManager() {
            return ghostManager;
        }

        @Override
        public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
            return registry;
        }
    }
}
