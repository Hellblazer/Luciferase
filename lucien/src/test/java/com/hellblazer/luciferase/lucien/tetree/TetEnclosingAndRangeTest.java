// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Tet.enclosing(Spatial)} and the range query behind {@code Tet.bounding} for a small volume, against a scan of
 * the tetrahedra around the volume. Both start from the finest level whose cells are as wide as the volume.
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
     * A box no wider than 10, or thin enough to hold no more than 1000, takes the basic range computation: levels L - 2
     * to L + 3 about the finest level L whose cells are as wide as the box, and at each of them every point of the box is
     * in one of the returned tetrahedra.
     */
    @Test
    void theRangeOfASmallVolumeCoversItAtTheLevelsAboutItsSize() {
        var random = new Random(0x4a9);
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        var missed = new ArrayList<String>();
        for (int i = 0; i < 300; i++) {
            var box = switch (i % 3) {
                // small cubes anywhere
                case 0 -> box(random, 0.05f + random.nextFloat() * 8);
                // a long thin box
                case 1 -> {
                    var x = random.nextFloat() * SPAN;
                    var y = random.nextFloat() * SPAN;
                    var z = random.nextFloat() * SPAN;
                    yield new Spatial.aabb(x, y, z, x + 400 + random.nextFloat() * 100, y + 1, z + 1);
                }
                // on the faces of cells
                default -> {
                    var x = 8 * (1 + random.nextInt(1000));
                    var y = 8 * (1 + random.nextInt(1000));
                    var z = 8 * (1 + random.nextInt(1000));
                    yield new Spatial.aabb(x, y, z, x + 8, y + 8, z + 8);
                }
            };
            var finest = finestAsWideAs(Math.max(box.extentX() - box.originX(), Math.max(
            box.extentY() - box.originY(), box.extentZ() - box.originZ())));

            var cells = new HashMap<String, List<Tet>>();
            var levels = new TreeSet<Integer>();
            root.bounding(box).forEach(key -> {
                var tet = Tet.tetrahedron(key);
                levels.add((int) tet.l());
                cells.computeIfAbsent(tet.l() + "," + tet.x() + "," + tet.y() + "," + tet.z(), k -> new ArrayList<>())
                     .add(tet);
            });

            var expectedLevels = new TreeSet<Integer>();
            for (var level = Math.max(0, finest - 2); level <= Math.min(21, finest + 3); level++) {
                expectedLevels.add(level);
            }
            assertEquals(expectedLevels, levels, "levels of the range of " + box);
            assertTrue(levels.first() > 0, "tighter than level 0: " + levels);

            var points = new ArrayList<float[]>();
            for (var corner : corners(box)) {
                points.add(corner);
            }
            for (int p = 0; p < 24; p++) {
                points.add(new float[] { between(random, box.originX(), box.extentX()),
                                         between(random, box.originY(), box.extentY()),
                                         between(random, box.originZ(), box.extentZ()) });
            }
            for (var level : levels) {
                for (var point : points) {
                    if (!covered(cells, level.byteValue(), point)) {
                        missed.add(box + " level " + level + " point " + point[0] + "," + point[1] + "," + point[2]);
                    }
                }
            }
        }
        assertEquals(List.of(), missed.stream().limit(5).toList(), missed.size() + " points outside the range");
    }

    private static boolean covered(Map<String, List<Tet>> cells, byte level, float[] point) {
        for (var tet : tetsAt(point, level)) {
            var returned = cells.get(level + "," + tet.x() + "," + tet.y() + "," + tet.z());
            if (returned != null && returned.stream().anyMatch(t -> t.type() == tet.type()) && holds(tet, point)) {
                return true;
            }
        }
        return false;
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

    private static int finestAsWideAs(float extent) {
        for (byte level = Constants.getMaxRefinementLevel(); level > 0; level--) {
            if (Constants.lengthAtLevel(level) >= extent) {
                return level;
            }
        }
        return 0;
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

    private static float between(Random random, float low, float high) {
        return Math.min(high, low + random.nextFloat() * (high - low));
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
