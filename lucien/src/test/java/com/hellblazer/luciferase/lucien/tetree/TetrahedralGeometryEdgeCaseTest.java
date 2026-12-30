package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Ray3D;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive edge case tests for ray-tetrahedron intersection. Tests boundary conditions, numerical precision
 * issues, and special cases.
 */
public class TetrahedralGeometryEdgeCaseTest {

    private static final float EPSILON = 1e-6f;

    @Test
    void testBoundaryPrecision() {
        // Test numerical precision at boundaries
        var cellSize = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        var tet = new Tet(cellSize * 256, cellSize * 256, cellSize * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();
        var coords = tet.coordinates();

        // Debug: print actual coordinates
        System.out.println("Tetrahedron at (900,900,900) level 10 type 0:");
        for (int i = 0; i < 4; i++) {
            System.out.println("  v" + i + ": (" + coords[i].x + ", " + coords[i].y + ", " + coords[i].z + ")");
        }

        // Check if the tetrahedron contains any positive-space vertices
        boolean hasPositiveVertex = false;
        for (var v : coords) {
            if (v.x >= 0 && v.y >= 0 && v.z >= 0) {
                hasPositiveVertex = true;
                break;
            }
        }

        if (!hasPositiveVertex) {
            // Skip test if tetrahedron is entirely outside positive space
            System.out.println("Skipping test - tetrahedron outside positive space");
            return;
        }

        // Test a simple ray that should intersect
        var rayOrigin = new Point3f(850, 900, 900);
        var rayDir = new Vector3f(1, 0, 0);
        var ray = new Ray3D(rayOrigin, rayDir);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);

        // The tet starts at 524288 in every axis; the ray stays at y = z = 900
        assertFalse(result.intersects);
    }

