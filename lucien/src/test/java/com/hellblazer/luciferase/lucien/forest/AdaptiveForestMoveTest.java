// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.visitor.TraversalStrategy;
import com.hellblazer.luciferase.lucien.visitor.TreeVisitor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The move of an entity from one tree of an adaptive forest to another: a query of the forest made while a split is
 * taking the entity out of its old tree waits and finds it once, or is refused when its thread must not wait, and what
 * the entity carries goes with it.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class AdaptiveForestMoveTest {

    private static final float SIDE = 1024;

    private enum Query {
        FOREST_REGION, FOREST_NEAREST, REGION, NEAREST, WITHIN_DISTANCE, RAY, FRUSTUM, FRUSTUM_SORTED;

        /** The ids the query returns, aimed at an entity at {@code p}. */
        List<LongEntityID> ask(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                               ForestSpatialQueries<MortonKey, LongEntityID, String> queries, Point3f p) {
            var region = new Spatial.Cube(p.x - 0.5f, p.y - 0.5f, p.z - 0.5f, 1);
            var camera = new Point3f(p.x, p.y, p.z + 5000);
            var frustum = Frustum3D.createPerspective(camera, p, new Vector3f(0, 1, 0), (float) Math.toRadians(2), 1,
                                                      10, 20_000);
            return switch (this) {
                case FOREST_REGION -> forest.findEntitiesInRegion(region);
                case FOREST_NEAREST -> forest.findKNearestNeighbors(p, 1);
                case REGION -> queries.findEntitiesInRegion(region);
                case NEAREST -> queries.findKNearestNeighbors(p, 1, Float.MAX_VALUE);
                case WITHIN_DISTANCE -> queries.findEntitiesWithinDistance(p, 1);
                case RAY -> queries.rayIntersectAll(new Ray3D(new Point3f(p.x, p.y, 0.25f), new Vector3f(0, 0, 1)))
                                   .stream()
                                   .map(hit -> hit.entityId())
                                   .toList();
                case FRUSTUM -> queries.frustumCullVisible(frustum);
                case FRUSTUM_SORTED -> queries.frustumCullVisibleSorted(frustum, camera);
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Query.class)
    void aQueryMadeDuringAMoveFindsTheEntityOnce(Query query) throws Exception {
        var forest = forest();
        // one tree at a time on the calling thread, so that the query's thread waits only for the move
        var queries = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                         .withMinTreesForParallel(1000)
                                                                                         .withMinKForParallel(1000));
        try {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var root = root(forest, index);
            var positions = fill(forest, index, root);
            var moved = new AtomicReference<LongEntityID>();
            var found = new AtomicReference<List<LongEntityID>>();
            var asking = new AtomicReference<Thread>();
            var waited = new AtomicBoolean();
            forest.duringHandOver = id -> {
                if (asking.get() != null) {
                    return;
                }
                moved.set(id);
                var thread = new Thread(() -> found.set(query.ask(forest, queries, positions.get((int) id.getValue()))));
                asking.set(thread);
                thread.start();
                awaitDoneOrWaiting(thread);
                waited.set(thread.isAlive());
            };

            forest.checkAndAdapt();

            assertNotNull(asking.get(), "an entity moved");
            assertTrue(waited.get(), "the query waited for the hand over");
            asking.get().join(TimeUnit.SECONDS.toMillis(10));
            assertNotNull(found.get(), "the query answered");
            assertEquals(1, Collections.frequency(found.get(), moved.get()), "times " + moved.get() + " is in "
            + found.get());
        } finally {
            queries.shutdown();
            forest.shutdown();
        }
    }

    /** The hand overs that take a forest's trees back: a set of children into their parent, and two trees into one. */
    private enum Merge {
        SIBLINGS, PAIR
    }

    @ParameterizedTest
    @CsvSource({ "SIBLINGS, FOREST_REGION", "SIBLINGS, FOREST_NEAREST", "SIBLINGS, REGION", "SIBLINGS, NEAREST",
                 "SIBLINGS, WITHIN_DISTANCE", "SIBLINGS, RAY", "SIBLINGS, FRUSTUM", "SIBLINGS, FRUSTUM_SORTED",
                 "PAIR, FOREST_REGION", "PAIR, FOREST_NEAREST", "PAIR, REGION", "PAIR, NEAREST",
                 "PAIR, WITHIN_DISTANCE", "PAIR, RAY", "PAIR, FRUSTUM", "PAIR, FRUSTUM_SORTED" })
    void aQueryMadeDuringAMergeFindsTheEntityOnce(Merge merge, Query query) throws Exception {
        var forest = forest(true);
        var queries = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                         .withMinTreesForParallel(1000)
                                                                                         .withMinKForParallel(1000));
        try {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var root = root(forest, index);
            var positions = merge == Merge.SIBLINGS ? thinnedChildren(forest, index, root)
                                                    : twoNeighbours(forest, root);
            var moved = new AtomicReference<LongEntityID>();
            var found = new AtomicReference<List<LongEntityID>>();
            var asking = new AtomicReference<Thread>();
            var waited = new AtomicBoolean();
            forest.duringHandOver = id -> {
                if (asking.get() != null) {
                    return;
                }
                moved.set(id);
                var thread = new Thread(() -> found.set(query.ask(forest, queries, positions.get(id))));
                asking.set(thread);
                thread.start();
                awaitDoneOrWaiting(thread);
                waited.set(thread.isAlive());
            };

            forest.performDensityAnalysis();

            assertNotNull(asking.get(), "an entity moved");
            assertTrue(waited.get(), "the query waited for the hand over");
            asking.get().join(TimeUnit.SECONDS.toMillis(10));
            assertNotNull(found.get(), "the query answered");
            assertEquals(1, Collections.frequency(found.get(), moved.get()), "times " + moved.get() + " is in "
            + found.get());
        } finally {
            queries.shutdown();
            forest.shutdown();
        }
    }

    /** A split root whose children hold four entities between them, few enough for the set to be taken back. */
    private static Map<LongEntityID, Point3f> thinnedChildren(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                                              Octree<LongEntityID, String> index,
                                                              TreeNode<MortonKey, LongEntityID, String> root) {
        var positions = fill(forest, index, root);
        forest.checkAndAdapt();
        assertFalse(root.isLeaf(), "fixture: the root split");
        var kept = new HashMap<LongEntityID, Point3f>();
        for (var child : forest.getLeaves()) {
            for (var id : List.copyOf(child.getSpatialIndex().getEntitiesWithPositions().keySet())) {
                if (kept.size() < 4) {
                    kept.put(id, positions.get((int) id.getValue()));
                } else {
                    child.getSpatialIndex().removeEntity(id);
                    forest.trackEntityRemoval(child.getTreeId(), id);
                }
            }
        }
        return kept;
    }

    /**
     * Two trees that are neighbours, as the boxes round their entities touch, and hold together at most half the split
     * threshold.
     */
    private static Map<LongEntityID, Point3f> twoNeighbours(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                                            TreeNode<MortonKey, LongEntityID, String> root) {
        var next = forest.getTree(forest.addTree(new Octree<LongEntityID, String>(new SequentialLongIDGenerator()),
                                                 metadata("next", SIDE)));
        var across = new float[] { 1000, SIDE - 0.5f, SIDE + 0.5f, 1100 };
        var positions = new HashMap<LongEntityID, Point3f>();
        for (var i = 0; i < across.length; i++) {
            var tree = i < 2 ? root : next;
            var position = new Point3f(across[i], 100, 100);
            var id = new LongEntityID(i);
            tree.getSpatialIndex().insert(id, position, (byte) 10, "e");
            forest.trackEntityInsertion(tree.getTreeId(), id, position);
            positions.put(id, position);
        }
        return positions;
    }

    /**
     * An entity given a box after its collision shape keeps that box, and the tree it goes to grows to the box, so that
     * a query at the far end of the box is routed there.
     */
    @Test
    void aMoveKeepsTheGivenBoxAndGrowsTheTargetToIt() throws Exception {
        var forest = forest();
        try {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var root = root(forest, index);
            fill(forest, index, root);
            var id = new LongEntityID(1000);
            var position = new Point3f(100, 100, 100);
            index.insert(id, position, (byte) 10, "boxed");
            forest.trackEntityInsertion(root.getTreeId(), id, position);
            index.setCollisionShape(id, new SphereShape(position, 20));
            // it reaches into the octant past the one that holds its position
            var box = new EntityBounds(new Point3f(97, 97, 97), new Point3f(900, 103, 103));
            index.getEntityManager().setEntityBounds(id, box);

            forest.checkAndAdapt();

            assertFalse(index.containsEntity(id), "the entity moved");
            var holder = forest.getLeaves()
                               .stream()
                               .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                               .findFirst()
                               .orElseThrow();
            var held = holder.getSpatialIndex().getEntityBounds(id);
            assertEquals(box.getMin(), held.getMin());
            assertEquals(box.getMax(), held.getMax());
            var farEnd = new Point3f(899, 100, 100);
            assertTrue(forest.routeQuery(new EntityBounds(farEnd, farEnd)).anyMatch(tree -> tree == holder),
                       "a query at the far end of the box is routed to the tree that holds it");
        } finally {
            forest.shutdown();
        }
    }

    private static void awaitDoneOrWaiting(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.isAlive() && thread.getState() != Thread.State.WAITING) {
            assertTrue(System.nanoTime() < deadline, "the query neither answered nor waited");
            Thread.onSpinWait();
        }
    }

    /** A forest whose adaptations run on the calling thread. */
    private static AdaptiveForest<MortonKey, LongEntityID, String> forest() throws ReflectiveOperationException {
        return forest(false);
    }

    private static AdaptiveForest<MortonKey, LongEntityID, String> forest(boolean merging)
    throws ReflectiveOperationException {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(10)
                                                    .minEntitiesPerTree(1000)
                                                    .densityThreshold(Float.MAX_VALUE)
                                                    .minTreeVolume(1.0f)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(merging)
                                                    .build();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                        new SequentialLongIDGenerator(), "move");
        var field = AdaptiveForest.class.getDeclaredField("adaptationExecutor");
        field.setAccessible(true);
        ((ScheduledExecutorService) field.get(forest)).shutdownNow();
        field.set(forest, new ScheduledThreadPoolExecutor(1) {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        return forest;
    }

    private static TreeNode<MortonKey, LongEntityID, String> root(
    AdaptiveForest<MortonKey, LongEntityID, String> forest, Octree<LongEntityID, String> index) {
        return forest.getTree(forest.addTree(index, metadata("root", 0)));
    }

    /** A cubic tree of side {@link #SIDE} that starts at {@code x} on the x axis. */
    private static TreeMetadata metadata(String name, float x) {
        return TreeMetadata.builder()
                           .name(name)
                           .treeType(TreeMetadata.TreeType.OCTREE)
                           .property("initialBounds", new CubicBounds(
                           new EntityBounds(new Point3f(x, 0, 0), new Point3f(x + SIDE, SIDE, SIDE))))
                           .build();
    }

    /** Thirty points, ids 0 to 29: enough for the root to split. */
    private static List<Point3f> fill(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                      Octree<LongEntityID, String> index,
                                      TreeNode<MortonKey, LongEntityID, String> root) {
        var random = new Random(53);
        var positions = new ArrayList<Point3f>();
        for (var i = 0; i < 30; i++) {
            var p = new Point3f(1 + random.nextFloat() * (SIDE - 2), 1 + random.nextFloat() * (SIDE - 2),
                                1 + random.nextFloat() * (SIDE - 2));
            var id = new LongEntityID(i);
            index.insert(id, p, (byte) 10, "e");
            forest.trackEntityInsertion(root.getTreeId(), id, p);
            positions.add(p);
        }
        return positions;
    }

    /**
     * A query that would have to wait for a hand-over, made from a traversal of the tree being split: the split waits
     * for the traversal, so the query is refused, and the split then completes.
     */
    @ParameterizedTest
    @EnumSource(Query.class)
    void aQueryFromATraversalOfTheTreeBeingSplitIsRefused(Query query) throws Exception {
        var forest = forest();
        var queries = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                         .withMinTreesForParallel(1000)
                                                                                         .withMinKForParallel(1000));
        try {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var root = root(forest, index);
            var positions = fill(forest, index, root);
            var split = new Thread(forest::checkAndAdapt);
            var answer = new AtomicReference<Object>();
            var traversal = new Thread(() -> index.traverse(duringTheFirstNode(() -> {
                split.start();
                awaitHandOver(forest);
                try {
                    answer.set(query.ask(forest, queries, positions.get(0)));
                } catch (Throwable e) {
                    answer.set(e);
                }
            }), TraversalStrategy.DEPTH_FIRST));
            // a regression leaves both threads blocked for good: they must not keep the JVM up
            split.setDaemon(true);
            traversal.setDaemon(true);

            traversal.start();
            traversal.join(TimeUnit.SECONDS.toMillis(10));

            assertFalse(traversal.isAlive(), "the query did not wait");
            var refusal = assertInstanceOf(IllegalStateException.class, answer.get(), "answer " + answer.get());
            assertTrue(refusal.getMessage().contains("must not wait"), refusal.getMessage());
            split.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(split.isAlive(), "the split completed");
            assertFalse(root.isLeaf(), "the tree split");
            assertEquals(1, query.ask(forest, queries, positions.get(0))
                                 .stream()
                                 .filter(new LongEntityID(0)::equals)
                                 .count(), "the same query, holding nothing, finds the entity");
        } finally {
            queries.shutdown();
            forest.shutdown();
        }
    }

    /** With no hand-over running there is nothing to wait for, so a traversal's query is answered. */
    @Test
    void aQueryFromATraversalIsAnsweredWhileNothingMoves() throws Exception {
        var forest = forest();
        try {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var root = root(forest, index);
            var positions = fill(forest, index, root);
            var found = new AtomicReference<List<LongEntityID>>();

            index.traverse(duringTheFirstNode(() -> found.set(forest.findKNearestNeighbors(positions.get(0), 1))),
                           TraversalStrategy.DEPTH_FIRST);

            assertEquals(List.of(new LongEntityID(0)), found.get());
        } finally {
            forest.shutdown();
        }
    }

    /**
     * A change listener told from inside a managed write holds the manager's lock, and its thread must not wait: its
     * query is refused while a hand-over runs.
     */
    @Test
    void aQueryFromAListenerInsideAManagedWriteDuringAHandOverIsRefused() throws Exception {
        var forest = forest();
        try {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var root = root(forest, index);
            var manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator());
            var positions = fill(forest, index, root);
            var other = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var otherId = forest.addTree(other, TreeMetadata.builder()
                                                           .name("other")
                                                           .treeType(TreeMetadata.TreeType.OCTREE)
                                                           .build());
            var split = new Thread(() -> forest.checkAndAdapt());
            var answer = new AtomicReference<Object>();
            var handingOver = new CountDownLatch(1);
            var asked = new CountDownLatch(1);
            forest.duringHandOver = id -> {
                handingOver.countDown();
                await(asked);
            };
            other.getEntityManager().addChangeListener(changed -> {
                split.start();
                await(handingOver);
                try {
                    answer.set(forest.findKNearestNeighbors(positions.get(0), 1));
                } catch (Throwable e) {
                    answer.set(e);
                } finally {
                    asked.countDown();
                }
            });
            var write = new Thread(() -> manager.insertInto(otherId, new LongEntityID(5000), "other",
                                                            new Point3f(2000, 2000, 2000), null));
            split.setDaemon(true);
            write.setDaemon(true);

            write.start();
            write.join(TimeUnit.SECONDS.toMillis(10));

            assertFalse(write.isAlive(), "the query did not wait");
            assertInstanceOf(IllegalStateException.class, answer.get(), "answer " + answer.get());
            split.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(split.isAlive(), "the split completed");
            assertFalse(root.isLeaf(), "the tree split");
        } finally {
            forest.shutdown();
        }
    }

    private static TreeVisitor<MortonKey, LongEntityID, String> duringTheFirstNode(Runnable action) {
        var done = new AtomicBoolean();
        return (node, level, parent) -> {
            if (done.compareAndSet(false, true)) {
                action.run();
            }
            return true;
        };
    }

    /** Wait until the split is handing over, and so blocked on what this thread holds. */
    private static void awaitHandOver(AdaptiveForest<MortonKey, LongEntityID, String> forest) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!forest.moves.isWriteLocked()) {
            assertTrue(System.nanoTime() < deadline, "the split never began to hand over");
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never got there");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
