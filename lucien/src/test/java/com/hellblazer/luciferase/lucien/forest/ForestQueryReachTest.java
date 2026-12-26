// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A forest's ray, frustum and distance queries leave out trees they can rule out without their locks. Their answers are
 * those of asking every tree.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestQueryReachTest {

    private static final int   QUERIES = 300;
    private static final float REGION  = 1000;

    private final Random                                       random    = new Random(8127);
    private final List<Point3f>                                positions = new ArrayList<>();
    private final Map<LongEntityID, Point3f>                   held      = new HashMap<>();
    private final Forest<MortonKey, LongEntityID, String>      forest    = new Forest<>();
    private final List<Octree<LongEntityID, String>>           trees     = new ArrayList<>();

    /** Eight trees, each with its positions in one octant of a cube at {@code base}; half of them hold boxes too. */
    private void scene(float base) {
        var ids = new SequentialLongIDGenerator();
        for (var octant = 0; octant < 8; octant++) {
            var tree = new Octree<LongEntityID, String>(ids, 4, (byte) 20);
            forest.addTree(tree);
            trees.add(tree);
            for (var i = 0; i < 6; i++) {
                var at = new Point3f(base + REGION * ((octant & 1) + 0.1f + 0.8f * random.nextFloat()),
                                     base + REGION * ((octant >> 1 & 1) + 0.1f + 0.8f * random.nextFloat()),
                                     base + REGION * ((octant >> 2 & 1) + 0.1f + 0.8f * random.nextFloat()));
                positions.add(at);
                var id = ids.generateID();
                held.put(id, at);
                if (octant >= 4 && i % 2 == 0) {
                    var reach = 50 + 300 * random.nextFloat();
                    tree.insert(id, at, (byte) 8, "boxed",
                                new EntityBounds(new Point3f(at.x - reach, at.y - 5, at.z - 5),
                                                 new Point3f(at.x + 5, at.y + reach, at.z + 5)));
                } else {
                    tree.insert(id, at, (byte) 8, "point");
                }
            }
        }
    }

    private Point3f anywhere(float base) {
        return new Point3f(base + 2 * REGION * random.nextFloat(), base + 2 * REGION * random.nextFloat(),
                           base + 2 * REGION * random.nextFloat());
    }

    /** A position held, moved off by up to {@code off}. */
    private Point3f near(float off) {
        var at = positions.get(random.nextInt(positions.size()));
        return new Point3f(at.x + off * (random.nextFloat() - 0.5f), at.y + off * (random.nextFloat() - 0.5f),
                           at.z + off * (random.nextFloat() - 0.5f));
    }

    /** The second base is where a float position is exact to no better than the radius a point is hit at. */
    @ParameterizedTest
    @ValueSource(floats = { 0, 1_000_000 })
    void theAnswersAreThoseOfAskingEveryTree(float base) {
        scene(base);
        var queries = new ForestSpatialQueries<>(forest);
        var hits = 0;
        var seen = 0;
        var near = 0;
        for (var query = 0; query < QUERIES; query++) {
            var eye = anywhere(base);
            var target = query % 2 == 0 ? near(0.2f) : anywhere(base);
            var toward = new Vector3f(target.x - eye.x, target.y - eye.y, target.z - eye.z);
            var ray = new Ray3D(eye, toward,
                                query % 3 == 0 ? Ray3D.UNBOUNDED : toward.length() * (0.5f + random.nextFloat()));
            var all = new HashSet<LongEntityID>();
            var first = Float.MAX_VALUE;
            for (var tree : trees) {
                tree.rayIntersectAll(ray).forEach(hit -> all.add(hit.entityId()));
                first = Math.min(first, tree.rayIntersectFirst(ray).map(hit -> hit.distance()).orElse(Float.MAX_VALUE));
            }
            assertEquals(all, Set.copyOf(queries.rayIntersectAll(ray).stream().map(hit -> hit.entityId()).toList()),
                         "ray " + ray);
            assertEquals(first, queries.rayIntersectFirst(ray).map(hit -> hit.distance()).orElse(Float.MAX_VALUE),
                         "first of " + ray);
            hits += all.size();

            var frustum = Frustum3D.createPerspective(eye, near(40), new Vector3f(0, 1, 0),
                                                      (float) Math.toRadians(2 + 30 * random.nextFloat()), 1, 1,
                                                      50 + 2 * REGION * random.nextFloat());
            var visible = new HashSet<LongEntityID>();
            trees.forEach(tree -> visible.addAll(tree.frustumCullVisible(frustum)));
            assertEquals(visible, Set.copyOf(queries.frustumCullVisible(frustum)), "frustum of query " + query);
            assertEquals(visible, Set.copyOf(queries.frustumCullVisibleSorted(frustum, eye)), "sorted " + query);
            seen += visible.size();

            var point = near(300);
            var limit = 400 * random.nextFloat();
            var within = trees.stream()
                              .flatMap(tree -> tree.kNearestNeighbors(point, 3, limit)
                                                   .stream()
                                                   .map(id -> new Forest.Neighbor<>(id, point.distance(
                                                   tree.getEntityPosition(id)))))
                              .filter(neighbor -> neighbor.distance() <= limit)
                              .toList();
            var expected = Forest.nearest(within, 3);
            var inside = new HashSet<LongEntityID>();
            held.forEach((id, at) -> {
                if (point.distance(at) <= limit) {
                    inside.add(id);
                }
            });
            assertEquals(inside, Set.copyOf(queries.findEntitiesWithinDistance(point, limit)), "within of " + point);
            assertEquals(expected, queries.findKNearestNeighbors(point, 3, limit), "nearest to " + point);
            near += expected.size();
        }
        queries.shutdown();
        assertTrue(hits > QUERIES / 4 && seen > QUERIES && near > QUERIES / 2,
                   "the queries meet entities: rays " + hits + ", frustums " + seen + ", nearest " + near);
    }

    /** An index that refuses a negative query point still refuses it, though the query could leave its tree out. */
    @Test
    void aPointAnIndexRefusesIsStillRefused() {
        var forest = new Forest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>();
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);
        forest.addTree(tree); // holds nothing
        var queries = new ForestSpatialQueries<>(forest);
        var outside = new Point3f(-10, 5, 5);
        var away = new Ray3D(outside, new Vector3f(-1, 0, 0), 5);

        assertThrows(IllegalArgumentException.class, () -> queries.rayIntersectAll(away));
        assertThrows(IllegalArgumentException.class, () -> queries.rayIntersectFirst(away));
        assertThrows(IllegalArgumentException.class, () -> queries.findKNearestNeighbors(outside, 1, 5));
        queries.shutdown();
    }
}
