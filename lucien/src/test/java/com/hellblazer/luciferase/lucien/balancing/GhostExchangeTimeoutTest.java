/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 2 of a balance waits no longer than {@link BalanceConfiguration#timeoutPerRound()} for the ghost exchange,
 * and a balance whose exchange did not complete is not reported as one.
 * <p>
 * The {@code @Timeout} is a hang guard, not a speed bound.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GhostExchangeTimeoutTest {

    private static final BalanceConfiguration CONFIG = BalanceConfiguration.defaultConfig()
                                                                           .withTimeoutPerRound(Duration.ofMillis(100))
                                                                           .withMaxRounds(3);

    private final List<CompletableFuture<Void>> flushes = new ArrayList<>();

    @Test
    void aBalanceWhoseGhostExchangeNeverCompletesReportsFailure() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG);

        var result = balancer.balance(distributed(manager(flush -> false)));

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("ghost exchange") && result.message().contains("[1]"), result.message());
        assertEquals(1, result.finalMetrics().resyncsUnanswered());
        assertEquals(1, flushes.size());
        assertTrue(flushes.getFirst().isCancelled(), "the unanswered flush is cancelled");
    }

    @Test
    void theGhostExchangeReportsItsOutcome() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG);

        var outcome = balancer.exchangeGhosts(manager(flush -> false));

        assertEquals(List.of(1), outcome.timedOut());
        assertEquals(1, balancer.getMetrics().resyncsUnanswered());
    }

    /** The wait is the round's, whatever the ghost manager's own sync timeout allows. */
    @Test
    void theGhostExchangeWaitsNoLongerThanARound() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG);
        var manager = manager(flush -> false);
        manager.setSyncTimeout(Duration.ofDays(1));

        var outcome = balancer.exchangeGhosts(manager);

        assertEquals(List.of(1), outcome.timedOut());
    }

    @Test
    void theRefinementPhaseRetriesAGhostExchangeThatTimedOut() {
        var balancer = refining();

        var result = balancer.balance(distributed(manager(flush -> flush > 1)));

        assertTrue(result.successful(), result.message());
        assertEquals(2, flushes.size(), "the exchange and its retry");
        assertEquals(2, result.finalMetrics().roundCount(), "the round that resyncs is not the one that converges");
    }

    @Test
    void aBalanceWhoseGhostExchangeNeverRecoversReportsFailure() {
        var balancer = refining();

        var result = balancer.balance(distributed(manager(flush -> false)));

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("ghost resync to rank(s) [1]"), result.message());
        assertEquals(3, result.finalMetrics().resyncsUnanswered(), "one in each refinement round");
    }

    private DefaultParallelBalancer<MortonKey, LongEntityID, String> refining() {
        return new DefaultParallelBalancer<>(CONFIG) {
            @Override
            RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(PartitionRegistry registry) {
                return (rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(
                RefinementResponse.empty());
            }
        };
    }

    /**
     * A ghost manager of rank 0 with rank 1 as its only peer.
     *
     * @param answered whether the flush of that number, from 1, completes
     */
    private DistributedGhostManager<MortonKey, LongEntityID, String> manager(IntPredicate answered) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        var manager = new DistributedGhostManager<>(octree, new GhostChannel<MortonKey, LongEntityID, String>() {
            @Override
            public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> element) {
            }

            @Override
            public CompletableFuture<Void> flushToTarget(int targetRank) {
                var flush = answered.test(flushes.size() + 1) ? CompletableFuture.<Void>completedFuture(null)
                                                              : new CompletableFuture<Void>();
                flushes.add(flush);
                return flush;
            }

            @Override
            public int getTotalPendingCount() {
                return 0;
            }

            @Override
            public void clear() {
            }

            @Override
            public int getCurrentRank() {
                return 0;
            }

            @Override
            public long getTreeId() {
                return 0;
            }

            @Override
            public GhostType getGhostType() {
                return GhostType.FACES;
            }
        }, detector);
        manager.addKnownProcess(1);
        return manager;
    }

    private static ParallelBalancer.DistributedForest<MortonKey, LongEntityID, String> distributed(
    DistributedGhostManager<MortonKey, LongEntityID, String> manager) {
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var registry = new ParallelBalancer.PartitionRegistry() {
            @Override
            public int getCurrentPartitionId() {
                return 0;
            }

            @Override
            public int getPartitionCount() {
                return 2;
            }

            @Override
            public void barrier(int round) {
            }

            @Override
            public void requestRefinement(Object elementKey) {
            }

            @Override
            public int getPendingRefinements() {
                return 0;
            }
        };
        return new ParallelBalancer.DistributedForest<>() {
            @Override
            public Forest<MortonKey, LongEntityID, String> getLocalForest() {
                return forest;
            }

            @Override
            public DistributedGhostManager<MortonKey, LongEntityID, String> getGhostManager() {
                return manager;
            }

            @Override
            public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
                return registry;
            }
        };
    }
}
