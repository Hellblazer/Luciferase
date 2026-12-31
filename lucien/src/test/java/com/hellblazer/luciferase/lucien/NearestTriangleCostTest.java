// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cost of the nearest triangle by {@link AbstractSpatialIndex#nearestEntity} with the triangles in an
 * {@link SFCArrayIndex}, against a plain box tree over the same triangles with the same distance: at most
 * {@value #LIMIT} times at 30,000 triangles. The mesh is a ball, and the points asked from are near its surface, a fifth
 * of its radius inside it, and about its centre, where every triangle is nearly as near as any.
 */
@Tag("performance")
@Timeout(120)
class NearestTriangleCostTest {

    private static final double LIMIT  = 5;
    private static final int    AROUND = 87; // 4 * 87 * 87 = 30,276 triangles
    private static final float  SCALE  = 1 << 19;
    private static final byte   LEVEL  = 7;  // cells about a triangle long

    /**
     * A plain box tree: cut at the middle item on the longest side of the items' centres, four to a leaf, and a
     * triangle's own box looked at before its distance is worked out.
     */
    private static final class Plain {
        private final Point3f[][] triangles;
        private final int[]       order;
        private final float[]     boxes;
        private final float[]     own;
        private final int[]       second;
        private final int[]       from;
        private final int[]       to;
        private int               nodes;
        private int               best;
        private double            found;

        private Plain(Point3f[][] triangles) {
            this.triangles = triangles;
            order = new int[triangles.length];
            for (var i = 0; i < order.length; i++) {
                order[i] = i;
            }
            boxes = new float[12 * triangles.length];
            second = new int[2 * triangles.length];
            from = new int[2 * triangles.length];
            to = new int[2 * triangles.length];
            build(0, triangles.length);
            own = new float[6 * triangles.length];
            for (var i = 0; i < triangles.length; i++) {
                for (var axis = 0; axis < 3; axis++) {
                    var one = coordinate(triangles[i][0], axis);
                    var two = coordinate(triangles[i][1], axis);
                    var three = coordinate(triangles[i][2], axis);
                    own[6 * i + axis] = Math.min(one, Math.min(two, three));
                    own[6 * i + 3 + axis] = Math.max(one, Math.max(two, three));
                }
            }
        }

        private static float coordinate(Point3f p, int axis) {
            return axis == 0 ? p.x : axis == 1 ? p.y : p.z;
        }

        private float centre(int triangle, int axis) {
            var t = triangles[triangle];
            return switch (axis) {
                case 0 -> t[0].x + t[1].x + t[2].x;
                case 1 -> t[0].y + t[1].y + t[2].y;
                default -> t[0].z + t[1].z + t[2].z;
            };
        }

        private int build(int first, int end) {
            var node = nodes++;
            from[node] = first;
            to[node] = end;
            var at = 6 * node;
            for (var axis = 0; axis < 3; axis++) {
                boxes[at + axis] = Float.MAX_VALUE;
                boxes[at + 3 + axis] = -Float.MAX_VALUE;
            }
            var widest = 0;
            var width = -1f;
            for (var axis = 0; axis < 3; axis++) {
                var low = Float.MAX_VALUE;
                var high = -Float.MAX_VALUE;
                for (var i = first; i < end; i++) {
                    for (var corner : triangles[order[i]]) {
                        var c = coordinate(corner, axis);
                        boxes[at + axis] = Math.min(boxes[at + axis], c);
                        boxes[at + 3 + axis] = Math.max(boxes[at + 3 + axis], c);
                    }
                    var c = centre(order[i], axis);
                    low = Math.min(low, c);
                    high = Math.max(high, c);
                }
                if (high - low > width) {
                    width = high - low;
                    widest = axis;
                }
            }
            if (end - first <= 4) {
                second[node] = -1;
                return node;
            }
            var middle = (first + end) >>> 1;
            select(first, end - 1, middle, widest);
            build(first, middle);
            second[node] = build(middle, end);
            return node;
        }

        private void select(int low, int high, int at, int axis) {
            while (low < high) {
                var pivot = centre(order[(low + high) >>> 1], axis);
                var i = low;
                var j = high;
                while (i <= j) {
                    while (centre(order[i], axis) < pivot) {
                        i++;
                    }
                    while (centre(order[j], axis) > pivot) {
                        j--;
                    }
                    if (i <= j) {
                        var swap = order[i];
                        order[i++] = order[j];
                        order[j--] = swap;
                    }
                }
                if (at <= j) {
                    high = j;
                } else if (at >= i) {
                    low = i;
                } else {
                    return;
                }
            }
        }

        private static double toBox(Point3f p, float[] boxes, int at) {
            var dx = Math.max(Math.max((double) boxes[at] - p.x, (double) p.x - boxes[at + 3]), 0);
            var dy = Math.max(Math.max((double) boxes[at + 1] - p.y, (double) p.y - boxes[at + 4]), 0);
            var dz = Math.max(Math.max((double) boxes[at + 2] - p.z, (double) p.z - boxes[at + 5]), 0);
            return dx * dx + dy * dy + dz * dz;
        }

        private double nearest(Point3f p) {
            best = -1;
            found = Double.POSITIVE_INFINITY;
            descend(p, 0);
            return found;
        }

        private void descend(Point3f p, int node) {
            if (second[node] < 0) {
                for (var i = from[node]; i < to[node]; i++) {
                    if (toBox(p, own, 6 * order[i]) > found * found) {
                        continue;
                    }
                    var t = triangles[order[i]];
                    var here = TriangleDistance.of(p, t[0], t[1], t[2]);
                    if (here < found) {
                        found = here;
                        best = order[i];
                    }
                }
                return;
            }
            var near = node + 1;
            var other = second[node];
            var nearer = toBox(p, boxes, 6 * near);
            var farther = toBox(p, boxes, 6 * other);
            if (farther < nearer) {
                var swap = near;
                near = other;
                other = swap;
                var d = nearer;
                nearer = farther;
                farther = d;
            }
            if (nearer <= found * found) {
                descend(p, near);
            }
            if (farther <= found * found) {
                descend(p, other);
            }
        }
    }

    private static Point3f[][] ball() {
        var corners = new ArrayList<Point3f>();
        for (var i = 0; i <= AROUND; i++) {
            for (var j = 0; j < 2 * AROUND; j++) {
                var down = Math.PI * i / AROUND;
                var turn = Math.PI * j / AROUND;
                corners.add(at(1, down, turn));
            }
        }
        var triangles = new ArrayList<Point3f[]>();
        for (var i = 0; i < AROUND; i++) {
            for (var j = 0; j < 2 * AROUND; j++) {
                var a = i * 2 * AROUND + j;
                var b = i * 2 * AROUND + (j + 1) % (2 * AROUND);
                triangles.add(new Point3f[] { corners.get(a), corners.get(a + 2 * AROUND), corners.get(b) });
                triangles.add(new Point3f[] { corners.get(b), corners.get(a + 2 * AROUND), corners.get(b + 2 * AROUND) });
            }
        }
        return triangles.toArray(Point3f[][]::new);
    }

    /** A point of the ball of radius 1 about (2,2,2), on lucien's grid. */
    private static Point3f at(double radius, double down, double turn) {
        return new Point3f((float) ((2 + radius * Math.sin(down) * Math.cos(turn)) * SCALE),
                           (float) ((2 + radius * Math.cos(down)) * SCALE),
                           (float) ((2 + radius * Math.sin(down) * Math.sin(turn)) * SCALE));
    }

    private static List<Point3f> about(long seed, int count, double radius, double spread) {
        var random = new Random(seed);
        var points = new ArrayList<Point3f>(count);
        for (var i = 0; i < count; i++) {
            var way = new Vector3f((float) random.nextGaussian(), (float) random.nextGaussian(),
                                   (float) random.nextGaussian());
            way.normalize();
            way.scale((float) ((radius + spread * (2 * random.nextDouble() - 1)) * SCALE));
            var point = new Point3f(2 * SCALE, 2 * SCALE, 2 * SCALE);
            point.add(way);
            points.add(point);
        }
        return points;
    }

    /** The best of several timings of every point asked once, in microseconds a query; the answers go to {@code out}. */
    private static double microseconds(List<Point3f> points, Function<Point3f, Double> nearest, double[] out) {
        var least = Long.MAX_VALUE;
        for (var round = 0; round < 12; round++) {
            var start = System.nanoTime();
            for (var i = 0; i < out.length; i++) {
                out[i] = nearest.apply(points.get(i));
            }
            least = Math.min(least, System.nanoTime() - start);
        }
        return least / 1_000.0 / out.length;
    }

    @Test
    void theNearestTriangleCostsAtMostFiveTimesThePlainTrees() {
        var triangles = ball();
        assertTrue(triangles.length >= 30_000, "triangles: " + triangles.length);
        var index = new SFCArrayIndex<LongEntityID, Integer>(new SequentialLongIDGenerator());
        for (var i = 0; i < triangles.length; i++) {
            var t = triangles[i];
            var low = new Point3f(t[0]);
            var high = new Point3f(t[0]);
            for (var c : t) {
                low.set(Math.min(low.x, c.x), Math.min(low.y, c.y), Math.min(low.z, c.z));
                high.set(Math.max(high.x, c.x), Math.max(high.y, c.y), Math.max(high.z, c.z));
            }
            var bounds = new EntityBounds(low, high);
            index.insert(new LongEntityID(i), bounds.getCenter(), LEVEL, i, bounds);
        }
        var plain = new Plain(triangles);
        Function<Point3f, Double> byPlain = plain::nearest;
        Function<Point3f, Double> byIndex = point -> index.nearestEntity(point, Double.POSITIVE_INFINITY, (id, i) -> {
            var t = triangles[i];
            return TriangleDistance.of(point, t[0], t[1], t[2]);
        }).orElseThrow().distance();

        var started = System.nanoTime();
        byIndex.apply(about(0, 1, 1, 0).getFirst()); // the first query builds the tree
        System.out.printf(Locale.ROOT, "triangles %d, first query with the build %.1f ms%n", triangles.length,
                          (System.nanoTime() - started) / 1e6);

        record Regime(String name, List<Point3f> points) {
        }
        var regimes = List.of(new Regime("near the surface", about(1, 2_000, 1, 0.01)),
                              new Regime("a fifth of the radius deep", about(2, 2_000, 0.8, 0.01)),
                              new Regime("about the centre", about(3, 100, 0, 0.001)));
        for (var regime : regimes) { // warm both before either is timed
            microseconds(regime.points, byPlain, new double[regime.points.size()]);
            microseconds(regime.points, byIndex, new double[regime.points.size()]);
        }
        var checks = new ArrayList<org.junit.jupiter.api.function.Executable>();
        for (var regime : regimes) {
            var expected = new double[regime.points.size()];
            var actual = new double[regime.points.size()];
            var reference = microseconds(regime.points, byPlain, expected);
            var cost = microseconds(regime.points, byIndex, actual);
            var ratio = cost / reference;
            var line = String.format(Locale.ROOT, "%s: plain tree %.2f us, nearestEntity %.2f us, ratio %.2f",
                                     regime.name, reference, cost, ratio);
            System.out.println(line);
            checks.add(() -> assertArrayEquals(expected, actual, "the same distances, " + regime.name));
            checks.add(() -> assertTrue(ratio <= LIMIT, line));
        }
        assertAll(checks);
    }
}
