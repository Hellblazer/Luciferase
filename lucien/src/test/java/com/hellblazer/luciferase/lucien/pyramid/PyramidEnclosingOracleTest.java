// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code PyramidIndex.enclosing(Spatial)} against a scan: the finest occupied node whose cell, a pyramid or a
 * tetrahedron, holds the volume's bounding box.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class PyramidEnclosingOracleTest {

    private static final int[][] TET_FACES = { { 0, 1, 2 }, { 0, 1, 3 }, { 0, 2, 3 }, { 1, 2, 3 } };
    /** Corners 0 to 3 are the base, in the order 0, 1, 3, 2 around it; corner 4 is the apex. */
    private static final int[][] PYRAMID_FACES = { { 0, 1, 3 }, { 0, 1, 4 }, { 1, 3, 4 }, { 3, 2, 4 }, { 2, 0, 4 } };

    @Test
    void theFinestOccupiedCellThatHoldsTheBoxIsFound() {
        var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        var random = new Random(0xe9c105L);
        var span = (float) (1 << 20);
        var levels = new byte[] { 2, 4, 6, 8, 10 };
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i < 1500; i++) {
            var p = new Point3f(random.nextFloat() * span, random.nextFloat() * span, random.nextFloat() * span);
            positions.add(p);
            index.insert(new LongEntityID(i), p, levels[random.nextInt(levels.length)], "e" + i);
        }
        var nodes = index.nodes().toList();

        var wrong = new ArrayList<String>();
        var found = 0;
        var foundLevels = new HashSet<Byte>();
        for (int i = 0; i < 4000; i++) {
            var at = positions.get(random.nextInt(positions.size()));
            var low = new float[3];
            var high = new float[3];
            var size = (float) Math.pow(2, random.nextDouble() * 25 - 6);
            var centre = new float[] { at.x, at.y, at.z };
            for (int axis = 0; axis < 3; axis++) {
                var extent = size * (0.2f + random.nextFloat() * 0.8f);
                low[axis] = Math.max(0, centre[axis] - extent * random.nextFloat());
                high[axis] = low[axis] + extent;
            }
            var box = new Spatial.aabb(low[0], low[1], low[2], high[0], high[1], high[2]);

            var expected = -1;
            for (var node : nodes) {
                if (node.sfcIndex().getLevel() > expected && holds(node.sfcIndex(), low, high)) {
                    expected = node.sfcIndex().getLevel();
                }
            }
            var enclosing = index.enclosing(box);
            if (enclosing == null) {
                if (expected >= 0) {
                    wrong.add(box + ": null, not a node of level " + expected);
                }
                continue;
            }
            var key = enclosing.sfcIndex();
            if (key.getLevel() != expected || !holds(key, low, high)) {
                wrong.add(box + ": " + key + " of level " + key.getLevel() + ", not " + expected);
                continue;
            }
            found++;
            foundLevels.add(key.getLevel());
        }
        assertEquals(List.of(), wrong.stream().limit(5).toList(), wrong.size() + " boxes differ");
        assertTrue(found > 500, "boxes with an enclosing node: " + found);
        assertTrue(foundLevels.size() >= 4, "levels found: " + foundLevels);
    }

    /** Whether the key's cell holds the box: the root is the whole cube. */
    private static boolean holds(PyramidKey key, float[] low, float[] high) {
        if (key.getLevel() == 0) {
            var edge = Constants.lengthAtLevel((byte) 0);
            return low[0] >= 0 && low[1] >= 0 && low[2] >= 0 && high[0] <= edge && high[1] <= edge && high[2] <= edge;
        }
        var element = PyramidIndex.elementFromKey(key);
        Point3i[] vertices;
        int[][] faces;
        if (element instanceof Tet tet) {
            vertices = tet.coordinates();
            faces = TET_FACES;
        } else {
            vertices = ((Pyramid) element).coordinates();
            faces = PYRAMID_FACES;
        }
        double cx = 0, cy = 0, cz = 0;
        for (var v : vertices) {
            cx += v.x / (double) vertices.length;
            cy += v.y / (double) vertices.length;
            cz += v.z / (double) vertices.length;
        }
        for (var face : faces) {
            var a = vertices[face[0]];
            var b = vertices[face[1]];
            var c = vertices[face[2]];
            double ux = b.x - (double) a.x, uy = b.y - (double) a.y, uz = b.z - (double) a.z;
            double vx = c.x - (double) a.x, vy = c.y - (double) a.y, vz = c.z - (double) a.z;
            double nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
            var inward = Math.signum(nx * (cx - a.x) + ny * (cy - a.y) + nz * (cz - a.z));
            for (int i = 0; i < 8; i++) {
                double x = (i & 1) == 0 ? low[0] : high[0];
                double y = (i & 2) == 0 ? low[1] : high[1];
                double z = (i & 4) == 0 ? low[2] : high[2];
                if (inward * (nx * (x - a.x) + ny * (y - a.y) + nz * (z - a.z)) < 0) {
                    return false;
                }
            }
        }
        return true;
    }
}
