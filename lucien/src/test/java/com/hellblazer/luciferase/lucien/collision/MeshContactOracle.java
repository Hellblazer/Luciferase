// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

/**
 * Whether two convex pieces are in one another, by separating axes in double: the normals of their faces and the crosses
 * of their edges. It also answers how far a point is from a piece, and whether a segment passes through a surface. It
 * uses no collision code, so that it can judge it.
 */
final class MeshContactOracle {

    /** A convex solid, or a convex flat polygon: its corners, triangles, face normals and edge directions. */
    static final class Part {
        private final double[][]   points;
        private final double[][][] triangles;
        private final double[][]   normals;
        private final double[][]   edges;
        private final boolean      flat;
        private final double[]     centre = new double[3];
        private final double[]     low    = { Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE };
        private final double[]     high   = { -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE };

        private Part(double[][] points, double[][][] triangles, double[][] normals, double[][] edges, boolean flat) {
            this.points = points;
            this.triangles = triangles;
            this.normals = normals;
            this.edges = edges;
            this.flat = flat;
            for (var p : points) {
                for (var i = 0; i < 3; i++) {
                    centre[i] += p[i] / points.length;
                    low[i] = Math.min(low[i], p[i]);
                    high[i] = Math.max(high[i], p[i]);
                }
            }
        }

        /**
         * The part whose corners these are and whose surface these triangles are, moved by {@code offset}. A triangle of
         * no area is no part of the surface.
         */
        static Part of(List<Point3f> corners, List<int[]> faces, Vector3f offset) {
            var used = new boolean[corners.size()];
            var normals = new ArrayList<Vector3d>();
            var edges = new ArrayList<Vector3d>();
            var triangles = new ArrayList<double[][]>();
            Vector3d largest = null;
            Vector3d on = null;
            var area = 0.0;
            for (var face : faces) {
                var a = vector(corners.get(face[0]));
                var b = vector(corners.get(face[1]));
                var c = vector(corners.get(face[2]));
                var normal = cross(minus(b, a), minus(c, a));
                if (normal.length() <= 1e-6 * minus(b, a).length() * minus(c, a).length()) {
                    continue;
                }
                for (var i : face) {
                    used[i] = true;
                }
                triangles.add(new double[][] { moved(a, offset), moved(b, offset), moved(c, offset) });
                var size = normal.length();
                normal.normalize();
                if (size > area) {
                    area = size;
                    largest = normal;
                    on = a;
                }
                add(normals, normal);
                add(edges, minus(b, a));
                add(edges, minus(c, b));
                add(edges, minus(a, c));
            }
            var points = new ArrayList<double[]>();
            // flat where every corner is in the plane of the largest triangle, to the last places of the coordinates
            var out = 0.0;
            var far = 0f;
            for (var i = 0; i < used.length; i++) {
                if (used[i]) {
                    var p = corners.get(i);
                    points.add(moved(vector(p), offset));
                    out = Math.max(out, Math.abs(largest.dot(minus(vector(p), on))));
                    far = Math.max(far, Math.max(Math.abs(p.x), Math.max(Math.abs(p.y), Math.abs(p.z))));
                }
            }
            var flat = largest != null && out <= Math.max(1e-6, 4 * Math.ulp(far));
            // a flat part has one normal; in its plane it is bounded by the crosses of the normal and its edges
            if (flat) {
                normals.clear();
                normals.add(largest);
                for (var edge : edges) {
                    var side = cross(largest, edge);
                    side.normalize();
                    add(normals, side);
                }
            }
            return new Part(points.toArray(double[][]::new), triangles.toArray(double[][][]::new), arrays(normals),
                            arrays(edges), flat);
        }

        Part moved(Vector3d by) {
            var movedPoints = new double[points.length][];
            for (var i = 0; i < points.length; i++) {
                movedPoints[i] = moved(points[i], by);
            }
            var movedTriangles = new double[triangles.length][][];
            for (var i = 0; i < triangles.length; i++) {
                movedTriangles[i] = new double[][] { moved(triangles[i][0], by), moved(triangles[i][1], by),
                                                     moved(triangles[i][2], by) };
            }
            return new Part(movedPoints, movedTriangles, normals, edges, flat);
        }

        double[] centre() {
            return centre.clone();
        }

        double[][] points() {
            return points;
        }

        boolean flat() {
            return flat;
        }

