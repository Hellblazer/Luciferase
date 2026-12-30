// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import java.util.function.Supplier;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismGeometry;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code enclosing(Spatial)} against a scan: the finest occupied node whose cell holds the volume's bounding box. The
 * scan takes each node's cell from the key's own vertices. The pyramid index has its own class, since its cells are
 * decoded in its package.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class EnclosingOracleTest {

    private static final int[][] TET_FACES   = { { 0, 1, 2 }, { 0, 1, 3 }, { 0, 2, 3 }, { 1, 2, 3 } };
    private static final int[][] PRISM_FACES = { { 0, 1, 2 }, { 3, 4, 5 }, { 0, 1, 4 }, { 1, 2, 5 }, { 2, 0, 3 } };

    @Test
    void theOctreeFindsTheFinestOccupiedCubeThatHoldsTheBox() {
        check(() -> new Octree<LongEntityID, String>(new SequentialLongIDGenerator()), 1 << 20, 1 << 21, 19,
              new byte[] { 2, 4, 6, 8, 10 }, EnclosingOracleTest::cubeHolds);
    }

    @Test
    void theSfcArrayFindsTheFinestOccupiedCubeThatHoldsTheBox() {
        check(() -> new SFCArrayIndex<LongEntityID, String>(new SequentialLongIDGenerator()), 1 << 20, 1 << 21, 19,
              new byte[] { 2, 4, 6, 8, 10 }, EnclosingOracleTest::cubeHolds);
    }

    @Test
    void theTetreeFindsTheFinestOccupiedTetrahedronThatHoldsTheBox() {
        BiPredicate<TetreeKey<? extends TetreeKey<?>>, Point3f[]> holds = (key, corners) -> {
            if (key.getLevel() == 0) {
                return inRootCube(corners);
            }
            var vertices = Tet.tetrahedron(key).coordinates();
            var shape = new Point3f[4];
            for (int i = 0; i < 4; i++) {
                shape[i] = new Point3f(vertices[i].x, vertices[i].y, vertices[i].z);
            }
            return inHull(shape, TET_FACES, corners);
        };
        check(() -> new Tetree<LongEntityID, String>(new SequentialLongIDGenerator()), 1 << 20, 1 << 21, 19,
              new byte[] { 2, 4, 6, 8, 10 }, holds);
    }

    @Test
    void thePrismIndexFindsTheFinestOccupiedPrismThatHoldsTheBox() {
        var world = 65_536f;
        BiPredicate<PrismKey, Point3f[]> holds = (key, corners) -> {
            var vertices = PrismGeometry.getVertices(key);
            var shape = new Point3f[6];
            for (int i = 0; i < 6; i++) {
                shape[i] = new Point3f(vertices.get(i));
                shape[i].scale(world);
            }
            return inHull(shape, PRISM_FACES, corners);
        };
        check(() -> new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21), world, world, 13,
              new byte[] { 1, 3, 5, 7, 9 }, holds);
    }

    /**
     * Fill the index at several levels, then ask it for boxes around its entities, from a hundredth of a unit to
     * 2^{@code widest} wide.
     */
    private static <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> void check(
    Supplier<AbstractSpatialIndex<Key, LongEntityID, String>> factory, float span, float domain, int widest,
    byte[] levels, BiPredicate<Key, Point3f[]> holds) {
        // as the index comes, and with boxes among the entities under a small spanning limit
        check(factory.get(), false, span, domain, widest, levels, holds);
        check(SmallSpanLimit.apply(factory.get()), true, span, domain, widest, levels, holds);
    }

    /** With {@code limited}, every third entity is a box three cells of its level wide, filed in coarser ones. */
    private static <Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>> void check(
    AbstractSpatialIndex<Key, LongEntityID, String> index, boolean limited, float span, float domain, int widest,
    byte[] levels, BiPredicate<Key, Point3f[]> holds) {
        var random = new Random(0xe9c105L);
        var positions = new ArrayList<Point3f>();
        var coarser = 0;
        var boxes = new ArrayList<LongEntityID>();
        for (int i = 0; i < 1500; i++) {
            var p = new Point3f(random.nextFloat() * span, random.nextFloat() * span, random.nextFloat() * span);
            positions.add(p);
            var level = levels[random.nextInt(levels.length)];
            var id = new LongEntityID(i);
            if (limited && i % 3 == 0) {
                var half = 1.5f * domain / (1 << level);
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
        var foundLevels = new HashSet<Byte>();
        for (int i = 0; i < 1500; i++) {
            var at = positions.get(random.nextInt(positions.size()));
            var low = new float[3];
            var high = new float[3];
            var size = (float) Math.pow(2, random.nextDouble() * (widest + 6) - 6);
            var centre = new float[] { at.x, at.y, at.z };
            for (int axis = 0; axis < 3; axis++) {
                var extent = size * (0.2f + random.nextFloat() * 0.8f);
                low[axis] = Math.max(0, centre[axis] - extent * random.nextFloat());
                high[axis] = low[axis] + extent;
            }
            var box = new Spatial.aabb(low[0], low[1], low[2], high[0], high[1], high[2]);
            var corners = corners(low, high);

            var expected = -1;
            for (var node : nodes) {
                if (node.sfcIndex().getLevel() > expected && holds.test(node.sfcIndex(), corners)) {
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
            if (key.getLevel() != expected || !holds.test(key, corners)) {
                wrong.add(box + ": " + key + " of level " + key.getLevel() + ", not " + expected);
                continue;
            }
            assertEquals(new HashSet<>(nodes.stream()
                                            .filter(n -> n.sfcIndex().equals(key))
                                            .findFirst()
                                            .orElseThrow()
                                            .entityIds()), new HashSet<>(enclosing.entityIds()), "entities of " + key);
            found++;
            foundLevels.add(key.getLevel());
        }
        assertEquals(List.of(), wrong.stream().limit(5).toList(), (limited ? "limited: " : "") + wrong.size() + " boxes differ");
        assertTrue(found > 300, "boxes with an enclosing node: " + found);
        assertTrue(foundLevels.size() >= 4, "levels found: " + foundLevels);
    }

    private static Point3f[] corners(float[] low, float[] high) {
        var corners = new Point3f[8];
        for (int i = 0; i < 8; i++) {
            corners[i] = new Point3f((i & 1) == 0 ? low[0] : high[0], (i & 2) == 0 ? low[1] : high[1],
                                     (i & 4) == 0 ? low[2] : high[2]);
        }
        return corners;
    }

    private static boolean cubeHolds(MortonKey key, Point3f[] corners) {
        var anchor = MortonCurve.decode(key.getMortonCode());
        var edge = Constants.lengthAtLevel(key.getLevel());
        for (var p : corners) {
            if (p.x < anchor[0] || p.y < anchor[1] || p.z < anchor[2] || p.x > (double) anchor[0] + edge
            || p.y > (double) anchor[1] + edge || p.z > (double) anchor[2] + edge) {
                return false;
            }
        }
        return true;
    }

    private static boolean inRootCube(Point3f[] corners) {
        var edge = (double) Constants.lengthAtLevel((byte) 0);
        for (var p : corners) {
            if (p.x < 0 || p.y < 0 || p.z < 0 || p.x > edge || p.y > edge || p.z > edge) {
                return false;
            }
        }
        return true;
    }

    /** Whether every point is on the inner side of every face of the convex shape. */
    private static boolean inHull(Point3f[] shape, int[][] faces, Point3f[] points) {
        double cx = 0, cy = 0, cz = 0;
        for (var v : shape) {
            cx += v.x / (double) shape.length;
            cy += v.y / (double) shape.length;
            cz += v.z / (double) shape.length;
        }
        for (var face : faces) {
            var a = shape[face[0]];
            var b = shape[face[1]];
            var c = shape[face[2]];
            double ux = b.x - (double) a.x, uy = b.y - (double) a.y, uz = b.z - (double) a.z;
            double vx = c.x - (double) a.x, vy = c.y - (double) a.y, vz = c.z - (double) a.z;
            double nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
            var inward = Math.signum(nx * (cx - a.x) + ny * (cy - a.y) + nz * (cz - a.z));
            for (var p : points) {
                if (inward * (nx * (p.x - a.x) + ny * (p.y - a.y) + nz * (p.z - a.z)) < 0) {
                    return false;
                }
            }
        }
        return true;
    }
}
