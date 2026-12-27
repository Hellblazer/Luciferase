// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

/**
 * Where a shape meets the ground of a heightmap: the bilinear surface over its grid, with nothing beside the grid. A
 * point over the grid and under the surface is in the ground, by how far it is straight down from the surface.
 * <p>
 * A sphere or a capsule whose segment is above the ground is measured to the nearest point of the surface, so that one
 * grazing a slope is met. A shape with flat faces is measured straight down, at the places where the surface can stand
 * furthest into it, so that a peak between its corners is met.
 *
 * @author hal.hildebrand
 */
final class HeightmapContact {

    /** Points whose depths in the ground differ by no more than this are as deep as one another. */
    private static final float  AS_DEEP     = 1e-5f;
    /** Ways within this cosine of one another are much the same. */
    private static final float  SAME_WAY    = 0.999f;
    /** How many times one way across a cell and then the other is gone, in the search for its nearest point. */
    private static final int    ALTERNATIONS = 24;
    /** The most places of a capsule's segment tried before the deepest is closed in on. */
    private static final int    PLACES      = 256;
    private static final int    NARROWINGS  = 40;

    /** A place in reach of the ground: how far into it, the point of the ground met there, and the way out. */
    private record Touch(double reach, Point3f on, Vector3f normal) {
    }

    private final HeightmapShape ground;
    private final float          cell;
    private final float          top;
    private final float          west;
    private final float          north;
    private final float          east;
    private final float          south;

    private HeightmapContact(HeightmapShape ground) {
        this.ground = ground;
        this.cell = ground.getCellSize();
        var box = ground.getAABB();
        this.west = box.getMinX();
        this.north = box.getMinZ();
        this.east = box.getMaxX();
        this.south = box.getMaxZ();
        this.top = box.getMaxY();
    }

    /**
     * A ball of {@code radius} swept along the segment from {@code a} to {@code b}: a capsule, or a sphere when the two
     * are one point. A capsule lying with both ends of the part over the grid in reach of the ground has its contacts
     * there.
     */
    static CollisionResult ball(Point3f a, Point3f b, float radius, HeightmapShape heightmap) {
        return new HeightmapContact(heightmap).swept(a, b, radius);
    }

    /**
     * A shape of flat faces, each a triangle. Where one of {@code samples} is as deep as any part of the shape, the
     * contact is at the middle of the samples that deep; where the ground stands further into a face or an edge than
     * into any of them, it is there.
     */
    static CollisionResult solid(List<Point3f> samples, List<Point3f[]> faces, HeightmapShape heightmap) {
        return new HeightmapContact(heightmap).faced(samples, faces);
    }

    private CollisionResult faced(List<Point3f> samples, List<Point3f[]> faces) {
        var over = samples.stream().filter(p -> over(p.x, p.z)).toList();
        var places = new ArrayList<Point3f>();
        for (var face : faces) {
            if (Math.min(face[0].y, Math.min(face[1].y, face[2].y)) > top) {
                continue; // above the highest of the ground
            }
            for (var i = 0; i < 3; i++) {
                alongEdge(face[i], face[(i + 1) % 3], places);
            }
            underNodes(face, places);
        }
        var sampled = deepest(over);
        var found = deepest(places);
        var depth = Math.max(sampled, found);
        if (depth < 0) {
            return CollisionResult.noCollision();
        }
        if (sampled >= depth - AS_DEEP) {
            var x = 0.0f;
            var z = 0.0f;
            var count = 0;
            for (var point : over) {
                if (depthOf(point) >= sampled - AS_DEEP) {
                    x += point.x;
                    z += point.z;
                    count++;
                }
            }
            x /= count;
            z /= count;
            return CollisionResult.collisionTowardFirst(new Point3f(x, ground.getHeightAtPosition(x, z), z),
                                                        ground.getNormalAtPosition(x, z), sampled);
        }
        float lowX = Float.MAX_VALUE, highX = -Float.MAX_VALUE, lowZ = Float.MAX_VALUE, highZ = -Float.MAX_VALUE;
        for (var point : places) {
            if (depthOf(point) >= found - AS_DEEP) {
                lowX = Math.min(lowX, point.x);
                highX = Math.max(highX, point.x);
                lowZ = Math.min(lowZ, point.z);
                highZ = Math.max(highZ, point.z);
            }
        }
        var x = (lowX + highX) / 2;
        var z = (lowZ + highZ) / 2;
        // the slope from a little way to each side: on a ridge or a peak that is the middle of the slopes that meet
        var step = cell * 1e-3f;
        var normal = new Vector3f(
        (ground.getHeightAtPosition(x - step, z) - ground.getHeightAtPosition(x + step, z)) / (2 * step), 1,
        (ground.getHeightAtPosition(x, z - step) - ground.getHeightAtPosition(x, z + step)) / (2 * step));
        normal.normalize();
        return CollisionResult.collisionTowardFirst(new Point3f(x, ground.getHeightAtPosition(x, z), z), normal, found);
    }

