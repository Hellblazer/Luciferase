// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whatever a forest does to its trees, a range, ray, frustum and nearest neighbour query aimed at a tracked entity
 * finds it. Each strategy runs over an octree root and a tetree root, on a box that is a cell of the tetrahedral grid
 * and on one that is not, through two splits and then, with few entities left, a merge of the split sets. The oracle is
 * the entity positions.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class AdaptiveForestQueryCompletenessTest {

    private static final int ENTITIES = 200;

    @ParameterizedTest
    @EnumSource(SubdivisionStrategy.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void everyQueryFindsEveryEntityThroughSplitsAndMerges(SubdivisionStrategy strategy) throws Exception {
        var roots = new LinkedHashMap<String, Supplier<AbstractSpatialIndex>>();
        roots.put("octree", () -> new Octree<LongEntityID, String>(new SequentialLongIDGenerator()));
        roots.put("tetree", () -> new Tetree<LongEntityID, String>(new SequentialLongIDGenerator()));
        var missed = new ArrayList<String>();
        for (var rootType : roots.entrySet()) {
            for (var side : new float[] { 1024, 1000 }) {
                var forest = forest(strategy);
                try {
                    var entities = fill(forest, rootType.getValue().get(), side);
                    var context = rootType.getKey() + " root, side " + side + ", ";
                    check(forest, entities, context + "before", missed);
                    forest.checkAndAdapt();
                    assertTrue(forest.getTreeCount() > 1, context + "the tree must split");
                    check(forest, entities, context + "after a split", missed);
                    forest.checkAndAdapt();
                    check(forest, entities, context + "after a second split", missed);
                    keepFew(forest, entities);
                    mergeLeaves(forest);
                    check(forest, entities, context + "after a merge", missed);
                } finally {
                    forest.shutdown();
                }
            }
        }
        assertEquals(List.of(), missed);
    }

    /**
     * A move between trees takes all of an entity: its box, which queries at a point of it must still answer, its
     * collision shape and its velocity history.
     */
    @ParameterizedTest
    @EnumSource(SubdivisionStrategy.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void boxedEntitiesKeepWhatTheyCarryThroughSplitsAndMerges(SubdivisionStrategy strategy) throws Exception {
        var roots = new LinkedHashMap<String, Supplier<AbstractSpatialIndex>>();
        roots.put("octree", () -> new Octree<LongEntityID, String>(new SequentialLongIDGenerator()));
        roots.put("tetree", () -> new Tetree<LongEntityID, String>(new SequentialLongIDGenerator()));
        var missed = new ArrayList<String>();
        for (var rootType : roots.entrySet()) {
            var forest = forest(strategy);
            try {
                var index = rootType.getValue().get();
                var entities = fill(forest, index, 1024);
                var boxes = new LinkedHashMap<LongEntityID, EntityBounds>();
                var shapes = new LinkedHashMap<LongEntityID, CollisionShape>();
                var random = new Random(0xb0c5);
                var n = 0;
                for (var entry : entities.entrySet()) {
                    var p = entry.getValue();
                    var id = entry.getKey();
                    if (n % 3 == 0) {
                        // filed again with a box that reaches well away from the position
                        var half = 20 + random.nextFloat() * 180;
                        var box = new EntityBounds(new Point3f(p.x - half, p.y - half, p.z - half),
                                                   new Point3f(p.x + half, p.y + half, p.z + half));
                        index.removeEntity(id);
                        index.insert(id, p, (byte) 10, "e", box);
                        boxes.put(id, box);
                    } else if (n % 7 == 1) {
                        var shape = new SphereShape(p, 30);
                        index.setCollisionShape(id, shape);
                        shapes.put(id, shape);
                        boxes.put(id, index.getEntityBounds(id));
                    }
                    var dynamics = index.getEntityManager().getOrCreateDynamics(id);
                    dynamics.updatePosition(p, 1_000);
                    dynamics.updatePosition(p, 2_000);
                    n++;
                }
                var context = rootType.getKey() + " root, ";
                forest.checkAndAdapt();
                assertTrue(forest.getTreeCount() > 1, context + "the tree must split");
                checkCarried(forest, entities, boxes, shapes, context + "after a split", missed);
                forest.checkAndAdapt();
                checkCarried(forest, entities, boxes, shapes, context + "after a second split", missed);
                keepFew(forest, entities);
                boxes.keySet().retainAll(entities.keySet());
                shapes.keySet().retainAll(entities.keySet());
                mergeLeaves(forest);
                checkCarried(forest, entities, boxes, shapes, context + "after a merge", missed);
            } finally {
                forest.shutdown();
            }
        }
        assertEquals(List.of(), missed);
    }

    private static <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> void checkCarried(
    AdaptiveForest<Key, LongEntityID, String> forest, Map<LongEntityID, Point3f> entities,
    Map<LongEntityID, EntityBounds> boxes, Map<LongEntityID, CollisionShape> shapes, String context,
    List<String> missed) {
        var queries = new ForestSpatialQueries<>(forest);
        int region = 0, ray = 0, bounds = 0, shape = 0, dynamics = 0;
        try {
            for (var id : entities.keySet()) {
                var holders = forest.getAllTrees()
                                    .stream()
                                    .map(tree -> (AbstractSpatialIndex<Key, LongEntityID, String>) tree.getSpatialIndex())
                                    .filter(index -> index.containsEntity(id))
                                    .toList();
                assertEquals(1, holders.size(), context + ": one tree holds " + id);
                var holder = holders.getFirst();
                var history = holder.getEntityManager().getDynamics(id);
                if (history == null || history.getHistoryCount() != 2) {
                    dynamics++;
                }
                if (shapes.containsKey(id) && holder.getCollisionShape(id) != shapes.get(id)) {
                    shape++;
                }
                var box = boxes.get(id);
                if (box == null) {
                    continue;
                }
                var held = holder.getEntityBounds(id);
                if (held == null || !held.getMin().equals(box.getMin()) || !held.getMax().equals(box.getMax())) {
                    bounds++;
                }
                // a point of the box away from the position
                var max = box.getMax();
                var q = new Point3f(max.x - 0.5f, max.y - 0.5f, max.z - 0.5f);
                if (!queries.findEntitiesInRegion(new Spatial.Cube(q.x - 0.25f, q.y - 0.25f, q.z - 0.25f, 0.5f))
                            .contains(id)) {
                    region++;
                }
                var along = new Ray3D(new Point3f(q.x, q.y, 0.25f), new Vector3f(0, 0, 1));
                if (queries.rayIntersectAll(along).stream().noneMatch(hit -> hit.entityId().equals(id))) {
                    ray++;
                }
            }
        } finally {
            queries.shutdown();
        }
        if (region + ray + bounds + shape + dynamics > 0) {
            missed.add(context + ": region " + region + ", ray " + ray + ", bounds " + bounds + ", shape " + shape
                       + ", dynamics " + dynamics);
        }
    }

    private static <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> void check(
    AdaptiveForest<Key, LongEntityID, String> forest, Map<LongEntityID, Point3f> entities, String context,
    List<String> missed) {
        var queries = new ForestSpatialQueries<>(forest);
        int region = 0, ray = 0, frustum = 0, nearest = 0;
        try {
            for (var entry : entities.entrySet()) {
                var id = entry.getKey();
                var p = entry.getValue();
                if (!queries.findEntitiesInRegion(new Spatial.Cube(p.x - 0.5f, p.y - 0.5f, p.z - 0.5f, 1))
                            .contains(id)) {
                    region++;
                }
                var along = new Ray3D(new Point3f(p.x, p.y, 0.25f), new Vector3f(0, 0, 1));
                if (queries.rayIntersectAll(along).stream().noneMatch(hit -> hit.entityId().equals(id))) {
                    ray++;
                }
                var camera = new Point3f(p.x, p.y, p.z + 5000);
                if (!queries.frustumCullVisible(
                Frustum3D.createPerspective(camera, p, new Vector3f(0, 1, 0), (float) Math.toRadians(10), 1, 10,
                                            20_000)).contains(id)) {
                    frustum++;
                }
                if (!queries.findKNearestNeighbors(p, 1, 1).equals(List.of(id))) {
                    nearest++;
                }
            }
        } finally {
            queries.shutdown();
        }
        if (region + ray + frustum + nearest > 0) {
            missed.add(context + ": region " + region + ", ray " + ray + ", frustum " + frustum + ", nearest "
                       + nearest);
        }
    }

    private static <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> forest(
    SubdivisionStrategy strategy) throws ReflectiveOperationException {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(10)
                                                    .minEntitiesPerTree(1000)
                                                    .densityThreshold(Float.MAX_VALUE)
                                                    .minTreeVolume(1.0f)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        var forest = new AdaptiveForest<Key, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                   new SequentialLongIDGenerator(), "complete");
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

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static Map<LongEntityID, Point3f> fill(AdaptiveForest forest, AbstractSpatialIndex index, float side) {
        var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f(side, side, side));
        var metadata = TreeMetadata.builder()
                                   .name("root")
                                   .treeType(index instanceof Octree ? TreeMetadata.TreeType.OCTREE
                                                                     : TreeMetadata.TreeType.TETREE)
                                   .property("initialBounds", new CubicBounds(box))
                                   .build();
        var root = forest.getTree(forest.addTree(index, metadata));
        var random = new Random(53);
        var ids = new SequentialLongIDGenerator();
        var entities = new LinkedHashMap<LongEntityID, Point3f>();
        for (int i = 0; i < ENTITIES; i++) {
            var p = new Point3f(1 + random.nextFloat() * (side - 2), 1 + random.nextFloat() * (side - 2),
                                1 + random.nextFloat() * (side - 2));
            var id = ids.generateID();
            index.insert(id, p, (byte) 10, "e");
            forest.trackEntityInsertion(root.getTreeId(), id, p);
            entities.put(id, p);
        }
        return entities;
    }

    /**
     * Keep five entities, half the split threshold, so that every set of a split's children can merge. In the boxed
     * test places 0 and 150 have a box of their own and places 1 and 92 a collision shape.
     */
    private static void keepFew(AdaptiveForest<?, ?, ?> forest, Map<LongEntityID, Point3f> entities) {
        var kept = Set.of(0, 1, 92, 150, ENTITIES - 1);
        ForestTestUtil.keepOnly(forest, entities, kept::contains);
        assertEquals(kept.size(), entities.size());
    }

    private static void mergeLeaves(AdaptiveForest<?, ?, ?> forest) throws ReflectiveOperationException {
        var merge = AdaptiveForest.class.getDeclaredMethod("mergeSiblingSets");
        merge.setAccessible(true);
        var trees = forest.getTreeCount();
        merge.invoke(forest);
        assertTrue(forest.getTreeCount() < trees, "leaves must merge");
    }
}
