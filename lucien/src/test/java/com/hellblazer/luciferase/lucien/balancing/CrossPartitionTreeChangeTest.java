/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.TreeNode;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager.SyncOutcome;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A round subdivides in the trees it lists. A tree may be removed or split between that listing and the call, and takes
 * no writes from then on: it is passed over. A round that fails after it has subdivided still owes the ghost
 * re-synchronization.
 * <p>
 * The {@code @Timeout} is a hang guard, not a speed bound.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CrossPartitionTreeChangeTest {

    private static final byte LEVEL = 10;

    private final ListedForest forest = new ListedForest();

    private MortonKey coarse;

    @Test
    void aTreeRemovedAfterTheListingIsPassedOver() {
        var first = plant(new Counted());
        var second = plant(new Counted());
        forest.afterList(listed -> forest.removeTree(listed.getFirst().getTreeId()));
        var order = forest.order(first, second);

        var result = phase(2).execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(1, result.refinementsApplied(), "the other tree that holds the key is refined");
        assertEquals(1, order.getLast().refined.get());
    }

    @Test
    void aTreeSplitAfterTheListingIsPassedOver() {
        var first = plant(new Counted());
        var second = plant(new Counted());
        forest.afterList(listed -> assertTrue(listed.getFirst().tryMarkSubdivided()));
        var order = forest.order(first, second);

        var result = phase(2).execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(1, result.refinementsApplied());
        assertEquals(1, order.getLast().refined.get());
    }

    @Test
    void aSplitTreeIsNotAsked() {
        var first = plant(new Counted());
        var second = plant(new Counted());
        var order = forest.order(first, second);
        assertTrue(forest.getAllTrees().getFirst().tryMarkSubdivided());

        var result = phase(2).execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(0, order.getFirst().asked.get());
        assertEquals(1, order.getLast().refined.get());
    }

    @Test
    void aTreeThatFailsWhileItIsInTheForestFailsTheRound() {
        plant(new Counted() {
            @Override
            public boolean subdivide(MortonKey key) {
                throw new IllegalStateException("broken");
            }
        });

        var result = phase(1).execute(forest, 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("the round failed: broken"), result.message());
    }

    /** As when a node listener throws: the node has been split by then. */
    @Test
    void aRoundThatFailsAfterItSubdividedStillOwesTheResync() {
        plant(new Counted() {
            @Override
            public boolean subdivide(MortonKey key) {
                super.subdivide(key);
                throw new IllegalStateException("listener failed");
            }
        });
        var resyncs = new AtomicInteger();
        var phase = phase(5);
        phase.setGhostResync(remaining -> {
            resyncs.incrementAndGet();
            return SyncOutcome.COMPLETE;
        });

        var result = phase.execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(1, resyncs.get());
        assertEquals(3, result.finalMetrics().roundCount(), "the round that resyncs is not the one that converges");
    }

    /** The split comes between the round's look at the tree and its call to subdivide. */
    @Test
    void aTreeSplitBetweenTheCheckAndTheCallIsPassedOver() {
        var first = plant(new Counted());
        var second = plant(new Counted());
        var order = forest.order(first, second);
        var listed = forest.getAllTrees().getFirst();
        order.getFirst().beforeSubdivide = () -> {
            assertTrue(listed.tryMarkSubdivided());
            throw new IllegalStateException("split");
        };

        var result = phase(2).execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(1, result.refinementsApplied(), "the other tree that holds the key is refined");
        assertEquals(1, order.getLast().refined.get());
    }

    @Test
    void aRoundThatFailsPartWayReportsWhatItSubdivided() {
        var calls = new AtomicInteger();
        var tree = plant(new Counted());
        var one = coarse;
        int cell = Constants.lengthAtLevel(LEVEL);
        int split = Constants.lengthAtLevel((byte) (LEVEL + 1));
        tree.insert(new Point3f(5 * cell + 100, cell + 100, cell + 100), LEVEL, "c");
        tree.insert(new Point3f(5 * cell + split + 100, cell + 100, cell + 100), LEVEL, "d");
        var two = tree.getSpatialKeys().stream().filter(k -> k.getLevel() == LEVEL && !k.equals(one)).findFirst()
                      .orElseThrow();
        tree.beforeSubdivide = () -> {
            if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("broken");
            }
        };

        var result = phase(1, new Registry(), one, two).execute(forest, 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("the round failed: broken"), result.message());
        assertEquals(1, result.refinementsApplied());
    }

    @Test
    void aBalanceThatFailsAfterItSubdividedReportsWhatItSubdivided() {
        plant(new Counted());

        var result = phase(2, new Registry() {
            @Override
            public void barrier(int round) {
                throw new IllegalStateException("no such group");
            }
        }, coarse).execute(forest, 0, 2);

        assertFalse(result.successful(), result.message());
        assertEquals("no such group", result.message());
        assertEquals(1, result.refinementsApplied());
    }

    /** Add a tree that holds a coarse cell at {@link #coarse}. */
    private Counted plant(Counted octree) {
        int cell = Constants.lengthAtLevel(LEVEL);
        int split = Constants.lengthAtLevel((byte) (LEVEL + 1));
        octree.insert(new Point3f(cell + 100, cell + 100, cell + 100), LEVEL, "a");
        octree.insert(new Point3f(cell + split + 100, cell + 100, cell + 100), LEVEL, "b");
        coarse = octree.getSpatialKeys().iterator().next();
        forest.addTree(octree);
        return octree;
    }

    /** A phase whose checker reports, in the first round only, one violation this partition resolves by subdividing. */
    private CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(int maxRounds) {
        return phase(maxRounds, new Registry(), coarse);
    }

    /** As {@link #phase(int)}, with one violation for each of {@code cells}. */
    private CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(int maxRounds, Registry registry,
                                                                              MortonKey... cells) {
        var config = BalanceConfiguration.defaultConfig()
                                         .withTimeoutPerRound(Duration.ofSeconds(30))
                                         .withMaxRounds(maxRounds);
        var phase = new CrossPartitionBalancePhase<MortonKey, LongEntityID, String>(
        (rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(RefinementResponse.empty()), registry,
        config);
        phase.setForestContext(forest, new GhostLayer<>(GhostType.FACES));
        phase.setBalanceChecker(new TwoOneBalanceChecker<MortonKey, LongEntityID, String>() {
            private boolean reported;

            @Override
            public List<BalanceViolation<MortonKey>> findViolations(
            GhostLayer<MortonKey, LongEntityID, String> ghostLayer, Forest<MortonKey, LongEntityID, String> local) {
                if (reported) {
                    return List.of();
                }
                reported = true;
                var violations = new ArrayList<BalanceViolation<MortonKey>>();
                for (var cell : cells) {
                    var finer = new MortonKey(cell.getMortonCode(), (byte) (LEVEL + 2));
                    violations.add(new BalanceViolation<>(cell, finer, LEVEL, LEVEL + 2, 2, 1));
                }
                return violations;
            }
        });
        return phase;
    }

    private static class Counted extends Octree<LongEntityID, String> {
        final AtomicInteger asked   = new AtomicInteger();
        final AtomicInteger refined = new AtomicInteger();

        Runnable beforeSubdivide = () -> {
        };

        Counted() {
            super(new SequentialLongIDGenerator());
        }

        @Override
        public boolean subdivide(MortonKey key) {
            asked.incrementAndGet();
            beforeSubdivide.run();
            var done = super.subdivide(key);
            if (done) {
                refined.incrementAndGet();
            }
            return done;
        }
    }

    private static class ListedForest extends Forest<MortonKey, LongEntityID, String> {
        private Consumer<List<TreeNode<MortonKey, LongEntityID, String>>> onList;

        ListedForest() {
            super(ForestConfig.defaultConfig());
        }

        /** Run {@code change} once, on the next listing of the trees, after the list has been made. */
        void afterList(Consumer<List<TreeNode<MortonKey, LongEntityID, String>>> change) {
            onList = change;
        }

        /** The two indexes in the order their trees are listed, without running what {@link #afterList} set. */
        List<Counted> order(Counted one, Counted other) {
            var first = super.getAllTrees().getFirst().getSpatialIndex();
            return first == one ? List.of(one, other) : List.of(other, one);
        }

        @Override
        public List<TreeNode<MortonKey, LongEntityID, String>> getAllTrees() {
            var listed = super.getAllTrees();
            var change = onList;
            if (change != null) {
                onList = null;
                change.accept(listed);
            }
            return listed;
        }
    }

    private static class Registry implements ParallelBalancer.PartitionRegistry {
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
    }
}
