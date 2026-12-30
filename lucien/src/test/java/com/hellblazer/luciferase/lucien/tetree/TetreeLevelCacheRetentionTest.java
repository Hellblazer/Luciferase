/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.tetree;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The TM-key cache keeps the keys of a grid of cells far smaller than itself. The slot was once the low bits of the
 * packed key, which hold z, level and type but none of x and two bits of y; a grid whose coordinates are multiples of
 * the cell size then shared a few dozen slots, and almost every lookup missed.
 *
 * @author hal.hildebrand
 */
class TetreeLevelCacheRetentionTest {

    @Test
    void theKeyCacheKeepsAGridOfCoarseCells() {
        var level = (byte) 14;
        var cell = 128; // the cell size at level 14, so these coordinates take the packed small-coordinate path
        TetreeLevelCache.clearCaches();
        var cached = 0;
        for (int x = 0; x < 8 * cell; x += cell) {
            for (int y = 0; y < 8 * cell; y += cell) {
                for (int z = 0; z < 8 * cell; z += cell) {
                    for (byte type = 0; type < 6; type++) {
                        new Tet(x, y, z, level, type).tmIndex();
                        cached++;
                    }
                }
            }
        }

        var kept = 0;
        for (int x = 0; x < 8 * cell; x += cell) {
            for (int y = 0; y < 8 * cell; y += cell) {
                for (int z = 0; z < 8 * cell; z += cell) {
                    for (byte type = 0; type < 6; type++) {
                        if (TetreeLevelCache.getCachedTetreeKey(x, y, z, level, type) != null) {
                            kept++;
                        }
                    }
                }
            }
        }

        // 3072 keys in 2^20 slots; the margin covers slot collisions and other tests of this JVM using the cache
        assertTrue(kept > cached * 9 / 10, "kept " + kept + " of " + cached);
    }
}