        /** Whether no separating axis leaves the parts less than {@code tolerance} in one another. */
        boolean overlaps(Part other, double tolerance) {
            for (var i = 0; i < 3; i++) {
                if (Math.min(high[i] - other.low[i], other.high[i] - low[i]) <= tolerance) {
                    return false;
                }
            }
            for (var axis : normals) {
                if (parts(other, axis[0], axis[1], axis[2], tolerance)) {
                    return false;
                }
            }
            for (var axis : other.normals) {
                if (parts(other, axis[0], axis[1], axis[2], tolerance)) {
                    return false;
                }
            }
            for (var mine : edges) {
                for (var theirs : other.edges) {
                    var x = mine[1] * theirs[2] - mine[2] * theirs[1];
                    var y = mine[2] * theirs[0] - mine[0] * theirs[2];
                    var z = mine[0] * theirs[1] - mine[1] * theirs[0];
                    var length = Math.sqrt(x * x + y * y + z * z);
                    var lengths = Math.sqrt((mine[0] * mine[0] + mine[1] * mine[1] + mine[2] * mine[2])
                                            * (theirs[0] * theirs[0] + theirs[1] * theirs[1] + theirs[2] * theirs[2]));
                    if (length > 1e-6 * lengths && parts(other, x, y, z, tolerance * length)) {
                        return false;
                    }
                }
            }
            return true;
        }

        private boolean parts(Part other, double x, double y, double z, double tolerance) {
            var mineLow = Double.MAX_VALUE;
            var mineHigh = -Double.MAX_VALUE;
            for (var p : points) {
                var along = p[0] * x + p[1] * y + p[2] * z;
                mineLow = Math.min(mineLow, along);
                mineHigh = Math.max(mineHigh, along);
            }
            var theirLow = Double.MAX_VALUE;
            var theirHigh = -Double.MAX_VALUE;
            for (var p : other.points) {
                var along = p[0] * x + p[1] * y + p[2] * z;
                theirLow = Math.min(theirLow, along);
                theirHigh = Math.max(theirHigh, along);
            }
            return Math.min(mineHigh - theirLow, theirHigh - mineLow) <= tolerance;
        }

        /** Whether the point is in this solid, at least {@code tolerance} under its surface. A flat part has no inside. */
        boolean contains(double[] p, double tolerance) {
            if (flat || triangles.length == 0) {
                return false;
            }
            for (var t : triangles) {
                var n = cross(minus(t[1], t[0]), minus(t[2], t[0]));
                var length = Math.sqrt(dot(n, n));
                var inward = Math.signum(dot(n, minus(centre, t[0])));
                // written so that a point that is no number is in nothing
                if (!(inward * dot(n, minus(p, t[0])) / length >= tolerance)) {
                    return false;
                }
            }
            return true;
        }

        /** How far the point is from this part: nothing inside a solid, else the distance to its surface. */
        double distance(double[] p) {
            if (contains(p, 0)) {
                return 0;
            }
            var least = Double.MAX_VALUE;
            for (var t : triangles) {
                var off = minus(p, nearest(p, t[0], t[1], t[2]));
                least = Math.min(least, Math.sqrt(dot(off, off)));
            }
            return least;
        }

        private static double[] moved(double[] p, Vector3d by) {
            return new double[] { p[0] + by.x, p[1] + by.y, p[2] + by.z };
        }

        private static double[] moved(Vector3d p, Vector3f by) {
            return new double[] { p.x + by.x, p.y + by.y, p.z + by.z };
        }

        private static double[][] arrays(List<Vector3d> directions) {
            return directions.stream().map(d -> new double[] { d.x, d.y, d.z }).toArray(double[][]::new);
        }

        private static void add(List<Vector3d> directions, Vector3d direction) {
            var unit = new Vector3d(direction);
            unit.normalize();
            for (var known : directions) {
                var other = new Vector3d(known);
                other.normalize();
                if (Math.abs(other.dot(unit)) > 1 - 1e-12) {
                    return;
                }
            }
            directions.add(direction);
        }
    }

    private MeshContactOracle() {
    }

