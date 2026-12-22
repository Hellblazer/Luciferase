package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.geometry.MortonCurve;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;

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

    @Test
    void testGeometricSubdivideProducesContainedChildren() {
        // Create a parent tetrahedron
        // At level 8 with max refinement 21, cellSize = 8192
        // Use coordinates that are valid multiples of 8192 (4096 * 4 = 2 * 8192)
        Tet parent = new Tet(4096 * 4, 4096 * 4, 4096 * 4, (byte) 8, (byte) 0);

        // Subdivide it
        Tet[] children = parent.geometricSubdivide();

        // Verify we get 8 children
        assertEquals(8, children.length, "Should produce 8 children");

        // Get parent vertices in subdivision coordinate space
        Point3i[] parentSubdivVerts = parent.subdivisionCoordinates();
        Point3f[] parentFloatVerts = toFloatArray(parentSubdivVerts);

        // Check that all children are contained in subdivision space
        int containedCount = 0;
        for (int i = 0; i < 8; i++) {
            Tet child = children[i];

            // Child should be at next level
            assertEquals(parent.l() + 1, child.l(), "Child should be at next level");

            // Check containment in subdivision coordinate space
            Point3i[] childSubdivVerts = child.subdivisionCoordinates();
            boolean isContained = true;

            for (Point3i vertex : childSubdivVerts) {
                Point3f p = new Point3f(vertex.x, vertex.y, vertex.z);
                if (!TetrahedralGeometry.containsPoint(p, parentFloatVerts)) {
                    isContained = false;
                    break;
                }
            }

            if (isContained) {
                containedCount++;
            }
        }

        // All children should be contained in subdivision space
        assertEquals(8, containedCount,
                     "All 8 children should be geometrically contained within parent in subdivision space");
    }

    @Test
    void testSubdivisionCoordinatesMatchCoordinates() {
        // Since the type alignment with t8code dtet (RDR-010, Luciferase-4pd), coordinates() already has
        // v3 = anchor + (h,h,h) for every type, so subdivisionCoordinates() must be the same four vertices.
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
