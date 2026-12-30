// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;

/**
 * Where a shape meets the ground of a heightmap: the bilinear surface over its grid, with nothing beside the grid. A
 * point over the grid and under the surface is in the ground, by how far it is straight down from the surface.
 * <p>
 * A sphere or a capsule whose segment is above the ground is measured to the nearest point of the surface, so that one
 * grazing a slope is met. Only the cells its footprint covers are looked at, a cell whose highest node cannot reach is
 * passed over, and each of the rest is solved for the point nearest the whole segment, not tried at places along it.
 * <p>
 * A shape with flat faces is measured straight down, at the places where the surface can stand furthest into it, so
 * that a peak between its corners is met.
 * <p>
 * The work is done in the heightmap's own frame, in doubles, from the heights of its nodes, so that where the pair
 * stands in the world comes into it only as far as its floats are rounded.
 *
 * @author hal.hildebrand
 */
final class HeightmapContact {

    /** Points whose depths in the ground differ by no more than this are as deep as one another. */
    private static final double AS_DEEP  = 1e-5;
    /** Ways within this cosine of one another are much the same. */
    private static final float  SAME_WAY = 0.999f;
    /** The most Newton steps to the point of a cell nearest a point. */
    private static final int    STEPS    = 16;
    /** How many times the stretch of a segment over a twisted cell is narrowed. */
    private static final int    NARROWED = 32;
    private static final double GOLDEN   = 0.6180339887498949;

    /**
     * A place in reach of the ground: how far into it, the point of the ground met there, in the heightmap's own frame,
     * and the way out.
     */
    private record Touch(double reach, double x, double y, double z, Vector3f normal) {
    }

    /** What is done with each place found along a segment: how far along, and how deep the ground stands there. */
    private interface Place {
        void at(double share, double depth);
    }

    private final HeightmapShape ground;
    private final double         cell;
    private final double         originX;
    private final double         originY;
    private final double         originZ;
    private final int            cellsX;
    private final int            cellsZ;
    private final double         width; // of the grid along x
    private final double         length; // and along z
    private final double         top; // the highest of the ground, from the origin
    private final double         slack; // how far past its edge is still over the grid

    /* The segment of a search, from its first end, and what the search has found nearest it. */
    private double  ax, ay, az, dx, dy, dz;
    private double  nearest; // the distance to beat
    private boolean met;
    private double  nearestShare, onX, onY, onZ;

    /** How many shares of grid lines this query has worked out: what its walks cost, for the test of that. */
    int linesWorkedOut;

