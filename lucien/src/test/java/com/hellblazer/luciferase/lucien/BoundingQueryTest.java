// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code bounding} returns the nodes whose cell meets the volume, on the two Morton indices: exactly for a cube (which
 * must overlap, not only touch) and a sphere, and for every other volume those whose cell meets or touches the volume's
 * bounding box (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BoundingQueryTest {

    private static final float EXTENT = 60_000;
    /** The size of a cell at level 12: a multiple of it is a face between cells. */
    private static final float CELL   = 512;
    private static final byte  LEVEL  = 12;

    private static AbstractSpatialIndex<MortonKey, LongEntityID, String> index(boolean sfc) {
        AbstractSpatialIndex<MortonKey, LongEntityID, String> index = sfc ? new SFCArrayIndex<>(
        new SequentialLongIDGenerator()) : new Octree<>(new SequentialLongIDGenerator());
        var random = new Random(0x5eed);
        for (int i = 0; i < 400; i++) {
            index.insert(new Point3f(random.nextFloat() * EXTENT, random.nextFloat() * EXTENT,
                                     random.nextFloat() * EXTENT), LEVEL, "e" + i);
        }
        // a cell on either side of each face of the box 10..50 cells, and of the plane at 40 cells
        for (int face : new int[] { 10, 40, 50 }) {
            for (int side : new int[] { -1, 0 }) {
                var on = (face + side) * CELL + 1;
                var across = 30 * CELL + 1;
                index.insert(new Point3f(on, across, across), LEVEL, "x");
                index.insert(new Point3f(across, on, across), LEVEL, "y");
                index.insert(new Point3f(across, across, on), LEVEL, "z");
            }
        }
        // cells that touch the box only at its lowest corner and along the edges there: they come before the lowest
        // corner's own cell in Morton order
        var below = 9 * CELL + 1;
        var at = 10 * CELL + 1;
        for (int mask = 1; mask < 8; mask++) {
            index.insert(new Point3f((mask & 1) != 0 ? below : at, (mask & 2) != 0 ? below : at,
                                     (mask & 4) != 0 ? below : at), LEVEL, "corner");
        }
        return index;
    }

    /** The lowest and highest corner of the node's cell. */
    private static float[] cell(MortonKey key) {
        var min = MortonCurve.decode(key.getMortonCode());
        var size = Constants.lengthAtLevel(key.getLevel());
        return new float[] { min[0], min[1], min[2], min[0] + size, min[1] + size, min[2] + size };
    }

    private static void check(boolean sfc, Spatial volume, Predicate<float[]> meets) {
        var index = index(sfc);
        var expected = index.nodes()
                            .map(SpatialIndex.SpatialNode::sfcIndex)
                            .filter(key -> meets.test(cell(key)))
                            .collect(Collectors.toSet());
        assertFalse(expected.isEmpty(), "the volume meets some nodes");
        assertTrue(expected.size() < index.nodes().count(), "and not all of them");

        Set<MortonKey> bounding = index.bounding(volume)
                                       .map(SpatialIndex.SpatialNode::sfcIndex)
                                       .collect(Collectors.toSet());

        assertEquals(expected, bounding);
    }

    /** The cell meets or touches the box. */
    private static Predicate<float[]> box(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        return c -> c[0] <= maxX && c[3] >= minX && c[1] <= maxY && c[4] >= minY && c[2] <= maxZ && c[5] >= minZ;
    }

    private static final float LOW  = 10 * CELL;
    private static final float HIGH = 50 * CELL;

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aCubeOverlaps(boolean sfc) {
        check(sfc, new Spatial.Cube(LOW, LOW, LOW, HIGH - LOW),
              c -> c[0] < HIGH && c[3] > LOW && c[1] < HIGH && c[4] > LOW && c[2] < HIGH && c[5] > LOW);
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aSphere(boolean sfc) {
        var center = new Point3f(30_000, 30_000, 30_000);
        check(sfc, new Spatial.Sphere(center.x, center.y, center.z, 12_000), c -> {
            var near = new Point3f(Math.max(c[0], Math.min(center.x, c[3])),
                                   Math.max(c[1], Math.min(center.y, c[4])),
                                   Math.max(c[2], Math.min(center.z, c[5])));
            return near.distance(center) <= 12_000;
        });
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void anAabbAndWhatTouchesIt(boolean sfc) {
        check(sfc, new Spatial.aabb(LOW, LOW, LOW, HIGH, HIGH, HIGH), box(LOW, LOW, LOW, HIGH, HIGH, HIGH));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aFlatAabbOnAFace(boolean sfc) {
        var z = 40 * CELL;
        check(sfc, new Spatial.aabb(LOW, LOW, z, HIGH, HIGH, z), box(LOW, LOW, z, HIGH, HIGH, z));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aParallelepiped(boolean sfc) {
        check(sfc, new Spatial.Parallelepiped(LOW, LOW, LOW, HIGH - LOW, HIGH - LOW, HIGH - LOW),
              box(LOW, LOW, LOW, HIGH, HIGH, HIGH));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void anAlignedBox(boolean sfc) {
        check(sfc, new Spatial.aabt.Box(LOW, LOW, LOW, HIGH, HIGH, HIGH), box(LOW, LOW, LOW, HIGH, HIGH, HIGH));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aTetrahedronByItsBox(boolean sfc) {
        check(sfc, new Spatial.Tetrahedron(new Point3f(LOW, LOW, LOW), new Point3f(HIGH, LOW, LOW),
                                           new Point3f(LOW, HIGH, LOW), new Point3f(LOW, LOW, HIGH)),
              box(LOW, LOW, LOW, HIGH, HIGH, HIGH));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aTetrahedronTheOtherWayUpByItsBox(boolean sfc) {
        check(sfc, new Spatial.Tetrahedron(new Point3f(HIGH, HIGH, HIGH), new Point3f(LOW, HIGH, HIGH),
                                           new Point3f(HIGH, LOW, HIGH), new Point3f(HIGH, HIGH, LOW)),
              box(LOW, LOW, LOW, HIGH, HIGH, HIGH));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aFlatTetrahedronByItsBox(boolean sfc) {
        var z = 40 * CELL;
        check(sfc, new Spatial.Tetrahedron(new Point3f(LOW, LOW, z), new Point3f(HIGH, LOW, z),
                                           new Point3f(LOW, HIGH, z), new Point3f(HIGH, HIGH, z)),
              box(LOW, LOW, z, HIGH, HIGH, z));
    }
}