    /** Whether any piece of one is more than {@code tolerance} in any piece of the other. */
    static boolean overlap(List<Part> first, List<Part> second, double tolerance) {
        for (var a : first) {
            for (var b : second) {
                if (a.overlaps(b, tolerance)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * How far along the unit vector {@code way} the body has to go to be clear of the obstacle: the first doubling that
     * is clear, bisected back toward the last that is not.
     */
    static double clearance(List<MeshContactScenes.Model> body, List<MeshContactScenes.Model> obstacle, Vector3d way) {
        var none = new Vector3f();
        var pieces = body.stream().map(m -> Part.of(m.corners(), m.faces(), none)).toList();
        var still = obstacle.stream().map(m -> Part.of(m.corners(), m.faces(), none)).toList();
        var near = 0.0;
        var far = 0.01;
        while (overlapAt(pieces, still, way, far)) {
            near = far;
            far *= 2;
            if (far > 100) {
                throw new IllegalStateException("no clear placement along " + way);
            }
        }
        for (var i = 0; i < 8; i++) {
            var middle = (near + far) / 2;
            if (overlapAt(pieces, still, way, middle)) {
                near = middle;
            } else {
                far = middle;
            }
        }
        return far;
    }

    private static boolean overlapAt(List<Part> pieces, List<Part> still, Vector3d way, double at) {
        var by = new Vector3d(way);
        by.scale(at);
        return overlap(pieces.stream().map(p -> p.moved(by)).toList(), still, 0);
    }

    /**
     * Whether the segment passes through the surface an odd number of times. The surface is given as its triangles. The
     * ends are put a hair aside first, so that the segment does not run through an edge and count twice.
     */
    static boolean across(double[] from, double[] to, List<Part> surface, double unit) {
        var a = new double[] { from[0] + 1.3e-7 * unit, from[1] + 2.9e-7 * unit, from[2] + 1.7e-7 * unit };
        var b = new double[] { to[0] + 2.3e-7 * unit, to[1] + 1.1e-7 * unit, to[2] + 3.1e-7 * unit };
        var passes = 0;
        for (var part : surface) {
            for (var t : part.triangles) {
                if (!Double.isNaN(passes(a, b, t))) {
                    passes++;
                }
            }
        }
        return (passes & 1) == 1;
    }

    /** Where along the segment from {@code a} to {@code b} it passes through the triangle, or no number. */
    private static double passes(double[] a, double[] b, double[][] t) {
        var first = minus(t[1], t[0]);
        var second = minus(t[2], t[0]);
        var along = minus(b, a);
        var p = cross(along, second);
        var det = dot(first, p);
        if (det == 0) {
            return Double.NaN;
        }
        var from = minus(a, t[0]);
        var u = dot(from, p) / det;
        if (u < 0 || u > 1) {
            return Double.NaN;
        }
        var q = cross(from, first);
        var v = dot(along, q) / det;
        if (v < 0 || u + v > 1) {
            return Double.NaN;
        }
        var s = dot(second, q) / det;
        return s >= 0 && s <= 1 ? s : Double.NaN;
    }

    /** A point where an edge of the first passes through a triangle of the second, or nothing. */
    static double[] crossing(Part first, Part second) {
        for (var mine : first.triangles) {
            for (var i = 0; i < 3; i++) {
                var from = mine[i];
                var to = mine[(i + 1) % 3];
                for (var theirs : second.triangles) {
                    var at = passes(from, to, theirs);
                    if (!Double.isNaN(at)) {
                        var along = minus(to, from);
                        return new double[] { from[0] + at * along[0], from[1] + at * along[1],
                                              from[2] + at * along[2] };
                    }
                }
            }
        }
        return null;
    }

    /** The point of the triangle nearest to {@code p} (Ericson, Real-Time Collision Detection, 5.1.5). */
    private static double[] nearest(double[] p, double[] a, double[] b, double[] c) {
        var ab = minus(b, a);
        var ac = minus(c, a);
        var ap = minus(p, a);
        var d1 = dot(ab, ap);
        var d2 = dot(ac, ap);
        if (d1 <= 0 && d2 <= 0) {
            return a;
        }
        var bp = minus(p, b);
        var d3 = dot(ab, bp);
        var d4 = dot(ac, bp);
        if (d3 >= 0 && d4 <= d3) {
            return b;
        }
        var vc = d1 * d4 - d3 * d2;
        if (vc <= 0 && d1 >= 0 && d3 <= 0) {
            return on(a, ab, d1 / (d1 - d3), ac, 0);
        }
        var cp = minus(p, c);
        var d5 = dot(ab, cp);
        var d6 = dot(ac, cp);
        if (d6 >= 0 && d5 <= d6) {
            return c;
        }
        var vb = d5 * d2 - d1 * d6;
        if (vb <= 0 && d2 >= 0 && d6 <= 0) {
            return on(a, ab, 0, ac, d2 / (d2 - d6));
        }
        var va = d3 * d6 - d5 * d4;
        if (va <= 0 && d4 - d3 >= 0 && d5 - d6 >= 0) {
            var w = (d4 - d3) / ((d4 - d3) + (d5 - d6));
            return on(b, minus(c, b), w, ac, 0);
        }
        return on(a, ab, vb / (va + vb + vc), ac, vc / (va + vb + vc));
    }

    private static double[] on(double[] from, double[] first, double v, double[] second, double w) {
        return new double[] { from[0] + v * first[0] + w * second[0], from[1] + v * first[1] + w * second[1],
                              from[2] + v * first[2] + w * second[2] };
    }

    private static Vector3d vector(Point3f p) {
        return new Vector3d(p.x, p.y, p.z);
    }

    private static Vector3d minus(Vector3d to, Vector3d from) {
        var difference = new Vector3d();
        difference.sub(to, from);
        return difference;
    }

    private static Vector3d cross(Vector3d a, Vector3d b) {
        var cross = new Vector3d();
        cross.cross(a, b);
        return cross;
    }

    private static double[] minus(double[] to, double[] from) {
        return new double[] { to[0] - from[0], to[1] - from[1], to[2] - from[2] };
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }
}