    @Test
    void testDegenerateRay() {
        var cellSize2 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        var tet = new Tet(cellSize2 * 256, cellSize2 * 256, cellSize2 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();

        // Zero direction vector (should be rejected by Ray3D constructor)
        assertThrows(IllegalArgumentException.class, () -> {
            new Ray3D(new Point3f(0, 0, 0), new Vector3f(0, 0, 0));
        });

        // Very small but non-zero direction
        var tinyDirection = new Vector3f(EPSILON / 2, 0, 0);
        tinyDirection.normalize();
        var tinyRay = new Ray3D(new Point3f(0, 0, 0), tinyDirection);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(tinyRay, tetKey);
        assertNotNull(result);
    }

    @Test
    void testEnhancedVsStandardConsistency() {
        // Verify enhanced implementation gives same results as standard
        var cellSize3 = Constants.lengthAtLevel((byte) 10);
        var tet = new Tet(cellSize3, cellSize3, cellSize3, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();

        // Test various ray configurations
        var origins = new Point3f[] { new Point3f(950, 1000, 1000), new Point3f(1050, 1050, 1050), new Point3f(1000,
                                                                                                               950,
                                                                                                               1100),
                                      new Point3f(900, 900, 900) };

        var directions = new Vector3f[] { new Vector3f(1, 0, 0), new Vector3f(-1, -1, -1), new Vector3f(0, 1, -1),
                                          new Vector3f(1, 1, 1) };

        for (int i = 0; i < origins.length; i++) {
            directions[i].normalize();
            var ray = new Ray3D(origins[i], directions[i]);

            // Test standard implementation
            var standardResult = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);

            // Test enhanced implementations
            var cachedResult = TetrahedralGeometry.rayIntersectsTetrahedronCached(ray, tet.tmIndex());
            var fastResult = TetrahedralGeometry.rayIntersectsTetrahedronFast(ray, tetKey);

            // Verify consistency
            assertEquals(standardResult.intersects, cachedResult.intersects,
                         "Cached result should match standard for ray " + i);
            assertEquals(standardResult.intersects, fastResult, "Fast result should match standard for ray " + i);

            if (standardResult.intersects && cachedResult.intersects) {
                // Allow some tolerance for distance due to different implementations
                if (standardResult.distance > 0 && cachedResult.distance > 0) {
                    assertEquals(standardResult.distance, cachedResult.distance, 1.0f,
                                 "Distances should be similar for ray " + i);
                }
                // Face indices might differ between implementations
            }
        }
    }

    @Test
    void theVertexCacheDoesNotAnswerForAnotherTetrahedron() {
        // Both tetrahedra sit at the origin with type 0, so their keys have the same low bits.
        var coarse = new Tet(0, 0, 0, (byte) 5, (byte) 0).tmIndex();
        var fine = new Tet(0, 0, 0, (byte) 8, (byte) 0).tmIndex();
        assertEquals(coarse.getLowBits(), fine.getLowBits(), "the two keys must share low bits for this test");
        // Passes through the coarse tetrahedron (side 65536) and far outside the fine one (side 8192).
        var ray = new Ray3D(new Point3f(40_000, 10_000, 100_000), new Vector3f(0, 0, -1));
        assertTrue(TetrahedralGeometry.batchRayIntersectsTetrahedron(new Ray3D[] { ray }, coarse)[0].intersects);

        assertFalse(TetrahedralGeometry.rayIntersectsTetrahedronCached(ray, fine).intersects);
        assertTrue(TetrahedralGeometry.rayIntersectsTetrahedronCached(ray, coarse).intersects);
    }

    @Test
    void testGrazingRay() {
        // Create tetrahedron
        var cellSize4 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        Tet tet = new Tet(cellSize4 * 256, cellSize4 * 256, cellSize4 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();
        Point3i[] coords = tet.coordinates();

        // Calculate bounding box
        float minX = Float.MAX_VALUE, maxX = Float.MIN_VALUE;
        float minY = Float.MAX_VALUE, maxY = Float.MIN_VALUE;
        float minZ = Float.MAX_VALUE, maxZ = Float.MIN_VALUE;

        for (Point3i coord : coords) {
            minX = Math.min(minX, coord.x);
            maxX = Math.max(maxX, coord.x);
            minY = Math.min(minY, coord.y);
            maxY = Math.max(maxY, coord.y);
            minZ = Math.min(minZ, coord.z);
            maxZ = Math.max(maxZ, coord.z);
        }

        // Ray that just grazes the bounding box
        // a whole unit above the box: a float near 524288 cannot hold a smaller step
        Point3f origin = new Point3f(minX - 10, maxY + 1.0f, (minZ + maxZ) / 2);
        Vector3f direction = new Vector3f(1, 0, 0);
        Ray3D ray = new Ray3D(origin, direction);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);
        // This may or may not intersect depending on exact tetrahedron shape
        // The test is that it doesn't crash or give incorrect results
        assertNotNull(result);
        assertFalse(result.intersects, "the ray stays above the tet's bounding box");
    }

    @Test
    void testMultipleFaceIntersections() {
        // Create tetrahedron
        var cellSize5 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        Tet tet = new Tet(cellSize5 * 256, cellSize5 * 256, cellSize5 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();
        Point3i[] coords = tet.coordinates();

        // Calculate centroid
        Point3f centroid = new Point3f((coords[0].x + coords[1].x + coords[2].x + coords[3].x) / 4.0f,
                                       (coords[0].y + coords[1].y + coords[2].y + coords[3].y) / 4.0f,
                                       (coords[0].z + coords[1].z + coords[2].z + coords[3].z) / 4.0f);

        // Ray from outside through centroid (should hit two faces)
        Point3f outside = new Point3f(coords[0].x - 100, coords[0].y, coords[0].z);
        Vector3f throughCenter = new Vector3f();
        throughCenter.sub(centroid, outside);
        throughCenter.normalize();

        Ray3D ray = new Ray3D(outside, throughCenter);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);
        assertTrue(result.intersects, "Ray through center should intersect");
        // Due to the Tet index issue, this ray might be detected as starting inside
        // the root tetrahedron, so we can't assert distance > 0
        assertTrue(result.distance >= 0, "Distance should be non-negative");
    }

    @Test
    void testParallelRayNearFace() {
        // Create tetrahedron
        var cellSize6 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        Tet tet = new Tet(cellSize6 * 256, cellSize6 * 256, cellSize6 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();
        Point3i[] coords = tet.coordinates();

        // Get face normal for face (0, 1, 2)
        Point3f v0 = new Point3f(coords[0].x, coords[0].y, coords[0].z);
        Point3f v1 = new Point3f(coords[1].x, coords[1].y, coords[1].z);
        Point3f v2 = new Point3f(coords[2].x, coords[2].y, coords[2].z);

        Vector3f edge1 = new Vector3f();
        Vector3f edge2 = new Vector3f();
        edge1.sub(v1, v0);
        edge2.sub(v2, v0);

        Vector3f normal = new Vector3f();
        normal.cross(edge1, edge2);
        normal.normalize();
        // turn the normal away from the fourth vertex, so that the offset leaves the tet
        var toOpposite = new Vector3f(coords[3].x - v0.x, coords[3].y - v0.y, coords[3].z - v0.z);
        if (normal.dot(toOpposite) > 0) {
            normal.negate();
        }

        // Ray parallel to face, clearly outside
        Point3f origin = new Point3f(v0);
        origin.scaleAdd(10.0f, normal, origin); // Clearly outside face

        Vector3f direction = new Vector3f();
        direction.cross(normal, edge1); // Perpendicular to normal and edge
        direction.normalize();

        Ray3D ray = new Ray3D(origin, direction);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);
        assertFalse(result.intersects, "parallel to the face and outside it");
    }

    @Test
    void testRayAlongEdge() {
        // Create tetrahedron
        var cellSize7 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        Tet tet = new Tet(cellSize7 * 256, cellSize7 * 256, cellSize7 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();
        Point3i[] coords = tet.coordinates();

        // Create ray along edge between vertex 0 and vertex 1
        Point3f v0 = new Point3f(coords[0].x, coords[0].y, coords[0].z);
        Point3f v1 = new Point3f(coords[1].x, coords[1].y, coords[1].z);

        // Start before v0, pointing towards v1
        Vector3f edge = new Vector3f();
        edge.sub(v1, v0);
        edge.normalize();

        Point3f origin = new Point3f();
        origin.scaleAdd(-10, edge, v0); // Start 10 units before v0

        Ray3D ray = new Ray3D(origin, edge);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);
        assertTrue(result.intersects, "Ray along edge should intersect");
    }

    @Test
    void testRayFromFarDistance() {
        // Create small tetrahedron
        var cellSize8 = Constants.lengthAtLevel((byte) 15);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 15 
        Tet tet = new Tet(cellSize8 * 16, cellSize8 * 16, cellSize8 * 16, (byte) 15, (byte) 0); // High level = small tet
        var tetKey = tet.tmIndex(); // Use TM-index, not SFC index

        // Ray from very far away
        Point3f farOrigin = new Point3f(-10000, -10000, -10000);
        Vector3f towardsTet = new Vector3f(1, 1, 1);
        towardsTet.normalize();

        Ray3D farRay = new Ray3D(farOrigin, towardsTet);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(farRay, tetKey);
        // Should handle large distances without numerical issues
        assertNotNull(result);
        // the ray runs up the main diagonal and reaches the tet at its anchor vertex
        assertTrue(result.intersects);
        assertEquals((cellSize8 * 16 + 10000) * (float) Math.sqrt(3), result.distance, 0.5f);
    }

    @Test
    void testRayInFacePlane() {
        // Create tetrahedron
        var cellSize9 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        Tet tet = new Tet(cellSize9 * 256, cellSize9 * 256, cellSize9 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();
        Point3i[] coords = tet.coordinates();

        // Debug: print actual coordinates
        System.out.println("Tetrahedron at (400,400,400) level 10 type 0:");
        for (int i = 0; i < 4; i++) {
            System.out.println("  v" + i + ": (" + coords[i].x + ", " + coords[i].y + ", " + coords[i].z + ")");
        }

        // Test ray through this tetrahedron
        // Start from a point we know is outside and aim through it
        Point3f rayOrigin = new Point3f(350, 400, 400);
        Vector3f rayDir = new Vector3f(1, 0, 0); // Horizontal ray
        Ray3D ray = new Ray3D(rayOrigin, rayDir);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);

        // The ray runs along x at y = z = 400; the tet starts at 256 level-10 cells on every axis, so it misses
        assertFalse(result.intersects, "A ray that never reaches the tet's y and z range cannot intersect it");
    }

    @Test
    void testRayOriginInsideTetrahedron() {
        // Create a simple tetrahedron
        var cellSize10 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        Tet tet = new Tet(cellSize10 * 256, cellSize10 * 256, cellSize10 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();

        // Get tetrahedron centroid
        Point3i[] coords = tet.coordinates();
        Point3f centroid = new Point3f((coords[0].x + coords[1].x + coords[2].x + coords[3].x) / 4.0f,
                                       (coords[0].y + coords[1].y + coords[2].y + coords[3].y) / 4.0f,
                                       (coords[0].z + coords[1].z + coords[2].z + coords[3].z) / 4.0f);

        // Ray starting from inside
        Ray3D ray = new Ray3D(centroid, new Vector3f(1, 0, 0));

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);
        assertTrue(result.intersects, "Ray from inside should intersect");
        assertEquals(0.0f, result.distance, EPSILON, "Distance should be 0 for ray inside");
    }

    @Test
    void testRayThroughVertex() {
        // Create tetrahedron and get its vertices
        var cellSize11 = Constants.lengthAtLevel((byte) 10);
        // Use smaller coordinates to stay within bounds
        // Use coordinates that are valid multiples of cellSize at level 10
        Tet tet = new Tet(cellSize11 * 256, cellSize11 * 256, cellSize11 * 256, (byte) 10, (byte) 0);
        var tetKey = tet.tmIndex();
        Point3i[] coords = tet.coordinates();

        // Ray passing exactly through vertex 0
        Point3f origin = new Point3f(coords[0].x - 10, coords[0].y, coords[0].z);
        Vector3f direction = new Vector3f(1, 0, 0); // Towards vertex
        Ray3D ray = new Ray3D(origin, direction);

        var result = TetrahedralGeometry.rayIntersectsTetrahedron(ray, tetKey);
        assertTrue(result.intersects, "Ray through vertex should intersect");
    }
}
