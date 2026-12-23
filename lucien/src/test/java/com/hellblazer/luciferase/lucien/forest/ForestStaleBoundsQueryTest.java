// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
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
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A {@link Forest}'s queries answer from its trees' indexes, whatever the trees' global bounds say: only the forest's
 * own managers keep those, so a tree written through its index has none, or stale ones. And a query that fails in one
 * tree fails, rather than answering from the others (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ForestStaleBoundsQueryTest {

    private static final byte LEVEL = 10;

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private static void withQueries(Forest<MortonKey, LongEntityID, String> forest,
                                    Consumer<ForestSpatialQueries<MortonKey, LongEntityID, String>> check) {
        for (var config : List.of(ForestSpatialQueries.QueryConfig.defaultConfig().withMinTreesForParallel(100),
                                  ForestSpatialQueries.QueryConfig.defaultConfig().withMinTreesForParallel(1)
                                                                  .withMinKForParallel(0))) {
            var queries = new ForestSpatialQueries<>(forest, config);
            try {
                check.accept(queries);
            } finally {
                queries.shutdown();
            }
        }
    }

    private static Spatial around(Point3f point) {
        return new Spatial.Cube(point.x - 50, point.y - 50, point.z - 50, 100);
    }

    private static void assertFound(Forest<MortonKey, LongEntityID, String> forest, LongEntityID id, Point3f at) {
        assertEquals(List.of(id), forest.findEntitiesInRegion(around(at)), "region at " + at);
        withQueries(forest, queries -> assertEquals(List.of(id), queries.findEntitiesWithinDistance(at, 50),
                                                    "within distance of " + at));
    }

    @Test
    void aTreeAddedWithEntitiesIsQueried() {
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var populated = new Octree<LongEntityID, String>(ids);
        var at = new Point3f(1_000, 1_000, 1_000);
        var id = populated.insert(at, LEVEL, "before the tree was added");
        var treeId = forest.addTree(populated);
        forest.addTree(new Octree<>(ids)); // empty, and without bounds

        assertFound(forest, id, at);
        var routed = forest.routeQuery(new EntityBounds(new Point3f(0, 0, 0), new Point3f(2_000, 2_000, 2_000)))
                           .map(TreeNode::getTreeId)
                           .toList();
        assertEquals(List.of(treeId), routed, "the tree that has entities and no bounds, not the empty one");
    }

    @Test
    void anEntityTakenOutsideItsTreesBoundsThroughTheIndexIsFound() {
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var treeId = ForestTestUtil.addTreeWithBounds(forest, new Octree<>(ids), new EntityBounds(
        new Point3f(0, 0, 0), new Point3f(10_000, 10_000, 10_000)), "tree");
        var index = forest.getTree(treeId).getSpatialIndex();

        var inserted = new Point3f(500_000, 1_000, 1_000);
        var first = index.insert(inserted, LEVEL, "inserted outside");
        assertFound(forest, first, inserted);

        var second = index.insert(new Point3f(5_000, 5_000, 5_000), LEVEL, "moved outside");
        var moved = new Point3f(1_000, 500_000, 1_000);
        index.updateEntity(second, moved, LEVEL);
        assertFound(forest, second, moved);
    }

    @ParameterizedTest
    @ValueSource(strings = { "nearest", "within", "ray", "frustum", "sorted" })
    void aTreeThatFailsFailsTheQuery(String query) {
        var failure = new IllegalStateException("the tree fails");
        var broken = new Octree<LongEntityID, String>(ids) {
            @Override
            public List<LongEntityID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance) {
                throw failure;
            }

            @Override
            public List<SpatialIndex.RayIntersection<LongEntityID, String>> rayIntersectAll(Ray3D ray) {
                throw failure;
            }

            @Override
            public List<LongEntityID> frustumCullVisible(Frustum3D frustum) {
                throw failure;
            }
        };
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var sound = new Octree<LongEntityID, String>(ids);
        var eye = new Point3f(1_000, 1_000, 100);
        var at = new Point3f(1_000, 1_000, 1_000);
        sound.insert(at, LEVEL, "found by a sound tree");
        broken.insert(at, LEVEL, "so that the query reaches the tree");
        forest.addTree(sound);
        forest.addTree(broken);
        var ray = new Ray3D(eye, new Vector3f(0, 0, 1), 2_000);
        var frustum = Frustum3D.createPerspective(eye, at, new Vector3f(0, 1, 0), (float) Math.toRadians(10), 1, 1,
                                                  2_000);

        withQueries(forest, queries -> assertSame(failure, assertThrows(IllegalStateException.class, () -> {
            switch (query) {
                case "nearest" -> queries.findKNearestNeighbors(at, 1, Float.MAX_VALUE);
                case "within" -> queries.findEntitiesWithinDistance(at, 50);
                case "ray" -> queries.rayIntersectAll(ray);
                case "frustum" -> queries.frustumCullVisible(frustum);
                default -> queries.frustumCullVisibleSorted(frustum, eye);
            }
        })));
    }
}
