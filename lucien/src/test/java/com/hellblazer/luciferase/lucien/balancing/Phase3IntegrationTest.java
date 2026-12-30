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

import com.hellblazer.luciferase.lucien.balancing.fault.Phase44ForestIntegrationFixture;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * Phase 3 Integration Tests - End-to-End Cross-Partition Balance Protocol.
 *
 * <p>Updated for Inc3-C4: uses MockRefinementExchange (domain interface) instead of
 * MockBalanceCoordinatorClient. Sent-request captures are domain RefinementRequest records;
 * assertions use record accessors instead of proto getters.
 *
 * @author hal.hildebrand
 */
public class Phase3IntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(Phase3IntegrationTest.class);

    private Phase44ForestIntegrationFixture fixture;
    private BalanceConfiguration config;

    @BeforeEach
    public void setUp() {
        fixture = new Phase44ForestIntegrationFixture();
        config = BalanceConfiguration.defaultConfig();
    }

    /**
     * SCENARIO 1: Two-Partition Single Round Convergence.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void testTwoPartitionSingleRound_ConvergesQuickly() {
        log.info("=== SCENARIO 1: Two-Partition Single Round Convergence ===");

        var distributedForest = fixture.createForest(0, 2);
        fixture.syncGhostLayer();

        var forest = fixture.getForest();
        var ghostLayer = fixture.getGhostLayer();
        // local level 13 beside a level-16 ghost of rank 1: two splits of the local cell balance it
        var violation = fixture.addViolation(1, 0, (byte) 13, (byte) 16);
        assertThat(fixture.findCurrentViolations()).extracting(v -> v.localKey()).containsExactly(violation.localKey());

        var exchange = new MockRefinementExchange();
        var registry = new MockPartitionRegistry(2);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(exchange, registry, config);

        phase.setForestContext(forest, ghostLayer);

        var result = phase.execute(forest, 0, 2);

        assertThat(result.successful())
            .as("Phase 3 should complete successfully for 2 partitions")
            .isTrue();

        assertThat(result.refinementsApplied()).as("one split a round").isEqualTo(2);
        assertThat(result.finalMetrics().roundCount()).as("two splits, then a balanced round").isEqualTo(3);
        assertThat(exchange.getSentRequests()).as("the local side is the coarse one").isEmpty();
        assertThat(fixture.findCurrentViolations()).isEmpty();

        assertThat(registry.getBarrierCount())
            .as("One barrier per executed round")
            .isEqualTo(3);

        log.info("Scenario 1 PASSED: Converged in {} rounds with {} refinements",
                result.finalMetrics().roundCount(), result.refinementsApplied());
    }

    /**
     * SCENARIO 2: Four-Partition Two Rounds: a violation against each of the three other partitions, each one split deep.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testFourPartitionTwoRounds_ButterflyPattern() {
        fixture.createForest(0, 4);
        fixture.syncGhostLayer();
        var forest = fixture.getForest();
        for (int rank = 1; rank < 4; rank++) {
            fixture.addViolation(rank, rank - 1, (byte) 13, (byte) 15);
        }
        assertThat(fixture.findCurrentViolations()).extracting(v -> v.sourceRank()).containsExactlyInAnyOrder(1, 2, 3);

        var exchange = new MockRefinementExchange();
        var registry = new MockPartitionRegistry(4);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(exchange, registry, config);
        phase.setForestContext(forest, fixture.getGhostLayer());

        var result = phase.execute(forest, 0, 4);

        assertThat(result.successful()).as(result.message()).isTrue();
        assertThat(result.refinementsApplied()).as("one split a violation").isEqualTo(3);
        assertThat(result.finalMetrics().roundCount()).as("the splits, then a balanced round").isEqualTo(2);
        assertThat(registry.getBarrierCount()).as("One barrier per executed round").isEqualTo(2);
        assertThat(exchange.getSentRequests()).as("the local side is the coarse one").isEmpty();
        assertThat(fixture.findCurrentViolations()).isEmpty();
    }

    /**
     * SCENARIO 3: Asymmetric Violations Partial Recovery.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void testAsymmetricViolations_PartialRecovery() {
        log.info("=== SCENARIO 3: Asymmetric Violations Partial Recovery ===");

        var distributedForest = fixture.createForest(0, 4);
        fixture.syncGhostLayer();

        var forest = fixture.getForest();
        var ghostLayer = fixture.getGhostLayer();

        // two splits for rank 1's ghost, three for rank 3's
        fixture.addViolation(1, 0, (byte) 13, (byte) 16);
        fixture.addViolation(3, 1, (byte) 13, (byte) 17);
        assertThat(fixture.findCurrentViolations()).hasSize(2);

        var exchange = new MockRefinementExchange();
        var registry = new MockPartitionRegistry(4);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(exchange, registry, config);

        phase.setForestContext(forest, ghostLayer);

        var result = phase.execute(forest, 0, 4);

        assertThat(result.successful())
            .as("Phase 3 should complete successfully even with asymmetric violations")
            .isTrue();

        assertThat(result.refinementsApplied()).isEqualTo(5);
        assertThat(result.finalMetrics().roundCount()).as("three splits deep, then a balanced round").isEqualTo(4);
        assertThat(fixture.findCurrentViolations()).isEmpty();
        assertThat(ghostLayer.getNumGhostElements()).as("the two ghosts stay").isEqualTo(2);

        log.info("Scenario 3 PASSED: Asymmetric violations handled in {} rounds",
                result.finalMetrics().roundCount());
    }

    /**
     * SCENARIO 4: Partition Failure Graceful Degradation. Rank 2's cell is the coarse side of one violation, and it does
     * not answer; rank 1's ghost is finer than a local cell. The local side is still refined, and the balance says which
     * rank it could not reach instead of claiming to have converged.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testPartitionFailure_GracefulDegradation() {
        fixture.createForest(0, 3);
        fixture.syncGhostLayer();
        var forest = fixture.getForest();
        var local = fixture.addViolation(1, 0, (byte) 13, (byte) 16);
        var remote = fixture.addViolation(2, 1, (byte) 16, (byte) 13);
        assertThat(fixture.findCurrentViolations()).hasSize(2);

        var exchange = new MockRefinementExchange();
        exchange.setPartitionFailed(2, true); // Partition 2 is failed
        var registry = new MockPartitionRegistry(3);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(exchange, registry, config);
        phase.setForestContext(forest, fixture.getGhostLayer());

        var result = phase.execute(forest, 0, 3);

        assertThat(result.successful()).isFalse();
        assertThat(result.message()).contains("request(s) to rank(s) [2] failed");
        assertThat(result.finalMetrics().requestsUnanswered()).as("asked every round").isEqualTo(config.maxRounds());
        assertThat(exchange.getRequestCount()).isEqualTo(config.maxRounds());
        assertThat(result.refinementsApplied()).as("the violation that needs nobody else is resolved").isEqualTo(2);
        assertThat(fixture.findCurrentViolations()).extracting(v -> v.localKey())
                                                   .containsExactly(remote.localKey())
                                                   .doesNotContain(local.localKey());
    }

    /**
     * SCENARIO 5: Large Forest Scaling (8 Partitions, O(log 8) = 3 Rounds).
     */
    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    public void testLargeForestScaling_8Partitions_3Rounds() {
        log.info("=== SCENARIO 5: Large Forest Scaling (8 Partitions, O(log 8) = 3) ===");

        var distributedForest = fixture.createForest(0, 8);
        fixture.syncGhostLayer();

        var forest = fixture.getForest();
        var ghostLayer = fixture.getGhostLayer();
        // a violation against each of the seven other partitions, two splits deep
        for (int rank = 1; rank < 8; rank++) {
            fixture.addViolation(rank, rank - 1, (byte) 13, (byte) 16);
        }
        assertThat(fixture.findCurrentViolations()).hasSize(7);

        var exchange = new MockRefinementExchange();
        var registry = new MockPartitionRegistry(8);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(exchange, registry, config);

        phase.setForestContext(forest, ghostLayer);

        var result = phase.execute(forest, 0, 8);

        assertThat(result.successful())
            .as("Phase 3 should complete successfully for 8 partitions")
            .isTrue();

        // The round count follows the depth of the violations (two splits, then a balanced round), not the seven of them
        assertThat(result.finalMetrics().roundCount()).isEqualTo(3);
        assertThat(result.refinementsApplied()).isEqualTo(14);
        assertThat(exchange.getSentRequests()).isEmpty();
        assertThat(fixture.findCurrentViolations()).isEmpty();

        assertThat(registry.getBarrierCount())
            .as("Exactly one barrier per executed round")
            .isEqualTo(result.finalMetrics().roundCount());

        log.info("Scenario 5 PASSED: 8 partitions converged in {} rounds", result.finalMetrics().roundCount());
    }

    /**
     * SCENARIO 5, its wall-clock bounds.
     */
    @Test
    @Tag("performance")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testLargeForestScaling_8Partitions_WithinTimeBounds() {
        fixture.createForest(0, 8);
        fixture.syncGhostLayer();
        var forest = fixture.getForest();
        for (int rank = 1; rank < 8; rank++) {
            fixture.addViolation(rank, rank - 1, (byte) 13, (byte) 16);
        }
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(new MockRefinementExchange(), new MockPartitionRegistry(8),
                                                            config);
        phase.setForestContext(forest, fixture.getGhostLayer());

        var startTime = System.nanoTime();
        var result = phase.execute(forest, 0, 8);
        var elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);

        assertThat(elapsed)
            .as("Total execution time should be reasonable (<15s)")
            .isLessThan(15000L);
        assertThat(result.finalMetrics().averageRoundTime().toMillis())
            .as("Average round time should be reasonable (<5s)")
            .isLessThan(5000L);
    }

    /**
     * SCENARIO 6: End-to-End Correctness Full Phase 3 Protocol.
     */
    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    public void testEndToEndCorrectness_FullPhase3Protocol() {
        log.info("=== SCENARIO 6: End-to-End Correctness Full Phase 3 Protocol ===");

        var distributedForest = fixture.createForest(0, 4);
        fixture.syncGhostLayer();

        var forest = fixture.getForest();
        var ghostLayer = fixture.getGhostLayer();

        var exchange = new MockRefinementExchange();
        var registry = new MockPartitionRegistry(4);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(exchange, registry, config);

        phase.setForestContext(forest, ghostLayer);

        // STEP 1: Identify violations before execution
        var violation = fixture.addViolation(2, 0, (byte) 13, (byte) 16);
        var initialViolations = fixture.findCurrentViolations();
        assertThat(initialViolations).extracting(v -> v.localKey()).containsExactly(violation.localKey());
        assertThat(initialViolations.get(0).sourceRank()).isEqualTo(2);
        assertThat(initialViolations.get(0).levelDifference()).isEqualTo(3);

        // STEP 2: Execute complete Phase 3 workflow
        var result = phase.execute(forest, 0, 4);

        // STEP 3: Verify end-to-end correctness
        assertThat(result.successful())
            .as("Phase 3 workflow should complete successfully")
            .isTrue();

        // Luciferase-uhsn: data-driven convergence within [1, maxRounds], not a fixed ceil(log2 4)=2.
        assertThat(result.finalMetrics().roundCount())
            .as("Data-driven convergence within [1, maxRounds]")
            .isBetween(1, config.maxRounds());

        // STEP 4/5: the local side is the coarse one, so it is split here and nothing is asked of rank 2
        var sentRequests = exchange.getSentRequests();
        assertThat(sentRequests).isEmpty();
        assertThat(result.refinementsApplied()).isEqualTo(2);

        // STEP 6: Verify synchronization — one barrier per executed round (data-driven convergence).
        assertThat(registry.getBarrierCount())
            .as("Exactly one barrier per executed round")
            .isEqualTo(result.finalMetrics().roundCount());

        // STEP 7: Verify metrics collection
        var metrics = result.finalMetrics();
        assertThat(metrics.totalTime().toNanos())
            .as("Should track total execution time")
            .isGreaterThan(0L);

        assertThat(metrics.averageRoundTime().toNanos())
            .as("Should track average round time")
            .isGreaterThan(0L);

        assertThat(metrics.maxRoundTime().toNanos())
            .as("Should track max round time")
            .isGreaterThan(0L);

        // STEP 8/9: the ghost stays and nothing violates against it
        assertThat(ghostLayer.getNumGhostElements()).isEqualTo(1);
        assertThat(fixture.findCurrentViolations()).isEmpty();

        log.info("Scenario 6 PASSED: Full Phase 3 protocol executed successfully");
        log.info("  - Rounds: {}", result.finalMetrics().roundCount());
        log.info("  - Refinements: {}", result.refinementsApplied());
        log.info("  - Requests sent: {}", sentRequests.size());
        log.info("  - Barriers: {}", registry.getBarrierCount());
        log.info("  - Total time: {}ms", metrics.totalTime().toMillis());
        log.info("  - Avg round time: {}ms", metrics.averageRoundTime().toMillis());
    }

    /**
     * SCENARIO 7: a coarse ghost over a fine local cell is for the ghost's owner to refine. It is asked, with the two
     * cells, and until its ghost is finer the balance reports that it did not converge.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testGhostCoarser_AsksTheOwnerAndReportsNoConvergence() {
        fixture.createForest(0, 4);
        fixture.syncGhostLayer();
        var violation = fixture.addViolation(1, 0, (byte) 16, (byte) 13);

        var exchange = new MockRefinementExchange();
        // The owner has not refined: what it answers it holds in the asked cells is still the coarse ghost
        exchange.mockResponses.put(1, new RefinementResponse<>(0, 1, 0L, 1,
                                                               fixture.getGhostLayer().getAllGhostElements(), false, 1L));
        var registry = new MockPartitionRegistry(4);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>(exchange, registry, config);
        phase.setForestContext(fixture.getForest(), fixture.getGhostLayer());

        var result = phase.execute(fixture.getForest(), 0, 4);

        assertThat(result.successful()).isFalse();
        assertThat(result.refinementsApplied()).isZero();
        var requests = exchange.getSentRequests();
        assertThat(requests).hasSize(config.maxRounds());
        for (int round = 1; round <= config.maxRounds(); round++) {
            var request = requests.get(round - 1);
            assertThat(request.roundNumber()).isEqualTo(round);
            assertThat(request.treeLevel()).isEqualTo(16);
            assertThat(request.boundaryKeys()).containsExactlyInAnyOrder(violation.localKey(), violation.ghostKey());
            assertThat(request.timestamp()).isGreaterThan(0L);
        }
    }

    // ========== Helper Methods ==========

    // ========== Mock Infrastructure ==========

    /**
     * Mock RefinementExchange — domain implementation replacing MockBalanceCoordinatorClient.
     * Captures sent requests as domain RefinementRequest records.
     */
    private static class MockRefinementExchange
            implements RefinementExchange<MortonKey, LongEntityID, Phase44ForestIntegrationFixture.TestEntity> {

        private final Map<Integer, RefinementResponse<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>> mockResponses = new ConcurrentHashMap<>();
        private final List<RefinementRequest<MortonKey>> sentRequests =
            Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger requestCount = new AtomicInteger(0);
        private final Set<Integer> failedPartitions = ConcurrentHashMap.newKeySet();
        private volatile boolean alwaysNeedsRefinement = false;

        @Override
        public CompletableFuture<RefinementResponse<MortonKey, LongEntityID,
                Phase44ForestIntegrationFixture.TestEntity>> requestRefinementAsync(
                int targetRank, long treeId, int roundNumber, int treeLevel,
                List<MortonKey> boundaryKeys) {

            requestCount.incrementAndGet();

            // Simulate failed partition — complete exceptionally so the .exceptionally handler
            // in sendRequestsParallel maps it to RefinementResponse.empty()
            if (failedPartitions.contains(targetRank)) {
                var failedFuture =
                    new CompletableFuture<RefinementResponse<MortonKey, LongEntityID,
                            Phase44ForestIntegrationFixture.TestEntity>>();
                failedFuture.completeExceptionally(
                    new RuntimeException("Partition " + targetRank + " is failed"));
                return failedFuture;
            }

            // Capture the domain request
            var request = new RefinementRequest<>(0, treeId, roundNumber, treeLevel,
                                                   boundaryKeys, System.currentTimeMillis());
            sentRequests.add(request);

            var response = mockResponses.getOrDefault(targetRank,
                createDefaultResponse(targetRank, roundNumber));

            return CompletableFuture.completedFuture(response);
        }

        public void setPartitionFailed(int rank, boolean failed) {
            if (failed) failedPartitions.add(rank);
            else failedPartitions.remove(rank);
        }

        public void setAlwaysNeedsRefinement(boolean alwaysNeedsRefinement) {
            this.alwaysNeedsRefinement = alwaysNeedsRefinement;
        }

        public int getRequestCount() { return requestCount.get(); }

        public List<RefinementRequest<MortonKey>> getSentRequests() {
            return new ArrayList<>(sentRequests);
        }

        private RefinementResponse<MortonKey, LongEntityID, Phase44ForestIntegrationFixture.TestEntity>
        createDefaultResponse(int responderRank, int roundNumber) {
            return new RefinementResponse<>(0, responderRank, 0L, roundNumber,
                                            List.of(), alwaysNeedsRefinement, System.currentTimeMillis());
        }
    }

    private static class MockPartitionRegistry implements ParallelBalancer.PartitionRegistry {
        private final int partitionCount;
        private final AtomicInteger barrierCount = new AtomicInteger(0);
        private final AtomicInteger refinementRequests = new AtomicInteger(0);

        public MockPartitionRegistry(int partitionCount) {
            this.partitionCount = partitionCount;
        }

        @Override
        public int getCurrentPartitionId() { return 0; }

        @Override
        public int getPartitionCount() { return partitionCount; }

        @Override
        public void barrier(int round) throws InterruptedException {
            barrierCount.incrementAndGet();
            Thread.sleep(10);
        }

        @Override
        public void requestRefinement(Object elementKey) {
            refinementRequests.incrementAndGet();
        }

        @Override
        public int getPendingRefinements() { return refinementRequests.get(); }

        public int getBarrierCount() { return barrierCount.get(); }
    }
}