    private float depthOf(Point3f point) {
        return ground.getHeightAtPosition(point.x, point.z) - point.y;
    }

    private float deepest(List<Point3f> points) {
        var depth = -Float.MAX_VALUE;
        for (var point : points) {
            depth = Math.max(depth, depthOf(point));
        }
        return depth;
    }

    private boolean over(double x, double z) {
        var slack = 1e-4 * cell;
        return x >= west - slack && x <= east + slack && z >= north - slack && z <= south + slack;
    }

    /**
     * The places of an edge where the ground can stand furthest into it: its ends, where it crosses a line of the grid,
     * and within a cell, where the ground along it is a parabola, at the top of that.
     */
    private void alongEdge(Point3f from, Point3f to, List<Point3f> places) {
        var cuts = new ArrayList<>(List.of(0.0, 1.0));
        crossings(from.x, to.x, west, east, cuts);
        crossings(from.z, to.z, north, south, cuts);
        cuts.sort(null);
        for (var k = 0; k + 1 < cuts.size(); k++) {
            double low = cuts.get(k), high = cuts.get(k + 1);
            var first = between(from, to, low);
            var middle = between(from, to, (low + high) / 2);
            var last = between(from, to, high);
            add(first, places);
            add(last, places);
            if (!over(middle.x, middle.z)) {
                continue;
            }
            double atFirst = depthOf(first), atMiddle = depthOf(middle), atLast = depthOf(last);
            var bend = 2 * atFirst - 4 * atMiddle + 2 * atLast;
            var slope = -3 * atFirst + 4 * atMiddle - atLast;
            var top = -slope / (2 * bend);
            if (bend < 0 && top > 0 && top < 1) {
                add(between(from, to, low + top * (high - low)), places);
            }
        }
    }

    private void add(Point3f place, List<Point3f> places) {
        if (over(place.x, place.z)) {
            places.add(place);
        }
    }

    /** Where, as a share of the way from one coordinate to the other, a line of the grid or its edge is crossed. */
    private void crossings(float from, float to, float low, float high, List<Double> cuts) {
        if (from == to) {
            return;
        }
        var first = Math.max(0, (int) Math.ceil((Math.min(from, to) - low) / cell));
        var last = Math.min(Math.round((high - low) / cell), (int) Math.floor((Math.max(from, to) - low) / cell));
        for (var line = first; line <= last; line++) {
            var at = (low + line * (double) cell - from) / (to - (double) from);
            if (at > 0 && at < 1) {
                cuts.add(at);
            }
        }
    }

    private static Point3f between(Point3f from, Point3f to, double share) {
        var point = new Point3f();
        point.interpolate(from, to, (float) share);
        return point;
    }

    /** The places of a face straight under or over a node of the grid. */
    private void underNodes(Point3f[] face, List<Point3f> places) {
        double ax = face[0].x, az = face[0].z;
        double bx = face[1].x - ax, bz = face[1].z - az;
        double cx = face[2].x - ax, cz = face[2].z - az;
        var area = bx * cz - bz * cx;
        if (area == 0) {
            return; // upright: its edges have it
        }
        var lowX = Math.min(face[0].x, Math.min(face[1].x, face[2].x));
        var highX = Math.max(face[0].x, Math.max(face[1].x, face[2].x));
        var lowZ = Math.min(face[0].z, Math.min(face[1].z, face[2].z));
        var highZ = Math.max(face[0].z, Math.max(face[1].z, face[2].z));
        var firstX = Math.max(0, (int) Math.ceil((lowX - west) / cell));
        var lastX = Math.min(ground.getWidth() - 1, (int) Math.floor((highX - west) / cell));
        var firstZ = Math.max(0, (int) Math.ceil((lowZ - north) / cell));
        var lastZ = Math.min(ground.getDepth() - 1, (int) Math.floor((highZ - north) / cell));
        for (var i = firstX; i <= lastX; i++) {
            for (var j = firstZ; j <= lastZ; j++) {
                var x = west + i * cell;
                var z = north + j * cell;
                var s = ((x - ax) * cz - (z - az) * cx) / area;
                var t = (bx * (z - az) - bz * (x - ax)) / area;
                if (s >= 0 && t >= 0 && s + t <= 1) {
                    var y = face[0].y + s * (face[1].y - face[0].y) + t * (face[2].y - face[0].y);
                    places.add(new Point3f(x, (float) y, z));
                }
            }
        }
    }

