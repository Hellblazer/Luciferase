// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Trees that number their entities alike, against the forest's contract that an id names one entity: a query answers
 * with each id once, and one tree's entity does not hide another's from an answer (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ForestSharedIdQueryTest {

    private static final byte LEVEL = 10;

    private final Forest<MortonKey, LongEntityID, String> forest = new Forest<>(ForestConfig.defaultConfig());

    private Octree<LongEntityID, String> tree() {
        var tree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        forest.addTree(tree);
        return tree;
    }

    /** Each tree holds one of the two ids in the region and the other outside it, so either order of trees shows it. */
    @Test
    void anEntityOfOneTreeOutsideTheRegionDoesNotHideTheOtherTrees() {
        var a = tree();
        var b = tree();
        var inside = new Point3f(5_000, 5_000, 5_000);
        var outside = new Point3f(100, 100, 100);
        var first = a.insert(outside, LEVEL, "A");
        var second = a.insert(inside, LEVEL, "A");
        assertEquals(first, b.insert(inside, LEVEL, "B"), "both trees number from the same start");
        assertEquals(second, b.insert(outside, LEVEL, "B"), "both trees number from the same start");
        // Away from its nodes, so that a query of the tree tests it whatever the region
        var away = new Point3f(900_000, 900_000, 900_000);
        a.getEntityManager().updateEntityPosition(first, away);
        b.getEntityManager().updateEntityPosition(second, away);

        var found = forest.findEntitiesInRegion(new Spatial.Cube(4_900, 4_900, 4_900, 200));

        assertEquals(2, found.size(), found.toString());
        assertEquals(Set.of(first, second), Set.copyOf(found));
    }

    @Test
    void everyQueryAnswersWithAnIdOnce() {
        var a = tree();
        var b = tree();
        var id = a.insert(new Point3f(1_000, 1_000, 1_000), LEVEL, "A");
        b.insert(new Point3f(1_100, 1_000, 1_000), LEVEL, "B");
        var point = new Point3f(1_050, 1_000, 1_000);
        var queries = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                        .withMinTreesForParallel(100));
        var parallel = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                         .withMinTreesForParallel(1)
                                                                                         .withMinKForParallel(0));
        try {
            var once = List.of(id);
            assertEquals(once, forest.findEntitiesInRegion(new Spatial.Cube(900, 900, 900, 300)));
            assertEquals(once, forest.findKNearestNeighbors(point, 5));
            var ray = new Ray3D(new Point3f(0, 1_000, 1_000), new Vector3f(1, 0, 0));
            for (var each : List.of(queries, parallel)) {
                assertEquals(once, each.findKNearestNeighbors(point, 5, Float.MAX_VALUE));
                assertEquals(once, each.findEntitiesWithinDistance(point, 200));
                assertEquals(once, each.rayIntersectAll(ray).stream().map(hit -> hit.entityId()).toList());
            }
        } finally {
            queries.shutdown();
            parallel.shutdown();
        }
    }

    /** The ids both trees hand out are one id each to the query: the nearer of the two copies is the one that counts. */
    @Test
    void aHierarchicalNearestQueryCountsTheNearerEntityOfASharedId() {
        var hierarchy = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        var upper = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var lower = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        hierarchy.addTree(upper, atLevel(0));
        hierarchy.addTree(lower, atLevel(1));
        var point = new Point3f(1_000, 1_000, 1_000);
        var shared = upper.insert(new Point3f(9_000, 1_000, 1_000), LEVEL, "far");
        assertEquals(shared, lower.insert(new Point3f(1_010, 1_000, 1_000), LEVEL, "near"),
                     "both trees number from the same start");
        var middle = lower.insert(new Point3f(1_500, 1_000, 1_000), LEVEL, "middle");

        assertEquals(List.of(shared), hierarchy.hierarchicalKNN(point, 1));
        assertEquals(List.of(shared, middle), hierarchy.hierarchicalKNN(point, 2));
        assertEquals(List.of(shared, middle), hierarchy.hierarchicalKNN(point, 5));
    }

    /** The nearer copy seen first, in the level asked first, is not replaced by a farther one seen after it. */
    @Test
    void aHierarchicalNearestQueryKeepsTheNearerCopyItSawFirst() {
        var hierarchy = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        var upper = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var lower = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        hierarchy.addTree(upper, atLevel(0));
        hierarchy.addTree(lower, atLevel(1));
        var point = new Point3f(1_000, 1_000, 1_000);
        var shared = upper.insert(new Point3f(1_010, 1_000, 1_000), LEVEL, "near");
        assertEquals(shared, lower.insert(new Point3f(9_000, 1_000, 1_000), LEVEL, "far"),
                     "both trees number from the same start");
        var middle = lower.insert(new Point3f(1_500, 1_000, 1_000), LEVEL, "middle");

        assertEquals(List.of(shared, middle), hierarchy.hierarchicalKNN(point, 2));
        assertEquals(List.of(shared, middle), hierarchy.hierarchicalKNN(point, 5));
    }

    @Test
    void aSortedFrustumCullAnswersWithASharedIdOnceAtItsNearerEntity() {
        var a = tree();
        var b = tree();
        var shared = a.insert(new Point3f(1_000, 1_000, 8_000), LEVEL, "far");
        assertEquals(shared, b.insert(new Point3f(1_000, 1_000, 2_000), LEVEL, "near"),
                     "both trees number from the same start");
        var middle = b.insert(new Point3f(1_000, 1_000, 5_000), LEVEL, "middle");
        var eye = new Point3f(1_000, 1_000, 100);
        var frustum = Frustum3D.createPerspective(eye, new Point3f(1_000, 1_000, 10_000), new Vector3f(0, 1, 0),
                                                  (float) Math.toRadians(30), 1, 1, 20_000);
        var queries = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                        .withMinTreesForParallel(100));
        var parallel = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                         .withMinTreesForParallel(1));
        try {
            for (var each : List.of(queries, parallel)) {
                assertEquals(List.of(shared, middle), each.frustumCullVisibleSorted(frustum, eye));
            }
        } finally {
            queries.shutdown();
            parallel.shutdown();
        }
    }

    private static TreeMetadata atLevel(int level) {
        return TreeMetadata.builder()
                           .name("level" + level)
                           .treeType(TreeMetadata.TreeType.OCTREE)
                           .property("hierarchyLevel", level)
                           .build();
    }
}
