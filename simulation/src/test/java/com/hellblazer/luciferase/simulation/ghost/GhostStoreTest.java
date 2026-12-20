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
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RDR-024 step 3b (Luciferase-rfxk9.7): the per-sender ghost store, and the messages it stores. */
@Timeout(60)
class GhostStoreTest {

    private static final TetreeKey<?> A = new Tet(0, 0, 0, (byte) 12, (byte) 0).tmIndex();
    private static final TetreeKey<?> B = new Tet(0, 0, 0, (byte) 12, (byte) 1).tmIndex();

    private static GhostRecord ghost(String id, float x) {
        return new GhostRecord(id, new Point3f(x, 1, 2), new Vector3f(0, 1, 0), EntityType.PREY);
    }

    private static GhostBatch batch(TetreeKey<?> from, long tick, GhostRecord... ghosts) {
        return new GhostBatch(from, tick, List.of(ghosts));
    }

    @Test
    void aBatchReplacesEverythingHeldFromItsSender() {
        var store = new GhostStore();
        store.accept(batch(A, 1, ghost("x", 1), ghost("y", 2)));
        store.accept(batch(B, 1, ghost("z", 3)));
        assertEquals(3, store.size());

        store.accept(batch(A, 2, ghost("y", 5)));
        assertEquals(Set.of("y", "z"), store.ids(), "x was not in the second batch from A and is gone; B's z is untouched");
        assertEquals(5f, store.from(A).get(0).position().x);

        store.accept(batch(A, 3));
        assertEquals(Set.of("z"), store.ids(), "an empty batch replaces everything from its sender");
        assertEquals(Set.of(A, B), store.senders());
    }

    @Test
    void theOrderBatchesArriveInDoesNotChangeWhatIsHeld() {
        var batches = new ArrayList<GhostBatch>();
        for (int s = 0; s < 6; s++) {
            var key = new Tet(0, 0, 0, (byte) 12, (byte) s).tmIndex();
            batches.add(batch(key, 4, ghost("a" + s, s), ghost("b" + s, s + 0.5f), ghost("c" + (s % 2), s)));
        }
        var reference = new GhostStore();
        batches.forEach(reference::accept);
        for (long seed = 0; seed < 10; seed++) {
            var shuffled = new ArrayList<>(batches);
            Collections.shuffle(shuffled, new Random(seed));
            var store = new GhostStore();
            shuffled.forEach(store::accept);
            assertEquals(reference.records(), store.records(), "seed " + seed);
        }
    }

    @Test
    void acceptLeavesOutTheGhostsOfIdsTheReceiverOwnsAndSaysHowManyAndStillReplacesTheSender() {
        var store = new GhostStore();
        store.accept(batch(A, 1, ghost("old", 0)));
        int skipped = store.accept(batch(A, 2, ghost("x", 1), ghost("y", 2), ghost("z", 3)), Set.of("x", "z")::contains);
        assertEquals(2, skipped);
        assertEquals(Set.of("y"), store.ids(), "x and z are owned and left out; the earlier batch from A is replaced");
        assertEquals(0, store.accept(batch(B, 2, ghost("q", 1)), id -> false));
        assertEquals(Set.of("y", "q"), store.ids());
    }

    @Test
    void purgeDropsAnIdFromEverySender() {
        var store = new GhostStore();
        store.accept(batch(A, 1, ghost("x", 1), ghost("y", 2)));
        store.accept(batch(B, 1, ghost("x", 3)));
        assertEquals(2, store.purge("x"));
        assertFalse(store.holds("x"));
        assertTrue(store.holds("y"));
        assertEquals(0, store.purge("x"), "nothing left to drop");
    }

    @Test
    void clearDiscardsEverything() {
        var store = new GhostStore();
        store.accept(batch(A, 1, ghost("x", 1)));
        store.clear();
        assertEquals(0, store.size());
        assertEquals(Set.of(), store.senders());
    }

    /** Nothing caps the count and nothing expires: a batch from a tick long gone is held until the next clear. */
    @Test
    void thereIsNoCapAndNoExpiry() {
        var store = new GhostStore();
        var ghosts = new ArrayList<GhostRecord>();
        for (int i = 0; i < 20_000; i++) {
            ghosts.add(ghost("g" + i, i));
        }
        store.accept(new GhostBatch(A, 1L, ghosts));
        store.accept(new GhostBatch(B, Long.MIN_VALUE, ghosts.subList(0, 10)));
        assertEquals(20_010, store.size());
        assertTrue(store.holds("g19999"));
        assertEquals(10, store.from(B).size(), "a batch stamped with an ancient tick is held as any other");
    }

    @Test
    void recordsAreInIdOrderAndAnIdFromTwoSendersListsTheLowerKeyFirst() {
        var store = new GhostStore();
        store.accept(batch(B, 1, ghost("x", 9), ghost("a", 8)));
        store.accept(batch(A, 1, ghost("x", 7)));
        var records = store.records();
        assertEquals(List.of("a", "x", "x"), records.stream().map(GhostRecord::id).toList());
        assertEquals(List.of(8f, 7f, 9f), records.stream().map(r -> r.position().x).toList(), "x from A (the lower key) is first");
    }

    @Test
    void messagesRefuseWhatCannotBeSent() {
        assertThrows(IllegalArgumentException.class,
                     () -> new GhostRecord("x", new Point3f(Float.NaN, 0, 0), new Vector3f(), EntityType.PREY));
        assertThrows(IllegalArgumentException.class,
                     () -> new GhostRecord("x", new Point3f(), new Vector3f(0, Float.POSITIVE_INFINITY, 0), EntityType.PREY));
        assertThrows(IllegalArgumentException.class, () -> new Advert(A, EntityBox.EMPTY, 1f, 0.0, 1L));
        var box = EntityBox.of(new Point3f(), new Point3f(1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Advert(A, box, -1f, 0.0, 1L));
        assertThrows(IllegalArgumentException.class, () -> new Advert(A, box, 1f, -0.5, 1L));
        assertThrows(IllegalArgumentException.class, () -> new Advert(A, box, Float.NaN, 0.0, 1L));
    }

    @Test
    void aGhostRecordCopiesItsVectorsInAndOut() {
        var p = new Point3f(1, 2, 3);
        var record = new GhostRecord("x", p, new Vector3f(), EntityType.PREDATOR);
        p.x = 99;
        record.position().x = 77;
        assertEquals(1f, record.position().x);
        var list = new ArrayList<>(List.of(record));
        var batch = new GhostBatch(A, 1L, list);
        list.clear();
        assertEquals(1, batch.ghosts().size(), "the batch holds its own copy of the list");
        assertThrows(UnsupportedOperationException.class, () -> batch.ghosts().clear());
    }
}
