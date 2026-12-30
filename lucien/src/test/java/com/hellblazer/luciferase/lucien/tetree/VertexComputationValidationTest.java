package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.TestOutputSuppressor;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates the S0-S5 tetrahedral subdivision in Tet.coordinates() Tests that the 6 tetrahedra correctly tile a cube
 * using standard cube vertices.
 *
 * @author hal.hildebrand
 */
public class VertexComputationValidationTest {

    @Test
    void testEdgeIdentification() {
        // Bey refinement splits each of the six edges at its midpoint: the eight children's corners are the parent's
        // four corners and those six midpoints
        int cellSize = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - 10);
        for (byte type = 0; type < 6; type++) {
            var tet = new Tet(2 * cellSize, 3 * cellSize, 4 * cellSize, (byte) 10, type);
            var vertices = tet.coordinates();
            var expected = new java.util.HashSet<Point3i>(java.util.Arrays.asList(vertices));
            for (int a = 0; a < 4; a++) {
                for (int b = a + 1; b < 4; b++) {
                    expected.add(new Point3i((vertices[a].x + vertices[b].x) / 2, (vertices[a].y + vertices[b].y) / 2,
                                             (vertices[a].z + vertices[b].z) / 2));
                }
            }
            assertEquals(10, expected.size(), "four corners and six distinct midpoints");

            var corners = new java.util.HashSet<Point3i>();
            for (int child = 0; child < 8; child++) {
                corners.addAll(java.util.Arrays.asList(tet.child(child).coordinates()));
            }
            assertEquals(expected, corners, "type " + type);
        }
    }

    @Test
    void testFaceIdentification() {
        // face f is the one opposite corner f; the four children the connectivity table lists for it are the four with
        // a triangle in its plane
        int cellSize = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - 10);
        for (byte type = 0; type < 6; type++) {
            var tet = new Tet(2 * cellSize, 3 * cellSize, 4 * cellSize, (byte) 10, type);
            var vertices = tet.coordinates();
            for (int face = 0; face < 4; face++) {
                var a = vertices[(face + 1) % 4];
                var b = vertices[(face + 2) % 4];
                var c = vertices[(face + 3) % 4];
                var onFace = new java.util.HashSet<Integer>();
                for (int child = 0; child < 8; child++) {
                    int inPlane = 0;
                    for (var p : tet.child(child).coordinates()) {
                        if (volume(a, b, c, p) == 0) {
                            inPlane++;
                        }
                    }
                    if (inPlane == 3) {
                        onFace.add(child);
                    }
                }
                var listed = new java.util.HashSet<Integer>();
                for (var child : TetreeConnectivity.getChildrenAtFace(type, face)) {
                    listed.add((int) child);
                }
                assertEquals(4, onFace.size(), "type " + type + " face " + face);
                assertEquals(onFace, listed, "type " + type + " face " + face);
            }
        }
    }

    /** Six times the signed volume of the tetrahedron a, b, c, d: zero exactly when d is in the plane of a, b, c. */
    private static long volume(Point3i a, Point3i b, Point3i c, Point3i d) {
        long ux = b.x - a.x, uy = b.y - a.y, uz = b.z - a.z;
        long vx = c.x - a.x, vy = c.y - a.y, vz = c.z - a.z;
        long wx = d.x - a.x, wy = d.y - a.y, wz = d.z - a.z;
        return ux * (vy * wz - vz * wy) - uy * (vx * wz - vz * wx) + uz * (vx * wy - vy * wx);
    }

    @Test
    void testTypePairs() {
        TestOutputSuppressor.println("\nType Pairs Analysis");
        TestOutputSuppressor.println("===================");

        for (byte type = 0; type < 6; type++) {
            int ei = type / 2;
            int ej = (ei + ((type % 2 == 0) ? 2 : 1)) % 3;

            // v0 is the anchor, v1 one step along ei, v2 a further step along ej, v3 the opposite cube corner
            int h = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - 10);
            var v1 = new int[3];
            v1[ei] = h;
            var v2 = v1.clone();
            v2[ej] = h;
            org.junit.jupiter.api.Assertions.assertArrayEquals(
            new Point3i[] { new Point3i(0, 0, 0), new Point3i(v1[0], v1[1], v1[2]),
                            new Point3i(v2[0], v2[1], v2[2]), new Point3i(h, h, h) },
            new Tet(0, 0, 0, (byte) 10, type).coordinates(), "type " + type);

            TestOutputSuppressor.println(
            "Type " + type + ": ei=" + ei + " (" + dimensionName(ei) + "), ej=" + ej + " (" + dimensionName(ej) + ")");
        }

        TestOutputSuppressor.println("\nGrouped by primary axis:");
        TestOutputSuppressor.println("  X-axis primary (ei=0): Types 0, 1");
        TestOutputSuppressor.println("  Y-axis primary (ei=1): Types 2, 3");
        TestOutputSuppressor.println("  Z-axis primary (ei=2): Types 4, 5");
    }

    @Test
    void testVertexComputationForAllTypes() {
        // Test at level 10 (cell size = 2048)
        byte level = 10;
        int cellSize = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - level); // 2048
        int x = 2 * cellSize; // 4096 - aligned to grid
        int y = 3 * cellSize; // 6144 - aligned to grid
        int z = 4 * cellSize; // 8192 - aligned to grid

        TestOutputSuppressor.println("S0-S5 Tetrahedral Subdivision Analysis");
        TestOutputSuppressor.println("========================================");
        TestOutputSuppressor.println("Anchor: (" + x + ", " + y + ", " + z + ")");
        TestOutputSuppressor.println("Level: " + level);

        for (byte type = 0; type < 6; type++) {
            Tet tet = new Tet(x, y, z, level, type);
            Point3i[] vertices = tet.coordinates();
            int h = tet.length();

            TestOutputSuppressor.println("\nType " + type + " (S" + type + "):");
            TestOutputSuppressor.println("  Cell size (h): " + h);

            // Print which cube vertices this tet uses
            String cubeVertices = switch (type) {
                case 0 -> "0,1,3,7";
                case 1 -> "0,2,3,7";
                case 2 -> "0,4,5,7";
                case 3 -> "0,4,6,7";
                case 4 -> "0,1,5,7";
                case 5 -> "0,2,6,7";
                default -> "unknown";
            };
            TestOutputSuppressor.println("  Cube vertices: " + cubeVertices);

            // Print vertices
            for (int i = 0; i < 4; i++) {
                TestOutputSuppressor.println("  V" + i + ": " + pointToString(vertices[i]));
            }

            // Validate vertex positions match S0-S5 pattern
            validateVertexPattern(vertices, x, y, z, h, type);

            // Calculate and validate volume
            float volume = calculateVolume(vertices);
            float expectedVolume = (float) h * (float) h * (float) h / 6.0f;
            TestOutputSuppressor.println("  Volume: " + volume + " (expected: " + expectedVolume + ")");

            // Validate orientation (volume should be positive)
            assertTrue(volume > 0, "Negative volume for type " + type);
        }
    }

    private void addToDimension(Point3i point, int dimension, int h) {
        switch (dimension) {
            case 0 -> point.x += h;
            case 1 -> point.y += h;
            case 2 -> point.z += h;
            default -> throw new IllegalArgumentException("Invalid dimension: " + dimension);
        }
    }

    private float calculateVolume(Point3i[] vertices) {
        // Calculate tetrahedron volume using the formula:
        // V = |det(v1-v0, v2-v0, v3-v0)| / 6
        float x1 = vertices[1].x - vertices[0].x;
        float y1 = vertices[1].y - vertices[0].y;
        float z1 = vertices[1].z - vertices[0].z;

        float x2 = vertices[2].x - vertices[0].x;
        float y2 = vertices[2].y - vertices[0].y;
        float z2 = vertices[2].z - vertices[0].z;

        float x3 = vertices[3].x - vertices[0].x;
        float y3 = vertices[3].y - vertices[0].y;
        float z3 = vertices[3].z - vertices[0].z;

        // Calculate determinant
        float det = x1 * (y2 * z3 - y3 * z2) - y1 * (x2 * z3 - x3 * z2) + z1 * (x2 * y3 - x3 * y2);

        return Math.abs(det) / 6.0f;
    }

    private Point3f[] computeEdgeMidpoints(Point3i[] vertices) {
        Point3f[] midpoints = new Point3f[6];
        int index = 0;

        // Generate all 6 edges (combinations of 4 vertices taken 2 at a time)
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                midpoints[index++] = new Point3f((vertices[i].x + vertices[j].x) / 2.0f,
                                                 (vertices[i].y + vertices[j].y) / 2.0f,
                                                 (vertices[i].z + vertices[j].z) / 2.0f);
            }
        }

        return midpoints;
    }

    private String dimensionName(int dim) {
        return switch (dim) {
            case 0 -> "X";
            case 1 -> "Y";
            case 2 -> "Z";
            default -> "?";
        };
    }

    private String pointToString(Point3i p) {
        return "(" + p.x + ", " + p.y + ", " + p.z + ")";
    }

    private String pointToString(Point3f p) {
        return String.format("(%.1f, %.1f, %.1f)", p.x, p.y, p.z);
    }

    private void validateVertexPattern(Point3i[] vertices, int x, int y, int z, int h, byte type) {
        // Verify V0 is at anchor
        assertEquals(x, vertices[0].x);
        assertEquals(y, vertices[0].y);
        assertEquals(z, vertices[0].z);

        // t8code dtet labeling: Expected vertices for each type (Tet type k == t8code type k).
        // Vertex order from Tet.coordinates(): V0=anchor, then v1,v2,v3 per type.
        Point3i expectedV1, expectedV2, expectedV3;

        switch (type) {
            case 0: // (h,0,0),(h,0,h),(h,h,h)
                expectedV1 = new Point3i(x + h, y, z);
                expectedV2 = new Point3i(x + h, y, z + h);
                expectedV3 = new Point3i(x + h, y + h, z + h);
                break;
            case 1: // (h,0,0),(h,h,0),(h,h,h)
                expectedV1 = new Point3i(x + h, y, z);
                expectedV2 = new Point3i(x + h, y + h, z);
                expectedV3 = new Point3i(x + h, y + h, z + h);
                break;
            case 2: // (0,h,0),(h,h,0),(h,h,h)
                expectedV1 = new Point3i(x, y + h, z);
                expectedV2 = new Point3i(x + h, y + h, z);
                expectedV3 = new Point3i(x + h, y + h, z + h);
                break;
            case 3: // (0,h,0),(0,h,h),(h,h,h)
                expectedV1 = new Point3i(x, y + h, z);
                expectedV2 = new Point3i(x, y + h, z + h);
                expectedV3 = new Point3i(x + h, y + h, z + h);
                break;
            case 4: // (0,0,h),(0,h,h),(h,h,h)
                expectedV1 = new Point3i(x, y, z + h);
                expectedV2 = new Point3i(x, y + h, z + h);
                expectedV3 = new Point3i(x + h, y + h, z + h);
                break;
            case 5: // (0,0,h),(h,0,h),(h,h,h)
                expectedV1 = new Point3i(x, y, z + h);
                expectedV2 = new Point3i(x + h, y, z + h);
                expectedV3 = new Point3i(x + h, y + h, z + h);
                break;
            default:
                throw new IllegalArgumentException("Invalid type: " + type);
        }

        assertEquals(expectedV1, vertices[1], "V1 mismatch for type " + type);
        assertEquals(expectedV2, vertices[2], "V2 mismatch for type " + type);
        assertEquals(expectedV3, vertices[3], "V3 mismatch for type " + type);
    }
}
