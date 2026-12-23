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
import org.junit.jupiter.params.provider.CsvSource;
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
 * {@code boundedBy} returns the nodes whose whole cell is inside the volume, for every kind of volume, on the two
 * Morton indices (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BoundedByQueryTest {

    private static final float EXTENT = 60_000;

    private static AbstractSpatialIndex<MortonKey, LongEntityID, String> index(boolean sfc) {
        AbstractSpatialIndex<MortonKey, LongEntityID, String> index = sfc ? new SFCArrayIndex<>(
        new SequentialLongIDGenerator()) : new Octree<>(new SequentialLongIDGenerator());
        var random = new Random(0x5eed);
        for (int i = 0; i < 400; i++) {
            index.insert(new Point3f(random.nextFloat() * EXTENT, random.nextFloat() * EXTENT,
                                     random.nextFloat() * EXTENT), (byte) 12, "e" + i);
        }
        return index;
    }

    /** The keys of the nodes whose eight corners all pass {@code inside}: what a convex volume contains. */
    private static Set<MortonKey> expected(AbstractSpatialIndex<MortonKey, LongEntityID, String> index,
                                           Predicate<Point3f> inside) {
        return index.nodes().map(SpatialIndex.SpatialNode::sfcIndex).filter(key -> {
            var min = MortonCurve.decode(key.getMortonCode());
            var size = Constants.lengthAtLevel(key.getLevel());
            for (int corner = 0; corner < 8; corner++) {
                var point = new Point3f(min[0] + ((corner & 1) != 0 ? size : 0),
                                        min[1] + ((corner & 2) != 0 ? size : 0),
                                        min[2] + ((corner & 4) != 0 ? size : 0));
                if (!inside.test(point)) {
                    return false;
                }
            }
            return true;
        }).collect(Collectors.toSet());
    }

    private static void check(boolean sfc, Spatial volume, Predicate<Point3f> inside) {
        var index = index(sfc);
        var expected = expected(index, inside);
        assertFalse(expected.isEmpty(), "the volume contains some nodes");
        assertTrue(expected.size() < index.nodes().count(), "and not all of them");

        var bounded = index.boundedBy(volume).map(SpatialIndex.SpatialNode::sfcIndex).collect(Collectors.toSet());

        assertEquals(expected, bounded);
    }

    private static boolean inBox(Point3f p, float min, float max) {
        return p.x >= min && p.x <= max && p.y >= min && p.y <= max && p.z >= min && p.z <= max;
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aCube(boolean sfc) {
        check(sfc, new Spatial.Cube(5_000, 5_000, 5_000, 30_000), p -> inBox(p, 5_000, 35_000));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void anAabb(boolean sfc) {
        check(sfc, new Spatial.aabb(5_000, 5_000, 5_000, 35_000, 35_000, 35_000), p -> inBox(p, 5_000, 35_000));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aParallelepiped(boolean sfc) {
        // its "extent" components are lengths for the range pass, as VolumeBounds reads them
        check(sfc, new Spatial.Parallelepiped(5_000, 5_000, 5_000, 30_000, 30_000, 30_000),
              p -> inBox(p, 5_000, 35_000));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void anAlignedBox(boolean sfc) {
        check(sfc, new Spatial.aabt.Box(5_000, 5_000, 5_000, 35_000, 35_000, 35_000), p -> inBox(p, 5_000, 35_000));
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aSphere(boolean sfc) {
        var center = new Point3f(30_000, 30_000, 30_000);
        check(sfc, new Spatial.Sphere(center.x, center.y, center.z, 20_000), p -> p.distance(center) <= 20_000);
    }

    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aTetrahedron(boolean sfc) {
        // the corner x, y, z >= 0 and x + y + z <= 90000
        var volume = new Spatial.Tetrahedron(new Point3f(0, 0, 0), new Point3f(90_000, 0, 0),
                                             new Point3f(0, 90_000, 0), new Point3f(0, 0, 90_000));
        check(sfc, volume, p -> p.x >= 0 && p.y >= 0 && p.z >= 0 && p.x + p.y + p.z <= 90_000);
    }

    /**
     * A tetrahedron whose four faces all cut through the entities, its vertices given in either order of turning.
     */
    @ParameterizedTest(name = "sfcArray={0}, turned={1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void aTetrahedronSlantedOnEveryFace(boolean sfc, boolean turned) {
        var a = new Point3f(EXTENT, EXTENT, EXTENT);
        var b = new Point3f(EXTENT, 0, 0);
        var c = new Point3f(0, EXTENT, 0);
        var d = new Point3f(0, 0, EXTENT);
        var volume = turned ? new Spatial.Tetrahedron(a, c, b, d) : new Spatial.Tetrahedron(a, b, c, d);
        check(sfc, volume, p -> p.x + p.y + p.z >= EXTENT && p.x - p.y - p.z >= -EXTENT
        && p.y - p.x - p.z >= -EXTENT && p.z - p.x - p.y >= -EXTENT);
    }

    /** Four points of one slanted plane: a flat tetrahedron, though its bounding box holds cells. */
    @ParameterizedTest(name = "sfcArray={0}")
    @ValueSource(booleans = { false, true })
    void aFlatTetrahedronContainsNothing(boolean sfc) {
        var flat = new Spatial.Tetrahedron(new Point3f(0, 0, 0), new Point3f(EXTENT, EXTENT, 0),
                                           new Point3f(0, 0, EXTENT), new Point3f(EXTENT, EXTENT, EXTENT));
        var index = index(sfc);
        var box = new Spatial.aabb(0, 0, 0, EXTENT, EXTENT, EXTENT);
        assertFalse(index.boundedBy(box).findAny().isEmpty(), "its bounding box contains nodes");

        assertEquals(Set.of(), index.boundedBy(flat).collect(Collectors.toSet()));
    }
}
