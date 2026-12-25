package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A split or a merge holds off every write to the trees it works on, until it has finished; reads go on. Each test
 * stops a split or a merge in the middle, from inside the copy of an entity, and starts a write on another thread
 * there. The write has either finished or is waiting for a lock before the split or merge goes on, so what happens does
 * not depend on timing.
 */
@Timeout(60)
class ForestSplitMergeLockTest {

    private final SequentialLongIDGenerator idGenerator = new SequentialLongIDGenerator();

    private Hooked                                               forest;
    private ForestEntityManager<MortonKey, LongEntityID, String> manager;
    private DynamicForestManager<MortonKey, LongEntityID, String> dynamic;
    /** Where the assignment strategy puts a new entity; null takes the next tree in turn. */
    private volatile Supplier<String>                            choose;
    /** Where a move asked for next goes; null keeps the entity in its tree. */
    private volatile String                                      moveTo;

    private static final class Hooked extends AdaptiveForest<MortonKey, LongEntityID, String> {
        /** Run once, with the next entity a split or merge copies. */
        private volatile BiConsumer<String, LongEntityID> hook;

        private Hooked(AdaptationConfig config, SequentialLongIDGenerator idGenerator) {
            super(ForestConfig.defaultConfig(), config, idGenerator, "split-merge-lock");
        }

        @Override
        void entityCopied(String treeId, LongEntityID entityId, Point3f position) {
            super.entityCopied(treeId, entityId, position);
            var once = hook;
            if (once != null && !"elsewhere".equals(Thread.currentThread().getName())) {
                hook = null;
                once.accept(treeId, entityId);
            }
        }
    }

    @AfterEach
    void shutdown() {
        if (dynamic != null) {
            dynamic.shutdown();
        }
        if (forest != null) {
            forest.shutdown();
        }
    }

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

        // It ran once the split had moved the entity to a child, so it found nothing to remove, and says so
        assertFalse(finished(write));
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

    // ----- fixtures -----

    private void move(LongEntityID id, Random random, Map<LongEntityID, Point3f> live) {
        var at = anywhere(random);
        assertTrue(manager.updatePosition(id, at), "moved " + id);
        live.put(id, at);
    }

    private void awaitASplit() {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (forest.getSubdivisionCount() == 0) {
            assertTrue(System.nanoTime() < deadline, "the analysis never split the forest");
            Thread.onSpinWait();
        }
    }