    private CollisionResult swept(Point3f a, Point3f b, float radius) {
        // clear above the highest of the ground, or clear to one side of the grid
        if (Math.min(a.y, b.y) - radius > top || Math.max(a.x, b.x) + radius < west
            || Math.min(a.x, b.x) - radius > east || Math.max(a.z, b.z) + radius < north
            || Math.min(a.z, b.z) - radius > south) {
            return CollisionResult.noCollision();
        }
        var from = new Point3d(a);
        var to = new Point3d(b);
        var length = from.distance(to);
        var count = length == 0 ? 0 : (int) Math.min(PLACES, Math.ceil(2 * length / Math.min(cell, radius)));
        // a place a little past reach still says which way to close in on one that is not
        var beyond = count == 0 ? 0 : length / count;
        var shares = new double[count + 1];
        var reaches = new double[count + 1];
        var best = 0;
        for (var k = 0; k <= count; k++) {
            shares[k] = count == 0 ? 0 : k / (double) count;
            reaches[k] = reach(from, to, shares[k], radius, beyond);
            if (reaches[k] > reaches[best]) {
                best = k;
            }
        }
        var share = shares[best];
        var reach = reaches[best];
        if (count > 0) {
            // close in on the deepest between the places either side of the deepest tried
            var low = Math.max(0, share - 1.0 / count);
            var high = Math.min(1, share + 1.0 / count);
            for (var i = 0; i < NARROWINGS; i++) {
                var one = low + (high - low) / 3;
                var two = high - (high - low) / 3;
                if (reach(from, to, one, radius, beyond) < reach(from, to, two, radius, beyond)) {
                    low = one;
                } else {
                    high = two;
                }
            }
            var closer = reach(from, to, (low + high) / 2, radius, beyond);
            if (closer > reach) {
                share = (low + high) / 2;
                reach = closer;
            }
        }
        if (!(reach >= 0)) {
            return CollisionResult.noCollision();
        }
        // where much of the segment is as deep, it is met at the middle of that
        double first = share, last = share;
        for (var k = 0; k <= count; k++) {
            if (reaches[k] >= reach - AS_DEEP) {
                first = Math.min(first, shares[k]);
                last = Math.max(last, shares[k]);
            }
        }
        if (reach(from, to, (first + last) / 2, radius, beyond) >= reach - AS_DEEP) {
            share = (first + last) / 2;
        }
        var touch = touch(at(from, to, share), radius, beyond);
        var ends = count == 0 ? List.<Point3f>of() : ends(from, to, radius, touch.normal());
        return ends.isEmpty() ? CollisionResult.collisionTowardFirst(touch.on(), touch.normal(), (float) reach)
                              : CollisionResult.collisionTowardFirst(touch.on(), touch.normal(), (float) reach, ends);
    }

    /**
     * The contacts at the two ends of the part of the segment over the grid: both in reach of the ground and held much
     * the way the capsule is, and, where one is only just in reach, the two level.
     */
    private List<Point3f> ends(Point3d from, Point3d to, float radius, Vector3f normal) {
        var span = new double[] { 0, 1 };
        clip(from.x, to.x, west, east, span);
        clip(from.z, to.z, north, south, span);
        if (!(span[0] < span[1])) {
            return List.of();
        }
        var first = touch(at(from, to, span[0]), radius, 0);
        var last = touch(at(from, to, span[1]), radius, 0);
        if (first == null || last == null || first.normal().dot(normal) < SAME_WAY
            || last.normal().dot(normal) < SAME_WAY) {
            return List.of();
        }
        var tolerance = 1e-5 * Math.max(radius, from.distance(to)) + 4 * Math.ulp((float) Math.max(
        Math.max(Math.abs(from.x), Math.abs(from.y)), Math.abs(from.z)));
        var least = Math.min(first.reach(), last.reach());
        var held = least > tolerance
                   || Math.abs(first.reach() - last.reach()) <= tolerance && least >= -tolerance;
        return held && first.on().distance(last.on()) > 1e-3f * radius ? List.of(first.on(), last.on()) : List.of();
    }

    private static void clip(double from, double to, double low, double high, double[] span) {
        if (from == to) {
            if (from < low || from > high) {
                span[1] = -1;
            }
            return;
        }
        var one = (low - from) / (to - from);
        var two = (high - from) / (to - from);
        span[0] = Math.max(span[0], Math.min(one, two));
        span[1] = Math.min(span[1], Math.max(one, two));
    }

    private static Point3d at(Point3d from, Point3d to, double share) {
        var point = new Point3d();
        point.interpolate(from, to, share);
        return point;
    }

