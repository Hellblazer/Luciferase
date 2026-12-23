// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismGeometry;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An entity with bounds reaching over several cells is filed in each of them, so that a query touching only the far part
 * of its box finds it, on every index.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class BoundedEntitySpanningTest {

    private static final float WORLD = 1 << 16;

    enum Index {
        OCTREE(10), TETREE(10), SFC_ARRAY(10), PYRAMID(10), PRISM(5);

        /** The level of cells 2048 wide: the cube indices reach to 2^21, the prism index here to 2^16. */
        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            var spanning = com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy.withSpanning();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 100, (byte) 21, spanning);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 100, (byte) 21, spanning);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 100, (byte) 21, spanning);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 100, (byte) 21, spanning);
                case PRISM -> new Prism<LongEntityID, String>(ids, WORLD, 21);
            };
        }
    }

    /** A long thin box from near its position to far along x. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aQueryTouchingOnlyTheFarPartOfABoxFindsIt(Index kind) {
        var index = kind.create();
        var level = kind.level;
        var box = new LongEntityID(1000);
        var position = new Point3f(1500, 1500, 1200);
        index.insert(box, position, level, "box",
                     new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(30_000, 3000, 1500)));
        var far = new Point3f(29_500, 2000, 1200);
        var point = new LongEntityID(1001);
        index.insert(point, far, level, "point");

        var missing = new ArrayList<String>();
        if (index.getEntitySpanCount(box) <= 1) {
            missing.add("one cell only");
        }
        if (!index.entitiesInRegion(new Spatial.Cube(28_900, 1900, 1100, 200)).contains(box)) {
            missing.add("region");
        }
        var ray = new Ray3D(new Point3f(28_000, 60_000, 1200), new Vector3f(0, -1, 0));
        if (index.rayIntersectAll(ray).stream().noneMatch(hit -> hit.entityId().equals(box))) {
            missing.add("ray");
        }
        if (index.findCollisions(point).stream().noneMatch(pair -> pair.involves(box))) {
            missing.add("collision");
        }
        // Prism does not implement plane queries (Luciferase-h9r0z)
        if (kind != Index.PRISM && index.planeIntersectAll(Plane3D.parallelToYZ(29_500))
                                       .stream()
                                       .noneMatch(hit -> hit.entityId().equals(box))) {
            missing.add("plane");
        }
        if (!index.lookup(far, level).contains(box)) {
            missing.add("lookup");
        }
        if (index.bounding(new Spatial.Cube(28_900, 1900, 1100, 200)).noneMatch(node -> node.entityIds().contains(box))) {
            missing.add("bounding");
        }

        assertEquals(List.of(), missing, "queries that miss the far part of the box");

        // filed in several cells, it is still one entity
        assertEquals(1, index.rayIntersectAll(ray).stream().filter(hit -> hit.entityId().equals(box)).count(), "ray");
        assertEquals(1, index.kNearestNeighbors(position, 5, Float.MAX_VALUE).stream().filter(box::equals).count(),
                     "neighbours");
        assertEquals(1, index.entitiesInRegion(new Spatial.Cube(0, 0, 0, 40_000)).stream().filter(box::equals).count(),
                     "region");
        assertEquals(1, index.findAllCollisions().stream().filter(pair -> pair.involves(box)).count(), "collisions");
    }

    /**
     * The prisms that list a box are the ones it reaches: every prism it shares a volume with, and none it does not
     * touch. The oracle separates each prism from the box along the box's axes and the triangle's edge normals.
     */
    @Test
    void aBoxIsListedInThePrismsItReaches() {
        float world = 16;
        byte level = 3;
        float size = world / (1 << level);
        var random = new Random(0x5eed);
        var keys = cellsAt(world, level);
        assertEquals(2 * (1 << level) * (1 << level) * (1 << level), keys.size());

        var wrong = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21);
            var min = new float[3];
            var max = new float[3];
            for (int axis = 0; axis < 3; axis++) {
                // half of them with faces on the faces of cells
                var from = random.nextFloat() * world * 0.6f;
                var extent = size * 2 + random.nextFloat() * world * 0.35f;
                if (i % 2 == 0) {
                    from = size * (int) (from / size);
                    extent = size * (int) (extent / size);
                }
                min[axis] = from;
                max[axis] = from + extent;
            }
            var id = new LongEntityID(i);
            var bounds = new EntityBounds(new Point3f(min[0], min[1], min[2]), new Point3f(max[0], max[1], max[2]));
            index.insert(id, bounds.getCenter(), level, "box", bounds);

            var listed = new HashSet<PrismKey>();
            index.nodes().filter(node -> node.entityIds().contains(id)).forEach(node -> listed.add(node.sfcIndex()));
            var missed = keys.stream()
                             .filter(key -> reaches(key, world, min, max, true) && !listed.contains(key))
                             .count();
            var extra = listed.stream().filter(key -> !reaches(key, world, min, max, false)).count();
            if (missed + extra > 0) {
                wrong.add("box " + i + ": " + missed + " missed, " + extra + " extra of " + listed.size());
            }
        }
        assertEquals(List.of(), wrong);

        // a box reaching out of the world is listed in the cells inside it
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21);
        var id = new LongEntityID(100);
        index.insert(id, new Point3f(1, 1, 1), level, "box",
                     new EntityBounds(new Point3f(-50, -50, -50), new Point3f(50, 50, 50)));
        assertTrue(index.getEntitySpanCount(id) == keys.size(), "every cell: " + index.getEntitySpanCount(id));
    }

    /** The keys of all the prisms at the level. */
    private static HashSet<PrismKey> cellsAt(float world, byte level) {
        var probe = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), world, 21);
        var n = 1 << level;
        var size = world / n;
        var id = 0;
        for (int x = 0; x < n; x++) {
            for (int y = 0; y < n; y++) {
                for (int z = 0; z < n; z++) {
                    probe.insert(new LongEntityID(id++), new Point3f((x + 0.75f) * size, (y + 0.25f) * size,
                                                                     (z + 0.5f) * size), level, "a");
                    probe.insert(new LongEntityID(id++), new Point3f((x + 0.25f) * size, (y + 0.75f) * size,
                                                                     (z + 0.5f) * size), level, "b");
                }
            }
        }
        var keys = new HashSet<PrismKey>();
        probe.nodes().forEach(node -> keys.add(node.sfcIndex()));
        return keys;
    }

    /** Whether the prism and the box share a volume ({@code strictly}), or at least touch. */
    private static boolean reaches(PrismKey key, float world, float[] min, float[] max, boolean strictly) {
        var vertices = PrismGeometry.getVertices(key);
        vertices.forEach(v -> v.scale(world));
        var axes = new ArrayList<double[]>(List.of(new double[] { 1, 0, 0 }, new double[] { 0, 1, 0 },
                                                   new double[] { 0, 0, 1 }));
        for (int i = 0; i < 3; i++) {
            var a = vertices.get(i);
            var b = vertices.get((i + 1) % 3);
            axes.add(new double[] { (double) b.y - a.y, (double) a.x - b.x, 0 });
        }
        for (var axis : axes) {
            double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
            for (var v : vertices) {
                var at = axis[0] * v.x + axis[1] * v.y + axis[2] * v.z;
                low = Math.min(low, at);
                high = Math.max(high, at);
            }
            double boxLow = 0, boxHigh = 0;
            for (int i = 0; i < 3; i++) {
                boxLow += Math.min(axis[i] * min[i], axis[i] * max[i]);
                boxHigh += Math.max(axis[i] * min[i], axis[i] * max[i]);
            }
            var apart = strictly ? high <= boxLow || boxHigh <= low : high < boxLow || boxHigh < low;
            if (apart) {
                return false;
            }
        }
        return true;
    }
}
