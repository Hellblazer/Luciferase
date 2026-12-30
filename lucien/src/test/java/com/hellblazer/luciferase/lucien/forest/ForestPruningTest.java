// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@link Forest}'s region and within-distance queries skip a tree that cannot answer, and lose no entity to it,
 * however the entity was written (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ForestPruningTest {

    private static final byte LEVEL = 10;

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private final Forest<MortonKey, LongEntityID, String> forest = new Forest<>(ForestConfig.defaultConfig());

    private static EntityBounds cube(float origin, float side) {
        return new EntityBounds(new Point3f(origin, origin, origin),
                                new Point3f(origin + side, origin + side, origin + side));
    }

    private static Spatial around(Point3f point) {
        return new Spatial.Cube(point.x - 50, point.y - 50, point.z - 50, 100);
    }

    private List<LongEntityID> within(Point3f center, float radius) {
        var queries = new ForestSpatialQueries<>(forest);
        try {
            return queries.findEntitiesWithinDistance(center, radius);
        } finally {
            queries.shutdown();
        }
    }

    @Test
    void aQueryFarFromATreeDoesNotAskIt() {
        var near = new CountingOctree(ids);
        var far = new CountingOctree(ids);
        var empty = new CountingOctree(ids);
        var nearId = ForestTestUtil.addTreeWithBounds(forest, near, cube(0, 10_000), "near");
        ForestTestUtil.addTreeWithBounds(forest, far, cube(500_000, 10_000), "far");
        forest.addTree(empty);
        var at = new Point3f(1_000, 1_000, 1_000);
        var id = near.insert(at, LEVEL, "near");
        far.insert(new Point3f(501_000, 501_000, 501_000), LEVEL, "far");

        assertEquals(List.of(id), forest.findEntitiesInRegion(around(at)));
        assertTrue(near.asked() > 0, "the near tree");
        assertEquals(0, far.asked(), "the far tree, for a region");
        assertEquals(0, empty.asked(), "the empty tree, for a region");

        assertEquals(List.of(id), within(at, 50));
        assertTrue(near.asked() > 0, "the near tree");
        assertEquals(0, far.asked(), "the far tree, within a distance");
        assertEquals(0, empty.asked(), "the empty tree, within a distance");

        assertEquals(List.of(nearId),
                     forest.routeQuery(cube(900, 200)).map(TreeNode::getTreeId).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = { "added", "insert", "update", "managerMove", "managerRewrite", "entityWrite", "batch",
                             "stack", "parallel" })
    void aQueryFindsAnEntityWrittenOutsideItsTreesBounds(String path) {
        var start = new Point3f(1_000, 1_000, 1_000);
        var at = new Point3f(500_000, 2_000, 2_000);
        var tree = new Octree<LongEntityID, String>(ids);
        LongEntityID id = null;
        if (path.equals("added")) {
            id = tree.insert(at, LEVEL, "before the tree was added");
        }
        var treeId = ForestTestUtil.addTreeWithBounds(forest, tree, cube(0, 10_000), "tree");
        switch (path) {
            case "added" -> { }
            case "insert" -> id = tree.insert(at, LEVEL, "e");
            case "batch" -> id = tree.insertBatch(List.of(at), List.of("e"), LEVEL).getFirst();
            case "stack" -> {
                var bulk = BulkOperationConfig.highPerformance()
                                              .withStackBasedBuilder(true)
                                              .withStackBuilderThreshold(1);
                bulk.getStackBuilderConfig().withTrackInsertedIds(true);
                tree.configureBulkOperations(bulk);
                id = tree.insertBatch(List.of(at), List.of("e"), LEVEL).getFirst();
            }
            case "parallel" -> {
                try {
                    id = tree.insertBatchParallel(List.of(at), List.of("e"), LEVEL).getInsertedIds().getFirst();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            default -> {
                id = tree.insert(start, LEVEL, "e");
                // answered, and so perhaps remembered, before the write
                assertEquals(List.of(), within(at, 50));
                assertEquals(List.of(), tree.kNearestNeighbors(at, 1, 50));
                var manager = tree.getEntityManager();
                switch (path) {
                    case "update" -> tree.updateEntity(id, at, LEVEL);
                    case "managerMove" -> manager.updateEntityPosition(id, at);
                    case "managerRewrite" -> manager.createOrUpdateEntity(id, "e", at, null);
                    default -> manager.getEntity(id).setPosition(at);
                }
            }
        }

        assertEquals(List.of(id), forest.findEntitiesInRegion(around(at)), "region");
        assertEquals(List.of(id), within(at, 50), "within a distance");
        assertEquals(List.of(treeId),
                     forest.routeQuery(new EntityBounds(at, 50)).map(TreeNode::getTreeId).toList(), "routed");
        assertEquals(List.of(id), tree.kNearestNeighbors(at, 1, 50), "and the index finds it");
    }

    /** Rounding puts this entity within the radius, though the query's box as floats ends short of it. */
    /** A box reaches past the positions written to its tree, so a tree that has held one is not skipped by them. */
    @Test
    void aBoxThatReachesFarFromItsPositionIsNotPrunedAway() {
        var index = new Octree<LongEntityID, String>(ids);
        ForestTestUtil.addTreeWithBounds(forest, index, cube(0, 10_000), "boxed");
        var id = ids.generateID();
        index.insert(id, new Point3f(1_000, 1_000, 1_000), LEVEL, "box", cube(900, 40_000));

        assertEquals(List.of(id), forest.findEntitiesInRegion(around(new Point3f(30_000, 30_000, 30_000))));
    }

    @Test
    void anEntityThatRoundingPutsWithinTheRadiusDoesNotLoseItsTree() {
        var tree = new Octree<LongEntityID, String>(ids);
        forest.addTree(tree);
        var center = new Point3f(0.0625f, 100, 100);
        var radius = 1 << 20;
        var at = new Point3f(1_048_576.125f, 100, 100);
        assertTrue(center.x + radius < at.x && center.distance(at) <= radius, "the case this is about");
        var id = tree.insert(at, LEVEL, "e");

        assertEquals(new ArrayList<>(List.of(id)),
                     forest.findEntitiesInRegion(new Spatial.Sphere(center.x, center.y, center.z, radius)), "region");
        assertEquals(List.of(id), within(center, radius), "within a distance");
    }

    /** One excursion to the far corner and back, and each of many trees is asked only about where its entity is. */
    @Test
    void anExcursionDoesNotStopPruningForGood() {
        var trees = new ArrayList<CountingOctree>();
        var held = new ArrayList<LongEntityID>();
        var home = new ArrayList<Point3f>();
        var far = new Point3f(1_000_000, 1_000_000, 1_000_000);
        for (var i = 0; i < 64; i++) {
            var tree = new CountingOctree(ids);
            forest.addTree(tree);
            var at = new Point3f(1_000 + 10_000 * (i % 4), 1_000 + 10_000 * (i / 4 % 4), 1_000 + 10_000 * (i / 16));
            trees.add(tree);
            home.add(at);
            held.add(tree.insert(at, LEVEL, "e"));
        }
        for (var i = 0; i < trees.size(); i++) {
            trees.get(i).updateEntity(held.get(i), far, LEVEL);
            trees.get(i).updateEntity(held.get(i), home.get(i), LEVEL);
        }

        assertEquals(List.of(held.get(21)), forest.findEntitiesInRegion(around(home.get(21))));

        assertEquals(1, trees.stream().filter(tree -> tree.asked() > 0).count(), "trees asked");
    }

    /** A tree of many entities is worked out again once it has been asked as often as it has entities. */
    @Test
    void aTreeOfManyEntitiesRecoversAfterAsManyQueries() {
        var tree = new CountingOctree(ids);
        forest.addTree(tree);
        var held = new ArrayList<LongEntityID>();
        for (var i = 0; i < 50; i++) {
            held.add(tree.insert(new Point3f(1_000 + 100 * i, 1_000, 1_000), LEVEL, "e"));
        }
        var far = new Point3f(1_000_000, 1_000_000, 1_000_000);
        tree.updateEntity(held.get(7), far, LEVEL);
        tree.updateEntity(held.get(7), new Point3f(1_700, 1_000, 1_000), LEVEL);

        for (var i = 0; i < 49; i++) {
            forest.findEntitiesInRegion(around(far));
        }
        tree.asked();
        forest.findEntitiesInRegion(around(far));
        forest.findEntitiesInRegion(around(far));
        assertEquals(0, tree.asked(), "asked about the corner it was in");
        assertEquals(List.of(held.get(0)), forest.findEntitiesInRegion(new Spatial.Cube(975, 975, 975, 50)));
    }

    /** A removal of the outermost entity, and a clear, shrink what a tree is asked about. */
    @Test
    void removingAndClearingShrinkWhatATreeIsAskedAbout() {
        var tree = new CountingOctree(ids);
        forest.addTree(tree);
        var near = tree.insert(new Point3f(1_000, 1_000, 1_000), LEVEL, "near");
        var far = new Point3f(1_000_000, 1_000_000, 1_000_000);
        var id = tree.insert(far, LEVEL, "far");
        tree.removeEntity(id);

        // two queries: the tree has one entity
        forest.findEntitiesInRegion(around(far));
        tree.asked();
        forest.findEntitiesInRegion(around(far));
        assertEquals(0, tree.asked(), "asked after the removal");
        assertEquals(List.of(near), forest.findEntitiesInRegion(around(new Point3f(1_000, 1_000, 1_000))));

        tree.clear();
        tree.asked();
        assertEquals(List.of(), forest.findEntitiesInRegion(around(new Point3f(1_000, 1_000, 1_000))));
        assertEquals(0, tree.asked(), "asked after the clear");
        assertNull(tree.getEntityManager().positionExtent());
    }
}
