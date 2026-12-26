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

    /**
     * The single prism test in world coordinates, against clipping the ray by the prism's five faces in double. Rays
     * within a thousandth of the cell of a face are left out: there the two float answers may differ.
     */
    @Test
    void theIntersectorAnswersInWorldCoordinatesAsClippingByTheFaces() {
        var random = new Random(73);
        var wrong = new ArrayList<String>();
        for (var world : new float[] { 1, WORLD, 123456.7f }) {
            var hits = 0;
            var misses = 0;
            for (int i = 0; i < 3000; i++) {
                var level = random.nextInt(13);
                var x = random.nextFloat() * 0.999f;
                var y = random.nextFloat() * 0.999f;
                var z = random.nextFloat() * 0.999f;
                var prism = PrismKey.fromWorldCoordinates(x, y, z, level);
                var cell = world / (double) (1 << level);
                // aim near the cell, from a few cells away; every third ray starts at the point the cell was found by
                var at = new Point3f(x * world, y * world, z * world);
                var target = around(at, cell, random);
                var origin = i % 3 == 0 ? at : around(at, 4 * cell, random);
                var direction = new Vector3f();
                direction.sub(target, origin);
                if (direction.length() < cell / 100) {
                    continue;
                }
                direction.normalize();
                var ray = new Ray3D(origin, direction);
                var within = clip(prism, world, ray, -cell / 1000);
                var around = clip(prism, world, ray, cell / 1000);

                var result = PrismRayIntersector.intersectRayPrism(ray, prism, world);

                if (within != null) {
                    hits++;
                    var exact = clip(prism, world, ray, 0);
                    var tolerance = cell / 1000 + 8 * Math.ulp(world);
                    if (!result.hit || Math.abs(result.tNear - exact[0]) > tolerance
                        || Math.abs(result.tFar - exact[1]) > tolerance) {
                        wrong.add("world " + world + " level " + level + " ray " + i + " expected " + exact[0] + ".."
                                  + exact[1] + " got " + result.hit + " " + result.tNear + ".." + result.tFar);
                    }
                } else if (around == null) {
                    misses++;
                    if (result.hit) {
                        wrong.add("world " + world + " level " + level + " ray " + i + " hit a prism it misses");
                    }
                }
            }
            assertTrue(hits > 500 && misses > 500, "world " + world + ": " + hits + " hits, " + misses + " misses");
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong, first " + wrong.getFirst());
    }

    @Test
    void theIntersectorStopsAtTheRaysMaximumDistance() {
        var prism = PrismKey.fromWorldCoordinates(0.6f, 0.2f, 0.5f, 3);
        var origin = new Point3f(600, 200, 10);
        var up = new Vector3f(0, 0, 1);
        var entry = 500 - origin.z;

        var reaching = PrismRayIntersector.intersectRayPrism(new Ray3D(origin, up, entry + 1), prism, WORLD);
        var short_ = PrismRayIntersector.intersectRayPrism(new Ray3D(origin, up, entry - 1), prism, WORLD);

        assertTrue(reaching.hit);
        assertEquals(entry, reaching.tNear, 0.01f);
        assertEquals(new Point3f(600, 200, 500), reaching.nearPoint);
        assertTrue(!short_.hit, "the prism is beyond the ray's reach");
        assertTrue(PrismRayIntersector.intersectRayAABB(new Ray3D(origin, up), prism, WORLD));
        assertEquals(entry, PrismRayIntersector.findEntryExitPoints(new Ray3D(origin, up), prism, WORLD)[0], 0.01f);
    }

    private static Point3f around(Point3f at, double reach, Random random) {
        return new Point3f((float) (at.x + (random.nextDouble() - 0.5) * 2 * reach),
                           (float) (at.y + (random.nextDouble() - 0.5) * 2 * reach),
                           (float) (at.z + (random.nextDouble() - 0.5) * 2 * reach));
    }

    /**
     * Where the ray runs inside the prism of the given world size with every face moved out by {@code grow}: its entry
     * and exit distances, or null when it does not.
     */
    private static double[] clip(PrismKey prism, float world, Ray3D ray, double grow) {
        var vertices = PrismGeometry.getVertices(prism);
        double enter = 0;
        double exit = Double.MAX_VALUE;
        var planes = new ArrayList<double[]>();
        var centreX = (vertices.get(0).x + vertices.get(1).x + vertices.get(2).x) / 3.0 * world;
        var centreY = (vertices.get(0).y + vertices.get(1).y + vertices.get(2).y) / 3.0 * world;
        for (int i = 0; i < 3; i++) {
            var a = vertices.get(i);
            var b = vertices.get((i + 1) % 3);
            double nx = -(b.y - a.y), ny = b.x - a.x;
            var length = Math.hypot(nx, ny);
            var sign = nx * (centreX - a.x * (double) world) + ny * (centreY - a.y * (double) world) < 0 ? 1 : -1;
            nx *= sign / length;
            ny *= sign / length;
            // outward normal and offset: inside where n.p <= d
            planes.add(new double[] { nx, ny, 0, nx * a.x * world + ny * a.y * world });
        }
        planes.add(new double[] { 0, 0, -1, -(double) vertices.get(0).z * world });
        planes.add(new double[] { 0, 0, 1, (double) vertices.get(3).z * world });
        var o = ray.origin();
        var d = ray.direction();
        for (var plane : planes) {
            var toward = plane[0] * d.x + plane[1] * d.y + plane[2] * d.z;
            var room = plane[3] + grow - (plane[0] * o.x + plane[1] * o.y + plane[2] * o.z);
            if (toward == 0) {
                if (room < 0) {
                    return null;
                }
            } else if (toward > 0) {
                exit = Math.min(exit, room / toward);
            } else {
                enter = Math.max(enter, room / toward);
            }
        }
        return enter < exit ? new double[] { enter, exit } : null;
    }
}
