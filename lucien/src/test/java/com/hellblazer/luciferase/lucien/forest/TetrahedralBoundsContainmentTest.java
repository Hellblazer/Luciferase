// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TetrahedralBounds#containsPoint}, which decides by the order of the coordinates, against the determinants of
 * {@link ExactTetrahedronOracle} and, inside a grid cell, against {@link Tet#contains12DOP}.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TetrahedralBoundsContainmentTest {

    static Stream<Arguments> boxes() {
        return Stream.of(Arguments.of("cube", box(0, 0, 0, 1024, 1024, 1024)),
                         Arguments.of("no cube", box(0, 8, 16, 1000, 520, 400)),
                         Arguments.of("thin", box(3, 5.1f, 1, 980, 5.8f, 99999)),
                         Arguments.of("negative", box(-700.5f, -3, -100000, -0.25f, 9, -99000)),
                         Arguments.of("grid cell", box(2048, 4096, 6144, 4096, 6144, 8192)),
                         Arguments.of("large offset, one float wide",
                                      box(16777216f, -16777218f, 16777216f, 16777218f, -16777216f, 16777218f)));
    }

    /** Every tetrahedron to depth 3, at the lattice of its sub-box, its vertices, edges and faces, and at random. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("boxes")
    void agreesWithTheDeterminants(String name, EntityBounds box) {
        var random = new Random(0x447);
        var held = 0;
        var refused = 0;
        for (var tetrahedron : toDepth(box, 3)) {
            var oracle = new ExactTetrahedronOracle(tetrahedron);
            for (var p : queries(tetrahedron, random)) {
                var expected = oracle.containsPoint(p.x, p.y, p.z);
                assertEquals(expected, tetrahedron.containsPoint(p.x, p.y, p.z), () -> p + " in " + tetrahedron);
                if (expected) {
                    held++;
                } else {
                    refused++;
                }
            }
        }
        assertTrue(held > 3000 && refused > 3000, name + ": held " + held + ", refused " + refused);
    }

    /**
     * A point near zero in a box that reaches far below it: its difference from the low corner is not a double, so all
     * three round to one value, and only exact arithmetic tells which axis is ahead.
     */
    @Test
    void agreesWithTheDeterminantsWhereADifferenceFromTheLowCornerIsNotADouble() {
        var values = new float[] { -1048576f, -1e-30f, -Float.MIN_VALUE, -0.0f, 0f, Float.MIN_VALUE, 1e-30f,
                                   1048576f };
        for (var box : List.of(box(-1048576, -1048576, -1048576, 1048576, 1048576, 1048576),
                               box(-1048576, -1048576, -1048576, 1048576, 2097152, 3145728))) {
            var tetrahedra = toDepth(box, 2);
            for (var tetrahedron : tetrahedra) {
                var oracle = new ExactTetrahedronOracle(tetrahedron);
                for (var x : values) {
                    for (var y : values) {
                        for (var z : values) {
                            assertEquals(oracle.containsPoint(x, y, z), tetrahedron.containsPoint(x, y, z),
                                         () -> x + " " + y + " " + z + " in " + tetrahedron);
                        }
                    }
                }
            }
        }
        // z is ahead of y and y of x, by less than a double can add to the corner
        var six = TetrahedralBounds.ofBox(box(-1048576, -1048576, -1048576, 1048576, 1048576, 1048576));
        for (int type = 0; type < 6; type++) {
            assertEquals(type == 4, six.get(type).containsPoint(-1e-30f, 0, 1e-30f), "type " + type);
        }
    }

    /**
     * Corners so far apart that the first midpoint is rounded: the tetrahedra of each level still tile the box, though
     * a child need not lie in its parent.
     */
    @Test
    void eachLevelTilesABoxWhoseMidpointsAreRounded() {
        var box = box(-1e30f, -1e30f, -1e30f, 1, 2, 3);
        var mid = (float) ((-1e30f + 1.0) * 0.5);
        var values = new float[] { -1e30f, Math.nextDown(mid), mid, Math.nextUp(mid), -1, 0, 1, 2, 3 };
        List<TetrahedralBounds> level = TetrahedralBounds.ofBox(box);
        for (int depth = 0; depth < 3; depth++) {
            for (var x : values) {
                for (var y : values) {
                    for (var z : values) {
                        if (x > 1 || y > 2) {
                            continue;
                        }
                        var holders = level.stream().filter(t -> t.containsPoint(x, y, z)).count();
                        assertEquals(1, holders, "depth " + depth + " at " + x + " " + y + " " + z);
                    }
                }
            }
            level = level.stream().flatMap(t -> t.subdivide().stream()).toList();
        }
    }

    /**
     * Low corners at -2^29 give offsets that use all of a double, so that the products deciding between two shares
     * round to one value: only what was rounded off each tells them apart.
     */
    @Test
    void tellsApartTwoSharesWhoseProductsRoundToOneDouble() {
        float low = -0x1p29f, x = 1.25f, y = x + Math.ulp(x), highX = 1.5f, highY = highX + Math.ulp(highX);
        var box = box(low, low, 0, highX, highY, 1);
        // the fixture: y is the further along its axis, and the doubles cannot say so
        assertEquals(((double) x - low) * ((double) highY - low), ((double) y - low) * ((double) highX - low));
        assertTrue(new BigDecimal((double) y - low).multiply(new BigDecimal((double) highX - low))
                                                   .compareTo(new BigDecimal((double) x - low)
                                                   .multiply(new BigDecimal((double) highY - low))) > 0);
        var six = TetrahedralBounds.ofBox(box);
        for (int type = 0; type < 6; type++) {
            // type 2 steps along y, then x, then z
            assertEquals(type == 2, six.get(type).containsPoint(x, y, 0.5f), "type " + type);
            assertEquals(type == 2, new ExactTetrahedronOracle(six.get(type)).containsPoint(x, y, 0.5f), "oracle");
        }
    }

    /** Off their faces, the six of a grid cell hold what the cell's {@code Tet}s hold. */
    @Test
    void agreesWithTheGridInsideAGridCell() {
        var random = new Random(0x447);
        var compared = 0;
        for (var level : new byte[] { 3, 10, 11, 18 }) {
            var h = 1 << (21 - level);
            for (int cell = 0; cell < 20; cell++) {
                var anchor = new int[] { random.nextInt(1 << level) * h, random.nextInt(1 << level) * h,
                                         random.nextInt(1 << level) * h };
                var six = TetrahedralBounds.ofBox(box(anchor[0], anchor[1], anchor[2], anchor[0] + h, anchor[1] + h,
                                                      anchor[2] + h));
                for (int point = 0; point < 200; point++) {
                    float x = anchor[0] + random.nextFloat() * h, y = anchor[1] + random.nextFloat() * h,
                    z = anchor[2] + random.nextFloat() * h;
                    float u = x - anchor[0], v = y - anchor[1], w = z - anchor[2];
                    if (u == 0 || v == 0 || w == 0 || u == h || v == h || w == h || u == v || v == w || u == w) {
                        continue;
                    }
                    for (byte type = 0; type < 6; type++) {
                        var tet = new Tet(anchor[0], anchor[1], anchor[2], level, type);
                        assertEquals(tet.contains12DOP(x, y, z), six.get(type).containsPoint(x, y, z),
                                     tet + " at " + x + " " + y + " " + z);
                        compared++;
                    }
                }
            }
        }
        assertTrue(compared > 50_000, "compared " + compared);
    }

    /** Containment reads the order of the axes off the vertices, so it refuses what has none. */
    @Test
    void refusesVerticesThatDoNotStepUpOneAxisAtATime() {
        var box = box(0, 0, 0, 1, 1, 1);
        var origin = new Point3d(0, 0, 0);
        var x = new Point3d(1, 0, 0);
        var xy = new Point3d(1, 1, 0);
        var high = new Point3d(1, 1, 1);
        assertTrue(new TetrahedralBounds(origin, x, xy, high, box).containsPoint(0.75f, 0.5f, 0.25f));
        // two axes in one step, out of order, and an axis taken twice
        assertThrows(IllegalArgumentException.class, () -> new TetrahedralBounds(origin, xy, high, high, box));
        assertThrows(IllegalArgumentException.class, () -> new TetrahedralBounds(origin, xy, x, high, box));
        assertThrows(IllegalArgumentException.class,
                     () -> new TetrahedralBounds(origin, x, new Point3d(2, 0, 0), high, box));
    }

    private static List<TetrahedralBounds> toDepth(EntityBounds box, int depth) {
        List<TetrahedralBounds> level = TetrahedralBounds.ofBox(box);
        var all = new ArrayList<>(level);
        for (int i = 0; i < depth; i++) {
            level = level.stream().flatMap(t -> t.subdivide().stream()).toList();
            all.addAll(level);
        }
        return all;
    }

    /** The 125 lattice points of the sub-box, the vertices, edge midpoints and face centroids, and 40 around it. */
    private static List<Point3f> queries(TetrahedralBounds tetrahedron, Random random) {
        var v = tetrahedron.vertices();
        var low = v[0];
        var high = v[3];
        var queries = new ArrayList<Point3f>();
        for (int i = 0; i <= 4; i++) {
            for (int j = 0; j <= 4; j++) {
                for (int k = 0; k <= 4; k++) {
                    queries.add(between(low, high, i / 4.0, j / 4.0, k / 4.0));
                }
            }
        }
        for (int i = 0; i < 4; i++) {
            queries.add(new Point3f((float) v[i].x, (float) v[i].y, (float) v[i].z));
            for (int j = i + 1; j < 4; j++) {
                queries.add(new Point3f((float) ((v[i].x + v[j].x) / 2), (float) ((v[i].y + v[j].y) / 2),
                                        (float) ((v[i].z + v[j].z) / 2)));
            }
            var others = new Point3d(0, 0, 0);
            for (int j = 0; j < 4; j++) {
                if (j != i) {
                    others.add(v[j]);
                }
            }
            queries.add(new Point3f((float) (others.x / 3), (float) (others.y / 3), (float) (others.z / 3)));
        }
        for (int i = 0; i < 40; i++) {
            queries.add(between(low, high, random.nextFloat() * 1.5 - 0.25, random.nextFloat() * 1.5 - 0.25,
                                random.nextFloat() * 1.5 - 0.25));
        }
        return queries;
    }

    private static Point3f between(Point3d low, Point3d high, double x, double y, double z) {
        return new Point3f((float) (low.x + x * (high.x - low.x)), (float) (low.y + y * (high.y - low.y)),
                           (float) (low.z + z * (high.z - low.z)));
    }

    private static EntityBounds box(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        return new EntityBounds(new Point3f(minX, minY, minZ), new Point3f(maxX, maxY, maxZ));
    }
}
