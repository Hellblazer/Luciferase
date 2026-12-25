package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A split or a merge holds off every write to the trees it works on, until it has finished; reads go on. Each test
 * stops a split or a merge in the middle, from inside the copy of an entity, and starts a write on another thread
 * there. The write has either finished or is waiting for a lock before the split or merge goes on, so what happens does
 * not depend on timing.
 */
class ForestSplitMergeLockTest extends ForestLockFixture {

    // ----- splits -----

    @Test
    void anInsertByNameDuringASplitEndsInALeaf() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        var late = idGenerator.generateID();
        var write = during(() -> manager.insertInto(r, late, "late", new Point3f(50, 50, 50), null));

        analyse();

        assertNotNull(finished(write));
        assertHeldOnceInALeaf(late);
    }

    @Test
    void anInsertTheStrategyPlacesDuringASplitEndsInALeaf() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        choose = () -> r;
        var late = idGenerator.generateID();
        var write = during(() -> manager.insert(late, "late", new Point3f(50, 50, 50), null));

        analyse();

        assertNotNull(finished(write));
        assertHeldOnceInALeaf(late);
    }

    @Test
    void aRemoveDuringASplitStaysRemoved() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        var victim = new LongEntityID[1];
        var write = during(id -> {
            victim[0] = id;
            return manager.remove(id);
        });

        analyse();

        assertTrue(finished(write));
        assertGone(victim[0]);
    }

    @Test
    void anUpdateDuringASplitIsKept() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        var victim = new LongEntityID[1];
        var moved = new Point3f();
        var write = during(id -> {
            victim[0] = id;
            var from = forest.getTree(r).getSpatialIndex().getEntityPosition(id);
            moved.set(from.x + 7, from.y + 7, from.z + 7);
            return manager.updatePosition(id, moved);
        });

        analyse();

        assertTrue(finished(write));
        assertHeldOnceInALeaf(victim[0]);
        assertEquals(moved, manager.getEntityPosition(victim[0]));
        assertEquals(moved, forest.getTree(manager.getEntityLocation(victim[0]).getTreeId())
                                  .getSpatialIndex()
                                  .getEntityPosition(victim[0]));
    }

    @Test
    void aMigrationDuringASplitLeavesOneCopy() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var other = root("o", 4096, 0, 0, 1024);
        eight(r);
        var victim = new LongEntityID[1];
        var write = during(id -> {
            victim[0] = id;
            moveTo = other;
            return manager.updatePosition(id, new Point3f(4200, 100, 100));
        });

        analyse();

        assertTrue(finished(write));
        assertHeldOnceInALeaf(victim[0]);
        assertEquals(other, manager.getEntityLocation(victim[0]).getTreeId());
    }

    @Test
    void clearDuringASplitLeavesNothingBehind() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var ids = eight(r);
        var write = during(() -> {
            manager.clear();
            return true;
        });

        analyse();

        finished(write);
        assertEquals(0, manager.getEntityCount());
        ids.forEach(this::assertGone);
    }

    @Test
    void aWriteStraightToTheSplittingTreesIndexWaits() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        var index = forest.getTree(r).getSpatialIndex();
        var victim = new LongEntityID[1];
        var write = during(id -> {
            victim[0] = id;
            return index.removeEntity(id);
        });

        analyse();

        // It waited, and by then the tree was split, which takes no writes
        var thrown = assertThrows(AssertionError.class, () -> finished(write));
        assertInstanceOf(IllegalStateException.class, thrown.getCause().getCause());
        assertHeldOnceInALeaf(victim[0]);
    }

    @Test
    void queriesGoOnDuringASplitAndSeeEachEntityOnce() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var ids = eight(r);
        var queries = new ForestSpatialQueries<>(forest);
        var answers = new ArrayList<List<LongEntityID>>();
        var content = new String[1];
        var doneInTheSplit = new boolean[1];
        forest.hook = (treeId, id) -> {
            var read = elsewhere(() -> {
                answers.add(forest.findKNearestNeighbors(new Point3f(100, 100, 100), 16));
                answers.add(queries.findKNearestNeighbors(new Point3f(100, 100, 100), 16, Float.MAX_VALUE));
                content[0] = manager.getEntityContent(id);
                return true;
            });
            // waited for here, in the middle of the split: a read held off by the split would never finish
            doneInTheSplit[0] = finished(read);
        };

        analyse();

        assertTrue(doneInTheSplit[0], "a read does not wait for a split");
        assertEquals("m", content[0]);
        for (var answer : answers) {
            assertEquals(answer.size(), new HashSet<>(answer).size(), "an entity is reported once: " + answer);
            assertEquals(new HashSet<>(ids), new HashSet<>(answer));
        }
        queries.shutdown();
    }

    @Test
    void writesToAnotherTreeGoOnDuringASplit() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var other = root("o", 4096, 0, 0, 1024);
        eight(r);
        var late = idGenerator.generateID();
        var doneInTheSplit = new boolean[1];
        forest.hook = (treeId, id) -> {
            var write = elsewhere(() -> manager.insertInto(other, late, "late", new Point3f(4200, 100, 100), null));
            doneInTheSplit[0] = write.isDone();
        };

        analyse();

        assertTrue(doneInTheSplit[0], "a tree that is not being split takes writes");
        assertHeldOnceInALeaf(late);
    }

    // ----- merges by the forest -----

    @Test
    void anInsertByNameDuringASiblingMergeIsKeptOrRefused() {
        var r = splitAndThinned();
        var late = idGenerator.generateID();
        var write = new FutureTask<?>[1];
        forest.hook = (treeId, copiedId) -> {
            var child = childHolding(r, copiedId);
            write[0] = elsewhere(
            () -> manager.insertInto(child, late, "late", new Point3f(60, 60, 60), null));
        };

        analyse();

        assertFalse(forest.getTree(r).isSubdivided(), "merged");
        // The child named is gone by the time the insert runs, so the insert is refused: never taken and then dropped
        if (finished(write[0]) == null) {
            assertGone(late);
        } else {
            assertHeldOnceInALeaf(late);
        }
    }

    @Test
    void anInsertTheStrategyPlacesDuringASiblingMergeIsKept() {
        var r = splitAndThinned();
        var late = idGenerator.generateID();
        var write = new FutureTask<?>[1];
        forest.hook = (treeId, copiedId) -> {
            var child = childHolding(r, copiedId);
            choose = () -> forest.getTree(child) == null ? r : child;
            write[0] = elsewhere(
            () -> manager.insert(late, "late", new Point3f(60, 60, 60), null));
        };

        analyse();

        assertEquals(r, finished(write[0]));
        assertHeldOnceInALeaf(late);
    }

    @Test
    void anInsertByNameDuringAPairwiseMergeIsKeptOrRefused() {
        create(100, 10, false, true);
        var a = root("a", 0, 0, 0, 512);
        var b = root("b", 512, 0, 0, 512);
        var first = put(a, 10, 10, 10);
        put(b, 600, 10, 10);
        var late = idGenerator.generateID();
        var write = new FutureTask<?>[1];
        forest.hook = (treeId, copiedId) -> {
            var source = copiedId.equals(first) ? a : b;
            write[0] = elsewhere(
            () -> manager.insertInto(source, late, "late", new Point3f(60, 60, 60), null));
        };

        analyse();

        assertEquals(1, forest.getTreeCount(), "merged");
        if (finished(write[0]) == null) {
            assertGone(late);
        } else {
            assertHeldOnceInALeaf(late);
        }
    }

    @Test
    void aRemovalOfASourceWaitsForTheForestsPairwiseMerge() {
        create(100, 10, false, true);
        var a = root("a", 0, 0, 0, 512);
        var b = root("b", 512, 0, 0, 512);
        var ids = List.of(put(a, 10, 10, 10), put(b, 600, 10, 10));
        var write = new FutureTask<?>[1];
        forest.hook = (treeId, copiedId) -> write[0] = elsewhere(() -> forest.removeTree(a));

        analyse();

        assertEquals(Boolean.FALSE, finished(write[0]), "the merge had taken the tree by the time it could go");
        ids.forEach(this::assertHeldOnceInALeaf);
    }

    // ----- splits, merges and removals by a DynamicForestManager -----

    @Test
    void aRemoveDuringAManagerSplitStaysRemoved() {
        create(10000, 1, false, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        dynamic();
        var victim = new LongEntityID[1];
        var write = during(id -> {
            victim[0] = id;
            return manager.remove(id);
        });

        assertTrue(dynamic.splitTree(forest.getTree(r)));

        assertTrue(finished(write));
        assertGone(victim[0]);
    }

    @Test
    void anInsertWaitsForAManagersTreeRemoval() {
        create(10000, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var ids = eight(a);
        dynamic();
        var late = idGenerator.generateID();
        var write = during(() -> manager.insertInto(a, late, "late", new Point3f(50, 50, 50), null));

        assertTrue(dynamic.removeTree(a, b), "nothing was added to the tree while it was being emptied");

        assertNull(finished(write), "the tree named is gone");
        assertGone(late);
        ids.forEach(this::assertHeldOnceInALeaf);
    }

    @Test
    void aForestSplitOfASourceWaitsForAManagersMerge() {
        create(10, 1, true, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        var originals = List.of(put(a, 10, 10, 10), put(b, 1100, 100, 100), put(b, 1900, 900, 900));
        dynamic();
        var write = new FutureTask<?>[1];
        forest.hook = (treeId, copiedId) -> write[0] = elsewhere(() -> {
            // the source becomes crowded between the check and the end of the move, and the forest wants to split it
            for (var i = 0; i < 12; i++) {
                // refused once the merge has taken b
                manager.insertInto(b, idGenerator.generateID(), "late", new Point3f(1100 + 60 * i, 200, 200), null);
            }
            forest.performDensityAnalysis();
            return true;
        });

        var merged = dynamic.mergeTrees(new DynamicForestManager.MergeGroup(List.of(a, b), a));

        finished(write[0]);
        assertTrue(merged);
        originals.forEach(this::assertHeldOnceInALeaf);
    }

    @Test
    void aRemovalOfTheTargetWaitsForAManagersMerge() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var b = root("b", 1024, 0, 0, 1024);
        put(a, 10, 10, 10);
        put(b, 1100, 100, 100);
        put(b, 1900, 900, 900);
        dynamic();
        var write = new FutureTask<?>[1];
        forest.hook = (treeId, copiedId) -> write[0] = elsewhere(() -> forest.removeTree(a));

        var merged = dynamic.mergeTrees(new DynamicForestManager.MergeGroup(List.of(a, b), a));

        assertEquals(Boolean.TRUE, finished(write[0]));
        assertTrue(merged, "the target did not go from under the merge");
        assertEquals(0, manager.getEntityCount(), "and then went, with everything in it");
    }

    // ----- other writers -----

    @Test
    void aLoadBalancersMoveHoldsOffASplitOfItsSource() {
        create(5, 1, true, false);
        var source = root("r", 0, 0, 0, 1024);
        var target = root("o", 4096, 0, 0, 1024);
        var ids = eight(source);
        var moving = ids.get(0);
        var from = forest.getTree(source).getSpatialIndex();
        var to = forest.getTree(target).getSpatialIndex();
        var write = new FutureTask<?>[1];
        to.getEntityManager().addChangeListener(id -> {
            if (write[0] == null) {
                write[0] = elsewhere(() -> {
                    forest.performDensityAnalysis();
                    return true;
                });
            }
        });

        new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, java.util.Set.of(moving), 0.5), Map.of(0, from, 1, to),
        (id, point) -> point.set(from.getEntityPosition(id)), () -> {});

        finished(write[0]);
        ids.forEach(id -> assertEquals(1, holders(id).size(), "held once: " + id));
    }

    @Test
    void aHierarchicalInsertWaitsForItsTreeAndChoosesAgainWhenItHasGone() {
        var levels = HierarchicalForest.HierarchyConfig.builder()
                                                       .maxLevels(1)
                                                       .levelDistances(1000.0f)
                                                       .maxEntitiesPerLevel(100)
                                                       .build();
        var hierarchy = new HierarchicalForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), levels,
                                                                                idGenerator);
        var first = idGenerator.generateID();
        hierarchy.insertAtLevel(first, "m", new Point3f(10, 10, 10), 0, null);
        var tree = hierarchy.getAllTrees().stream().filter(t -> t.getSpatialIndex().containsEntity(first)).findFirst()
                            .orElseThrow();
        var late = idGenerator.generateID();
        var held = tree.getSpatialIndex().writeGate().writeLock();
        FutureTask<Boolean> write;
        held.lock();
        try {
            write = elsewhere(() -> {
                hierarchy.insertAtLevel(late, "late", new Point3f(20, 20, 20), 0, null);
                return true;
            });
            assertTrue(hierarchy.removeTree(tree.getTreeId()), "the holder of the gate removes the tree");
        } finally {
            held.unlock();
        }

        finished(write);
        assertEquals(1, hierarchy.getAllTrees().stream().filter(t -> t.getSpatialIndex().containsEntity(late)).count(),
                     "in a tree of the forest, not in the one that went");
    }

    // ----- the gates themselves -----

    /** Two gates are taken both or neither, so that two splits or merges cannot each hold what the other waits for. */
    @Test
    void aWaitForSeveralGatesHoldsNoneOfThem() {
        var first = new Octree<LongEntityID, String>(idGenerator);
        var second = new Octree<LongEntityID, String>(idGenerator);
        var held = second.writeGate().writeLock();
        FutureTask<Boolean> both;
        held.lock();
        try {
            both = elsewhere(() -> {
                try (var gates = TreeGates.exclusive(List.of(first, second), true)) {
                    return gates != null;
                }
            });
            assertFalse(both.isDone());
            var free = first.writeGate().readLock().tryLock();
            assertTrue(free, "the gate that was free is not held by the one waiting for the other");
            first.writeGate().readLock().unlock();
        } finally {
            held.unlock();
        }

        assertTrue(finished(both));
    }

    // ----- what cannot wait -----

    @Test
    void aTreeIsNotRemovedFromWithinAWriteToIt() {
        create(100, 1, false, false);
        var a = root("a", 0, 0, 0, 1024);
        var removed = new ArrayList<Boolean>();
        forest.getTree(a).getSpatialIndex().getEntityManager().addChangeListener(
        id -> removed.add(forest.removeTree(a)));

        put(a, 10, 10, 10);

        assertFalse(removed.isEmpty(), "the listener ran");
        assertFalse(removed.contains(true), "the tree being written to is not removed");
        assertNotNull(forest.getTree(a));
    }

    @Test
    void aWriteFromWithinAWriteDoesNotWaitForASplit() throws Exception {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var other = root("o", 4096, 0, 0, 1024);
        eight(r);
        var splitting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        forest.hook = (treeId, id) -> {
            splitting.countDown();
            await(release);
        };
        var split = new Thread(forest::performDensityAnalysis);
        split.start();
        await(splitting);
        var outer = idGenerator.generateID();
        var inner = idGenerator.generateID();
        forest.getTree(other).getSpatialIndex().getEntityManager().addChangeListener(id -> {
            if (id.equals(outer)) {
                manager.insertInto(r, inner, "inner", new Point3f(50, 50, 50), null);
            }
        });

        try {
            assertThrows(IllegalStateException.class,
                         () -> manager.insertInto(other, outer, "outer", new Point3f(4200, 100, 100), null));
        } finally {
            release.countDown();
            split.join();
        }

        assertHeldOnceInALeaf(outer);
        assertGone(inner);
    }

    // ----- contention -----

    /**
     * A writer inserts, moves and removes while another thread splits and merges without pause. The order the two run in
     * varies from run to run; what is asserted holds in every order.
     */
    @Test
    void underContentionNothingIsLostKeptOrHeldTwice() throws Exception {
        for (var round = 0; round < 6; round++) {
            create(50, 40, true, true);
            var r = root("r", 0, 0, 0, 1024);
            var random = new Random(round);
            var live = new HashMap<LongEntityID, Point3f>();
            var writer = new FutureTask<>(() -> {
                var order = new ArrayList<LongEntityID>();
                for (var cycle = 0; cycle < 6; cycle++) {
                    // Crowd the forest, so that it splits, then thin it out, so that it merges, moving entities throughout
                    for (var i = 0; i < 200; i++) {
                        var id = idGenerator.generateID();
                        var at = anywhere(random);
                        assertNotNull(manager.insert(id, "w", at, null), "inserted");
                        order.add(id);
                        live.put(id, at);
                        if (i % 3 == 0) {
                            move(order.get(random.nextInt(order.size())), random, live);
                        }
                    }
                    awaitASplit();
                    while (order.size() > 10) {
                        if (random.nextInt(4) == 0) {
                            move(order.get(random.nextInt(order.size())), random, live);
                        } else {
                            var id = order.remove(random.nextInt(order.size()));
                            assertTrue(manager.remove(id), "removed " + id);
                            live.remove(id);
                        }
                    }
                }
                return true;
            });
            new Thread(writer).start();
            while (!writer.isDone()) {
                forest.performDensityAnalysis();
            }
            writer.get();
            analyse();
            assertTrue(forest.getSubdivisionCount() > 0, "nothing was split");
            assertTrue(forest.getMergeCount() > 0, "nothing was merged");

            var where = new HashMap<LongEntityID, List<String>>();
            forest.getAllTrees()
                  .forEach(tree -> tree.getSpatialIndex()
                                       .getEntitiesWithPositions()
                                       .keySet()
                                       .forEach(id -> where.computeIfAbsent(id, k -> new ArrayList<>())
                                                           .add(tree.getTreeId())));
            var inRound = "round " + round;
            assertEquals(live.keySet(), where.keySet(), inRound + ": what the forest holds is what was left in it");
            assertEquals(live.keySet(), manager.getAllEntityIds(), inRound);
            assertAll(live.entrySet().stream().map(entry -> (Executable) () -> {
                var id = entry.getKey();
                var tree = manager.getEntityLocation(id).getTreeId();
                assertEquals(List.of(tree), where.get(id), inRound + ": held once, where the manager has it");
                assertFalse(forest.getTree(tree).isSubdivided(), inRound + ": not left in a split tree");
                assertEquals(entry.getValue(), forest.getTree(tree).getSpatialIndex().getEntityPosition(id), inRound);
            }));
            forest.shutdown();
        }
    }
}
