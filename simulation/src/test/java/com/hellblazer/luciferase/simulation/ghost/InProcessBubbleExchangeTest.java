/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RDR-024 step 3b (Luciferase-rfxk9.7): the in-process exchange delivers each message to the addressed bubble only. */
@Timeout(60)
class InProcessBubbleExchangeTest {

    private static TetreeKey<?> leaf(int type) {
        return new Tet(0, 0, 0, (byte) 12, (byte) type).tmIndex();
    }

    private static Advert advert(TetreeKey<?> from, long tick) {
        return new Advert(from, EntityBox.of(new Point3f(), new Point3f(1, 1, 1)), 42f, 0.0, tick);
    }

    @Test
    void aMessageReachesTheAddressedBubbleAndNoOther() {
        var exchange = new InProcessBubbleExchange();
        var advert = advert(leaf(0), 1);
        var batch = new GhostBatch(leaf(0), 1, List.of());
        exchange.send(leaf(1), advert);
        exchange.send(leaf(2), batch);

        assertEquals(List.of(advert), exchange.adverts(leaf(1)));
        assertEquals(List.of(), exchange.adverts(leaf(2)), "an advert addressed to the first is not in the second's box");
        assertEquals(List.of(), exchange.adverts(leaf(0)), "nor in the sender's");
        assertEquals(List.of(batch), exchange.batches(leaf(2)));
        assertEquals(List.of(), exchange.batches(leaf(1)), "a batch is not an advert and goes to its own box");
    }

    @Test
    void clearEmptiesEveryMailbox() {
        var exchange = new InProcessBubbleExchange();
        exchange.send(leaf(1), advert(leaf(0), 1));
        exchange.send(leaf(1), new GhostBatch(leaf(0), 1, List.of()));
        exchange.clear();
        assertEquals(List.of(), exchange.adverts(leaf(1)));
        assertEquals(List.of(), exchange.batches(leaf(1)));
    }

    @Test
    void aReadReturnsACopyAndKeepsTheMailbox() {
        var exchange = new InProcessBubbleExchange();
        exchange.send(leaf(1), advert(leaf(0), 1));
        exchange.adverts(leaf(1)).clear();
        assertEquals(1, exchange.adverts(leaf(1)).size());
    }

    @Test
    void theDeliveryShuffleReordersWithoutAddingOrLosingAnything() {
        var exchange = new InProcessBubbleExchange();
        for (int s = 0; s < 6; s++) {
            exchange.send(leaf(0), advert(leaf(s), s));
        }
        var plain = exchange.adverts(leaf(0));
        exchange.setDeliveryShuffle(new Random(11));
        boolean reordered = false;
        for (int i = 0; i < 5; i++) {
            var shuffled = exchange.adverts(leaf(0));
            assertEquals(new HashSet<>(plain), new HashSet<>(shuffled));
            reordered |= !plain.equals(shuffled);
        }
        assertTrue(reordered, "the shuffle changes the order");
        exchange.setDeliveryShuffle(null);
        assertEquals(plain, exchange.adverts(leaf(0)), "null restores arrival order");
        assertNotEquals(0, plain.size());
    }
}
