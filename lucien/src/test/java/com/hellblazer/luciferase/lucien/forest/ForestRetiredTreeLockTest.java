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
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.ParallelBulkOperations;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.visitor.AbstractTreeVisitor;
import com.hellblazer.luciferase.lucien.visitor.TraversalStrategy;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What happens to a write that finds, after it has waited or after it has looked, that a tree has left the forest or has
 * been split; and each place the forest takes a gate or looks again after taking one.
 */
class ForestRetiredTreeLockTest extends ForestLockFixture {

    // ----- a load balancer's move -----

    @Test
    void aBalancerMoveWhoseTargetIsRemovedWhileItWaitsLeavesTheEntity() {
        create(100, 1, false, false);
        var source = root("s", 0, 0, 0, 1024);
        var target = root("t", 1024, 0, 0, 1024);
        var moving = put(source, 10, 10, 10);
        var from = index(source);
        var to = index(target);
        var held = gate(to).writeLock();
        FutureTask<Boolean> move;
        held.lock();
        try {
            move = elsewhere(() -> balance(moving, Map.of(0, from, 1, to)));
            assertTrue(forest.removeTree(target));
        } finally {
            held.unlock();
        }

        finished(move);

        assertTrue(from.containsEntity(moving), "still in its source");
        assertFalse(to.containsEntity(moving), "not in the tree the forest no longer holds");
        assertHeldOnceInALeaf(moving);
    }

    @Test
    void aBalancerMoveWhoseSourceIsRemovedWhileItWaitsDoesNotBringTheEntityBack() {
        create(100, 1, false, false);
        var source = root("s", 0, 0, 0, 1024);
        var target = root("t", 1024, 0, 0, 1024);
        var moving = put(source, 10, 10, 10);
        var from = index(source);
        var to = index(target);
        var held = gate(from).writeLock();
        FutureTask<Boolean> move;
        held.lock();
        try {
            move = elsewhere(() -> balance(moving, Map.of(0, from, 1, to)));
            assertTrue(forest.removeTree(source));
        } finally {
            held.unlock();
        }

        finished(move);

        assertGone(moving);
    }

    @Test
    void aBalancerMoveWhoseTargetIsSplitWhileItWaitsLeavesTheEntity() {
        create(5, 1, true, false);
        var target = root("r", 0, 0, 0, 1024);
        var source = root("o", 4096, 0, 0, 1024);
        eight(target);
        var moving = put(source, 4200, 100, 100);
        var from = index(source);
        var to = index(target);
        var move = during(() -> balance(moving, Map.of(0, from, 1, to)));

        analyse();

        finished(move);
        assertTrue(forest.getTree(target).isSubdivided(), "split");
        assertTrue(from.containsEntity(moving), "still in its source");
        assertFalse(to.containsEntity(moving), "not in the split tree, outside every leaf");
        assertHeldOnceInALeaf(moving);
    }

    @Test
    void aBalancerMoveMadeWhileHoldingTheGateOfAThirdTreeDoesNotWait() {
        create(100, 1, false, false);
        var source = root("s", 0, 0, 0, 1024);
        var target = root("t", 1024, 0, 0, 1024);
        var third = root("u", 2048, 0, 0, 1024);
        var moving = put(source, 10, 10, 10);
        var from = index(source);
        var to = index(target);
        var held = gate(to).writeLock();
        boolean finishedAlone;
        held.lock();
        try {
            var move = elsewhere(() -> holding(gate(index(third)).readLock(),
                                               () -> balance(moving, Map.of(0, from, 1, to, 2, index(third)))));
            finishedAlone = move.isDone();
        } finally {
            held.unlock();
        }

        assertTrue(finishedAlone, "a thread that holds a gate does not wait for another");
        assertTrue(from.containsEntity(moving));
    }

    // ----- the hierarchical forest -----

    @Test
    void aHierarchicalInsertWhoseTreeGoesBetweenChoiceAndLookChoosesAgain() {
        hierarchicalInsertWhoseTreeGoes(false);
    }

