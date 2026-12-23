// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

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
}
