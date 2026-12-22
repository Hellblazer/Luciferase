/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Cell sizes at every level: the root cell is 2^21 on a side and each level halves it, down to 1 at level 21.
 *
 * @author hal.hildebrand
 */
public class LevelSizeTest {

    @Test
    void cellSizeHalvesAtEveryLevel() {
        int[] expected = { 2097152, 1048576, 524288, 262144, 131072, 65536, 32768, 16384, 8192, 4096, 2048, 1024, 512,
                           256, 128, 64, 32, 16, 8, 4, 2, 1 };

        for (byte level = 0; level < expected.length; level++) {
            assertEquals(expected[level], Constants.lengthAtLevel(level), "cell size at level " + level);
        }
        assertEquals(21, Constants.getMaxRefinementLevel());
        assertEquals(2097151, Constants.MAX_COORD, "the largest coordinate is one less than the root cell size");
        assertEquals(2097152, Constants.MAX_EXTENT);
    }
}
