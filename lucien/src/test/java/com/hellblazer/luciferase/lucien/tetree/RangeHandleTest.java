// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RangeHandle} against a scan of the tetrahedra around the box: the tetrahedra of its level that meet the box, or
 * those inside it. The scan decides by separating axes on the vertices, in {@code double}, not by the tests the handle
 * uses.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RangeHandleTest {

    private static final byte LEVEL = 18;
    private static final int  SIZE  = Constants.lengthAtLevel(LEVEL);
    private static final Tet  ROOT  = new Tet(0, 0, 0, (byte) 0, (byte) 0);

    /** Boxes with faces on whole and half units, so that some only touch a tetrahedron. */
    private static List<VolumeBounds> boxes(int base) {
        var random = new Random(0x5eed + base);
        var boxes = new ArrayList<VolumeBounds>();
        for (var i = 0; i < 100; i++) {
            var low = new float[3];
            var high = new float[3];
            for (var axis = 0; axis < 3; axis++) {
                low[axis] = base + random.nextInt(80) / 2f;
                high[axis] = low[axis] + random.nextInt(i % 4 == 0 ? 3 : 60) / 2f;
            }
            boxes.add(new VolumeBounds(low[0], low[1], low[2], high[0], high[1], high[2]));
        }
        return boxes;
    }

    private static Set<TetreeKey<?>> scan(VolumeBounds box, boolean intersecting) {
        var found = new HashSet<TetreeKey<?>>();
        for (var x = first(box.minX()); x <= box.maxX() + SIZE; x += SIZE) {
            for (var y = first(box.minY()); y <= box.maxY() + SIZE; y += SIZE) {
                for (var z = first(box.minZ()); z <= box.maxZ() + SIZE; z += SIZE) {
                    for (var type = 0; type < 6; type++) {
                        var tet = new Tet(x, y, z, LEVEL, (byte) type);
                        var corners = tet.coordinates();
                        if (intersecting ? meets(corners, box) : inside(corners, box)) {
                            found.add(tet.tmIndex());
                        }
                    }
                }
            }
        }
        return found;
    }

    private static int first(float min) {
        return Math.max(0, ((int) min / SIZE - 1) * SIZE);
    }

    private static boolean inside(Point3i[] corners, VolumeBounds box) {
        for (var c : corners) {
            if (c.x < box.minX() || c.x > box.maxX() || c.y < box.minY() || c.y > box.maxY() || c.z < box.minZ()
            || c.z > box.maxZ()) {
                return false;
            }
        }
        return true;
    }

    /** Separating axes of a tetrahedron and a box: the box's, the face normals, and each edge crossed with each axis. */
    static boolean meets(Point3i[] t, VolumeBounds box) {
        var axes = new ArrayList<double[]>(List.of(new double[] { 1, 0, 0 }, new double[] { 0, 1, 0 },
                                                   new double[] { 0, 0, 1 }));
        int[][] faces = { { 0, 1, 2 }, { 0, 1, 3 }, { 0, 2, 3 }, { 1, 2, 3 } };
        for (var f : faces) {
            axes.add(cross(edge(t, f[0], f[1]), edge(t, f[0], f[2])));
        }
        for (var i = 0; i < 4; i++) {
            for (var j = i + 1; j < 4; j++) {
                for (var k = 0; k < 3; k++) {
                    axes.add(cross(edge(t, i, j), axes.get(k)));
                }
            }
        }
        double[] low = { box.minX(), box.minY(), box.minZ() };
        double[] high = { box.maxX(), box.maxY(), box.maxZ() };
        for (var a : axes) {
            double tetLow = Double.POSITIVE_INFINITY, tetHigh = Double.NEGATIVE_INFINITY;
            for (var c : t) {
                var at = a[0] * c.x + a[1] * c.y + a[2] * c.z;
                tetLow = Math.min(tetLow, at);
                tetHigh = Math.max(tetHigh, at);
            }
            double boxLow = 0, boxHigh = 0;
            for (var i = 0; i < 3; i++) {
                boxLow += Math.min(a[i] * low[i], a[i] * high[i]);
                boxHigh += Math.max(a[i] * low[i], a[i] * high[i]);
            }
            if (tetHigh < boxLow || boxHigh < tetLow) {
                return false;
            }
        }
        return true;
    }

    private static double[] edge(Point3i[] t, int from, int to) {
        return new double[] { (double) t[to].x - t[from].x, (double) t[to].y - t[from].y,
                              (double) t[to].z - t[from].z };
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 700_000 })
    void theTetrahedraThatMeetTheBox(int base) {
        againstTheScan(base, true);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 700_000 })
    void theTetrahedraInsideTheBox(int base) {
        againstTheScan(base, false);
    }

    private static void againstTheScan(int base, boolean intersecting) {
        var wrong = new ArrayList<String>();
        var expectedInAll = 0;
        for (var box : boxes(base)) {
            var expected = scan(box, intersecting);
            expectedInAll += expected.size();
            var handle = new RangeHandle(ROOT, box, intersecting, LEVEL);
            var found = handle.stream().toList();
            if (found.size() != expected.size() || !new HashSet<Object>(found).equals(expected)) {
                wrong.add(box + " found " + found.size() + " of " + expected.size());
            }
            assertEquals(!expected.isEmpty(), handle.exists(), "exists " + box);
            assertEquals(expected.size(), handle.count(), "count " + box);
        }
        assertEquals(List.of(), wrong);
        assertTrue(expectedInAll > 200, "tetrahedra expected over all boxes: " + expectedInAll);
    }

    /**
     * A cell that meets the box has one to six tetrahedra that do, so an estimate of six to a cell is at least what the
     * scan counts and at most six times it, flat boxes and boxes across a cell's face included.
     */
    @ParameterizedTest
    @ValueSource(ints = { 0, 700_000 })
    void theEstimateFollowsTheCount(int base) {
        var random = new Random(base + 7);
        var flat = 0;
        var wrong = new ArrayList<String>();
        for (var box : boxes(base)) {
            var low = new float[] { box.minX(), box.minY(), box.minZ() };
            var high = new float[] { box.maxX(), box.maxY(), box.maxZ() };
            var axis = random.nextInt(3);
            high[axis] = low[axis]; // a sheet
            for (var each : List.of(box, new VolumeBounds(low[0], low[1], low[2], high[0], high[1], high[2]),
                                    new VolumeBounds(low[0], low[1], low[2], low[0], low[1], low[2]))) {
                var count = scan(each, true).size();
                flat += each != box && count > 0 ? 1 : 0;
                var estimate = new RangeHandle(ROOT, each, true, LEVEL).estimateSize();
                if (estimate < count || estimate > 6L * count) {
                    wrong.add(each + " estimated " + estimate + " of " + count);
                }
                var inside = new RangeHandle(ROOT, each, false, LEVEL);
                if (inside.estimateSize() < scan(each, false).size()) {
                    wrong.add(each + " inside estimated " + inside.estimateSize());
                }
            }
        }
        assertTrue(flat > 100, "flat boxes that meet tetrahedra: " + flat);
        assertEquals(List.of(), wrong.stream().limit(5).toList(), wrong.size() + " estimates");
    }

    @Test
    void theEstimateAtTheEdgesOfTheDomain() {
        float top = Constants.lengthAtLevel((byte) 0);
        var all = new VolumeBounds(0, 0, 0, top, top, top);
        var outside = new VolumeBounds(-20, -20, -20, -10, -10, -10);
        var beyond = new VolumeBounds(top + 10, 0, 0, top + 20, 10, 10);
        var corner = new VolumeBounds(top, top, top, top, top, top);

        assertEquals(1, new RangeHandle(ROOT, all, true, (byte) 0).estimateSize());
        assertEquals(0, new RangeHandle(ROOT, outside, true, LEVEL).estimateSize());
        assertEquals(0, new RangeHandle(ROOT, beyond, true, LEVEL).estimateSize());
        assertEquals(6, new RangeHandle(ROOT, corner, true, LEVEL).estimateSize());
        assertEquals(6L << 30, new RangeHandle(ROOT, all, true, (byte) 10).estimateSize());
        assertEquals(Long.MAX_VALUE, new RangeHandle(ROOT, all, true, (byte) 21).estimateSize());

        for (var low : new float[] { -Float.MAX_VALUE, Float.NEGATIVE_INFINITY }) {
            var unbounded = new VolumeBounds(low, low, low, top, top, top);
            assertEquals(1, new RangeHandle(ROOT, unbounded, true, (byte) 0).estimateSize(), "from " + low);
            assertEquals(6 * 512, new RangeHandle(ROOT, unbounded, true, (byte) 3).estimateSize(), "from " + low);
        }
    }

    /**
     * A bound too large for a long must not wrap: a box that reaches far past the domain on the low side, to infinity
     * included, holds every tetrahedron, and the estimate is never less than the count.
     */
    @ParameterizedTest
    @ValueSource(floats = { 1e25f, Float.MAX_VALUE, Float.POSITIVE_INFINITY })
    void theEstimateOfAHugeBoxIsNotLessThanTheCount(float reach) {
        var huge = new VolumeBounds(-reach, -reach, -reach, reach, reach, reach);
        var handle = new RangeHandle(ROOT, huge, true, (byte) 3);

        assertEquals(6 * 512, handle.count(), "the whole domain at level 3");
        assertEquals(6 * 512, handle.estimateSize());
    }

    /** Level 0 is the root, which stands for the whole cube. */
    @Test
    void atLevelZeroTheRootStandsForTheCube() {
        float top = Constants.lengthAtLevel((byte) 0);
        var small = new VolumeBounds(10, 10, 10, 20, 20, 20);
        var all = new VolumeBounds(0, 0, 0, top, top, top);
        var outside = new VolumeBounds(-20, -20, -20, -10, -10, -10);

        assertEquals(List.of(Tet.ROOT_TET), new RangeHandle(ROOT, small, true, (byte) 0).stream().toList());
        assertEquals(List.of(), new RangeHandle(ROOT, small, false, (byte) 0).stream().toList());
        assertEquals(List.of(Tet.ROOT_TET), new RangeHandle(ROOT, all, false, (byte) 0).stream().toList());
        assertEquals(List.of(), new RangeHandle(ROOT, outside, true, (byte) 0).stream().toList());
    }

    /** The parts of a split cover the box: together they meet what the whole meets. */
    @Test
    void thePartsOfASplitMeetWhatTheWholeMeets() {
        var cube = new Spatial.Cube(3, 5, 7, 41);
        for (var box : List.of(VolumeBounds.from(cube), new VolumeBounds(3, 5, 7, 20, 90, 30),
                               new VolumeBounds(3, 5, 7, 20, 30, 90))) {
            var handle = new RangeHandle(ROOT, box, true, LEVEL);
            var parts = new HashSet<TetreeKey<?>>();
            for (var part : handle.split(4)) {
                part.stream().forEach(parts::add);
            }
            assertEquals(scan(box, true), parts, "parts of " + box);
        }
    }
}
