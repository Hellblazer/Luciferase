package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.Constants;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Test to validate the cubeId fix and demonstrate the issue. This test shows how the incorrect use of > 0 instead of !=
 * 0 causes tetrahedra to be assigned to the wrong octant.
 */
public class TetCubeIdValidationTest {

    @Test
    void compareWithExpectedBehavior() {
        // Test that cubeId produces the expected octant IDs
        // for a simple subdivision at level 1

        byte level = 15; // Mid-level for reasonable cell sizes
        int cellSize = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - level); // Size of cells at this level

        System.out.printf("\nExpected octant assignment at level %d (cell size = %d):\n", level, cellSize);

        // Test the 8 octants
        int offset = 0; // Use grid-aligned coordinates (start of octant)

        int[][] octantCenters = { { offset, offset, offset },           // Octant 0: ---
                                  { cellSize + offset, offset, offset }, // Octant 1: +--
                                  { offset, cellSize + offset, offset }, // Octant 2: -+-
                                  { cellSize + offset, cellSize + offset, offset }, // Octant 3: ++-
                                  { offset, offset, cellSize + offset }, // Octant 4: --+
                                  { cellSize + offset, offset, cellSize + offset }, // Octant 5: +-+
                                  { offset, cellSize + offset, cellSize + offset }, // Octant 6: -++
                                  { cellSize + offset, cellSize + offset, cellSize + offset } // Octant 7: +++
        };

