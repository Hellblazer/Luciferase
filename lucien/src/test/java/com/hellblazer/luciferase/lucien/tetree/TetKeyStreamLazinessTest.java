// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The keys of the tetrahedra meeting a volume are made as they are taken: taking the first ones of a level does not make
 * the rest of it. A volume as wide as the domain meets every tetrahedron, 6 * 8^L of them at level L.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class TetKeyStreamLazinessTest {

    private static final float TOP = Constants.lengthAtLevel((byte) 0);

    /** The root's key and the keys of levels 1 to {@code level}. */
    private static long keysThrough(int level) {
        var keys = 1L;
        for (var at = 1; at <= level; at++) {
            keys += 6L << (3 * at);
        }
        return keys;
    }

    /** The tetrahedra a descent to each of the levels 1 to {@code level} tests. */
    private static long testedThrough(int level) {
        var tested = 0L;
        for (var to = 1; to <= level; to++) {
            for (var at = 0; at <= to; at++) {
                tested += 6L << (3 * at);
            }
        }
        return tested;
    }

    @Test
    void takingThroughALevelMakesNoMoreThanTheFirstKeyOfTheNext() {
        var tested = new LongAdder();
        var wide = new VolumeBounds(0, 0, 0, TOP, TOP, TOP);

        var taken = Tet.keysMeeting(wide, tet -> tested.increment()).takeWhile(key -> key.getLevel() <= 3).count();

        assertEquals(keysThrough(3), taken);
        // the first key of level 4 is under four tetrahedra
        assertTrue(tested.sum() <= testedThrough(3) + 5,
                   "tetrahedra tested: " + tested.sum() + " for " + testedThrough(3) + " through level 3");
    }

    @Test
    void aLimitMakesNoMoreThanItTakes() {
        var tested = new LongAdder();
        var wide = new VolumeBounds(0, 0, 0, TOP, TOP, TOP);
        var limit = keysThrough(3) + 1;

        var keys = Tet.keysMeeting(wide, tet -> tested.increment()).limit(limit).iterator();
        var taken = 0;
        while (keys.hasNext()) {
            keys.next();
            taken++;
        }

        assertEquals(limit, taken);
        assertTrue(tested.sum() <= testedThrough(3) + 5, "tetrahedra tested: " + tested.sum());
    }

    /** Through the public queries, one element at a time. */
    @Test
    void thePublicStreamsAreReadKeyByKey() {
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        var wide = new Spatial.aabb(0, 0, 0, TOP, TOP, TOP);
        // level 7 has 12.6 million keys: its first is taken
        var keys = root.bounding(wide).limit(keysThrough(6) + 1).iterator();
        var last = keys.next();
        while (keys.hasNext()) {
            last = keys.next();
        }
        assertEquals(7, last.getLevel());
        assertEquals(keysThrough(4), root.boundedBy(wide).takeWhile(key -> key.getLevel() <= 4).count());
    }
}
