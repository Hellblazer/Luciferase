// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every query of a {@link Forest} finds an entity that a direct write of a tree's entity manager has moved, where it now
 * is: inside its tree's global bounds, or outside every tree's (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ForestAwayEntityQueryTest {

    private static final byte LEVEL = 10;

    /** Where the moved entity ends up: no other entity is near either place. */
    private static Point3f destination(String where) {
        return where.equals("inside") ? new Point3f(90_000, 90_000, 90_000) : new Point3f(500_000, 90_000, 90_000);
    }

    /**
     * Two trees of twenty entities each, their global bounds far apart in x, and one entity of the first tree moved by a
     * direct write. Runs {@code queries} with a forest that asks its trees one after another, then with one that asks
     * them in parallel.
     */
    private static void moved(String where,
                              BiConsumer<Forest<MortonKey, LongEntityID, String>, ForestSpatialQueries<MortonKey, LongEntityID, String>> check,
                              LongEntityID[] mover, Point3f to) {
        var random = new Random(0xa3a7);
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var ids = new SequentialLongIDGenerator();
        var trees = new String[2];
        for (int tree = 0; tree < trees.length; tree++) {
            var x = 200_000f * tree;
            trees[tree] = ForestTestUtil.addTreeWithBounds(forest, new Octree<>(ids), new EntityBounds(
            new Point3f(x, 0, 0), new Point3f(x + 100_000, 100_000, 100_000)), "tree_" + tree);
            var index = forest.getTree(trees[tree]).getSpatialIndex();
            for (int i = 0; i < 20; i++) {
                index.insert((LongEntityID) ids.generateID(),
                             new Point3f(x + random.nextInt(50_000), random.nextInt(50_000), random.nextInt(50_000)),
                             LEVEL, "e");
            }
        }
        var index = forest.getTree(trees[0]).getSpatialIndex();
        mover[0] = (LongEntityID) ids.generateID();
        index.insert(mover[0], new Point3f(25_000, 25_000, 25_000), LEVEL, "mover");
        index.getEntityManager().updateEntityPosition(mover[0], to);

        for (var config : List.of(ForestSpatialQueries.QueryConfig.defaultConfig().withMinTreesForParallel(100),
                                  ForestSpatialQueries.QueryConfig.defaultConfig().withMinTreesForParallel(1)
                                                                  .withMinKForParallel(0))) {
            var queries = new ForestSpatialQueries<>(forest, config);
            try {
                check.accept(forest, queries);
            } finally {
                queries.shutdown();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({ "inside", "outside" })
    void aRegionQueryFindsIt(String where) {
        var to = destination(where);
        var mover = new LongEntityID[1];
        var regions = List.<Spatial>of(new Spatial.Cube(to.x - 50, to.y - 50, to.z - 50, 100),
                                       new Spatial.aabb(to.x - 50, to.y - 50, to.z - 50, to.x + 50, to.y + 50,
                                                        to.z + 50),
                                       new Spatial.Sphere(to.x, to.y, to.z, 50));
        moved(where, (forest, queries) -> {
            for (var region : regions) {
                assertEquals(List.of(mover[0]), forest.findEntitiesInRegion(region), region.toString());
                assertEquals(List.of(mover[0]), queries.findEntitiesInRegion(region), region.toString());
            }
            // and it is no longer where it was
            assertEquals(List.of(), forest.findEntitiesInRegion(new Spatial.Cube(24_950, 24_950, 24_950, 100)));
        }, mover, to);
    }

    @ParameterizedTest
    @CsvSource({ "inside", "outside" })
    void aNearestNeighbourQueryFindsIt(String where) {
        var to = destination(where);
        var mover = new LongEntityID[1];
        moved(where, (forest, queries) -> {
            assertEquals(List.of(mover[0]), forest.findKNearestNeighbors(to, 1));
            assertEquals(List.of(mover[0]), queries.findKNearestNeighbors(to, 1, Float.MAX_VALUE));
        }, mover, to);
    }

    @ParameterizedTest
    @CsvSource({ "inside", "outside" })
    void aWithinDistanceQueryFindsIt(String where) {
        var to = destination(where);
        var mover = new LongEntityID[1];
        moved(where, (forest, queries) -> assertEquals(List.of(mover[0]), queries.findEntitiesWithinDistance(to, 50)),
              mover, to);
    }

    @ParameterizedTest
    @CsvSource({ "inside", "outside" })
    void aRayFindsIt(String where) {
        var to = destination(where);
        var mover = new LongEntityID[1];
        var ray = new Ray3D(new Point3f(to.x, to.y, to.z - 1_000), new Vector3f(0, 0, 1), 2_000);
        moved(where, (forest, queries) -> {
            assertEquals(List.of(mover[0]),
                         queries.rayIntersectAll(ray).stream().map(hit -> hit.entityId()).toList());
            assertEquals(mover[0], queries.rayIntersectFirst(ray).orElseThrow().entityId());
        }, mover, to);
    }

    @ParameterizedTest
    @CsvSource({ "inside", "outside" })
    void aFrustumCullFindsIt(String where) {
        var to = destination(where);
        var mover = new LongEntityID[1];
        var eye = new Point3f(to.x, to.y, to.z - 1_000);
        var frustum = Frustum3D.createPerspective(eye, to, new Vector3f(0, 1, 0), (float) Math.toRadians(10), 1, 1,
                                                  2_000);
        moved(where, (forest, queries) -> {
            assertEquals(List.of(mover[0]), queries.frustumCullVisible(frustum));
            assertEquals(List.of(mover[0]), queries.frustumCullVisibleSorted(frustum, eye));
        }, mover, to);
    }

    /**
     * A tree that is empty when the query begins is still looked at when its turn comes: the entity moves into it while
     * the tree before it is asked. One thread in the pool, so that the parallel query asks the trees in order too.
     */
    @ParameterizedTest
    @ValueSource(ints = { 100, 1 })
    void aWithinDistanceQueryFindsAnEntityThatEntersAnEmptyTreeAsItRuns(int minTreesForParallel) {
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var ids = new SequentialLongIDGenerator();
        var whileAsked = new AtomicReference<Runnable>();
        var first = new Octree<LongEntityID, String>(ids) {
            @Override
            public List<LongEntityID> kNearestNeighbors(Point3f point, int k, float maxDistance) {
                var hook = whileAsked.getAndSet(null);
                if (hook != null) {
                    hook.run();
                }
                return super.kNearestNeighbors(point, k, maxDistance);
            }
        };
        var second = new Octree<LongEntityID, String>(ids);
        forest.addTree(first);
        forest.addTree(second);
        var at = new Point3f(1_000, 1_000, 1_000);
        var staying = first.insert(at, LEVEL, "staying");
        var entering = new AtomicReference<LongEntityID>();
        whileAsked.set(() -> entering.set(second.insert(at, LEVEL, "entering")));
        var queries = new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                        .withParallelism(1)
                                                                                        .withMinTreesForParallel(
                                                                                        minTreesForParallel));
        try {
            var found = queries.findEntitiesWithinDistance(at, 50);

            assertEquals(Set.of(staying, entering.get()), Set.copyOf(found));
        } finally {
            queries.shutdown();
        }
    }
}
