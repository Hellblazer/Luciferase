// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Tet.enclosing(Spatial)} and the range query behind {@code Tet.bounding}, {@code boundedBy} and
 * {@code intersecting}, against a scan of the tetrahedra around the volume.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class TetEnclosingAndRangeTest {

    private static final int[][] FACES = { { 0, 1, 2 }, { 0, 1, 3 }, { 0, 2, 3 }, { 1, 2, 3 } };
    private static final float   SPAN  = 1 << 20;

    @Test
    void enclosingIsTheFinestTetrahedronThatHoldsTheVolume() {
        var random = new Random(0x7e7);
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        var wrong = new ArrayList<String>();
        var levels = new HashSet<Byte>();
        for (int i = 0; i < 3000; i++) {
            var box = box(random, (float) Math.pow(2, random.nextDouble() * 25 - 6));

            byte expected = 0;
            for (byte level = Constants.getMaxRefinementLevel(); level > 0 && expected == 0; level--) {
                for (var tet : tetsAt(centre(box), level)) {
                    if (holdsBox(tet, box)) {
                        expected = level;
                        break;
                    }
                }
            }
            var actual = Tet.tetrahedron(root.enclosing(box));
            if (actual.l() != expected || expected > 0 && !holdsBox(actual, box)) {
                wrong.add(box + ": " + actual.x() + "," + actual.y() + "," + actual.z() + " of level " + actual.l()
                          + ", not " + expected);
            }
            levels.add(expected);
        }
        assertEquals(List.of(), wrong.stream().limit(5).toList(), wrong.size() + " volumes differ");
        assertTrue(levels.size() > 10, "levels enclosing: " + levels);
        // no tetrahedron below the root holds a box that reaches out of the domain
        for (var outside : List.of(new Spatial.aabb(-10, 5, 5, -2, 9, 9), new Spatial.aabb(-1, 5, 5, 3, 9, 9),
                                   new Spatial.aabb(5, 5, (1 << 21) - 2, 9, 9, (1 << 21) + 2))) {
            assertEquals(0, Tet.tetrahedron(root.enclosing(outside)).l(), outside.toString());
        }
    }

    /**
     * {@code bounding}, {@code boundedBy} and {@code intersecting} of a small volume, at every level: the tetrahedra a
     * scan of the cells about the volume finds, no more and no fewer.
     */
    @Test
    void theRangeOfASmallVolumeIsEveryTetrahedronThatMeetsIt() {
        var random = new Random(0x4a9);
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        for (int i = 0; i < 24; i++) {
            var box = switch (i % 3) {
                // small cubes anywhere, on half units: the box test subtracts in float, and there it subtracts exactly
                case 0 -> halves(box(random, 0.05f + random.nextFloat() * 4));
                // a long thin box
                case 1 -> {
                    var x = random.nextInt((int) SPAN);
                    var y = random.nextInt((int) SPAN);
                    var z = random.nextInt((int) SPAN);
                    yield new Spatial.aabb(x, y, z, x + 30 + random.nextInt(20), y + 0.5f, z + 0.5f);
                }
                // on the faces of cells
                default -> {
                    var x = 8 * (1 + random.nextInt(1000));
                    var y = 8 * (1 + random.nextInt(1000));
                    var z = 8 * (1 + random.nextInt(1000));
                    yield new Spatial.aabb(x, y, z, x + 4, y + 4, z + 4);
                }
            };
            compareRanges(root, box, Constants.getMaxRefinementLevel());
        }
    }

    /**
     * The same for wide volumes, down to the level at which the scan is still small: the range is a lazy stream in order
     * of level, so a caller can take its coarse levels from one of any size.
     */
    @Test
    void theRangeOfAWideVolumeHasEveryLevelFromTheRoot() {
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        compareRanges(root, new Spatial.aabb(1000, 1000, 1000, 1003, 1003, 1003), 21);
        compareRanges(root, new Spatial.aabb(1000, 1000, 1000, 1040, 1040, 1040), 18);
        compareRanges(root, new Spatial.aabb(1000, 2000, 3000, 1100, 2100, 3100), 17);
        compareRanges(root, new Spatial.aabb(1000, 1000, 1000, 6000, 6000, 6000), 12);
        var domain = 1 << 21;
        compareRanges(root, new Spatial.aabb(0, 0, 0, domain, domain, domain), 3);
        assertNull(root.intersecting(new Spatial.aabb(-30, 5, 5, -20, 9, 9)), "outside the domain");
        assertEquals(0, root.bounding(new Spatial.aabb(-30, 5, 5, -20, 9, 9)).count(), "outside the domain");
    }

    /** The box grown to half units. */
    private static Spatial.aabb halves(Spatial.aabb box) {
        return new Spatial.aabb(down(box.originX()), down(box.originY()), down(box.originZ()), up(box.extentX()),
                                up(box.extentY()), up(box.extentZ()));
    }

    private static float down(float value) {
        return (float) Math.floor(value * 2) / 2;
    }

    private static float up(float value) {
        return (float) Math.ceil(value * 2) / 2;
    }

    private static void compareRanges(Tet root, Spatial.aabb box, int deepest) {
        var meeting = new TreeSet<String>();
        var contained = new TreeSet<String>();
        var domain = 1 << 21;
        var low = new float[] { box.originX(), box.originY(), box.originZ() };
        var high = new float[] { box.extentX(), box.extentY(), box.extentZ() };
        // the root node is the whole cube
        meeting.add(name(new Tet(0, 0, 0, (byte) 0, (byte) 0)));
        if (low[0] <= 0 && low[1] <= 0 && low[2] <= 0 && high[0] >= domain && high[1] >= domain && high[2] >= domain) {
            contained.add(name(new Tet(0, 0, 0, (byte) 0, (byte) 0)));
        }
        for (byte level = 1; level <= deepest; level++) {
            var size = Constants.lengthAtLevel(level);
            var from = new int[3];
            var to = new int[3];
            for (var axis = 0; axis < 3; axis++) {
                from[axis] = Math.max(0, (int) Math.floor(low[axis] / size) - 1) * size;
                to[axis] = Math.min(domain - size, (int) Math.floor(high[axis] / size) * size);
            }
            for (var x = from[0]; x <= to[0]; x += size) {
                for (var y = from[1]; y <= to[1]; y += size) {
                    for (var z = from[2]; z <= to[2]; z += size) {
                        for (byte type = 0; type < 6; type++) {
                            var tet = new Tet(x, y, z, level, type);
                            if (meets(tet, box)) {
                                meeting.add(name(tet));
                                if (within(tet, box)) {
                                    contained.add(name(tet));
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(meeting, names(root.bounding(box), deepest), "bounding " + describe(box));
        assertEquals(contained, names(root.boundedBy(box), deepest), "boundedBy " + describe(box));
        var first = root.intersecting(box);
        assertTrue(first != null && meeting.contains(name(Tet.tetrahedron(first))), "intersecting " + describe(box));
    }

    private static TreeSet<String> names(Stream<TetreeKey<?>> keys, int deepest) {
        var names = new TreeSet<String>();
        keys.takeWhile(key -> key.getLevel() <= deepest).forEach(key -> names.add(name(Tet.tetrahedron(key))));
        return names;
    }

    private static String name(Tet tet) {
        return tet.l() + ":" + tet.x() + "," + tet.y() + "," + tet.z() + "/" + tet.type();
    }

    private static String describe(Spatial.aabb box) {
        return box.originX() + "," + box.originY() + "," + box.originZ() + " to " + box.extentX() + "," + box.extentY()
        + "," + box.extentZ();
    }

    /**
     * Whether the closed tetrahedron and box meet: no axis separates them among the box's axes, the faces' normals and
     * the cross products of the edges with the box's axes. The axes are taken from the edges in units of the cell, so
     * that they are small integers and every projection is exact.
     */
    private static boolean meets(Tet tet, Spatial.aabb box) {
        var v = tet.coordinates();
        var size = (double) Constants.lengthAtLevel(tet.l());
        var edges = new ArrayList<double[]>();
        for (var i = 0; i < 4; i++) {
            for (var j = i + 1; j < 4; j++) {
                edges.add(new double[] { (v[j].x - v[i].x) / size, (v[j].y - v[i].y) / size, (v[j].z - v[i].z) / size });
            }
        }
        var units = List.of(new double[] { 1, 0, 0 }, new double[] { 0, 1, 0 }, new double[] { 0, 0, 1 });
        var axes = new ArrayList<>(units);
        for (var edge : edges) {
            for (var unit : units) {
                axes.add(cross(edge, unit));
            }
            for (var other : edges) {
                axes.add(cross(edge, other)); // the face normals are among these
            }
        }
        var corners = corners(box);
        for (var n : axes) {
            double tetLow = Double.MAX_VALUE, tetHigh = -Double.MAX_VALUE;
            for (var p : v) {
                var along = n[0] * p.x + n[1] * p.y + n[2] * p.z;
                tetLow = Math.min(tetLow, along);
                tetHigh = Math.max(tetHigh, along);
            }
            double boxLow = Double.MAX_VALUE, boxHigh = -Double.MAX_VALUE;
            for (var p : corners) {
                var along = n[0] * p[0] + n[1] * p[1] + n[2] * p[2];
                boxLow = Math.min(boxLow, along);
                boxHigh = Math.max(boxHigh, along);
            }
            if (tetHigh < boxLow || boxHigh < tetLow) {
                return false;
            }
        }
        return true;
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    private static boolean within(Tet tet, Spatial.aabb box) {
        for (var p : tet.coordinates()) {
            if (p.x < box.originX() || p.x > box.extentX() || p.y < box.originY() || p.y > box.extentY()
            || p.z < box.originZ() || p.z > box.extentZ()) {
                return false;
            }
        }
        return true;
    }

    /** The tetrahedra of the level that hold the point: those of its cell, and of the one below a face it is on. */
    private static List<Tet> tetsAt(float[] point, byte level) {
        var size = Constants.lengthAtLevel(level);
        var anchors = new int[3][];
        for (int axis = 0; axis < 3; axis++) {
            var anchor = (int) Math.floor(point[axis] / size) * size;
            anchors[axis] = anchor == point[axis] && anchor > 0 ? new int[] { anchor, anchor - size }
                                                                : new int[] { anchor };
        }
        var tets = new ArrayList<Tet>();
        for (var x : anchors[0]) {
            for (var y : anchors[1]) {
                for (var z : anchors[2]) {
                    for (byte type = 0; type < 6; type++) {
                        var tet = new Tet(x, y, z, level, type);
                        if (holds(tet, point)) {
                            tets.add(tet);
                        }
                    }
                }
            }
        }
        return tets;
    }

    private static Spatial.aabb box(Random random, float size) {
        var low = new float[3];
        var high = new float[3];
        for (int axis = 0; axis < 3; axis++) {
            var centre = random.nextFloat() * SPAN;
            var extent = size * (0.2f + random.nextFloat() * 0.8f);
            low[axis] = Math.max(0, centre - extent * random.nextFloat());
            high[axis] = low[axis] + extent;
        }
        return new Spatial.aabb(low[0], low[1], low[2], high[0], high[1], high[2]);
    }

    private static float[] centre(Spatial.aabb box) {
        return new float[] { (box.originX() + box.extentX()) / 2, (box.originY() + box.extentY()) / 2,
                             (box.originZ() + box.extentZ()) / 2 };
    }

    private static float[][] corners(Spatial.aabb box) {
        var corners = new float[8][];
        for (int i = 0; i < 8; i++) {
            corners[i] = new float[] { (i & 1) == 0 ? box.originX() : box.extentX(),
                                       (i & 2) == 0 ? box.originY() : box.extentY(),
                                       (i & 4) == 0 ? box.originZ() : box.extentZ() };
        }
        return corners;
    }

    private static boolean holdsBox(Tet tet, Spatial.aabb box) {
        for (var corner : corners(box)) {
            if (!holds(tet, corner)) {
                return false;
            }
        }
        return true;
    }

    /** Whether the point is on the inner side of every face. */
    private static boolean holds(Tet tet, float[] p) {
        var v = tet.coordinates();
        double cx = (v[0].x + (double) v[1].x + v[2].x + v[3].x) / 4;
        double cy = (v[0].y + (double) v[1].y + v[2].y + v[3].y) / 4;
        double cz = (v[0].z + (double) v[1].z + v[2].z + v[3].z) / 4;
        for (var face : FACES) {
            var a = v[face[0]];
            var b = v[face[1]];
            var c = v[face[2]];
            double ux = b.x - a.x, uy = b.y - a.y, uz = b.z - a.z;
            double wx = c.x - a.x, wy = c.y - a.y, wz = c.z - a.z;
            double nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
            var inward = Math.signum(nx * (cx - a.x) + ny * (cy - a.y) + nz * (cz - a.z));
            if (inward * (nx * (p[0] - a.x) + ny * (p[1] - a.y) + nz * (p[2] - a.z)) < 0) {
                return false;
            }
        }
        return true;
    }
}
