/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which slots of a stream are done with. */
@Timeout(60)
class SlotsTest {

    @Test
    void theHighestSlotThereIsIsOneLikeAnyOther() {
        var max = Long.MAX_VALUE;
        var all = Slots.none(1).closed(max, Set.of());
        assertEquals(new Slots(1, max, new TreeMap<>()), all);
        var butTheLast = Slots.none(1).closed(max, Set.of(max));
        assertEquals(new Slots(1, max - 1, new TreeMap<>()), butTheLast);
        assertEquals(all, butTheLast.with(max));
        var butTheFirst = Slots.none(1).closed(max, Set.of(1L));
        assertEquals(new Slots(1, 0, new TreeMap<>(Map.of(2L, max))), butTheFirst);
        assertEquals(all, butTheFirst.with(1));
        var theLast = Slots.none(1).with(max);
        assertFalse(theLast.covers(max - 1));
        assertEquals(new Slots(1, 0, new TreeMap<>(Map.of(max - 1, max))), theLast.with(max - 1));
        assertEquals(all, theLast.closed(max, Set.of()));
        // Nothing is beyond the highest: no sum wraps round.
        assertEquals(all, all.with(5));
        assertEquals(all, all.with(max));
        assertEquals(all, all.closed(max, Set.of(5L)));
        // Runs that begin inside one that reaches the highest slot join it.
        var fromThree = new Slots(1, 0, new TreeMap<>(Map.of(3L, max)));
        assertEquals(new Slots(1, 0, new TreeMap<>(Map.of(2L, max))), fromThree.closed(8, Set.of(1L, 5L)));
    }

    @Test
    void noRunBeginsWithinTheSlotsDoneWithOrBelowThem() {
        // Far enough below, the distance from there to a run wraps round and looks like a gap.
        for (var first : new long[] { Long.MIN_VALUE, -1, 0, 3 }) {
            assertThrows(IllegalArgumentException.class, () -> new Slots(1, 3, new TreeMap<>(Map.of(first, 10L))),
                         "a run from " + first);
        }
    }

    @Test
    void itIsDoneWithTheSameSlotsAsAPlainSet() {
        var random = new Random(27);
        for (int stream = 0; stream < 300; stream++) {
            var slots = Slots.none(1);
            var done = new TreeSet<Long>();
            for (int step = 0; step < 30; step++) {
                var what = "stream " + stream + ", step " + step + ": ";
                if (random.nextInt(3) > 0) {
                    var slot = (long) random.nextInt(1, 40);
                    slots = slots.with(slot);
                    done.add(slot);
                } else {
                    var given = (long) random.nextInt(40);
                    var owed = new TreeSet<Long>();
                    for (int i = random.nextInt(12); i > 0; i--) {
                        owed.add((long) random.nextInt(1, 45));
                    }
                    slots = slots.closed(given, owed);
                    for (var slot = 1L; slot <= given; slot++) {
                        if (!owed.contains(slot)) {
                            done.add(slot);
                        }
                    }
                }
                for (var slot = 1L; slot <= 45; slot++) {
                    assertEquals(done.contains(slot), slots.covers(slot), what + slot + " of " + slots);
                }
                assertEquals(done.isEmpty(), slots.isEmpty(), what + slots);
            }
        }
    }
}
