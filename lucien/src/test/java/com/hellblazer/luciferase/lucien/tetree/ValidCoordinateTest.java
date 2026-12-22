package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Round trip between a tetrahedron and its consecutive index. The index names a descendant of the type 0 root, so it
 * round trips only for tetrahedra inside that root, where x >= z >= y.
 */
public class ValidCoordinateTest {

    @Test
    public void testValidCoordinates() {
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        assertEquals(0, root.consecutiveIndex());
        assertEquals(root, Tet.tetrahedron(0, (byte) 0));

        for (byte level = 1; level <= 5; level++) {
            int step = Constants.lengthAtLevel(level);

            // The corner child and its neighbour along x are the first two cells of the curve at this level.
            var atOrigin = new Tet(0, 0, 0, level, (byte) 0);
            assertEquals(0, atOrigin.consecutiveIndex(), "level " + level);
            assertEquals(atOrigin, Tet.tetrahedron(0, level), "level " + level);

            var alongX = new Tet(step, 0, 0, level, (byte) 0);
            assertEquals(1, alongX.consecutiveIndex(), "level " + level);
            assertEquals(alongX, Tet.tetrahedron(1, level), "level " + level);

            // z > x in this cube, so it is outside the type 0 root and no index can name it.
            var alongZ = new Tet(0, 0, step, level, (byte) 0);
            assertNotEquals(alongZ, Tet.tetrahedron(alongZ.consecutiveIndex(), level), "level " + level);
        }
    }
}
