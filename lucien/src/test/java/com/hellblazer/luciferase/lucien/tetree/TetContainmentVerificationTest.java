package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.geometry.MortonCurve;
import org.junit.jupiter.api.Test;
import javax.vecmath.Point3f;
import javax.vecmath.Point3i;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verify containment using barycentric coordinates to validate S0-S5 implementation
 */
public class TetContainmentVerificationTest {
    
    @Test
    void verifyS0S5UsingBarycentricCoordinates() {
        byte level = 5;
        int h = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - level);
        var tets = new Tet[6];
        var vertices = new Point3i[6][];

        for (byte type = 0; type <= 5; type++) {
            tets[type] = new Tet(0, 0, 0, level, type);
            vertices[type] = tets[type].coordinates();
            assertEquals(new Point3i(0, 0, 0), vertices[type][0], "type " + type + " shares the origin");
            assertEquals(new Point3i(h, h, h), vertices[type][3], "type " + type + " shares the opposite corner");
            // Six tetrahedra of equal volume fill the cube, so six times each volume is the cube's.
            assertEquals((long) h * h * h, sixVolumes(vertices[type]), "volume of type " + type);
        }

        // Points on the main diagonal belong to all six.
        for (float d : new float[] { h / 4f, h / 2f, 3 * h / 4f }) {
            for (byte type = 0; type <= 5; type++) {
                assertTrue(tets[type].contains(new Point3f(d, d, d)), "type " + type + " at " + d);
                assertTrue(containsPointBarycentric(vertices[type], d, d, d), "type " + type + " at " + d);
            }
        }

        // Every grid point of the cube: the barycentric test, Tet.contains and the coordinate ordering must agree.
        int gridSize = 10;
        int[] histogram = new int[7];
        for (int i = 0; i <= gridSize; i++) {
            for (int j = 0; j <= gridSize; j++) {
                for (int k = 0; k <= gridSize; k++) {
                    float x = (float) i * h / gridSize;
                    float y = (float) j * h / gridSize;
                    float z = (float) k * h / gridSize;

                    int count = 0;
                    for (byte type = 0; type <= 5; type++) {
                        boolean expected = inOrdering(type, x, y, z);
                        var context = "type " + type + " at (" + i + ", " + j + ", " + k + ")";
                        assertEquals(expected, containsPointBarycentric(vertices[type], x, y, z), context);
                        assertEquals(expected, tets[type].contains(new Point3f(x, y, z)), context);
                        if (expected) {
                            count++;
                        }
                    }
                    histogram[count]++;
                }
            }
        }

        // Of the 11^3 points, 11*10*9 have distinct coordinates (one tetrahedron), 3*11*10 have exactly two equal (two)
        // and 11 have all three equal (six).
        assertArrayEquals(new int[] { 0, 990, 330, 0, 0, 0, 11 }, histogram);
    }

    /** The coordinate ordering that defines each S0-S5 tetrahedron, closed on its faces. */
    private static boolean inOrdering(int type, float x, float y, float z) {
        return switch (type) {
            case 0 -> x >= z && z >= y;
            case 1 -> x >= y && y >= z;
            case 2 -> y >= x && x >= z;
            case 3 -> y >= z && z >= x;
            case 4 -> z >= y && y >= x;
            case 5 -> z >= x && x >= y;
            default -> throw new IllegalArgumentException("type " + type);
        };
    }

    /** |det(v1 - v0, v2 - v0, v3 - v0)|, six times the volume, in exact integer arithmetic. */
    private static long sixVolumes(Point3i[] v) {
        long ax = v[1].x - v[0].x, ay = v[1].y - v[0].y, az = v[1].z - v[0].z;
        long bx = v[2].x - v[0].x, by = v[2].y - v[0].y, bz = v[2].z - v[0].z;
        long cx = v[3].x - v[0].x, cy = v[3].y - v[0].y, cz = v[3].z - v[0].z;
        return Math.abs(ax * (by * cz - bz * cy) - ay * (bx * cz - bz * cx) + az * (bx * cy - by * cx));
    }
    
    /**
     * Check if point is inside tetrahedron using barycentric coordinates.
     * A point is inside if all barycentric coordinates are non-negative.
     */
    private boolean containsPointBarycentric(Point3i[] v, float px, float py, float pz) {
        // Convert to float arrays for easier manipulation
        float[] p = {px, py, pz};
        float[][] verts = new float[4][3];
        for (int i = 0; i < 4; i++) {
            verts[i][0] = v[i].x;
            verts[i][1] = v[i].y;
            verts[i][2] = v[i].z;
        }
        
        // Compute barycentric coordinates
        float[] bary = computeBarycentricCoordinates(verts, p);
        
        // Check if all are non-negative (with small epsilon for numerical errors)
        float epsilon = -1e-6f;
        return bary[0] >= epsilon && bary[1] >= epsilon && 
               bary[2] >= epsilon && bary[3] >= epsilon;
    }
    
    /**
     * Compute barycentric coordinates of point p with respect to tetrahedron vertices
     */
    private float[] computeBarycentricCoordinates(float[][] v, float[] p) {
        // Create matrix with vertices relative to v0
        float[][] mat = new float[3][3];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                mat[i][j] = v[j+1][i] - v[0][i];
            }
        }
        
        // Vector from v0 to p
        float[] vec = new float[3];
        for (int i = 0; i < 3; i++) {
            vec[i] = p[i] - v[0][i];
        }
        
        // Solve for barycentric coordinates of v1, v2, v3
        float[] bary123 = solve3x3(mat, vec);
        
        // Compute barycentric coordinate for v0
        float bary0 = 1.0f - bary123[0] - bary123[1] - bary123[2];
        
        return new float[]{bary0, bary123[0], bary123[1], bary123[2]};
    }
    
    /**
     * Solve 3x3 linear system using Cramer's rule
     */
    private float[] solve3x3(float[][] A, float[] b) {
        float det = determinant3x3(A);
        
        if (Math.abs(det) < 1e-10) {
            // Degenerate tetrahedron
            return new float[]{0, 0, 0};
        }
        
        float[] x = new float[3];
        
        // Use Cramer's rule
        for (int i = 0; i < 3; i++) {
            float[][] Ai = new float[3][3];
            for (int j = 0; j < 3; j++) {
                for (int k = 0; k < 3; k++) {
                    Ai[j][k] = (k == i) ? b[j] : A[j][k];
                }
            }
            x[i] = determinant3x3(Ai) / det;
        }
        
        return x;
    }
    
    /**
     * Compute 3x3 matrix determinant
     */
    private float determinant3x3(float[][] m) {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
               m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
               m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    }
}
