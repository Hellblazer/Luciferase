/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.balancing.fault.InFlightOperationTracker;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.TreeNode;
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

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
                                                                           .withMaxRounds(3)
                                                                           // the barrier's wait is not the subject
                                                                           .withEndOfRoundFactor(10_000);

    private final List<CompletableFuture<Void>> flushes = new ArrayList<>();

    @Test
    void aBalanceWhoseGhostExchangeNeverCompletesReportsFailure() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG);

        var result = balancer.balance(distributed(manager(flush -> false)));

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("ghost exchange") && result.message().contains("[1]"), result.message());
        // both reasons: two partitions and no refinement exchange is a failure of its own
        assertTrue(result.message().contains("no refinement exchange is configured"), result.message());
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

    @Test
    void anInterruptedGhostExchangeEndsTheBalanceBeforeTheRefinement() {
        var balancer = refining();
        var manager = manager(flush -> {
            Thread.currentThread().interrupt();
            return false;
        });

        var result = balancer.balance(distributed(manager));

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertFalse(result.successful(), result.message());
        assertEquals("Interrupted during ghost exchange", result.message());
        assertEquals(1, flushes.size(), "no refinement round ran the exchange again");
        assertTrue(manager.isSyncOwed());
    }

    /** A balance run while another is between its ghost exchange and its refinement. */
    @Test
    void aBalanceRunningBesideAnotherKeepsWhatItsOwnExchangeOwes() {
        var other = distributed(manager(new ArrayList<>(), flush -> true));
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG) {
            private boolean running;

            @Override
            RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(PartitionRegistry registry) {
                if (!running) {
                    running = true;
                    var beside = CompletableFuture.supplyAsync(() -> balance(other));
                    assertTrue(beside.join().successful());
                }
                return answering();
            }
        };

        var result = balancer.balance(distributed(manager(flush -> flush > 1)));

        assertTrue(result.successful(), result.message());
        assertEquals(2, flushes.size(), "the exchange and the refinement's retry of it");
    }

    @Test
    void theBalancersMetricsCarryWhatTheRefinementCounted() {
        var balancer = refining();

        var result = balancer.balance(distributed(manager(flush -> false)));

        var metrics = balancer.getMetrics();
        assertEquals(result.finalMetrics().roundCount(), metrics.roundCount());
        assertEquals(4, metrics.resyncsUnanswered(), "one in the ghost exchange and one in each refinement round");
    }

    /** The balancer's own checker: a fine local element beside a ghost two levels coarser, which its owner refines. */
    @Test
    void theBalancersMetricsCarryTheRequestsNobodyAnswered() {
        var config = CONFIG.withTimeoutPerRound(Duration.ofMillis(200)).withMaxRounds(1);
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(config) {
            @Override
            RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(PartitionRegistry registry) {
                return (rank, treeId, round, level, keys) -> new CompletableFuture<>();
            }
        };
        var manager = manager(flush -> true);
        manager.getGhostLayer()
               .addGhostElement(new GhostElement<>(new MortonKey(0L, (byte) 4), new LongEntityID(7), "coarse",
                                                   new Point3f(1, 1, 1), 1, 0L));
        var distributed = distributed(manager);
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        float beside = Constants.lengthAtLevel((byte) 4) + 50;
        octree.insert(new Point3f(beside, 50, 50), (byte) 6, "fine");
        distributed.getLocalForest().addTree(octree);

        var result = balancer.balance(distributed);

        assertEquals(1, result.finalMetrics().requestsUnanswered(), result.message());
        assertEquals(1, balancer.getMetrics().requestsUnanswered());
    }

    @Test
    void theNumbersGivenToTheBarrierDifferBetweenTheBalancesOfOneBalancer() {
        var balancer = refining();
        var numbers = new ArrayList<Integer>();
        var forest = distributed(manager(flush -> true), numbers);

        assertTrue(balancer.balance(forest).successful());
        balancer.pauseCrossPartitionBalance();
        balancer.balance(forest); // counted, although it does nothing
        balancer.resumeCrossPartitionBalance();
        assertTrue(balancer.balance(forest).successful());

        assertEquals(List.of(1, 2 * CONFIG.maxRounds() + 1), numbers);
    }

    /**
     * A round that subdivided and could not run the re-synchronization owes it: the balancer passes that on to the
     * ghost manager, which was never asked to send and cannot know.
     */
    @Test
    void theGhostManagerIsToldOfAResyncTheRefinementCouldNotRun() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        var manager = new DistributedGhostManager<MortonKey, LongEntityID, String>(
        octree, channel(flushes, flush -> true), detector) {
            @Override
            public SyncOutcome updateDistributedGhostLayer(Duration timeout) {
                throw new IllegalStateException("the ghost layer could not be rebuilt");
            }
        };
        manager.addKnownProcess(1);
        // a coarse local cell, and beside it a ghost two levels finer: this partition has to subdivide
        byte level = 10;
        int cell = Constants.lengthAtLevel(level);
        int split = Constants.lengthAtLevel((byte) (level + 1));
        octree.insert(new Point3f(cell + 100, cell + 100, cell + 100), level, "a");
        octree.insert(new Point3f(cell + split + 100, cell + 100, cell + 100), level, "b");
        var beside = new Point3f(2 * cell + 10, cell + 100, cell + 100);
        byte fine = (byte) (level + 2);
        manager.getGhostLayer()
               .addGhostElement(new GhostElement<>(new MortonKey(Constants.calculateMortonIndex(beside, fine), fine),
                                                   new LongEntityID(7), "fine", beside, 1, 0L));
        var distributed = distributed(manager);
        distributed.getLocalForest().addTree(octree);

        var result = refining().balance(distributed);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("ghost resync could not run"), result.message());
        assertTrue(result.refinementsApplied() > 0, "the round subdivided: " + result.message());
        assertTrue(manager.isSyncOwed());
    }

    /** Phase 1 has modified the trees by the time the balance finds that it cannot refine across the partitions. */
    @Test
    void aRefinementThatDidNotRunStillReportsWhatTheLocalPhaseRefined() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG) {
            @Override
            public BalanceResult localBalance(Forest<MortonKey, LongEntityID, String> forest) {
                return BalanceResult.success(getMetrics().snapshot(), 3);
            }
        };

        var exchanged = balancer.balance(distributed(manager(flush -> true)));
        var incomplete = balancer.balance(distributed(manager(new ArrayList<>(), flush -> false)));

        assertFalse(exchanged.successful(), exchanged.message());
        assertEquals(3, exchanged.refinementsApplied(), exchanged.message());
        assertFalse(incomplete.successful(), incomplete.message());
        assertTrue(incomplete.message().contains("ghost exchange was incomplete"), incomplete.message());
        assertEquals(3, incomplete.refinementsApplied(), incomplete.message());
    }

    /** A balance that ends in an exception has still refined what its local phase refined. */
    @Test
    void aBalanceThatThrowsStillReportsWhatTheLocalPhaseRefined() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG) {
            @Override
            public BalanceResult localBalance(Forest<MortonKey, LongEntityID, String> forest) {
                return BalanceResult.success(getMetrics().snapshot(), 3);
            }
        };
        var forest = distributed(manager(flush -> true));

        var result = balancer.balance(new ParallelBalancer.DistributedForest<>() {
            @Override
            public Forest<MortonKey, LongEntityID, String> getLocalForest() {
                return forest.getLocalForest();
            }

            @Override
            public DistributedGhostManager<MortonKey, LongEntityID, String> getGhostManager() {
                return forest.getGhostManager();
            }

            @Override
            public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
                throw new IllegalStateException("no registry");
            }
        });

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("no registry"), result.message());
        assertEquals(3, result.refinementsApplied(), result.message());
    }

    /** The refinements of the balancer's earlier balances are not those of one that threw before refining. */
    @Test
    void aBalanceThatThrowsBeforeItRefinesReportsNoEarlierRefinements() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG);
        balancer.getMetrics().recordRefinementApplied();       // as an earlier balance leaves the metrics
        var forest = distributed(manager(flush -> true));

        var result = balancer.balance(new ParallelBalancer.DistributedForest<>() {
            @Override
            public Forest<MortonKey, LongEntityID, String> getLocalForest() {
                throw new IllegalStateException("no forest");
            }

            @Override
            public DistributedGhostManager<MortonKey, LongEntityID, String> getGhostManager() {
                return forest.getGhostManager();
            }

            @Override
            public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
                return forest.getPartitionRegistry();
            }
        });

        assertFalse(result.successful(), result.message());
        assertEquals(0, result.refinementsApplied(), result.message());
    }

    /** A local phase that fails at its first tree refined nothing, whatever earlier balances had. */
    @Test
    void aFailedLocalPhaseReportsNoEarlierRefinements() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG);
        balancer.getMetrics().recordRefinementApplied();       // as earlier balances leave the metrics
        balancer.getMetrics().recordRefinementApplied();

        var result = balancer.balance(distributing(failingAfter(List.of())));

        assertFalse(result.successful(), result.message());
        assertEquals("Local balance failed", result.message());
        assertEquals(0, result.refinementsApplied(), result.message());
    }

    /** What the local phase had refined when it failed is what the call reports. */
    @Test
    void aFailedLocalPhaseReportsWhatItHadRefined() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG);
        balancer.getMetrics().recordRefinementApplied();       // as earlier balances leave the metrics
        balancer.getMetrics().recordRefinementApplied();
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 2, (byte) 21);
        octree.enableBulkLoading();                            // leaves a cell for the balance to split
        for (var i = 0; i < 12; i++) {
            octree.insert(new Point3f(1000 + 40 * i, 500 + 20 * i, 100 + i), (byte) 10, "held");
        }
        var trees = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var tree = trees.getTree(trees.addTree(octree));

        var result = balancer.balance(distributing(failingAfter(List.of(tree))));

        var refined = balancer.getMetrics().refinementsApplied() - 2;
        assertTrue(refined > 0, "the first tree was split");
        assertFalse(result.successful(), result.message());
        assertEquals(refined, result.refinementsApplied(), result.message());
    }

    /** A direct call that fails has refined nothing, whatever earlier balances had. */
    @Test
    void aDirectRefinementThatCannotRunReportsNoEarlierRefinements() {
        var balancer = refining();
        balancer.getMetrics().recordRefinementApplied();       // as earlier balances leave the metrics
        balancer.getMetrics().recordRefinementApplied();

        var result = balancer.crossPartitionBalance(distributed(manager(flush -> true)).getPartitionRegistry());

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("no forest to look at"), result.message());
        assertEquals(0, result.refinementsApplied(), result.message());
    }

    /** As above, for a call that throws once it is in the refinement: it has the forest of the balance it is made in. */
    @Test
    void aDirectRefinementThatThrowsReportsNoEarlierRefinements() {
        var registry = mock(ParallelBalancer.PartitionRegistry.class);
        when(registry.getPartitionCount()).thenReturn(2);
        when(registry.getCurrentPartitionId()).thenThrow(new IllegalStateException("no rank"));
        var direct = new AtomicReference<BalanceResult>();
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG) {
            @Override
            public BalanceResult localBalance(Forest<MortonKey, LongEntityID, String> forest) {
                direct.set(crossPartitionBalance(registry));
                return BalanceResult.success(getMetrics().snapshot(), 0);
            }

            @Override
            RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(PartitionRegistry partitions) {
                return answering();
            }
        };
        balancer.getMetrics().recordRefinementApplied();       // as earlier balances leave the metrics
        balancer.getMetrics().recordRefinementApplied();

        balancer.balance(distributed(manager(flush -> true)));

        var result = direct.get();
        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("no rank"), result.message());
        assertEquals(0, result.refinementsApplied(), result.message());
    }

    /** The token of the operation throws as it closes, after the phases have run: what they refined is reported. */
    @Test
    void aBalanceWhoseOperationDoesNotCloseReportsWhatItRefined() {
        var token = mock(InFlightOperationTracker.OperationToken.class);
        doThrow(new IllegalStateException("the operation did not close")).when(token).close();
        var tracker = mock(InFlightOperationTracker.class);
        when(tracker.tryBeginOperation()).thenReturn(Optional.of(token));
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(CONFIG, tracker) {
            @Override
            public BalanceResult localBalance(Forest<MortonKey, LongEntityID, String> forest) {
                return BalanceResult.success(getMetrics().snapshot(), 3);
            }
        };
        balancer.getMetrics().recordRefinementApplied();       // as earlier balances leave the metrics
        balancer.getMetrics().recordRefinementApplied();

        var result = balancer.balance(distributed(manager(flush -> true)));

        assertFalse(result.successful(), result.message());
        assertEquals("Balance failed: the operation did not close", result.message());
        assertEquals(3, result.refinementsApplied(), result.message());
    }

    /** A forest that lists {@code first} and then a tree whose listing fails. */
    private static Forest<MortonKey, LongEntityID, String> failingAfter(
    List<TreeNode<MortonKey, LongEntityID, String>> first) {
        return new Forest<>(ForestConfig.defaultConfig()) {
            @Override
            public List<TreeNode<MortonKey, LongEntityID, String>> getAllTrees() {
                return new AbstractList<>() {
                    @Override
                    public TreeNode<MortonKey, LongEntityID, String> get(int index) {
                        if (index < first.size()) {
                            return first.get(index);
                        }
                        throw new IllegalStateException("the tree cannot be listed");
                    }

                    @Override
                    public int size() {
                        return first.size() + 1;
                    }
                };
            }
        };
    }

    private ParallelBalancer.DistributedForest<MortonKey, LongEntityID, String> distributing(
    Forest<MortonKey, LongEntityID, String> local) {
        var peers = distributed(manager(flush -> true));
        return new ParallelBalancer.DistributedForest<>() {
            @Override
            public Forest<MortonKey, LongEntityID, String> getLocalForest() {
                return local;
            }

            @Override
            public DistributedGhostManager<MortonKey, LongEntityID, String> getGhostManager() {
                return peers.getGhostManager();
            }

            @Override
            public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
                return peers.getPartitionRegistry();
            }
        };
    }

    private static RefinementExchange<MortonKey, LongEntityID, String> answering() {
        return (rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(RefinementResponse.empty());
    }

    private DefaultParallelBalancer<MortonKey, LongEntityID, String> refining() {
        return new DefaultParallelBalancer<>(CONFIG) {
            @Override
            RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(PartitionRegistry registry) {
                return answering();
            }
        };
    }

    /**
     * A ghost manager of rank 0 with rank 1 as its only peer.
     *
     * @param answered whether the flush of that number, from 1, completes
     */
    private DistributedGhostManager<MortonKey, LongEntityID, String> manager(IntPredicate answered) {
        return manager(flushes, answered);
    }

    /** As {@link #manager(IntPredicate)}, with the flushes recorded in {@code record}. */
    private static DistributedGhostManager<MortonKey, LongEntityID, String> manager(
    List<CompletableFuture<Void>> record, IntPredicate answered) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        var manager = new DistributedGhostManager<>(octree, channel(record, answered), detector);
        manager.addKnownProcess(1);
        return manager;
    }

    private static GhostChannel<MortonKey, LongEntityID, String> channel(List<CompletableFuture<Void>> record,
                                                                       IntPredicate answered) {
        return new GhostChannel<>() {
            @Override
            public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> element) {
            }

            @Override
            public CompletableFuture<Void> flushToTarget(int targetRank) {
                var flush = answered.test(record.size() + 1) ? CompletableFuture.<Void>completedFuture(null)
                                                             : new CompletableFuture<Void>();
                record.add(flush);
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
        };
    }

    private static ParallelBalancer.DistributedForest<MortonKey, LongEntityID, String> distributed(
    DistributedGhostManager<MortonKey, LongEntityID, String> manager) {
        return distributed(manager, new ArrayList<>());
    }

    /** As {@link #distributed(DistributedGhostManager)}, with the barrier's numbers recorded in {@code numbers}. */
    private static ParallelBalancer.DistributedForest<MortonKey, LongEntityID, String> distributed(
    DistributedGhostManager<MortonKey, LongEntityID, String> manager, List<Integer> numbers) {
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
                numbers.add(round);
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
