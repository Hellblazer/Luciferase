// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.SmallSpanLimit;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code PyramidIndex.enclosing(Spatial)} against a scan. A node is a candidate when it is the one the box's centre is
 * filed in at the node's level, seen by inserting a point there into an empty index, and its cube holds the box; the
 * finest candidate is the answer. A third of the cube is in neither root pyramid, and positions there are filed by
 * their cube.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class PyramidEnclosingOracleTest {

    @Test
    void theFinestOccupiedCellThatHoldsTheBoxIsFound() {
        // as the index comes, and with boxes among the entities under a small spanning limit
        check(false);
        check(true);
    }

    /** With {@code limited}, every third entity is a box three cells of its level wide, filed in coarser ones. */
    private static void check(boolean limited) {
        var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        if (limited) {
            SmallSpanLimit.apply(index);
        }
        var random = new Random(0xe9c105L);
        var span = (float) (1 << 20);
        var levels = new byte[] { 2, 4, 6, 8, 10 };
        var positions = new ArrayList<Point3f>();
        var coarser = 0;
        var boxes = new ArrayList<LongEntityID>();
        for (int i = 0; i < 1500; i++) {
            var p = new Point3f(random.nextFloat() * span, random.nextFloat() * span, random.nextFloat() * span);
            positions.add(p);
            var level = levels[random.nextInt(levels.length)];
            var id = new LongEntityID(i);
            if (limited && i % 3 == 0) {
                var half = 1.5f * Constants.lengthAtLevel(level);
                index.insert(id, p, level, "e" + i,
                             new EntityBounds(new Point3f(Math.max(0, p.x - half), Math.max(0, p.y - half),
                                                          Math.max(0, p.z - half)),
                                              new Point3f(p.x + half, p.y + half, p.z + half)));
                coarser += SmallSpanLimit.filedCoarser(index, id, level) ? 1 : 0;
                boxes.add(id);
            } else {
                index.insert(id, p, level, "e" + i);
            }
        }
        assertTrue(!limited || SmallSpanLimit.spansWithin(index, boxes), "the boxes are spanned within the limit");
        assertTrue(!limited || coarser > 100, "boxes filed coarser: " + coarser);
        var nodes = index.nodes().toList();

        var wrong = new ArrayList<String>();
        var found = 0;
        var foundOutside = 0;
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

            var middle = new Point3f((low[0] + high[0]) / 2, (low[1] + high[1]) / 2, (low[2] + high[2]) / 2);
            var expected = -1;
            var filedAt = new HashMap<Byte, PyramidKey>();
            for (var node : nodes) {
                var key = node.sfcIndex();
                if (key.getLevel() > expected && cubeHolds(key, low, high)
                && key.equals(filedAt.computeIfAbsent(key.getLevel(), level -> filedIn(middle, level)))) {
                    expected = key.getLevel();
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
            if (key.getLevel() != expected || !cubeHolds(key, low, high)) {
                wrong.add(box + ": " + key + " of level " + key.getLevel() + ", not " + expected);
                continue;
            }
            found++;
            foundLevels.add(key.getLevel());
            // z strictly between x and y: in neither root pyramid
            if (middle.z > Math.min(middle.x, middle.y) && middle.z < Math.max(middle.x, middle.y)) {
                foundOutside++;
            }
        }
        assertEquals(List.of(), wrong.stream().limit(5).toList(), (limited ? "limited: " : "") + wrong.size() + " boxes differ");
        assertTrue(found > 500, "boxes with an enclosing node: " + found);
        assertTrue(foundOutside > 100, "boxes found in the third outside the root pyramids: " + foundOutside);
        assertTrue(foundLevels.size() >= 4, "levels found: " + foundLevels);
    }

    /** The key a point inserted at the position at this level is filed under. */
    private static PyramidKey filedIn(Point3f position, byte level) {
        var probe = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        probe.insert(new LongEntityID(0), position, level, "probe");
        return probe.nodes().findFirst().orElseThrow().sfcIndex();
    }

    /** Whether the cube of the key's cell holds the box: the root is the whole cube. */
    private static boolean cubeHolds(PyramidKey key, float[] low, float[] high) {
        float x = 0, y = 0, z = 0, edge = Constants.lengthAtLevel((byte) 0);
        if (key.getLevel() > 0) {
            var element = PyramidIndex.elementFromKey(key);
            x = element.x();
            y = element.y();
            z = element.z();
            edge = element.length();
        }
        return low[0] >= x && low[1] >= y && low[2] >= z && high[0] <= x + edge && high[1] <= y + edge
        && high[2] <= z + edge;
    }
}
