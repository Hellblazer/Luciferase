// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ray queries of a {@link Prism} whose world is not the unit cube, against a scan of every entity.
 *
 * @author hal.hildebrand
 */
class PrismRayWorldSizeTest {

    private static final float WORLD  = 1000f;
    /** The radius a ray query gives an entity without bounds (Culler.getRayEntityDistance). */
    private static final float RADIUS = 0.1f;

    @Test
    void aRayFindsAPointInAWorldLargerThanOne() {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
        var id = prism.insert(new Point3f(250, 250, 500), (byte) 4, "p");

        var hits = prism.rayIntersectAll(new Ray3D(new Point3f(250, 250, 400), new Vector3f(0, 0, 1)));

        assertEquals(List.of(id), hits.stream().map(h -> h.entityId()).toList());
    }

    /**
     * Each ray is aimed through one entity. It must be found, the nearest hit of a scan must be the first hit, and
     * nothing farther from the ray than the entity radius may be found.
     */
    @Test
    void everyRayAnswersAsAScanOfTheEntities() {
        var wrong = new ArrayList<String>();
        var rays = 0;
        for (int seed = 0; seed < 6; seed++) {
            var random = new Random(seed);
            var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
            Map<LongEntityID, Point3f> entities = new LinkedHashMap<>();
            for (int i = 0; i < 200; i++) {
                var p = point(random);
                entities.put(prism.insert(p, (byte) (1 + random.nextInt(8)), "e"), p);
            }
            var targets = new ArrayList<>(entities.keySet());
            for (int q = 0; q < 100; q++) {
                var target = targets.get(random.nextInt(targets.size()));
                // every fourth ray starts in the cell next to its target, so inside a node the ray must not skip
                var origin = q % 4 == 0 ? near(entities.get(target), random) : point(random);
                var direction = new Vector3f();
                direction.sub(entities.get(target), origin);
                if (direction.length() < 1) {
                    continue;
                }
                direction.normalize();
                var ray = new Ray3D(origin, direction);
                rays++;

                var found = prism.rayIntersectAll(ray).stream().map(h -> h.entityId()).toList();
                for (var id : found) {
                    if (distanceToRay(entities.get(id), origin, direction) > RADIUS + 0.01) {
                        wrong.add("seed " + seed + " ray " + q + " found " + id + " off the ray");
                    }
                }
                var nearest = target;
                var nearestAlong = along(entities.get(target), origin, direction);
                for (var entry : entities.entrySet()) {
                    // entities well inside the radius; those at its rim depend on the sphere test's rounding
                    if (distanceToRay(entry.getValue(), origin, direction) < RADIUS / 2) {
                        var t = along(entry.getValue(), origin, direction);
                        if (t >= 0 && !found.contains(entry.getKey())) {
                            wrong.add("seed " + seed + " ray " + q + " missed " + entry.getKey() + " at "
                                      + entry.getValue());
                        }
                        if (t >= 0 && t < nearestAlong) {
                            nearest = entry.getKey();
                            nearestAlong = t;
                        }
                    }
                }
                var first = prism.rayIntersectFirst(ray).map(h -> h.entityId()).orElse(null);
                if (!nearest.equals(first)) {
                    wrong.add("seed " + seed + " ray " + q + " first " + first + ", nearest " + nearest);
                }
            }
        }
        assertTrue(rays > 500, "too few rays: " + rays);
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong, first " + wrong.getFirst());
    }

    private static Point3f point(Random random) {
        return new Point3f(random.nextFloat() * 999, random.nextFloat() * 999, random.nextFloat() * 999);
    }

    private static Point3f near(Point3f p, Random random) {
        return new Point3f(clamp(p.x + random.nextInt(41) - 20), clamp(p.y + random.nextInt(41) - 20),
                           clamp(p.z + random.nextInt(41) - 20));
    }

    private static float clamp(float c) {
        return Math.max(0, Math.min(999, c));
    }

    private static double along(Point3f p, Point3f origin, Vector3f direction) {
        return (p.x - origin.x) * (double) direction.x + (p.y - origin.y) * (double) direction.y
               + (p.z - origin.z) * (double) direction.z;
    }

    private static double distanceToRay(Point3f p, Point3f origin, Vector3f direction) {
        var t = Math.max(0, along(p, origin, direction));
        var dx = origin.x + t * direction.x - p.x;
        var dy = origin.y + t * direction.y - p.y;
        var dz = origin.z + t * direction.z - p.z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * The ray starts inside the coarse cell that holds the nearest entity, and a fine cell further along holds another.
     * Ordered by where the ray leaves it, the coarse cell would come after the fine one and the search would stop first.
     */
    @Test
    void theNearestEntityOfTheCellTheRayStartsInIsTheFirstHit() {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
        var near = prism.insert(new Point3f(100, 100, 105), (byte) 1, "coarse");
        prism.insert(new Point3f(100, 100, 150), (byte) 10, "fine");

        var first = prism.rayIntersectFirst(new Ray3D(new Point3f(100, 100, 100), new Vector3f(0, 0, 1)));

        assertEquals(near, first.orElseThrow().entityId());
    }

    /**
     * Fifteen entities on one ray, along each axis and diagonal both ways, so that whatever order the keys have some
     * ray meets them against it.
     */
    @Test
    void theFirstHitIsTheNearestWhateverOrderTheKeysAreIn() {
        var wrong = new ArrayList<String>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
                    // a prism world holds x + y < world, so the line stays in the low triangle of the square
                    var origin = new Point3f(dx < 0 ? 420 : 20, dy < 0 ? 420 : 20, dz < 0 ? 500 : 20);
                    var direction = new Vector3f(dx, dy, dz);
                    direction.normalize();
                    LongEntityID nearest = null;
                    for (int i = 0; i < 15; i++) {
                        var p = new Point3f();
                        p.scaleAdd(10 + 27 * ((i * 7) % 15), direction, origin);
                        var id = prism.insert(p, (byte) 8, "e");
                        if (i == 0) {
                            nearest = id;
                        }
                    }
                    var first = prism.rayIntersectFirst(new Ray3D(origin, direction)).orElseThrow().entityId();
                    if (!nearest.equals(first)) {
                        wrong.add("direction " + dx + "," + dy + "," + dz + " found " + first);
                    }
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    /**
     * Rays in the plane of a cell face, through an entity on that face or one float beside it. The cell is chosen by
     * float arithmetic of its own, so the entity can be just outside the bounds computed for the cell it is filed in.
     */
    @Test
    void aRayAlongACellFaceFindsTheEntityOnIt() {
        var world = 123456.7f;
        var random = new Random(71);
        var missed = new ArrayList<Point3f>();
        for (int i = 0; i < 4000; i++) {
            var level = 1 + random.nextInt(10);
            var cell = world / (1 << level);
            var face = (1 + random.nextInt((1 << level) - 1)) * cell;
            var x = switch (i % 3) {
                case 0 -> Math.nextDown(face);
                case 1 -> face;
                default -> Math.nextUp(face);
            };
            var p = new Point3f(x, random.nextFloat() * (world - x) * 0.999f, random.nextFloat() * world * 0.999f);
            var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21);
            var id = prism.insert(p, (byte) level, "e");

            var hits = prism.rayIntersectAll(new Ray3D(new Point3f(p.x, p.y, 0), new Vector3f(0, 0, 1)));

            if (hits.stream().noneMatch(h -> h.entityId().equals(id))) {
                missed.add(p);
            }
        }
        assertEquals(0, missed.size(), () -> missed.size() + " missed, first " + missed.getFirst());
    }
}