    private void create(int max, int min, boolean subdivide, boolean merge) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .enableAutoSubdivision(subdivide)
                                                    .enableAutoMerging(merge)
                                                    .build();
        forest = new Hooked(config, idGenerator);
        var turns = new ForestEntityManager.RoundRobinStrategy<MortonKey, LongEntityID, String>();
        manager = new ForestEntityManager<>(forest, idGenerator, new ForestEntityManager.TreeAssignmentStrategy<>() {
            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<MortonKey, LongEntityID, String> in) {
                var chosen = choose;
                return chosen == null ? turns.selectTree(id, position, bounds, in) : chosen.get();
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f position,
                                        Forest<MortonKey, LongEntityID, String> in) {
                return moveTo;
            }
        });
    }

    private void dynamic() {
        dynamic = new DynamicForestManager<>(forest, manager, () -> new Octree<>(idGenerator));
    }

    private String root(String name, float x, float y, float z, float edge) {
        var bounds = new CubicBounds(new EntityBounds(new Point3f(x, y, z), new Point3f(x + edge, y + edge, z + edge)));
        return forest.addTree(new Octree<>(idGenerator), TreeMetadata.builder()
                                                                     .name(name)
                                                                     .treeType(TreeMetadata.TreeType.OCTREE)
                                                                     .property("initialBounds", bounds)
                                                                     .build());
    }

    private LongEntityID put(String treeId, float x, float y, float z) {
        var id = idGenerator.generateID();
        assertNotNull(manager.insertInto(treeId, id, "m", new Point3f(x, y, z), null));
        return id;
    }

    /** One entity in each octant of a root of edge 1024 at the origin, or of the one next to it along x. */
    private List<LongEntityID> eight(String treeId) {
        var origin = forest.getTree(treeId).getTreeBounds().toAABB().getMin();
        var ids = new ArrayList<LongEntityID>();
        for (var i = 0; i < 8; i++) {
            ids.add(put(treeId, origin.x + (i & 1) * 512 + 100, origin.y + ((i >> 1) & 1) * 512 + 100,
                        origin.z + ((i >> 2) & 1) * 512 + 100));
        }
        return ids;
    }

    /** A root that has been split into octants and then emptied enough for the set to be merged back. */
    private String splitAndThinned() {
        create(20, 10, true, true);
        var r = root("r", 0, 0, 0, 1024);
        var ids = new ArrayList<LongEntityID>();
        for (var k = 0; k < 3; k++) {
            for (var i = 0; i < 8; i++) {
                ids.add(put(r, (i & 1) * 512 + 100 + k * 9, ((i >> 1) & 1) * 512 + 100,
                            ((i >> 2) & 1) * 512 + 100));
            }
        }
        analyse();
        assertTrue(forest.getTree(r).isSubdivided(), "split");
        ids.subList(0, 18).forEach(manager::remove);
        return r;
    }

    private String childHolding(String treeId, LongEntityID entityId) {
        return forest.getTree(treeId)
                     .getChildTreeIds()
                     .stream()
                     .filter(child -> forest.getTree(child).getSpatialIndex().containsEntity(entityId))
                     .findFirst()
                     .orElseThrow();
    }

    private static Point3f anywhere(Random random) {
        return new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000);
    }

    private void analyse() {
        forest.performDensityAnalysis();
        awaitAdaptation(forest);
    }

    /** Start this write on another thread in the middle of the next split or merge. */
    private <T> Supplier<Future<T>> during(Callable<T> write) {
        return during(id -> write.call());
    }

    private interface Write<T> {
        T on(LongEntityID copied) throws Exception;
    }

    private <T> Supplier<Future<T>> during(Write<T> write) {
        var started = new ArrayList<Future<T>>();
        forest.hook = (treeId, copied) -> started.add(elsewhere(() -> write.on(copied)));
        return () -> {
            assertEquals(1, started.size(), "the split or merge never copied an entity");
            return started.get(0);
        };
    }

    /** Start a task on a thread of its own, and return once it has finished or is waiting for a lock. */
    private static <T> FutureTask<T> elsewhere(Callable<T> task) {
        var future = new FutureTask<>(task);
        var thread = new Thread(future, "elsewhere");
        thread.setDaemon(true);
        thread.start();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.TERMINATED && thread.getState() != Thread.State.WAITING) {
            assertTrue(System.nanoTime() < deadline, () -> "neither finished nor waiting: " + thread.getState());
            Thread.onSpinWait();
        }
        return future;
    }

    private static <T> T finished(Supplier<Future<T>> started) {
        return finished(started.get());
    }

    private static <T> T finished(Future<T> future) {
        assertNotNull(future, "the split or merge never copied an entity");
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the write did not finish", e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never got there");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private List<TreeNode<MortonKey, LongEntityID, String>> holders(LongEntityID id) {
        return forest.getAllTrees().stream().filter(t -> t.getSpatialIndex().containsEntity(id)).toList();
    }

    private void assertHeldOnceInALeaf(LongEntityID id) {
        var held = holders(id);
        assertEquals(1, held.size(), () -> "entity " + id + " is held by " + held);
        assertFalse(held.get(0).isSubdivided(), "entity " + id + " is left in a split tree");
        assertEquals(held.get(0).getTreeId(), manager.getEntityLocation(id).getTreeId(), "the manager follows it");
    }

    private void assertGone(LongEntityID id) {
        assertEquals(List.of(), holders(id), "entity " + id);
        assertNull(manager.getEntityLocation(id), "entity " + id);
    }
}
