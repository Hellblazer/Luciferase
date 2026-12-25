package com.hellblazer.luciferase.lucien.forest;

import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.lang.invoke.MethodHandles;
import com.hellblazer.luciferase.lucien.internal.GateAccess;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The forest, the manager and the helpers of the lock tests. A write started on another thread has finished, or is
 * waiting for a lock, before the test goes on, so what happens does not depend on timing.
 * <p>
 * The timeout runs each test on a thread of its own: a thread stuck on a gate cannot be interrupted, and a timeout on the
 * test's own thread would never end it.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
abstract class ForestLockFixture {

    private static final GateAccess GATES = GateAccess.forLibrary(MethodHandles.lookup());

    /** The write gate of an index, which only the library can reach. */
    static ReentrantReadWriteLock gate(AbstractSpatialIndex<?, ?, ?> index) {
        return GATES.gate(index);
    }

    final SequentialLongIDGenerator idGenerator = new SequentialLongIDGenerator();

    Hooked                                               forest;
    ForestEntityManager<MortonKey, LongEntityID, String> manager;
    DynamicForestManager<MortonKey, LongEntityID, String> dynamic;
    /** Where the assignment strategy puts a new entity; null takes the next tree in turn. */
    volatile Supplier<String>                                    choose;
    /** Where a move asked for next goes; null keeps the entity in its tree. */
    volatile String                                              moveTo;
    /** Asked instead of {@link #moveTo} when set. */
    volatile Supplier<String>                                    retarget;

    static final class Hooked extends AdaptiveForest<MortonKey, LongEntityID, String> {
        /** Run once, with the next entity a split or merge copies. */
        volatile BiConsumer<String, LongEntityID> hook;
        /** Run once, when the named tree is next looked up: before the look, or after it. */
        private volatile Look                     look;
        /** Run once, after the trees are next listed. */
        private volatile Runnable                 onList;

        private record Look(String treeId, boolean before, Runnable once) {
        }

        void beforeLook(String treeId, Runnable once) {
            look = new Look(treeId, true, once);
        }

        void afterLook(String treeId, Runnable once) {
            look = new Look(treeId, false, once);
        }

        void afterList(Runnable once) {
            onList = once;
        }

        @Override
        public TreeNode<MortonKey, LongEntityID, String> getTree(String treeId) {
            var now = look;
            if (now == null || !now.treeId().equals(treeId)) {
                return super.getTree(treeId);
            }
            look = null;
            if (now.before()) {
                now.once().run();
                return super.getTree(treeId);
            }
            var node = super.getTree(treeId);
            now.once().run();
            return node;
        }

        @Override
        public List<TreeNode<MortonKey, LongEntityID, String>> getAllTrees() {
            var trees = super.getAllTrees();
            var once = onList;
            if (once != null) {
                onList = null;
                once.run();
            }
            return trees;
        }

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

    // ----- fixtures -----

    void move(LongEntityID id, Random random, Map<LongEntityID, Point3f> live) {
        var at = anywhere(random);
        assertTrue(manager.updatePosition(id, at), "moved " + id);
        live.put(id, at);
    }

    void awaitASplit() {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (forest.getSubdivisionCount() == 0) {
            assertTrue(System.nanoTime() < deadline, "the analysis never split the forest");
            Thread.onSpinWait();
        }
    }

    void create(int max, int min, boolean subdivide, boolean merge) {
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
                var asked = retarget;
                return asked == null ? moveTo : asked.get();
            }
        });
    }

    void dynamic() {
        dynamic = new DynamicForestManager<>(forest, manager, () -> new Octree<>(idGenerator));
    }

    String root(String name, float x, float y, float z, float edge) {
        var bounds = new CubicBounds(new EntityBounds(new Point3f(x, y, z), new Point3f(x + edge, y + edge, z + edge)));
        return forest.addTree(new Octree<>(idGenerator), TreeMetadata.builder()
                                                                     .name(name)
                                                                     .treeType(TreeMetadata.TreeType.OCTREE)
                                                                     .property("initialBounds", bounds)
                                                                     .build());
    }

    LongEntityID put(String treeId, float x, float y, float z) {
        var id = idGenerator.generateID();
        assertNotNull(manager.insertInto(treeId, id, "m", new Point3f(x, y, z), null));
        return id;
    }

    /** One entity in each octant of a root of edge 1024 at the origin, or of the one next to it along x. */
    List<LongEntityID> eight(String treeId) {
        var origin = forest.getTree(treeId).getTreeBounds().toAABB().getMin();
        var ids = new ArrayList<LongEntityID>();
        for (var i = 0; i < 8; i++) {
            ids.add(put(treeId, origin.x + (i & 1) * 512 + 100, origin.y + ((i >> 1) & 1) * 512 + 100,
                        origin.z + ((i >> 2) & 1) * 512 + 100));
        }
        return ids;
    }

    /** A root that has been split into octants and then emptied enough for the set to be merged back. */
    String splitAndThinned() {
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

    String childHolding(String treeId, LongEntityID entityId) {
        return forest.getTree(treeId)
                     .getChildTreeIds()
                     .stream()
                     .filter(child -> forest.getTree(child).getSpatialIndex().containsEntity(entityId))
                     .findFirst()
                     .orElseThrow();
    }

    static Point3f anywhere(Random random) {
        return new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000);
    }

    void analyse() {
        forest.performDensityAnalysis();
        awaitAdaptation(forest);
    }

    /** Start this write on another thread in the middle of the next split or merge. */
    <T> Supplier<Future<T>> during(Callable<T> write) {
        return during(id -> write.call());
    }

    interface Write<T> {
        T on(LongEntityID copied) throws Exception;
    }

    <T> Supplier<Future<T>> during(Write<T> write) {
        var started = new ArrayList<Future<T>>();
        forest.hook = (treeId, copied) -> started.add(elsewhere(() -> write.on(copied)));
        return () -> {
            assertEquals(1, started.size(), "the split or merge never copied an entity");
            return started.get(0);
        };
    }

    /** Start a task on a thread of its own, and return once it has finished or is waiting for a lock. */
    static <T> FutureTask<T> elsewhere(Callable<T> task) {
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

    static <T> T finished(Supplier<Future<T>> started) {
        return finished(started.get());
    }

    static <T> T finished(Future<T> future) {
        assertNotNull(future, "the split or merge never copied an entity");
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the write did not finish", e);
        }
    }

    static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never got there");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    List<TreeNode<MortonKey, LongEntityID, String>> holders(LongEntityID id) {
        return forest.getAllTrees().stream().filter(t -> t.getSpatialIndex().containsEntity(id)).toList();
    }

    void assertHeldOnceInALeaf(LongEntityID id) {
        var held = holders(id);
        assertEquals(1, held.size(), () -> "entity " + id + " is held by " + held);
        assertFalse(held.get(0).isSubdivided(), "entity " + id + " is left in a split tree");
        assertEquals(held.get(0).getTreeId(), manager.getEntityLocation(id).getTreeId(), "the manager follows it");
    }

    void assertGone(LongEntityID id) {
        assertEquals(List.of(), holders(id), "entity " + id);
        assertNull(manager.getEntityLocation(id), "entity " + id);
    }
}
