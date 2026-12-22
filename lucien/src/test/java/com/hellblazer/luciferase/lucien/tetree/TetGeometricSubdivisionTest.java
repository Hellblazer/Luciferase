package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test that verifies the geometricSubdivide() method produces children that are geometrically contained within the
 * parent.
 *
 * @author hal.hildebrand
 */
public class TetGeometricSubdivisionTest {

    @Test
    void testGeometricSubdivideAtMaxLevelThrows() {
        // Create a tetrahedron at max level - 1
        byte maxLevel = MortonCurve.MAX_REFINEMENT_LEVEL;
        Tet parent = new Tet(0, 0, 0, maxLevel, (byte) 0);

        // Should throw when trying to subdivide
        assertThrows(IllegalStateException.class, () -> parent.geometricSubdivide(),
                     "Should not be able to subdivide at max refinement level");
    }

    /**
     * Every vertex of every child lies in the parent, for all six types at several levels, with seeded anchors away
     * from the origin. Containment is checked twice: by {@code contains12DOP} (exact: vertices are ints below 2^21, so
     * they are exact floats) and by barycentric coordinates on the parent's vertices.
     */
    @ParameterizedTest(name = "type {0} level {1}")
    @MethodSource("typesAndLevels")
    void testGeometricSubdivideProducesContainedChildren(int type, int level) {
        int h = Constants.lengthAtLevel((byte) level);
        int cellsPerAxis = 1 << level;
        var random = new Random(31L * type + level);
        Tet parent = new Tet(h * random.nextInt(cellsPerAxis), h * random.nextInt(cellsPerAxis),
                             h * random.nextInt(cellsPerAxis), (byte) level, (byte) type);

        Tet[] children = parent.geometricSubdivide();
        assertEquals(8, children.length, "Should produce 8 children");

        Point3f[] parentFloatVerts = toFloatArray(parent.coordinates());
        for (int i = 0; i < 8; i++) {
            Tet child = children[i];
            assertEquals(parent.l() + 1, child.l(), "Child " + i + " should be at next level");
            for (Point3i vertex : child.coordinates()) {
                assertTrue(parent.contains12DOP(vertex.x, vertex.y, vertex.z),
                           "child " + i + " vertex " + vertex + " outside parent " + parent + " (12-DOP)");
                assertTrue(TetrahedralGeometry.containsPoint(new Point3f(vertex.x, vertex.y, vertex.z),
                                                             parentFloatVerts),
                           "child " + i + " vertex " + vertex + " outside parent " + parent + " (barycentric)");
            }
        }
    }

    static Stream<Arguments> typesAndLevels() {
        var args = new ArrayList<Arguments>();
        for (int type = 0; type < 6; type++) {
            for (int level : new int[] { 1, 4, 8, 12, 16, 20 }) {
                args.add(Arguments.of(type, level));
            }
        }
        return args.stream();
    }

    @Test
    void testSubdivisionCoordinatesMatchCoordinates() {
        // Since the type alignment with t8code dtet (RDR-010, Luciferase-4pd), coordinates() has
        // v3 = anchor + (h,h,h) for every type, and subdivisionCoordinates() returns the same four vertices.
        // At level 10 with max refinement 21, cellSize = 2048; anchors are multiples of it.
        int h = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - 10);
        for (byte type = 0; type < 6; type++) {
            Tet tet = new Tet(h * 8, h * 8, h * 8, (byte) 10, type);

            Point3i[] standardCoords = tet.coordinates();
            Point3i[] subdivCoords = tet.subdivisionCoordinates();

            assertEquals(4, subdivCoords.length, "type " + type + ": four vertices");
            for (int v = 0; v < 4; v++) {
                assertEquals(standardCoords[v], subdivCoords[v], "type " + type + ": V" + v + " should be the same");
            }

            // V3 is anchor + (h,h,h)
            assertEquals(h, tet.length(), "type " + type + ": cell length");
            assertEquals(new Point3i(tet.x() + h, tet.y() + h, tet.z() + h), subdivCoords[3],
                         "type " + type + ": subdivision V3 should be anchor + (h,h,h)");
        }
    }

    private Point3f[] toFloatArray(Point3i[] points) {
        Point3f[] result = new Point3f[points.length];
        for (int i = 0; i < points.length; i++) {
            result[i] = new Point3f(points[i].x, points[i].y, points[i].z);
        }
        return result;
    }
}