        for (int i = 0; i < 8; i++) {
            Tet tet = new Tet(octantCenters[i][0], octantCenters[i][1], octantCenters[i][2], level, (byte) 0);
            byte cubeId = tet.cubeId(level);

            System.out.printf("Octant %d at (%d,%d,%d): cubeId = %d %s\n", i, octantCenters[i][0], octantCenters[i][1],
                              octantCenters[i][2], cubeId, (cubeId == i) ? "✓" : "✗ Expected " + i);

            assertEquals(i, cubeId, String.format("Octant %d should have cubeId %d", i, i));
        }
    }

    @Test
    void demonstrateCubeIdIssue() {
        // at every level, the cube id of a cell is the three coordinate bits of that level
        int maxLevel = MortonCurve.MAX_REFINEMENT_LEVEL;
        for (byte level = 1; level <= maxLevel; level++) {
            int h = 1 << (maxLevel - level);
            for (int id = 0; id < 8; id++) {
                var tet = new Tet((id & 1) * h, ((id >> 1) & 1) * h, ((id >> 2) & 1) * h, level, (byte) 0);
                assertEquals(id, tet.cubeId(level), "level " + level);
            }
        }
    }

    @Test
    void testCubeIdAcrossLevels() {
        // Test a specific position across different levels
        int x = 0x40000000; // Large coordinate that will cause negative AND results
        int y = 0x20000000;
        int z = 0x10000000;

        // Can only test at valid coordinates for root tetrahedron
        // one coordinate bit per level: x at level 1, y at level 2, z at level 3
        Tet tet = new Tet(1 << 20, 1 << 19, 1 << 18, (byte) 3, (byte) 0);
        byte[] expected = { 0, 1, 2, 4 };

        System.out.printf("\nTesting coordinate (%d, %d, %d) across levels:\n", 0, 0, 0);
        System.out.println("Level | h         | cubeId | Binary");
        System.out.println("------|-----------|--------|-------");

        for (byte level = 0; level < 4; level++) {
            int h = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - level);
            byte cubeId = tet.cubeId(level);

            System.out.printf("%5d | %9d | %6d | %s\n", level, h, cubeId,
                              String.format("%3s", Integer.toBinaryString(cubeId)).replace(' ', '0'));
            org.junit.jupiter.api.Assertions.assertEquals(expected[level], cubeId, "level " + level);
        }
    }

    @Test
    void testSpecificProblematicCase() {
        // every bit of every level set: the finest cell at the far corner is child 7 of each of its ancestors, the
        // highest bit of the domain included
        int maxLevel = MortonCurve.MAX_REFINEMENT_LEVEL;
        int far = (1 << maxLevel) - 1;
        var corner = new Tet(far, far, far, (byte) maxLevel, (byte) 0);
        for (byte level = 1; level <= maxLevel; level++) {
            assertEquals(7, corner.cubeId(level), "level " + level);
        }
        // a cell has no cube id below its own level
        assertEquals(0, new Tet(1 << 20, 1 << 20, 1 << 20, (byte) 1, (byte) 0).cubeId((byte) 2));
    }

    @Test
    void validateCubeIdBehavior() {
        // Test that cubeId works correctly for coordinates that span different octants
        byte level = 10;
        int cellSize = Constants.lengthAtLevel(level);
        int h = 1 << (MortonCurve.MAX_REFINEMENT_LEVEL - level); // h = 2048 for level 10

        // These coordinates all have bit 11 = 0, so they correctly belong to same octant
        Tet tet1 = new Tet(cellSize, cellSize, cellSize, level, (byte) 0);
        Tet tet2 = new Tet(cellSize * 2, cellSize * 2, cellSize * 2, level, (byte) 0);
        Tet tet3 = new Tet(cellSize * 3, cellSize * 3, cellSize * 3, level, (byte) 0);

        // This coordinate has bit 11 = 1, so it belongs to different octant
        Tet tet4 = new Tet(h + cellSize, h + cellSize, h + cellSize, level, (byte) 0); // > h = 2048

        byte id1 = tet1.cubeId(level);
        byte id2 = tet2.cubeId(level);
        byte id3 = tet3.cubeId(level);
        byte id4 = tet4.cubeId(level);

        System.out.printf("\nCube IDs at level %d (h = %d):\n", level, h);
        System.out.printf("Tet(%d,%d,%d): cubeId = %d (bit 11 = 0)\n", cellSize, cellSize, cellSize, id1);
        System.out.printf("Tet(%d,%d,%d): cubeId = %d (bit 11 = 0)\n", cellSize * 2, cellSize * 2, cellSize * 2, id2);
        System.out.printf("Tet(%d,%d,%d): cubeId = %d (bit 11 = 0)\n", cellSize * 3, cellSize * 3, cellSize * 3, id3);
        System.out.printf("Tet(%d,%d,%d): cubeId = %d (bit 11 = 1)\n", h + cellSize, h + cellSize, h + cellSize, id4);

        // Debug: Check the actual bit patterns being tested
        System.out.printf("Checking bit %d for level %d (h = %d):\n", MortonCurve.MAX_REFINEMENT_LEVEL - level, level,
                          h);
        System.out.printf("tet1 coordinate %d & %d = %d -> bit set: %b\n", cellSize, h, cellSize & h,
                          (cellSize & h) != 0);
        System.out.printf("tet2 coordinate %d & %d = %d -> bit set: %b\n", cellSize * 2, h, (cellSize * 2) & h,
                          ((cellSize * 2) & h) != 0);
        System.out.printf("tet3 coordinate %d & %d = %d -> bit set: %b\n", cellSize * 3, h, (cellSize * 3) & h,
                          ((cellSize * 3) & h) != 0);
        System.out.printf("tet4 coordinate %d & %d = %d -> bit set: %b\n", h + cellSize, h, (h + cellSize) & h,
                          ((h + cellSize) & h) != 0);

        // Compare each pair based on their actual bit patterns
        if ((cellSize & h) == ((cellSize * 2) & h)) {
            assertEquals(id1, id2, "Coordinates with same bit pattern should have same cube ID");
        } else {
            assertNotEquals(id1, id2, "Coordinates with different bit patterns should have different cube IDs");
        }

        if (((cellSize * 2) & h) == ((cellSize * 3) & h)) {
            assertEquals(id2, id3, "Coordinates with same bit pattern should have same cube ID");
        } else {
            assertNotEquals(id2, id3, "Coordinates with different bit patterns should have different cube IDs");
        }

        // Fourth should be different only if it actually has different bit pattern
        if ((cellSize & h) != ((h + cellSize) & h)) {
            assertNotEquals(id1, id4, "Coordinates with different bit patterns should have different cube IDs");
        } else {
            assertEquals(id1, id4, "Coordinates with same bit patterns should have same cube IDs");
        }
    }
}