    HeightmapContact(HeightmapShape ground) {
        this.ground = ground;
        this.cell = ground.getCellSize();
        var origin = ground.getPosition();
        this.originX = origin.x;
        this.originY = origin.y;
        this.originZ = origin.z;
        this.cellsX = ground.getWidth() - 1;
        this.cellsZ = ground.getDepth() - 1;
        this.width = cellsX * cell;
        this.length = cellsZ * cell;
        this.top = ground.highestNode();
        this.slack = 1e-4 * cell;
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

    private static double largest(double[] point) {
        return Math.max(Math.abs(point[0]), Math.max(Math.abs(point[1]), Math.abs(point[2])));
    }

    // ---- the surface ----

    private double node(int i, int j) {
        return ground.node(i, j);
    }

    /** The cell a coordinate is over, or the nearest one. */
    private static int cellOf(double at, double cell, int cells) {
        return (int) Math.max(0, Math.min(cells - 1, Math.floor(at / cell)));
    }

    private boolean over(double x, double z) {
        return x >= -slack && x <= width + slack && z >= -slack && z <= length + slack;
    }

    /** The height of the ground over a point of the grid. */
    private double height(double x, double z) {
        if (cellsX < 1 || cellsZ < 1) {
            return ground.getHeightAtPosition((float) (x + originX), (float) (z + originZ)) - originY;
        }
        var i = cellOf(x, cell, cellsX);
        var j = cellOf(z, cell, cellsZ);
        var u = share(x / cell - i);
        var v = share(z / cell - j);
        return (node(i, j) * (1 - u) + node(i + 1, j) * u) * (1 - v)
               + (node(i, j + 1) * (1 - u) + node(i + 1, j + 1) * u) * v;
    }

    private static double share(double value) {
        return Math.max(0, Math.min(1, value));
    }

    private Point3f world(double x, double y, double z) {
        return new Point3f((float) (x + originX), (float) (y + originY), (float) (z + originZ));
    }

    // ---- shapes of flat faces ----

    CollisionResult faced(List<Point3f> samples, List<Point3f[]> faces) {
        var sampled = -Double.MAX_VALUE;
        for (var point : samples) {
            sampled = Math.max(sampled, depthOf(point));
        }

        // only what stands further in than every sample moves the contact from the samples
        var floor = Math.max(sampled + AS_DEEP, -AS_DEEP);
        if (cellsX >= 1 && cellsZ >= 1) {
            var local = new double[faces.size()][3][];
            for (var f = 0; f < local.length; f++) {
                for (var i = 0; i < 3; i++) {
                    var corner = faces.get(f)[i];
                    local[f][i] = new double[] { corner.x - originX, corner.y - originY, corner.z - originZ };
                }
            }
            if (mayStandIn(local, floor)) {
                var deepest = new double[] { floor };
                for (var face : local) {
                    places(face, deepest, null);
                }
                if (deepest[0] > floor && deepest[0] >= 0) {
                    return metAt(local, deepest[0]);
                }
            }
        }
        if (sampled < 0) {
            return CollisionResult.noCollision();
        }
        double x = 0, z = 0;
        var count = 0;
        for (var point : samples) {
            if (depthOf(point) >= sampled - AS_DEEP) {
                x += point.x - originX;
                z += point.z - originZ;
                count++;
            }
        }
        x /= count;
        z /= count;
        return CollisionResult.collisionTowardFirst(world(x, height(x, z), z), ground.normalOver(x, z),
                                                    (float) sampled);
    }

    /** How far the ground stands above a sample; nothing is below a sample beside the grid. */
    private double depthOf(Point3f sample) {
        var x = sample.x - originX;
        var z = sample.z - originZ;
        return over(x, z) ? height(x, z) - (sample.y - originY) : -Double.MAX_VALUE;
    }

    /** Whether any node under the shape stands further above its lowest point than {@code floor}. */
    private boolean mayStandIn(double[][][] faces, double floor) {
        double lowX = Double.MAX_VALUE, highX = -Double.MAX_VALUE, lowY = Double.MAX_VALUE;
        double lowZ = Double.MAX_VALUE, highZ = -Double.MAX_VALUE;
        for (var face : faces) {
            for (var corner : face) {
                lowX = Math.min(lowX, corner[0]);
                highX = Math.max(highX, corner[0]);
                lowY = Math.min(lowY, corner[1]);
                lowZ = Math.min(lowZ, corner[2]);
                highZ = Math.max(highZ, corner[2]);
            }
        }
        if (highX < -slack || lowX > width + slack || highZ < -slack || lowZ > length + slack) {
            return false;
        }
        var lastX = Math.min(cellsX, cellOf(highX, cell, cellsX) + 1);
        var lastZ = Math.min(cellsZ, cellOf(highZ, cell, cellsZ) + 1);
        for (var i = cellOf(lowX, cell, cellsX); i <= lastX; i++) {
            for (var j = cellOf(lowZ, cell, cellsZ); j <= lastZ; j++) {
                if (node(i, j) - lowY > floor) {
                    return true;
                }
            }
        }
        return false;
    }

    /** What is told of a place where the ground stands as far into a face as anywhere. */
    private interface Found {
        void at(double x, double z);
    }

    /**
     * The places of a face where the ground can stand furthest into it: along its edges, and straight under or over the
     * nodes of the grid. {@code deepest} is raised to the deepest of them; with {@code found}, every place as deep as it
     * is told.
     */
    private void places(double[][] face, double[] deepest, Found found) {
        var lowY = Math.min(face[0][1], Math.min(face[1][1], face[2][1]));
        if (top - lowY < deepest[0] - AS_DEEP) {
            return; // above the highest of the ground
        }
        for (var e = 0; e < 3; e++) {
            var from = face[e];
            var to = face[(e + 1) % 3];
            segment(from, to);
            alongSegment(deepest[0] - AS_DEEP, (share, depth) -> {
                deepest[0] = Math.max(deepest[0], depth);
                if (found != null && depth >= deepest[0] - AS_DEEP) {
                    found.at(ax + share * dx, az + share * dz);
                }
            });
        }

        double bx = face[1][0] - face[0][0], bz = face[1][2] - face[0][2];
        double cx = face[2][0] - face[0][0], cz = face[2][2] - face[0][2];
        var area = bx * cz - bz * cx;
        if (area == 0) {
            return; // upright: its edges have it
        }
        var lowX = Math.min(face[0][0], Math.min(face[1][0], face[2][0]));
        var highX = Math.max(face[0][0], Math.max(face[1][0], face[2][0]));
        var lowZ = Math.min(face[0][2], Math.min(face[1][2], face[2][2]));
        var highZ = Math.max(face[0][2], Math.max(face[1][2], face[2][2]));
        var lastX = (int) Math.min(cellsX, Math.floor(highX / cell));
        var lastZ = (int) Math.min(cellsZ, Math.floor(highZ / cell));
        for (var i = (int) Math.max(0, Math.ceil(lowX / cell)); i <= lastX; i++) {
            for (var j = (int) Math.max(0, Math.ceil(lowZ / cell)); j <= lastZ; j++) {
                var height = node(i, j);
                if (height - lowY < deepest[0] - AS_DEEP) {
                    continue;
                }
                var x = i * cell - face[0][0];
                var z = j * cell - face[0][2];
                var s = (x * cz - z * cx) / area;
                var t = (bx * z - bz * x) / area;
                if (s >= -1e-12 && t >= -1e-12 && s + t <= 1 + 1e-12) {
                    var depth = height - (face[0][1] + s * (face[1][1] - face[0][1]) + t * (face[2][1] - face[0][1]));
                    deepest[0] = Math.max(deepest[0], depth);
                    if (found != null && depth >= deepest[0] - AS_DEEP) {
                        found.at(i * cell, j * cell);
                    }
                }
            }
        }
    }

    /** The contact where the ground stands {@code depth} into the faces: at the middle of the places that deep. */
    private CollisionResult metAt(double[][][] faces, double depth) {
        var box = new double[] { Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE };
        var deepest = new double[] { depth };
        for (var face : faces) {
            places(face, deepest, (x, z) -> {
                box[0] = Math.min(box[0], x);
                box[1] = Math.max(box[1], x);
                box[2] = Math.min(box[2], z);
                box[3] = Math.max(box[3], z);
            });
        }
        var x = (box[0] + box[1]) / 2;
        var z = (box[2] + box[3]) / 2;
        return CollisionResult.collisionTowardFirst(world(x, height(x, z), z), slopeNormal(x, z), (float) depth);
    }

    /**
     * The way out of the ground over a point, from the slope of the cell's bilinear patch there. On a line of the grid
     * the slopes of the cells either side are met halfway, so that a ridge or a peak is left straight out.
     */
    private Vector3f slopeNormal(double x, double z) {
        var onLine = 1e-6 * cell;
        double slopeX = 0, slopeZ = 0;
        var count = 0;
        for (var i = cellOf(x - onLine, cell, cellsX); i <= cellOf(x + onLine, cell, cellsX); i++) {
            for (var j = cellOf(z - onLine, cell, cellsZ); j <= cellOf(z + onLine, cell, cellsZ); j++) {
                var u = share(x / cell - i);
                var v = share(z / cell - j);
                slopeX += ((node(i + 1, j) - node(i, j)) * (1 - v) + (node(i + 1, j + 1) - node(i, j + 1)) * v) / cell;
                slopeZ += ((node(i, j + 1) - node(i, j)) * (1 - u) + (node(i + 1, j + 1) - node(i + 1, j)) * u) / cell;
                count++;
            }
        }
        var normal = new Vector3f((float) (-slopeX / count), 1, (float) (-slopeZ / count));
        normal.normalize();
        return normal;
    }

    // ---- segments ----

    private void segment(double[] from, double[] to) {
        ax = from[0];
        ay = from[1];
        az = from[2];
        dx = to[0] - ax;
        dy = to[1] - ay;
        dz = to[2] - az;
    }

    /**
     * Narrow {@code span}, shares of the way along the segment, to where the coordinate that starts at {@code from} and
     * changes by {@code by} is between {@code low} and {@code high}; false where that is nowhere.
     */
    private static boolean clip(double from, double by, double low, double high, double[] span) {
        if (by == 0) {
            return from >= low && from <= high;
        }
        var one = (low - from) / by;
        var two = (high - from) / by;
        span[0] = Math.max(span[0], Math.min(one, two));
        span[1] = Math.min(span[1], Math.max(one, two));
        return span[0] <= span[1];
    }

    /**
     * The places of the part of the segment over the grid where the ground can stand furthest above it: its ends, where
     * it crosses a line of the grid, and within a cell, where the ground along it is a parabola, at the top of that.
     * Stretches over cells whose highest node is below {@code least} above them are passed over.
     */
    private void alongSegment(double least, Place place) {
        var span = new double[] { 0, 1 };
        if (!clip(ax, dx, -slack, width + slack, span) || !clip(az, dz, -slack, length + slack, span)) {
            return;
        }
        var at = span[0];
        // The line crossed next each way, by its number: the share at a line is worked out from the number, never added
        // up from the one before, so that there are no more stretches than lines, however far apart the ends are and
        // however few doubles lie between two lines' shares.
        var lineX = firstLine(ax, dx, at, cellsX);
        var lineZ = firstLine(az, dz, at, cellsZ);
        for (var stretch = 0; stretch < cellsX + cellsZ + 3; stretch++) {
            var nextX = shareAt(ax, dx, lineX, cellsX);
            var nextZ = shareAt(az, dz, lineZ, cellsZ);
            var to = Math.max(at, Math.min(span[1], Math.min(nextX, nextZ)));
            var middle = (at + to) / 2;
            var i = cellOf(ax + middle * dx, cell, cellsX);
            var j = cellOf(az + middle * dz, cell, cellsZ);
            var highest = Math.max(Math.max(node(i, j), node(i + 1, j)), Math.max(node(i, j + 1), node(i + 1, j + 1)));
            if (highest - Math.min(ay + at * dy, ay + to * dy) >= least) {
                double first = depth(at, i, j), half = depth(middle, i, j), last = depth(to, i, j);
                place.at(at, first);
                place.at(to, last);
                var bend = 2 * first - 4 * half + 2 * last;
                var peak = -(-3 * first + 4 * half - last) / (2 * bend);
                if (bend < 0 && peak > 0 && peak < 1) {
                    var inner = at + peak * (to - at);
                    place.at(inner, depth(inner, i, j));
                }
            }
            if (to >= span[1]) {
                return;
            }
            if (nextX <= to) {
                lineX += dx > 0 ? 1 : -1;
            }
            if (nextZ <= to) {
                lineZ += dz > 0 ? 1 : -1;
            }
            at = to;
        }
    }

    /** The share of the way at which a line of the grid is crossed; past every share where there is no such line. */
    private double shareAt(double from, double by, int line, int cells) {
        linesWorkedOut++;
        return by == 0 || line < 0 || line > cells ? Double.MAX_VALUE : (line * cell - from) / by;
    }

    /**
     * The number of the first line of the grid crossed past {@code after}: past the grid's last where there is none.
     * The shares of the lines never fall from one line to the next, so it is found from any line near it: the one past
     * where the segment is at {@code after}, as near as the sum of that can say.
     */
    private int firstLine(double from, double by, double after, int cells) {
        if (by == 0) {
            return 0; // no line is crossed
        }
        var step = by > 0 ? 1 : -1;
        var there = (from + after * by) / cell;
        var line = (int) Math.max(0, Math.min(cells, by > 0 ? Math.ceil(there) : Math.floor(there)));
        while (line - step >= 0 && line - step <= cells && shareAt(from, by, line - step, cells) > after) {
            line -= step;
        }
        while (shareAt(from, by, line, cells) <= after) {
            line += step;
        }
        return line;
    }

    /** How far the ground of a cell stands above the segment at a share of the way along it. */
    private double depth(double share, int i, int j) {
        var u = share((ax + share * dx) / cell - i);
        var v = share((az + share * dz) / cell - j);
        var height = (node(i, j) * (1 - u) + node(i + 1, j) * u) * (1 - v)
                     + (node(i, j + 1) * (1 - u) + node(i + 1, j + 1) * u) * v;
        return height - (ay + share * dy);
    }

    // ---- spheres and capsules ----

    CollisionResult swept(Point3f a, Point3f b, float radius) {
        // clear above the highest of the ground, or clear to one side of the grid
        if (Math.min(a.y, b.y) - originY - radius > top || Math.max(a.x, b.x) - originX + radius < 0
            || Math.min(a.x, b.x) - originX - radius > width || Math.max(a.z, b.z) - originZ + radius < 0
            || Math.min(a.z, b.z) - originZ - radius > length) {
            return CollisionResult.noCollision();
        }
        var from = new double[] { a.x - originX, a.y - originY, a.z - originZ };
        var to = new double[] { b.x - originX, b.y - originY, b.z - originZ };
        if (a.equals(b)) {
            var touch = touch(from, radius, AS_DEEP);
            return touch == null || touch.reach() < 0 ? CollisionResult.noCollision() : met(touch, List.of());
        }
        if (cellsX < 1 || cellsZ < 1) {
            var touch = tried(from, to, radius);
            return touch == null || touch.reach() < 0 ? CollisionResult.noCollision() : met(touch, List.of());
        }
        var touch = along(from, to, radius);
        if (touch == null || touch.reach() < 0) {
            return CollisionResult.noCollision();
        }
        // what the two ends of the part over the grid meet
        var span = new double[] { 0, 1 };
        if (!clip(from[0], to[0] - from[0], -slack, width + slack, span)
            || !clip(from[2], to[2] - from[2], -slack, length + slack, span) || !(span[0] < span[1])) {
            return met(touch, List.of());
        }
        var size = Math.max(radius, Math.sqrt(squared(to[0] - from[0], to[1] - from[1], to[2] - from[2])));
        // what rounding may have done to the ends, as floats of the heightmap's own frame: the same wherever it stands
        var tolerance = 1e-5 * size + 4 * Math.ulp((float) Math.max(largest(from), largest(to)));
        var first = touch(between(from, to, span[0]), radius, tolerance);
        var last = touch(between(from, to, span[1]), radius, tolerance);
        touch = amidst(from, to, radius, touch, span, first, last);
        return met(touch, ends(first, last, radius, tolerance, touch.normal()));
    }

    /** Where an end is as deep as the deepest found, the contact is at the middle of the two, if that is as deep too. */
    private Touch amidst(double[] from, double[] to, float radius, Touch deepest, double[] span, Touch first,
                         Touch last) {
        var asDeep = deepest.reach() - AS_DEEP;
        var low = first != null && first.reach() >= asDeep;
        var high = last != null && last.reach() >= asDeep;
        if (!low && !high) {
            return deepest;
        }
        var share = ((low ? span[0] : foot(from, to, deepest)) + (high ? span[1] : foot(from, to, deepest))) / 2;
        var middle = touch(between(from, to, share), radius, AS_DEEP);
        return middle != null && middle.reach() >= asDeep
               ? new Touch(deepest.reach(), middle.x(), middle.y(), middle.z(), middle.normal()) : deepest;
    }

    /** The share of the way along the segment abreast of the point met. */
    private double foot(double[] from, double[] to, Touch touch) {
        double x = to[0] - from[0], y = to[1] - from[1], z = to[2] - from[2];
        return share(((touch.x() - from[0]) * x + (touch.y() - from[1]) * y + (touch.z() - from[2]) * z)
                     / squared(x, y, z));
    }

    private CollisionResult met(Touch touch, List<Point3f> ends) {
        var on = world(touch.x(), touch.y(), touch.z());
        return ends.isEmpty() ? CollisionResult.collisionTowardFirst(on, touch.normal(), (float) touch.reach())
                              : CollisionResult.collisionTowardFirst(on, touch.normal(), (float) touch.reach(), ends);
    }

    /** A heightmap of one row has no cell to be near: straight down, at a few places. */
    private Touch tried(double[] from, double[] to, float radius) {
        Touch best = null;
        for (var k = 0; k <= 6; k++) {
            var touch = touch(between(from, to, k / 6.0), radius, AS_DEEP);
            if (touch != null && (best == null || touch.reach() > best.reach())) {
                best = touch;
            }
        }
        return best;
    }

    private static double[] between(double[] from, double[] to, double share) {
        return new double[] { from[0] + share * (to[0] - from[0]), from[1] + share * (to[1] - from[1]),
                              from[2] + share * (to[2] - from[2]) };
    }

    /** What a capsule, its segment from one point to another, meets of the ground; null if nothing. */
    private Touch along(double[] from, double[] to, float radius) {
        // straight down first: how far the ground stands above the segment, or how far short of it it stops
        segment(from, to);
        var vertical = new double[] { -Double.MAX_VALUE, 0 };
        var least = -(radius + AS_DEEP);
        alongSegment(least, (share, depth) -> {
            if (depth > vertical[0]) {
                vertical[0] = depth;
                vertical[1] = share;
            }
        });
        var deepest = vertical[0];
        if (deepest >= 0) {
            // where much of the segment is as deep, it is met at the middle of that
            var stretch = new double[] { vertical[1], vertical[1] };
            alongSegment(deepest - AS_DEEP, (share, depth) -> {
                if (depth >= deepest - AS_DEEP) {
                    stretch[0] = Math.min(stretch[0], share);
                    stretch[1] = Math.max(stretch[1], share);
                }
            });
            var share = (stretch[0] + stretch[1]) / 2;
            var there = between(from, to, share);
            if (!(over(there[0], there[2]) && height(there[0], there[2]) - there[1] >= deepest - AS_DEEP)) {
                share = vertical[1];
            }
            return under(between(from, to, share), radius + deepest);
        }

        nearest = radius + AS_DEEP;
        met = false;
        if (deepest > -nearest) {
            var there = between(from, to, vertical[1]);
            offer(-deepest, vertical[1], there[0], height(there[0], there[2]), there[2]);
        }
        if (Math.min(from[1], to[1]) - top < nearest) {
            search();
        }
        if (!met) {
            return null;
        }
        return above(between(from, to, nearestShare), radius);
    }

    private Touch under(double[] p, double reach) {
        return new Touch(reach, p[0], height(p[0], p[2]), p[2], ground.normalOver(p[0], p[2]));
    }

    /** What the search found, seen from the point {@code p} of the segment it is nearest. */
    private Touch above(double[] p, float radius) {
        var away = new Vector3f((float) (p[0] - onX), (float) (p[1] - onY), (float) (p[2] - onZ));
        if (nearest > 1e-6 * radius) {
            away.normalize();
        } else {
            away = ground.normalOver(onX, onZ);
        }
        return new Touch(radius - nearest, onX, onY, onZ, away);
    }

    /**
     * What a ball of this radius centred at {@code p} meets of the ground, or comes within {@code tie} of meeting, with a
     * reach below nothing; null if the ground is farther off than that.
     */
    private Touch touch(double[] p, float radius, double tie) {
        var flat = cellsX < 1 || cellsZ < 1;
        var inside = over(p[0], p[2]);
        var gap = inside || flat ? p[1] - height(p[0], p[2]) : Double.MAX_VALUE;
        if (inside && gap <= 0 || flat) {
            var reach = radius - gap;
            return reach < -tie ? null : under(p, reach);
        }
        segment(p, p);
        nearest = radius + tie;
        met = false;
        if (gap < nearest) {
            offer(gap, 0, p[0], p[1] - gap, p[2]);
        }
        if (p[1] - top < nearest) {
            search();
        }
        return met ? above(p, radius) : null;
    }

    /**
     * The contacts at the two ends of the part of the segment over the grid: both in reach of the ground and held much
     * the way the capsule is, and, where one is only just in reach, the two level.
     */
    private List<Point3f> ends(Touch first, Touch last, float radius, double tolerance, Vector3f normal) {
        if (first == null || last == null || first.normal().dot(normal) < SAME_WAY
            || last.normal().dot(normal) < SAME_WAY) {
            return List.of();
        }
        var least = Math.min(first.reach(), last.reach());
        var held = least > tolerance || Math.abs(first.reach() - last.reach()) <= tolerance && least >= -tolerance;
        var apart = Math.sqrt(squared(first.x() - last.x(), first.y() - last.y(), first.z() - last.z()));
        return held && apart > 1e-3f * radius ? List.of(world(first.x(), first.y(), first.z()),
                                                        world(last.x(), last.y(), last.z())) : List.of();
    }

    // ---- the nearest point of the ground to a segment ----

    private static double squared(double x, double y, double z) {
        return x * x + y * y + z * z;
    }

    private void offer(double distance, double share, double x, double y, double z) {
        if (distance < nearest) {
            nearest = distance;
            nearestShare = share;
            onX = x;
            onY = y;
            onZ = z;
            met = true;
        }
    }

    /** Look over the cells near the segment for a point of the ground nearer it than the best so far. */
    private void search() {
        var lastRow = cellOf(Math.max(az, az + dz) + nearest, cell, cellsZ);
        var span = new double[2];
        for (var j = cellOf(Math.min(az, az + dz) - nearest, cell, cellsZ); j <= lastRow; j++) {
            span[0] = 0;
            span[1] = 1;
            if (!clip(az, dz, j * cell - nearest, (j + 1) * cell + nearest, span)) {
                continue;
            }
            var one = ax + span[0] * dx;
            var two = ax + span[1] * dx;
            var low = Math.min(one, two) - nearest;
            var high = Math.max(one, two) + nearest;
            if (high < 0 || low > width) {
                continue;
            }
            var lowest = Math.min(ay + span[0] * dy, ay + span[1] * dy);
            var i = cellOf(low, cell, cellsX);
            var last = cellOf(high, cell, cellsX);
            var column = Math.max(node(i, j), node(i, j + 1));
            for (; i <= last; i++) {
                var next = Math.max(node(i + 1, j), node(i + 1, j + 1));
                if (Math.max(column, next) > lowest - nearest) {
                    solve(i, j);
                }
                column = next;
            }
        }
    }

    /** Offer the point of one cell nearest the segment, if the cell can hold one nearer than the best. */
    private void solve(int i, int j) {
        var x = i * cell;
        var z = j * cell;
        var span = new double[] { 0, 1 };
        if (!clip(ax, dx, x - nearest, x + cell + nearest, span)
            || !clip(az, dz, z - nearest, z + cell + nearest, span)) {
            return;
        }
        double a = node(i, j), b = node(i + 1, j), c = node(i, j + 1), d = node(i + 1, j + 1);
        double x0 = ax + span[0] * dx, x1 = ax + span[1] * dx;
        double y0 = ay + span[0] * dy, y1 = ay + span[1] * dy;
        double z0 = az + span[0] * dz, z1 = az + span[1] * dz;
        var offX = Math.max(0, Math.max(x - Math.max(x0, x1), Math.min(x0, x1) - x - cell));
        var offZ = Math.max(0, Math.max(z - Math.max(z0, z1), Math.min(z0, z1) - z - cell));
        var offY = Math.max(0, Math.max(Math.min(y0, y1) - Math.max(Math.max(a, b), Math.max(c, d)),
                                        Math.min(Math.min(a, b), Math.min(c, d)) - Math.max(y0, y1)));
        if (squared(offX, offY, offZ) >= nearest * nearest) {
            return;
        }
        // the patch keeps within a quarter of its twist of a plane, so it is no nearer than that plane less the quarter
        var twist = d - b - c + a;
        var alongU = b - a + twist / 2;
        var alongV = c - a + twist / 2;
        var base = a - twist / 4;
        var from = y0 - base - alongU * (x0 - x) / cell - alongV * (z0 - z) / cell;
        var to = y1 - base - alongU * (x1 - x) / cell - alongV * (z1 - z) / cell;
        if (from > 0 == to > 0) {
            var steep = Math.sqrt(1 + (alongU * alongU + alongV * alongV) / (cell * cell));
            if (Math.min(Math.abs(from), Math.abs(to)) / steep - Math.abs(twist) / 4 >= nearest) {
                return;
            }
        }

        // the four sides of the patch are straight, and the ends of the segment are tried against its inside
        side(x, a, z, x + cell, b, z);
        side(x + cell, b, z, x + cell, d, z + cell);
        side(x, c, z + cell, x + cell, d, z + cell);
        side(x, a, z, x, c, z + cell);
        inside(i, j, 0);
        if (dx == 0 && dy == 0 && dz == 0) {
            return;
        }
        inside(i, j, 1);
        // a flat patch has nothing more; a twisted one can be nearest the middle of the segment
        if (Math.abs(twist) > 1e-9 * cell) {
            narrow(i, j, span[0], span[1]);
        }
    }

    /** Close in on the share of the way along the segment that is nearest the inside of the patch. */
    private void narrow(int i, int j, double low, double high) {
        var best = 0;
        var least = Double.MAX_VALUE;
        for (var k = 0; k <= 4; k++) {
            var distance = inside(i, j, low + (high - low) * k / 4);
            if (distance < least) {
                least = distance;
                best = k;
            }
        }
        // the distance changes no faster than the place on the segment moves
        if (least - (high - low) / 8 * Math.sqrt(squared(dx, dy, dz)) >= nearest) {
            return;
        }
        var from = low + (high - low) * Math.max(0, best - 1) / 4;
        var to = low + (high - low) * Math.min(4, best + 1) / 4;
        var one = to - GOLDEN * (to - from);
        var two = from + GOLDEN * (to - from);
        var atOne = inside(i, j, one);
        var atTwo = inside(i, j, two);
        for (var k = 0; k < NARROWED && to - from > 1e-6; k++) {
            if (atOne < atTwo) {
                to = two;
                two = one;
                atTwo = atOne;
                one = to - GOLDEN * (to - from);
                atOne = inside(i, j, one);
            } else {
                from = one;
                one = two;
                atOne = atTwo;
                two = from + GOLDEN * (to - from);
                atTwo = inside(i, j, two);
            }
        }
    }

    /**
     * Offer the point inside the cell's patch nearest the segment at a share of the way along it: Newton's steps from the
     * foot on the plane nearest the patch, each kept only if it comes nearer, and from under the point as well where the
     * patch is so twisted that it may be nearest in two places. The sides are tried apart.
     *
     * @return how far the point found is
     */
    private double inside(int i, int j, double share) {
        var px = ax + share * dx - i * cell;
        var py = ay + share * dy;
        var pz = az + share * dz - j * cell;
        double a = node(i, j), b = node(i + 1, j) - a, c = node(i, j + 1) - a;
        var twist = node(i + 1, j + 1) - a - b - c;

        var alongU = b + twist / 2;
        var alongV = c + twist / 2;
        var rise = py - a + twist / 4;
        var uu = cell * cell + alongU * alongU;
        var vv = cell * cell + alongV * alongV;
        var uv = alongU * alongV;
        var determinant = uu * vv - uv * uv;
        var u = share((vv * (px * cell + alongU * rise) - uv * (pz * cell + alongV * rise)) / determinant);
        var v = share((uu * (pz * cell + alongV * rise) - uv * (px * cell + alongU * rise)) / determinant);

        var distance = downhill(i, j, share, px, py, pz, a, b, c, twist, u, v);
        if (Math.abs(twist) > cell / 4) {
            distance = Math.min(distance, downhill(i, j, share, px, py, pz, a, b, c, twist, share(px / cell),
                                                   share(pz / cell)));
        }
        return distance;
    }

    private double downhill(int i, int j, double share, double px, double py, double pz, double a, double b, double c,
                            double twist, double u, double v) {
        var apart = squared(u * cell - px, a + b * u + c * v + twist * u * v - py, v * cell - pz);
        for (var k = 0; k < STEPS; k++) {
            var off = a + b * u + c * v + twist * u * v - py;
            var slopeU = b + twist * v;
            var slopeV = c + twist * u;
            var gu = (u * cell - px) * cell + off * slopeU;
            var gv = (v * cell - pz) * cell + off * slopeV;
            var uu = cell * cell + slopeU * slopeU;
            var vv = cell * cell + slopeV * slopeV;
            var uv = slopeU * slopeV + off * twist;
            var determinant = uu * vv - uv * uv;
            if (!(determinant > 1e-9 * uu * vv)) {
                uv = slopeU * slopeV; // the step of least squares, which is always downhill
                determinant = uu * vv - uv * uv;
            }
            var stepU = share(u - (vv * gu - uv * gv) / determinant) - u;
            var stepV = share(v - (uu * gv - uv * gu) / determinant) - v;
            var taken = false;
            for (var half = 0; half < 8 && Math.abs(stepU) + Math.abs(stepV) >= 1e-9; half++) {
                var nextU = u + stepU;
                var nextV = v + stepV;
                var next = squared(nextU * cell - px, a + b * nextU + c * nextV + twist * nextU * nextV - py,
                                   nextV * cell - pz);
                if (next < apart) {
                    u = nextU;
                    v = nextV;
                    apart = next;
                    taken = true;
                    break;
                }
                stepU /= 2;
                stepV /= 2;
            }
            if (!taken) {
                break;
            }
        }
        var distance = Math.sqrt(apart);
        offer(distance, share, u * cell + i * cell, a + b * u + c * v + twist * u * v, v * cell + j * cell);
        return distance;
    }

    /** Offer the point of a side of a patch nearest the segment. */
    private void side(double px, double py, double pz, double qx, double qy, double qz) {
        double ex = qx - px, ey = qy - py, ez = qz - pz;
        double rx = ax - px, ry = ay - py, rz = az - pz;
        var along = squared(dx, dy, dz);
        var edge = squared(ex, ey, ez);
        var f = ex * rx + ey * ry + ez * rz;
        double s = 0, t;
        if (along == 0) {
            t = share(f / edge);
        } else {
            var c = dx * rx + dy * ry + dz * rz;
            var both = dx * ex + dy * ey + dz * ez;
            var denominator = along * edge - both * both;
            s = denominator > 1e-12 * along * edge ? share((both * f - c * edge) / denominator) : 0;
            t = (both * s + f) / edge;
            if (t < 0) {
                t = 0;
                s = share(-c / along);
            } else if (t > 1) {
                t = 1;
                s = share((both - c) / along);
            }
        }
        var x = px + t * ex;
        var y = py + t * ey;
        var z = pz + t * ez;
        offer(Math.sqrt(squared(ax + s * dx - x, ay + s * dy - y, az + s * dz - z)), s, x, y, z);
    }
}