    @Test
    void aHierarchicalInsertWhoseTreeGoesBetweenLookAndGateChoosesAgain() {
        hierarchicalInsertWhoseTreeGoes(true);
    }

    private void hierarchicalInsertWhoseTreeGoes(boolean afterTheLook) {
        var armed = new AtomicBoolean();
        var looks = new AtomicInteger();
        var levels = HierarchicalForest.HierarchyConfig.builder()
                                                       .maxLevels(1)
                                                       .levelDistances(1000.0f)
                                                       .maxEntitiesPerLevel(100)
                                                       .build();
        var hierarchy = new HierarchicalForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), levels,
                                                                                idGenerator) {
            @Override
            public TreeNode<MortonKey, LongEntityID, String> getTree(String treeId) {
                // the first look asks which tree contains the position, the second takes it to write to
                if (armed.get() && looks.incrementAndGet() == 2) {
                    armed.set(false);
                    var node = super.getTree(treeId);
                    removeTree(treeId);
                    return afterTheLook ? node : super.getTree(treeId);
                }
                return super.getTree(treeId);
            }
        };
        hierarchy.insertAtLevel(idGenerator.generateID(), "m", new Point3f(10, 10, 10), 0, null);
        var late = idGenerator.generateID();
        armed.set(true);

        hierarchy.insertAtLevel(late, "late", new Point3f(20, 20, 20), 0, null);

        assertFalse(armed.get(), "the tree went");
        assertEquals(1, holding(hierarchy, late).size(), "in a tree of the forest");
    }

    @Test
    void aLevelMoveThatCannotWaitLeavesTheEntityWhereItIs() {
        var two = new Levels();
        var target = two.index(two.keep);
        var source = two.index(two.moving);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var splitter = new Thread(() -> holding(gate(target).writeLock(), () -> {
            held.countDown();
            await(release);
            return true;
        }));
        splitter.start();
        await(held);
        try {
            // a thread that holds a gate of its own does not wait for the one the move would need
            holding(gate(source).readLock(), () -> {
                two.hierarchy.updateViewerPosition(new Point3f(10, 10, 10));
                return true;
            });
        } finally {
            release.countDown();
        }

        assertTrue(source.containsEntity(two.moving), "left where it was");
        assertEquals(1, holding(two.hierarchy, two.moving).size());
    }

    @Test
    void aRemovalOfTheTargetWaitsForALevelMove() {
        var two = new Levels();
        var targetId = two.treeHolding(two.keep);
        var source = two.index(two.moving);
        var removal = new ArrayList<FutureTask<Boolean>>();
        var thereDuringTheMove = new ArrayList<Boolean>();
        // told once the entity is in the target and has gone from the source
        source.getEntityManager().addChangeListener(id -> {
            if (removal.isEmpty()) {
                removal.add(elsewhere(() -> two.hierarchy.removeTree(targetId)));
                thereDuringTheMove.add(two.hierarchy.getTree(targetId) != null);
            }
        });

        two.hierarchy.updateViewerPosition(new Point3f(10, 10, 10));

        assertEquals(List.of(true), thereDuringTheMove, "the move holds its target");
        assertTrue(finished(removal.get(0)));
    }

    @Test
    void aLevelMoveWhoseTargetGoesWhileItWaitsChoosesAgain() {
        var two = new Levels();
        var targetId = two.treeHolding(two.keep);
        var held = gate(two.hierarchy.getTree(targetId).getSpatialIndex()).writeLock();
        FutureTask<Boolean> move;
        held.lock();
        try {
            move = elsewhere(() -> {
                two.hierarchy.updateViewerPosition(new Point3f(10, 10, 10));
                return true;
            });
            assertTrue(two.hierarchy.removeTree(targetId));
        } finally {
            held.unlock();
        }

        finished(move);

        assertEquals(1, holding(two.hierarchy, two.moving).size(), "moved to another tree of the level");
        assertEquals(0, two.level(two.moving));
    }

    @Test
    void aLevelMoveWhoseSourceGoesWhileItWaitsDoesNotBringTheEntityBack() {
        var two = new Levels();
        var sourceId = two.treeHolding(two.moving);
        var held = gate(two.hierarchy.getTree(sourceId).getSpatialIndex()).writeLock();
        FutureTask<Boolean> move;
        held.lock();
        try {
            move = elsewhere(() -> {
                two.hierarchy.updateViewerPosition(new Point3f(10, 10, 10));
                return true;
            });
            assertTrue(two.hierarchy.removeTree(sourceId));
        } finally {
            held.unlock();
        }

        finished(move);

        assertEquals(0, holding(two.hierarchy, two.moving).size());
    }

    /** One entity that stays at level 0 and one at level 1 that a viewer beside it brings down to level 0. */
    private final class Levels {
        final HierarchicalForest<MortonKey, LongEntityID, String> hierarchy;
        final LongEntityID                                        keep;
        final LongEntityID                                        moving;

        Levels() {
            var levels = HierarchicalForest.HierarchyConfig.builder()
                                                           .maxLevels(2)
                                                           .levelDistances(100.0f, 100000.0f)
                                                           .maxEntitiesPerLevel(100, 100)
                                                           .build();
            hierarchy = new HierarchicalForest<>(ForestConfig.defaultConfig(), levels, idGenerator);
            keep = idGenerator.generateID();
            hierarchy.insertAtLevel(keep, "k", new Point3f(5, 5, 5), 0, null);
            moving = idGenerator.generateID();
            hierarchy.insertAtLevel(moving, "m", new Point3f(10, 10, 10), 1, null);
        }

        String treeHolding(LongEntityID id) {
            return holding(hierarchy, id).get(0).getTreeId();
        }

        com.hellblazer.luciferase.lucien.AbstractSpatialIndex<MortonKey, LongEntityID, String> index(LongEntityID id) {
            return holding(hierarchy, id).get(0).getSpatialIndex();
        }

        int level(LongEntityID id) {
            var metadata = (TreeMetadata) holding(hierarchy, id).get(0).getMetadata("metadata");
            return metadata.getProperty("hierarchyLevel", Integer.class);
        }
    }

    // ----- writes made straight to the index of a tree that leaves -----

    @Test
    void aDirectWriteThatWaitedThroughAMergeThrows() {
        create(100, 10, false, true);
        var a = root("a", 0, 0, 0, 512);
        var b = root("b", 512, 0, 0, 512);
        put(a, 10, 10, 10);
        put(b, 600, 10, 10);
        var index = index(a);
        var late = idGenerator.generateID();
        var write = during(() -> {
            index.insert(late, new Point3f(60, 60, 60), (byte) 10, "late");
            return true;
        });

        analyse();

        var thrown = assertThrows(ExecutionException.class, () -> write.get().get(10, TimeUnit.SECONDS));
        assertTrue(thrown.getCause() instanceof IllegalStateException, thrown.toString());
        assertTrue(thrown.getCause().getMessage().contains("merged"), thrown.getCause().getMessage());
        assertFalse(index.containsEntity(late), "nothing was written to the dead index");
    }

    @Test
    void aDirectWriteThatWaitedThroughASiblingMergeThrows() {
        var r = splitAndThinned();
        var late = idGenerator.generateID();
        var write = new FutureTask<?>[1];
        var source = new SpatialIndex<?, ?, ?>[1];
        forest.hook = (treeId, copiedId) -> {
            var index = index(childHolding(r, copiedId));
            source[0] = index;
            write[0] = elsewhere(() -> {
                index.insert(late, new Point3f(60, 60, 60), (byte) 10, "late");
                return true;
            });
        };

        analyse();

        var thrown = assertThrows(ExecutionException.class, () -> write[0].get(10, TimeUnit.SECONDS));
        assertTrue(thrown.getCause() instanceof IllegalStateException, thrown.toString());
        assertTrue(thrown.getCause().getMessage().contains("merged back"), thrown.getCause().getMessage());
        assertGone(late);
    }

    @Test
    void theIndexOfARemovedTreeIsReadAndNotWrittenUntilATreeHoldsItAgain() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        root("b", 1024, 0, 0, 1024);
        var id = put(a, 10, 10, 10);
        var index = forest.getTree(a).getSpatialIndex();

        assertTrue(forest.removeTree(a));

        assertEquals("m", index.getEntity(id));
        assertEquals(new Point3f(10, 10, 10), index.getEntityPosition(id));
        var other = idGenerator.generateID();
        var thrown = assertThrows(IllegalStateException.class,
                                  () -> index.insert(other, new Point3f(20, 20, 20), (byte) 10, "o"));
        assertTrue(thrown.getMessage().contains("removed"), thrown.getMessage());
        assertThrows(IllegalStateException.class, () -> index.updateEntity(id, new Point3f(30, 30, 30), (byte) 10));
        assertThrows(IllegalStateException.class, () -> index.removeEntity(id));
        assertEquals(new Point3f(10, 10, 10), index.getEntityPosition(id));

        forest.addTree(index);

        assertTrue(index.removeEntity(id));
    }

    @Test
    void anIndexStillHeldByAnotherTreeOfTheForestStaysWritable() {
        var plain = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var index = new Octree<LongEntityID, String>(idGenerator);
        var first = plain.addTree(index);
        plain.addTree(index);

        assertTrue(plain.removeTree(first));

        var id = idGenerator.generateID();
        index.insert(id, new Point3f(10, 10, 10), (byte) 10, "m");
        assertTrue(index.containsEntity(id));
    }

    @Test
    void aDirectWriteToATreeAManagerHasSplitAwayThrows() {
        create(10000, 1, false, false);
        var r = root("r", 0, 0, 0, 1024);
        var ids = eight(r);
        dynamic();
        var index = forest.getTree(r).getSpatialIndex();

        assertTrue(dynamic.splitTree(forest.getTree(r)));

        var thrown = assertThrows(IllegalStateException.class, () -> index.removeEntity(ids.get(0)));
        assertTrue(thrown.getMessage().contains("split"), thrown.getMessage());
    }

    // ----- parallel batches by a thread that holds the gate -----

    @Test
    void aParallelRemovalByTheWriteHolderRunsOnIt() throws Exception {
        var index = new Octree<LongEntityID, String>(idGenerator);
        var ids = filled(index, 10);
        var held = gate(index).writeLock();
        held.lock();
        try {
            assertEquals(10, index.removeBatchParallel(ids).get(5, TimeUnit.SECONDS));
        } finally {
            held.unlock();
        }
    }

    @Test
    void aParallelUpdateByAReadHolderWithASplitQueuedRunsOnIt() throws Exception {
        var index = new Octree<LongEntityID, String>(idGenerator);
        var ids = filled(index, 10);
        var moved = ids.stream().map(id -> new Point3f(500, 500, 500)).toList();
        var held = gate(index).readLock();
        Thread splitter;
        held.lock();
        try {
            splitter = new Thread(() -> holding(gate(index).writeLock(), () -> true));
            splitter.start();
            awaitQueued(index);
            assertEquals(ids, index.updateBatchParallel(ids, moved, (byte) 10).get(5, TimeUnit.SECONDS));
        } finally {
            held.unlock();
        }
        splitter.join(10_000);
        assertFalse(splitter.isAlive(), "the splitter did not finish");
    }

    @Test
    void aParallelInsertByTheWriteHolderStoresTheBatch() throws Exception {
        var index = new Octree<LongEntityID, String>(idGenerator);
        index.configureParallelOperations(ParallelBulkOperations.defaultConfig().withLockTimeout(500));
        var positions = new ArrayList<Point3f>();
        var contents = new ArrayList<String>();
        // more than one thread's worth, so that it is split into regions for the pool
        var many = Runtime.getRuntime().availableProcessors() * 200;
        for (var i = 0; i < many; i++) {
            positions.add(new Point3f(i % 100 * 10, i / 100 % 100 * 10, i / 10000 * 10));
            contents.add("c");
        }
        var held = gate(index).writeLock();
        held.lock();
        try {
            var result = index.insertBatchParallel(positions, contents, (byte) 10);
            assertEquals(0, result.getFailedInputs().size());
            assertEquals(many, index.entityCount());
        } finally {
            held.unlock();
        }
    }

    // ----- a tree that goes between a manager's choice and its look -----

    @Test
    void anInsertTheStrategyPlacedInATreeThatThenWentIsPlacedAgain() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var asked = new AtomicInteger();
        choose = () -> {
            if (asked.getAndIncrement() == 0) {
                assertTrue(forest.removeTree(a));
                return a;
            }
            return b;
        };
        var late = idGenerator.generateID();

        assertEquals(b, manager.insert(late, "late", new Point3f(50, 50, 50), null));
        assertHeldOnceInALeaf(late);
    }

    @Test
    void anInsertByAStrategyThatNamesNoTreeIsRefused() {
        create(100, 1, false, false);
        root("a", 0, 0, 0, 1024);
        choose = () -> "no such tree";

        assertNull(manager.insert(idGenerator.generateID(), "late", new Point3f(50, 50, 50), null));
    }

    @Test
    void anUpdateWhoseTreeIsMergedAwayBeforeTheLookFollowsTheEntity() {
        create(10000, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var id = put(a, 10, 10, 10);
        dynamic();
        forest.beforeLook(a, () -> assertTrue(dynamic.removeTree(a, b)));
        var moved = new Point3f(30, 30, 30);

        assertTrue(manager.updatePosition(id, moved), "the entity is alive, in another tree");

        assertEquals(b, manager.getEntityLocation(id).getTreeId());
        assertEquals(moved, index(b).getEntityPosition(id));
    }

    @Test
    void anUpdateWhoseTargetGoesBeforeTheLookIsAskedAgain() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var t = root("t", 1024, 0, 0, 1024);
        var id = put(a, 10, 10, 10);
        var asked = new AtomicInteger();
        retarget = () -> {
            if (asked.getAndIncrement() == 0) {
                assertTrue(forest.removeTree(t));
                return t;
            }
            return null;
        };
        var moved = new Point3f(30, 30, 30);

        assertTrue(manager.updatePosition(id, moved));

        assertEquals(moved, index(a).getEntityPosition(id));
    }

    // ----- each look taken again once the gate is held -----

    @Test
    void anInsertWhoseTreeGoesBetweenLookAndGateIsRefused() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        root("b", 1024, 0, 0, 1024);
        forest.afterLook(a, () -> assertTrue(forest.removeTree(a)));
        var late = idGenerator.generateID();

        assertNull(manager.insertInto(a, late, "late", new Point3f(50, 50, 50), null));
        assertGone(late);
    }

    @Test
    void anUpdateWhoseTargetGoesBetweenLookAndGateStaysWithinItsTree() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var t = root("t", 1024, 0, 0, 1024);
        var id = put(a, 10, 10, 10);
        var asked = new AtomicInteger();
        retarget = () -> asked.getAndIncrement() == 0 ? t : null;
        forest.afterLook(t, () -> assertTrue(forest.removeTree(t)));
        var moved = new Point3f(30, 30, 30);

        assertTrue(manager.updatePosition(id, moved));

        assertEquals(moved, index(a).getEntityPosition(id));
    }

    @Test
    void clearTakesATreeAddedAfterTheTreesWereListed() {
        create(100, 1, false, false);
        root("a", 0, 0, 0, 1024);
        var added = new Octree<LongEntityID, String>(idGenerator);
        added.insert(idGenerator.generateID(), new Point3f(10, 10, 10), (byte) 10, "x");
        forest.afterList(() -> forest.addTree(added));

        manager.clear();

        assertEquals(0, added.entityCount());
    }

    @Test
    void aTreeRemovedWhileTheForestWaitsToSplitItIsNotSplit() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        root("o", 4096, 0, 0, 1024);
        eight(r);
        finished(removedWhileWaitedFor(r, this::reshape));

        assertEquals(1, forest.getTreeCount(), "no children were made of a tree that had gone");
        assertEquals(0, forest.getSubdivisionCount());
    }

    @Test
    void aChildRemovedWhileTheForestWaitsToMergeItsSetIsNotMergedBack() {
        var r = splitAndThinned();
        var child = forest.getTree(r)
                          .getChildTreeIds()
                          .stream()
                          .filter(c -> index(c).entityCount() > 0)
                          .findFirst()
                          .orElseThrow();
        var held = List.copyOf(index(child).getEntitiesWithPositions().keySet());
        finished(removedWhileWaitedFor(child, this::reshape));

        assertTrue(forest.getTree(r).isSubdivided(), "the set was not complete any more");
        held.forEach(this::assertGone);
    }

    @Test
    void aTreeRemovedWhileTheForestWaitsToMergeItIsNotMerged() {
        create(100, 10, false, true);
        var a = root("a", 0, 0, 0, 512);
        var b = root("b", 512, 0, 0, 512);
        put(a, 10, 10, 10);
        var gone = put(b, 600, 10, 10);
        finished(removedWhileWaitedFor(b, this::reshape));

        assertEquals(0, forest.getMergeCount());
        assertNotNull(forest.getTree(a));
        assertGone(gone);
    }

    @Test
    void whatIsKeptOfARemovedTreeIsDroppedBeforeItsGateIsLetGo() {
        var r = splitAndThinned();
        var child = forest.getTree(r).getChildTreeIds().getFirst();
        var listed = new ArrayList<Boolean>();
        // Told while the removal still holds the gate, so this sees what a split or merge that waited for it will see
        forest.addTreeRemovalListener(removed -> listed.add(forest.getTree(r).getChildTreeIds().contains(removed)));

        assertTrue(forest.removeTree(child));

        assertEquals(List.of(false), listed);
    }

    @Test
    void aTreeRemovedWhileAManagerWaitsToRemoveItDoesNotGiveItsEntitiesAway() {
        create(10000, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var gone = put(a, 10, 10, 10);
        dynamic();
        var removal = removedWhileWaitedFor(a, () -> dynamic.removeTree(a, b));

        assertEquals(Boolean.FALSE, finished(removal));
        assertGone(gone);
    }

    @Test
    void aTreeRemovedWhileAManagerWaitsToSplitItIsNotSplit() {
        create(10000, 1, false, false);
        var r = root("r", 0, 0, 0, 1024);
        root("o", 4096, 0, 0, 1024);
        var ids = eight(r);
        dynamic();
        var tree = forest.getTree(r);
        var split = removedWhileWaitedFor(r, () -> dynamic.splitTree(tree));

        assertEquals(Boolean.FALSE, finished(split));
        assertEquals(1, forest.getTreeCount());
        ids.forEach(this::assertGone);
    }

    // ----- each gate -----

    @Test
    void aWriteToAChildBeingFilledBySplitWaits() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        writeToTheTreeBeingFilledWaits(this::analyse);
    }

    @Test
    void aWriteToTheTreeAPairwiseMergeIsFillingWaits() {
        create(100, 10, false, true);
        put(root("a", 0, 0, 0, 512), 10, 10, 10);
        put(root("b", 512, 0, 0, 512), 600, 10, 10);
        writeToTheTreeBeingFilledWaits(this::analyse);
    }

    @Test
    void aWriteToATreeAManagersSplitIsFillingWaits() {
        create(10000, 1, false, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        dynamic();
        writeToTheTreeBeingFilledWaits(() -> assertTrue(dynamic.splitTree(forest.getTree(r))));
    }

    private void writeToTheTreeBeingFilledWaits(Runnable reshape) {
        var late = idGenerator.generateID();
        var write = new FutureTask<?>[1];
        var doneInTheReshape = new boolean[1];
        var destination = new SpatialIndex<?, ?, ?>[1];
        forest.hook = (treeId, copiedId) -> {
            var index = index(treeId);
            destination[0] = index;
            write[0] = elsewhere(() -> {
                index.insert(late, new Point3f(60, 60, 60), (byte) 10, "late");
                return true;
            });
            doneInTheReshape[0] = write[0].isDone();
        };

        reshape.run();

        assertFalse(doneInTheReshape[0], "nothing writes to a tree until it has been filled");
        finished(write[0]);
    }

    @Test
    void anEmptyTreeIsHeldFromTheCountToItsRemoval() {
        create(10000, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        put(b, 1100, 100, 100);
        dynamic();
        var late = idGenerator.generateID();
        var write = new FutureTask<?>[1];
        var doneBeforeTheRemoval = new boolean[1];
        // the first look at the tree by name is the removal's, after the count
        forest.beforeLook(a, () -> {
            write[0] = elsewhere(() -> manager.insertInto(a, late, "late", new Point3f(50, 50, 50), null));
            doneBeforeTheRemoval[0] = write[0].isDone();
        });

        assertEquals(1, dynamic.removeEmptyTrees());

        assertFalse(doneBeforeTheRemoval[0], "nothing arrives between the count and the removal");
        assertNull(finished(write[0]));
        assertGone(late);
    }

    @Test
    void aMoveBetweenTreesHoldsItsTargetUntilItIsOver() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var id = put(a, 10, 10, 10);
        moveTo = b;
        var removal = new ArrayList<FutureTask<Boolean>>();
        var thereDuringTheMove = new ArrayList<Boolean>();
        // told as the entity leaves its source, after the target has taken it
        index(a).getEntityManager().addChangeListener(changed -> {
            if (removal.isEmpty()) {
                removal.add(elsewhere(() -> forest.removeTree(b)));
                thereDuringTheMove.add(forest.getTree(b) != null);
            }
        });

        assertTrue(manager.updatePosition(id, new Point3f(1100, 100, 100)));

        assertEquals(List.of(true), thereDuringTheMove, "the move holds its target");
        assertTrue(finished(removal.get(0)));
    }

    @Test
    void aWriteHolderOfOneTreeIsRefusedTheRemovalOfAnotherInUse() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var held = gate(index(b)).writeLock();
        boolean finishedAlone;
        FutureTask<Boolean> removal;
        held.lock();
        try {
            removal = elsewhere(() -> holding(gate(index(a)).readLock(), () -> forest.removeTree(b)));
            finishedAlone = removal.isDone();
        } finally {
            held.unlock();
        }

        assertTrue(finishedAlone, "a thread that holds a gate does not wait for another");
        assertFalse(finished(removal));
    }

    // ----- a wait for several gates -----

    /**
     * The gate the taker is not waiting for is held, each time, for longer than a first attempt at it: an attempt of a
     * fixed length would fail every round.
     */
    @Test
    void aWaitForSeveralGatesIsNotKeptOutByHoldsThatAlternate() throws Exception {
        var first = new Octree<LongEntityID, String>(idGenerator);
        var second = new Octree<LongEntityID, String>(idGenerator);
        var stop = new AtomicBoolean();
        var holding = new CountDownLatch(1);
        var other = new Thread(() -> {
            var held = gate(second);
            var wanted = gate(first);
            held.readLock().lock();
            holding.countDown();
            while (!stop.get()) {
                if (!wanted.isWriteLocked()) {
                    Thread.onSpinWait();
                    continue;
                }
                pause(40);
                var took = wanted.readLock().tryLock();
                held.readLock().unlock();
                if (!took) {
                    return;
                }
                var swap = held;
                held = wanted;
                wanted = swap;
            }
            held.readLock().unlock();
        });
        other.setDaemon(true);
        other.start();
        await(holding);
        var both = new FutureTask<>(() -> {
            try (var gates = TreeGates.exclusive(List.of(first, second), true)) {
                return gates != null;
            }
        });
        var taker = new Thread(both);
        taker.setDaemon(true);
        taker.start();
        try {
            assertTrue(both.get(5, TimeUnit.SECONDS));
        } finally {
            stop.set(true);
            other.join(10_000);
        }
        assertFalse(other.isAlive(), "the other thread did not stop");
    }

    // ----- what runs under a lock and would wait for a gate -----

    @Test
    void aStrategyThatRemovesATreeInUseIsRefused() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var writer = gate(index(b)).readLock();
        var removed = new ArrayList<Boolean>();
        choose = () -> {
            removed.add(forest.removeTree(b));
            return a;
        };
        var late = idGenerator.generateID();
        boolean finishedAlone;
        FutureTask<String> insert;
        writer.lock();
        try {
            insert = elsewhere(() -> manager.insert(late, "late", new Point3f(50, 50, 50), null));
            finishedAlone = insert.isDone();
        } finally {
            writer.unlock();
        }

        assertTrue(finishedAlone, "the manager's lock is held: nothing under it waits for a tree");
        assertEquals(a, finished(insert));
        assertEquals(List.of(false), removed);
    }

    @Test
    void aVisitorThatRemovesATreeAWriterIsQueuedOnIsRefused() {
        var plain = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var index = new Octree<LongEntityID, String>(idGenerator);
        var tree = plain.addTree(index);
        filled(index, 1);
        var removed = new ArrayList<Boolean>();
        var write = new ArrayList<FutureTask<Boolean>>();
        var traversal = new FutureTask<>(() -> {
            index.traverse(new AbstractTreeVisitor<MortonKey, LongEntityID, String>() {
                @Override
                public boolean visitNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                         MortonKey parent) {
                    if (write.isEmpty()) {
                        // holds the tree's gate, and waits for the read lock this traversal holds
                        write.add(elsewhere(() -> {
                            index.insert(idGenerator.generateID(), new Point3f(50, 50, 50), (byte) 10, "w");
                            return true;
                        }));
                        removed.add(plain.removeTree(tree));
                    }
                    return true;
                }
            }, TraversalStrategy.DEPTH_FIRST);
            return true;
        });
        var thread = new Thread(traversal);
        thread.setDaemon(true);
        thread.start();

        finished(traversal);

        assertEquals(List.of(false), removed);
        finished(write.get(0));
    }

    // ----- fixtures -----

    /** An analysis of the forest, which splits and merges on the thread that asks for it. */
    private boolean reshape() {
        analyse();
        return true;
    }

    private com.hellblazer.luciferase.lucien.AbstractSpatialIndex<MortonKey, LongEntityID, String> index(String treeId) {
        return forest.getTree(treeId).getSpatialIndex();
    }

    private boolean balance(LongEntityID id,
                            Map<Integer, SpatialIndex<MortonKey, LongEntityID, String>> trees) {
        new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(id), 0.5), trees,
        (entity, point) -> point.set(trees.get(0).getEntityPosition(entity)), () -> {
        });
        return true;
    }

    private List<LongEntityID> filled(Octree<LongEntityID, String> index, int count) {
        var ids = new ArrayList<LongEntityID>();
        for (var i = 0; i < count; i++) {
            var id = idGenerator.generateID();
            index.insert(id, new Point3f(10 + i, 10, 10), (byte) 10, "c");
            ids.add(id);
        }
        return ids;
    }

    /**
     * Start {@code write} on another thread while this one holds the tree's gate, remove the tree once that thread is
     * waiting for the gate, and let it go.
     */
    private <T> FutureTask<T> removedWhileWaitedFor(String treeId, java.util.concurrent.Callable<T> write) {
        var gate = gate(index(treeId));
        var task = new FutureTask<>(write);
        gate.writeLock().lock();
        try {
            var thread = new Thread(task, "elsewhere");
            thread.setDaemon(true);
            thread.start();
            awaitQueued(forest.getTree(treeId).getSpatialIndex());
            assertTrue(forest.removeTree(treeId));
        } finally {
            gate.writeLock().unlock();
        }
        return task;
    }

    private static void awaitQueued(com.hellblazer.luciferase.lucien.AbstractSpatialIndex<?, ?, ?> index) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!gate(index).hasQueuedThreads()) {
            assertTrue(System.nanoTime() < deadline, "nothing came to wait for the gate");
            Thread.onSpinWait();
        }
    }

    private static <T> T holding(Lock lock, java.util.function.Supplier<T> work) {
        lock.lock();
        try {
            return work.get();
        } finally {
            lock.unlock();
        }
    }

    private static List<TreeNode<MortonKey, LongEntityID, String>> holding(
    Forest<MortonKey, LongEntityID, String> in, LongEntityID id) {
        return in.getAllTrees().stream().filter(t -> t.getSpatialIndex().containsEntity(id)).toList();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
