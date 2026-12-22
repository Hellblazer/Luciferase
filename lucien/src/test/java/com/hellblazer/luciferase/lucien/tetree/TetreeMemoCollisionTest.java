// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.vecmath.Point3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Pairs of level-10 type-0 tetrahedra whose coordinates mix to the same 64-bit memo hash. A memo that compares only
 * that hash hands the second tetrahedron of a pair the first one's TM-index, parent and type.
 */
@Timeout(60)
class TetreeMemoCollisionTest {

    private static final byte LEVEL = 10;
    private static final byte TYPE  = 0;

    private static final String PAIRS = """
    436224, 327680, 374784, 999424, 827392, 802816
    872448, 655360, 749568, 1998848, 1654784, 1605632
    212992, 40960, 1574912, 1189888, 1214464, 993280
    """;

    /** What is computed for a tetrahedron when no memo can hold another one's values. */
    private record Computed(TetreeKey<?> tmIndex, long consecutiveIndex, Tet parent) {
        static Computed alone(Tet tet) {
            TetreeLevelCache.clearCaches();
            return of(tet);
        }

        static Computed of(Tet tet) {
            return new Computed(tet.tmIndex(), tet.consecutiveIndex(), tet.parent());
        }
    }

    @ParameterizedTest
    @CsvSource(textBlock = PAIRS)
    void theSecondOfAPairGetsItsOwnValues(int ax, int ay, int az, int bx, int by, int bz) {
        var first = new Tet(ax, ay, az, LEVEL, TYPE);
        var second = new Tet(bx, by, bz, LEVEL, TYPE);
        var firstAlone = Computed.alone(first);
        var secondAlone = Computed.alone(second);
        assertNotEquals(firstAlone.tmIndex(), secondAlone.tmIndex(), "the pair is two different tetrahedra");

        TetreeLevelCache.clearCaches();
        assertEquals(firstAlone, Computed.of(first), "first of the pair");
        assertEquals(secondAlone, Computed.of(second), "second of the pair, after the first");
    }

    @ParameterizedTest
    @CsvSource(textBlock = PAIRS)
    void aStoredValueIsNotHandedToTheOtherOfAPair(int ax, int ay, int az, int bx, int by, int bz) {
        var first = new Tet(ax, ay, az, LEVEL, TYPE);
        TetreeLevelCache.clearCaches();
        TetreeLevelCache.cacheIndex(ax, ay, az, LEVEL, TYPE, 42);
        TetreeLevelCache.cacheParentType(ax, ay, az, LEVEL, TYPE, (byte) 3);
        TetreeLevelCache.cacheParentChain(first, new Tet[] { first });
        TetreeLevelCache.cacheTetreeKey(ax, ay, az, LEVEL, TYPE, TetreeKey.getRoot());
        TetreeLevelCache.cacheParent(ax, ay, az, LEVEL, TYPE, first);

        assertEquals(-1, TetreeLevelCache.getCachedIndex(bx, by, bz, LEVEL, TYPE));
        assertEquals(-1, TetreeLevelCache.getCachedParentType(bx, by, bz, LEVEL, TYPE));
        assertNull(TetreeLevelCache.getCachedParentChain(new Tet(bx, by, bz, LEVEL, TYPE)));
        assertNull(TetreeLevelCache.getCachedTetreeKey(bx, by, bz, LEVEL, TYPE));
        assertNull(TetreeLevelCache.getCachedParent(bx, by, bz, LEVEL, TYPE));
    }

    @ParameterizedTest
    @CsvSource(textBlock = PAIRS)
    void theRegionCacheDoesNotAnswerForTheOtherOfAPair(int ax, int ay, int az, int bx, int by, int bz) {
        var region = new TetreeRegionCache();
        region.precomputeRegion(new VolumeBounds(ax, ay, az, ax + 1, ay + 1, az + 1), LEVEL);

        assertNull(region.getCachedKey(bx, by, bz, LEVEL, TYPE), "a cell outside the precomputed region");
    }

    @Test
    void knnFindsAnEntityWhoseCellCollidesWithAnothers() {
        var cell = 2048f; // the side of a level-10 cell
        var anchors = new int[][] { { 436224, 327680, 374784, 999424, 827392, 802816 },
                                    { 872448, 655360, 749568, 1998848, 1654784, 1605632 },
                                    { 212992, 40960, 1574912, 1189888, 1214464, 993280 } };
        for (var pair : anchors) {
            TetreeLevelCache.clearCaches();
            var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
            // (0.75, 0.25, 0.5) of the cell has x >= z >= y, so it lies in the type-0 tetrahedron
            var first = new Point3f(pair[0] + 0.75f * cell, pair[1] + 0.25f * cell, pair[2] + 0.5f * cell);
            var second = new Point3f(pair[3] + 0.75f * cell, pair[4] + 0.25f * cell, pair[5] + 0.5f * cell);
            tetree.insert(new LongEntityID(0), first, LEVEL, "first");
            tetree.insert(new LongEntityID(1), second, LEVEL, "second");

            assertEquals(List.of(new LongEntityID(1)), tetree.kNearestNeighbors(second, 1, 5000),
                         "pair at " + second);
        }
    }
}