    private double reach(Point3d from, Point3d to, double share, float radius, double beyond) {
        var touch = touch(at(from, to, share), radius, beyond);
        return touch == null ? -Double.MAX_VALUE : touch.reach();
    }

    /**
     * What a ball of this radius centred at {@code p} meets of the ground, or comes within {@code beyond} of meeting,
     * with a reach below nothing; null if the ground is farther off than that.
     */
    private Touch touch(Point3d p, float radius, double beyond) {
        var flat = ground.getWidth() < 2 || ground.getDepth() < 2; // no cell to be near: straight down only
        if (flat || over(p.x, p.z)) {
            var height = ground.getHeightAtPosition((float) p.x, (float) p.z);
            if (p.y <= height || flat) {
                var reach = radius + height - p.y;
                return reach < -beyond ? null : new Touch(reach, new Point3f((float) p.x, height, (float) p.z),
                                                    ground.getNormalAtPosition((float) p.x, (float) p.z));
            }
        }
        var cellsX = ground.getWidth() - 1;
        var cellsZ = ground.getDepth() - 1;
        var nearest = new Point3d();
        var within = radius + beyond;
        var best = new double[] { within * within, 0 }; // the squared distance to beat, and whether beaten
        var underX = (int) Math.max(0, Math.min(cellsX - 1, Math.floor((p.x - west) / cell)));
        var underZ = (int) Math.max(0, Math.min(cellsZ - 1, Math.floor((p.z - north) / cell)));
        nearestOfCell(underX, underZ, p, best, nearest);
        var firstX = (int) Math.max(0, Math.floor((p.x - within - west) / cell));
        var lastX = (int) Math.min(cellsX - 1, Math.floor((p.x + within - west) / cell));
        var firstZ = (int) Math.max(0, Math.floor((p.z - within - north) / cell));
        var lastZ = (int) Math.min(cellsZ - 1, Math.floor((p.z + within - north) / cell));
        for (var i = firstX; i <= lastX; i++) {
            for (var j = firstZ; j <= lastZ; j++) {
                nearestOfCell(i, j, p, best, nearest);
            }
        }
        if (best[1] == 0) {
            return null;
        }
        var on = new Point3f(nearest);
        var away = new Vector3f((float) (p.x - nearest.x), (float) (p.y - nearest.y), (float) (p.z - nearest.z));
        var distance = Math.sqrt(best[0]);
        if (distance > 1e-6 * radius) {
            away.normalize();
        } else {
            away = ground.getNormalAtPosition(on.x, on.z);
        }
        return new Touch(radius - distance, on, away);
    }

    /** Take the point of one cell of the ground nearest {@code p}, if it is nearer than the best so far. */
    private void nearestOfCell(int i, int j, Point3d p, double[] best, Point3d nearest) {
        var x = west + i * (double) cell;
        var z = north + j * (double) cell;
        double a = height(i, j), b = height(i + 1, j), c = height(i, j + 1), d = height(i + 1, j + 1);
        var offX = Math.max(0, Math.max(x - p.x, p.x - x - cell));
        var offZ = Math.max(0, Math.max(z - p.z, p.z - z - cell));
        var offY = Math.max(0, Math.max(Math.min(a, Math.min(b, Math.min(c, d))) - p.y,
                                        p.y - Math.max(a, Math.max(b, Math.max(c, d)))));
        if (offX * offX + offY * offY + offZ * offZ > best[0]) {
            return;
        }
        var alongU = b - a;
        var alongV = c - a;
        var twist = d - b - c + a;
        for (var start : new double[][] { { share((p.x - x) / cell), share((p.z - z) / cell) }, { 0.5, 0.5 } }) {
            var u = start[0];
            var v = start[1];
            for (var k = 0; k < ALTERNATIONS; k++) {
                // with v held the squared distance is a quadratic in u, and the other way round
                var slope = alongU + twist * v;
                u = share(-((x - p.x) * cell + (a + alongV * v - p.y) * slope) / (cell * (double) cell + slope * slope));
                slope = alongV + twist * u;
                v = share(-((z - p.z) * cell + (a + alongU * u - p.y) * slope) / (cell * (double) cell + slope * slope));
            }
            var dx = x + u * cell - p.x;
            var dy = a + alongU * u + alongV * v + twist * u * v - p.y;
            var dz = z + v * cell - p.z;
            var distance = dx * dx + dy * dy + dz * dz;
            if (distance <= best[0]) {
                best[0] = distance;
                best[1] = 1;
                nearest.set(dx + p.x, dy + p.y, dz + p.z);
            }
        }
    }

    private float height(int i, int j) {
        return ground.getHeightAtPosition(west + i * cell, north + j * cell);
    }

    private static double share(double value) {
        return Math.max(0, Math.min(1, value));
    }
}
