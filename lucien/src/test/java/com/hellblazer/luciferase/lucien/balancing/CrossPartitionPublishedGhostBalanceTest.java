/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel.Publication;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-partition balance over ghosts that a partition has only as of its last fetch: two partitions, each balanced by a
 * {@link DefaultParallelBalancer} on a thread of its own, with a shared registry and an in-memory publishing channel.
 * <p>
 * The {@code @Timeout} is a hang guard, not a speed bound.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CrossPartitionPublishedGhostBalanceTest {

    private static final byte COARSE = 10;
    private static final byte FINE   = 12;

    @Test
    void aPartitionThatSubdividesNothingSeesTheOtherRefineAndBothConverge() throws Exception {
        var network = new Network<MortonKey>();
        var fine = rank(0, octree(), network);
        var coarse = rank(1, octree(), network);
        // Two entities in one coarse cell, so that it splits; a fine cell beside it, across the partition boundary
        coarse.index.insert(new Point3f(2148, 2148, 2148), COARSE, "a");
        coarse.index.insert(new Point3f(3172, 2148, 2148), COARSE, "b");
        fine.index.insert(new Point3f(4196, 2148, 2148), FINE, "fine");
        ownedByTheOther(fine);
        fine.ghosts.publish();
        coarse.ghosts.publish();

        var results = balance(fine, coarse);

        assertTrue(results.get(0).successful(), results.get(0).message());
        assertTrue(results.get(1).successful(), results.get(1).message());
        assertEquals(0, results.get(0).refinementsApplied(), "the fine partition subdivides nothing");
        assertEquals(1, results.get(1).refinementsApplied());
        assertTrue(fine.ghosts.getGhostLayer()
                              .getAllGhostElements()
                              .stream()
                              .allMatch(ghost -> ghost.getSpatialKey().getLevel() == COARSE + 1),
                   "the fine partition ends with the coarse one's refined cells");
        assertNoViolations(fine);
        assertNoViolations(coarse);
    }

    /**
     * A Tetree is probed for violations only from the coarse side. The coarse partition's exchange here runs before the
     * fine one has published its fine cell, as it may: nothing orders the two. Judging by that, both partitions would
     * report a balance that is not there.
     */
    @Test
    void noSuccessIsReportedOnGhostsFetchedBeforeTheOtherPartitionPublished() throws Exception {
        var network = new Network<TetreeKey<? extends TetreeKey<?>>>();
        var fine = rank(0, tetree(), network);
        var coarse = rank(1, tetree(), network);
        coarse.index.insert(new Point3f(2800, 2300, 2500), COARSE, "coarse");
        var fineAt = acrossAFaceFrom(coarse.index.getSpatialKeys().iterator().next(), coarse.index);
        fine.ghosts.setElementOwner(coarse.index.getSpatialKeys().iterator().next(), 1);
        fine.ghosts.publish(); // nothing yet: what the coarse partition's exchange will be given
        network.holdBack(0, network.published.get(0));
        fine.index.insert(fineAt, FINE, "fine");
        ownedByTheOther(fine);
        fine.ghosts.publish();
        coarse.ghosts.publish();

        var results = balance(fine, coarse);

        assertTrue(results.get(0).successful(), results.get(0).message());
        assertTrue(results.get(1).successful(), results.get(1).message());
        assertEquals(1, results.get(1).refinementsApplied(), "the coarse cell is split before success is reported");
        assertNoViolations(coarse);
    }

    /**
     * The fine cell is inside the coarse cell's neighbour of the coarse size, but does not touch the coarse cell. The
     * coarse partition has nothing to refine, so reporting it as a violation left a balance that could never converge.
     */
    @Test
    void aFineCellThatDoesNotTouchTheCoarseCellAcrossTheBoundaryIsNoViolation() throws Exception {
        var network = new Network<MortonKey>();
        var fine = rank(0, octree(), network);
        var coarse = rank(1, octree(), network);
        coarse.index.insert(new Point3f(2148, 2148, 2148), COARSE, "coarse"); // [2048, 4096) on each axis
        fine.index.insert(new Point3f(5700, 2148, 2148), FINE, "apart");       // [5632, 6144) in x
        ownedByTheOther(fine);
        fine.ghosts.publish();
        coarse.ghosts.publish();

        var results = balance(fine, coarse);

        for (var result : results) {
            assertTrue(result.successful(), result.message());
            assertEquals(0, result.refinementsApplied());
        }
        assertNoViolations(fine);
        assertNoViolations(coarse);
    }

    @Test
    void aBalancedForestConvergesInTwoRounds() throws Exception {
        var network = new Network<MortonKey>();
        var first = rank(0, octree(), network);
        var second = rank(1, octree(), network);
        second.index.insert(new Point3f(2148, 2148, 2148), COARSE, "a");
        first.index.insert(new Point3f(4196, 2148, 2148), COARSE, "b");
        ownedByTheOther(first);
        first.ghosts.publish();
        second.ghosts.publish();

        var results = balance(first, second);

        for (var result : results) {
            assertTrue(result.successful(), result.message());
            assertEquals(2, result.finalMetrics().roundCount(), "the first claims nothing, the second fetches and does");
            assertEquals(0, result.refinementsApplied());
        }
    }

    @Test
    void oneRoundOverAPublishingChannelFailsAndSaysThatItTakesTwo() throws Exception {
        var network = new Network<MortonKey>();
        var first = rank(0, octree(), network);
        var second = rank(1, octree(), network);
        first.ghosts.publish();
        second.ghosts.publish();

        var results = balance(first, second, 1);

        for (var result : results) {
            assertFalse(result.successful(), result.message());
            assertTrue(result.message().contains("maxRounds must be at least 2"), result.message());
        }
    }

    @Test
    void aRoundWhoseFetchFailsClaimsNothing() throws Exception {
        var network = new Network<MortonKey>();
        var first = rank(0, octree(), network);
        var second = rank(1, octree(), network);
        first.ghosts.publish();
        second.ghosts.publish();
        network.answering.set(2); // the two exchanges ahead of the rounds, and no fetch after them

        var results = balance(first, second);

        for (var result : results) {
            assertFalse(result.successful(), result.message());
            assertTrue(result.message().contains("ghost resync to rank(s)"), result.message());
        }
    }

    @Test
    void overAChannelThatPushesABalancedForestStillConvergesInOneRound() throws Exception {
        var first = rank(0, octree(), new Pushing<MortonKey>(0));
        var second = rank(1, octree(), new Pushing<MortonKey>(1));

        var results = balance(first, second);

        for (var result : results) {
            assertTrue(result.successful(), result.message());
            assertEquals(1, result.finalMetrics().roundCount());
        }
    }

    @Test
    void aResponsesGhostThatTheFetchHasGivenIsNotAddedAgain() {
        assertEquals(2, ghostsAfterAResponse(true), "the one held, and the one only the response had");
        assertEquals(3, ghostsAfterAResponse(false), "where ghosts are pushed, a response's ghosts are all added");
    }

    /** The ghosts held after a round whose response brings the one held and one more. */
    private long ghostsAfterAResponse(boolean refetching) {
        var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
        layer.addGhostElement(ghost(7));
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID, String>(
        (target, treeId, round, level, keys) -> CompletableFuture.completedFuture(
        new RefinementResponse<>(0, 1, 0L, round, List.of(ghost(7), ghost(8)), false, 0L)),
        new Votes(true).of(0), BalanceConfiguration.defaultConfig().withMaxRounds(1));
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        forest.addTree(octree());
        phase.setForestContext(forest, layer);
        phase.setBalanceChecker(new TwoOneBalanceChecker<>() {
            @Override
            public List<BalanceViolation<MortonKey>> findViolations(
            GhostLayer<MortonKey, LongEntityID, String> ghosts, Forest<MortonKey, LongEntityID, String> local) {
                // The ghost side is the coarser one: rank 1 is asked
                return List.of(new BalanceViolation<>(new MortonKey(0L, (byte) 6), new MortonKey(0L, (byte) 4), 6, 4,
                                                      2, 1));
            }
        });
        if (refetching) {
            phase.setGhostRefetch(remaining -> DistributedGhostManager.SyncOutcome.COMPLETE);
        }

        // One round, and no other partition to end it with: it cannot converge, and is not asked to
        phase.execute(forest, 0, 1);

        return layer.getNumGhostElements();
    }

    private static GhostElement<MortonKey, LongEntityID, String> ghost(long id) {
        return new GhostElement<>(new MortonKey(id, COARSE), new LongEntityID(id), "ghost", new Point3f(id, 0, 0), 1,
                                  0L);
    }

    // ---- two partitions ------------------------------------------------------------------------------------------

    private record Rank<K extends SpatialKey<K>>(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                 Forest<K, LongEntityID, String> forest,
                                                 DistributedGhostManager<K, LongEntityID, String> ghosts) {
    }

    private static Octree<LongEntityID, String> octree() {
        return new Octree<>(new SequentialLongIDGenerator());
    }

    private static Tetree<LongEntityID, String> tetree() {
        return new Tetree<>(new SequentialLongIDGenerator());
    }

    private static <K extends SpatialKey<K>> Rank<K> rank(int rank, AbstractSpatialIndex<K, LongEntityID, String> index,
                                                          Network<K> network) {
        return rank(rank, index, network.channel(rank));
    }

    private static <K extends SpatialKey<K>> Rank<K> rank(int rank, AbstractSpatialIndex<K, LongEntityID, String> index,
                                                          GhostChannel<K, LongEntityID, String> channel) {
        var forest = new Forest<K, LongEntityID, String>(ForestConfig.defaultConfig());
        forest.addTree(index);
        var detector = new GhostBoundaryDetector<>(index, index.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        detector.setCurrentRank(rank);
        var ghosts = new DistributedGhostManager<>(index, channel, detector);
        ghosts.addKnownProcess(1 - rank);
        return new Rank<>(index, forest, ghosts);
    }

    /**
     * Give the neighbours of rank 0's cells to rank 1. Rank 1 needs no telling: an unregistered cell is rank 0's.
     */
    private static <K extends SpatialKey<K>> void ownedByTheOther(Rank<K> first) {
        for (var key : first.index.getSpatialKeys()) {
            for (var neighbor : first.index.getNeighborDetector().findFaceNeighbors(key)) {
                first.ghosts.setElementOwner(neighbor, 1);
            }
        }
    }

    /**
     * A position whose fine cell has, across one of its faces, a fine descendant of {@code coarse}, and is not itself
     * inside it.
     */
    private static Point3f acrossAFaceFrom(TetreeKey<? extends TetreeKey<?>> coarse,
                                           AbstractSpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> index) {
        var origin = Tet.tetrahedron(coarse).coordinates()[0];
        for (int x = -512; x <= 2560; x += 256) {
            for (int y = -512; y <= 2560; y += 256) {
                for (int z = -512; z <= 2560; z += 256) {
                    var position = new Point3f(origin.x + x + 60, origin.y + y + 35, origin.z + z + 15);
                    var probe = tetree();
                    probe.insert(position, FINE, "probe");
                    var key = probe.getSpatialKeys().iterator().next();
                    if (coarse.equals(key.parent().parent())) {
                        continue;
                    }
                    for (var neighbor : index.getNeighborDetector().findFaceNeighbors(key)) {
                        if (neighbor.getLevel() == FINE && coarse.equals(neighbor.parent().parent())) {
                            return position;
                        }
                    }
                }
            }
        }
        throw new AssertionError("no fine cell faces " + coarse);
    }

    private static <K extends SpatialKey<K>> void assertNoViolations(Rank<K> rank) {
        assertTrue(rank.ghosts.synchronizeWithAllProcesses().complete());
        assertEquals(List.of(), new TwoOneBalanceChecker<K, LongEntityID, String>()
        .findViolations(rank.ghosts.getGhostLayer(), rank.forest));
    }

    private static <K extends SpatialKey<K>> List<BalanceResult> balance(Rank<K> first, Rank<K> second)
    throws Exception {
        return balance(first, second, 5);
    }

    private static <K extends SpatialKey<K>> List<BalanceResult> balance(Rank<K> first, Rank<K> second, int maxRounds)
    throws Exception {
        var votes = new Votes();
        try (var threads = Executors.newFixedThreadPool(2)) {
            var one = threads.submit(() -> balancer(first, maxRounds).balance(distributed(first, votes.of(0))));
            var two = threads.submit(() -> balancer(second, maxRounds).balance(distributed(second, votes.of(1))));
            return List.of(one.get(45, TimeUnit.SECONDS), two.get(45, TimeUnit.SECONDS));
        }
    }

    /** A balancer whose refinement requests are answered with nothing: what a rank learns, it learns by its ghosts. */
    private static <K extends SpatialKey<K>> DefaultParallelBalancer<K, LongEntityID, String> balancer(Rank<K> rank,
                                                                                                       int maxRounds) {
        var config = BalanceConfiguration.defaultConfig()
                                         .withMaxRounds(maxRounds)
                                         .withTimeoutPerRound(Duration.ofSeconds(30));
        return new DefaultParallelBalancer<K, LongEntityID, String>(config) {
            @Override
            RefinementExchange<K, LongEntityID, String> createRefinementExchange(
            ParallelBalancer.PartitionRegistry registry) {
                return (target, treeId, round, level, keys) -> CompletableFuture.completedFuture(
                RefinementResponse.empty());
            }
        };
    }

    private static <K extends SpatialKey<K>> ParallelBalancer.DistributedForest<K, LongEntityID, String> distributed(
    Rank<K> rank, ParallelBalancer.PartitionRegistry registry) {
        return new ParallelBalancer.DistributedForest<>() {
            @Override
            public Forest<K, LongEntityID, String> getLocalForest() {
                return rank.forest;
            }

            @Override
            public DistributedGhostManager<K, LongEntityID, String> getGhostManager() {
                return rank.ghosts;
            }

            @Override
            public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
                return registry;
            }
        };
    }

    /** The barrier and the all-reduce of two partitions. */
    private static final class Votes {
        private final CyclicBarrier barrier = new CyclicBarrier(2);
        private final CyclicBarrier cast    = new CyclicBarrier(2);
        private final CyclicBarrier counted = new CyclicBarrier(2);
        private final boolean[]     votes   = new boolean[2];
        private final boolean       alone;

        private Votes() {
            this(false);
        }

        private Votes(boolean alone) {
            this.alone = alone;
        }

        private static void await(CyclicBarrier at) throws InterruptedException {
            try {
                at.await(30, TimeUnit.SECONDS);
            } catch (BrokenBarrierException | TimeoutException e) {
                throw new IllegalStateException("the other partition did not arrive", e);
            }
        }

        private ParallelBalancer.PartitionRegistry of(int rank) {
            return new ParallelBalancer.PartitionRegistry() {
                @Override
                public int getCurrentPartitionId() {
                    return rank;
                }

                @Override
                public int getPartitionCount() {
                    return 2;
                }

                @Override
                public void barrier(int round) throws InterruptedException {
                    if (!alone) {
                        await(barrier);
                    }
                }

                @Override
                public void requestRefinement(Object elementKey) {
                }

                @Override
                public int getPendingRefinements() {
                    return 0;
                }

                @Override
                public boolean allReduceConverged(boolean locallyConverged) throws InterruptedException {
                    if (alone) {
                        return locallyConverged;
                    }
                    votes[rank] = locallyConverged;
                    await(cast);
                    var all = votes[0] && votes[1];
                    await(counted);
                    return all;
                }
            };
        }
    }

    // ---- channels ------------------------------------------------------------------------------------------------

    /** What each rank last published, and who is given it. */
    private static final class Network<K extends SpatialKey<K>> {
        private final Map<Integer, Publication<K, LongEntityID, String>> published = new ConcurrentHashMap<>();
        private final Map<Integer, Publication<K, LongEntityID, String>> held      = new ConcurrentHashMap<>();
        private final AtomicLong                                         versions  = new AtomicLong();
        /** How many fetches are still answered. */
        private final AtomicInteger                                      answering = new AtomicInteger(1_000);

        /** Answer the next fetch of {@code rank}'s publication with {@code publication}. */
        private void holdBack(int rank, Publication<K, LongEntityID, String> publication) {
            held.put(rank, publication);
        }

        private PublishingGhostChannel<K, LongEntityID, String> channel(int rank) {
            return new PublishingGhostChannel<>() {
                @Override
                public void publish(List<GhostElement<K, LongEntityID, String>> boundary) {
                    published.put(rank, new Publication<>(versions.incrementAndGet(), List.copyOf(boundary)));
                }

                @Override
                public CompletableFuture<Publication<K, LongEntityID, String>> fetch(int targetRank) {
                    if (answering.getAndDecrement() <= 0) {
                        return CompletableFuture.failedFuture(new IllegalStateException("not answering"));
                    }
                    var stale = held.remove(targetRank);
                    return CompletableFuture.completedFuture(stale != null ? stale : published.get(targetRank));
                }

                @Override
                public void withdraw() {
                    published.remove(rank);
                }

                @Override
                public void queueGhost(int targetRank, GhostElement<K, LongEntityID, String> ghostElement) {
                    throw new AssertionError("a publishing channel is not queued to");
                }

                @Override
                public CompletableFuture<Void> flushToTarget(int targetRank) {
                    throw new AssertionError("a publishing channel is not flushed");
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
                    return rank;
                }

                @Override
                public long getTreeId() {
                    return 0L;
                }

                @Override
                public GhostType getGhostType() {
                    return GhostType.FACES;
                }
            };
        }
    }

    /** A channel that delivers unasked, with nothing to deliver. */
    private record Pushing<K extends SpatialKey<K>>(int rank) implements GhostChannel<K, LongEntityID, String> {
        @Override
        public void queueGhost(int targetRank, GhostElement<K, LongEntityID, String> ghostElement) {
        }

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            return CompletableFuture.completedFuture(null);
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
            return rank;
        }

        @Override
        public long getTreeId() {
            return 0L;
        }

        @Override
        public GhostType getGhostType() {
            return GhostType.FACES;
        }
    }
}
