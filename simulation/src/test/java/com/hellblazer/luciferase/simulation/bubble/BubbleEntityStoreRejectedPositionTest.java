/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.entity.StringEntityIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A position the spatial index rejects must leave the store as it was (Luciferase-bh09s).
 * <p>
 * {@link BubbleEntityStore#updateEntityPosition} used to remove the entity from the Tetree and then insert it at the
 * new position. The Tetree refuses a negative position, so a rejected move left the entity out of the index while the
 * id maps still held it. NaN and infinity passed every check and reached the bounds tracker. Each test names one way a
 * position can be refused and asserts that the index, the id maps, the listeners and the bounds all still describe the
 * entity at its old position.
 */
@Timeout(60)
class BubbleEntityStoreRejectedPositionTest {

    private static final Point3f HOME = new Point3f(100f, 200f, 300f);
    /** Past the end of the index's domain, so a move here is filed at once. A move inside the domain waits for a search. */
    private static final Point3f OUTSIDE = new Point3f(2.5e6f, 5f, 5f);

    private static BubbleEntityStore newStore() {
        return new BubbleEntityStore((byte) 10, new RealTimeController(UUID.randomUUID(), "rejected-position", 100));
    }

    private static void assertStillAtHome(BubbleEntityStore store, String id) {
        assertTrue(store.hasEntity(id), "the id map must still hold the entity");
        assertEquals(1, store.entityCount(), "the spatial index must still hold the entity");
        var records = store.getAllEntityRecords();
        assertEquals(1, records.size(), "an entity both in the id map and in the index shows in the records");
        assertEquals(HOME, records.get(0).position());
        var found = store.kNearestNeighbors(HOME, 1);
        assertEquals(1, found.size(), "a query through the spatial index must still find the entity");
        assertEquals(id, found.get(0).id());
    }

    @Test
    void rejectedMoveToNegativePositionLeavesEntityInIndex() {
        var store = newStore();
        store.addEntity("e1", HOME, "content");

        assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", new Point3f(-1f, 5f, 5f)));

        assertStillAtHome(store, "e1");
    }

    @Test
    void rejectedMoveKeepsVelocityTypeAndSensingRadius() {
        var store = newStore();
        var velocity = new Vector3f(1f, 2f, 3f);
        store.putRecord(new BubbleEntityStore.BubbleEntityRecord("e1", HOME, "content", 7L, velocity,
                                                                 com.hellblazer.luciferase.simulation.entity.EntityType.PREY,
                                                                 4.5f));

        assertThrows(IllegalArgumentException.class,
                     () -> store.updateEntityPosition("e1", new Point3f(5f, -5f, 5f), new Vector3f(9f, 9f, 9f)));

        var record = store.getAllEntityRecords().get(0);
        assertEquals(HOME, record.position());
        assertEquals(velocity, record.velocity(), "a rejected move must not change the velocity");
        assertEquals(com.hellblazer.luciferase.simulation.entity.EntityType.PREY, record.type());
        assertEquals(4.5f, record.sensingRadius());
        assertEquals(7L, record.addedBucket());
    }

    @Test
    void nanMoveIsRejectedAndLeavesEntityInIndex() {
        var store = newStore();
        store.addEntity("e1", HOME, "content");

        assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", new Point3f(Float.NaN, 5f, 5f)));
        assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", new Point3f(5f, 5f, Float.NaN)));

        assertStillAtHome(store, "e1");
    }

    @Test
    void infiniteMoveIsRejectedAndLeavesEntityInIndex() {
        var store = newStore();
        store.addEntity("e1", HOME, "content");

        assertThrows(IllegalArgumentException.class,
                     () -> store.updateEntityPosition("e1", new Point3f(Float.POSITIVE_INFINITY, 5f, 5f)));
        assertThrows(IllegalArgumentException.class,
                     () -> store.updateEntityPosition("e1", new Point3f(5f, Float.NEGATIVE_INFINITY, 5f)));

        assertStillAtHome(store, "e1");
    }

    @Test
    void moveBeyondTheIndexRangeIsRolledBack() {
        // A position past the Tetree's coordinate range is not caught by the up-front check (it is finite and
        // non-negative); the index refuses it, and the entity must be put back where it was.
        var store = newStore();
        store.addEntity("e1", HOME, "content");

        assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", new Point3f(2.5e6f, 5f, 5f)));

        assertStillAtHome(store, "e1");
    }

    @Test
    void addBeyondTheIndexRangeRegistersNothing() {
        // The up-front check lets this through and the index refuses it: neither the index nor the id maps may keep it.
        var store = newStore();

        assertThrows(IllegalArgumentException.class, () -> store.addEntity("e1", new Point3f(2.5e6f, 5f, 5f), "content"));

        assertFalse(store.hasEntity("e1"), "a refused add leaves no id behind");
        assertEquals(0, store.entityCount(), "and nothing in the index");
        assertTrue(store.getAllEntityRecords().isEmpty());
    }

    @Test
    void refusedAddOfAHeldIdLeavesTheHeldEntityAsItWas() {
        // addEntity does not refuse a held id; when the index refuses the new position it must not take the held
        // entity out with it (the index keys an entity by id, so discarding "the refused one" discards that one).
        var store = newStore();
        var velocity = new Vector3f(1f, 2f, 3f);
        store.putRecord(new BubbleEntityStore.BubbleEntityRecord("e1", HOME, "content", 7L, velocity,
                                                                 com.hellblazer.luciferase.simulation.entity.EntityType.PREY,
                                                                 4.5f));

        assertThrows(IllegalArgumentException.class, () -> store.addEntity("e1", new Point3f(2.5e6f, 5f, 5f), "other"));
        assertStillAtHome(store, "e1");
        assertThrows(IllegalArgumentException.class, () -> store.addEntity("e1", new Point3f(-1f, 5f, 5f), "other"));
        assertStillAtHome(store, "e1");

        var record = store.getAllEntityRecords().get(0);
        assertEquals("content", record.content());
        assertEquals(7L, record.addedBucket());
        assertEquals(velocity, record.velocity());
        assertEquals(com.hellblazer.luciferase.simulation.entity.EntityType.PREY, record.type());
        assertEquals(4.5f, record.sensingRadius());
    }

    /**
     * An index that takes inserts until told to refuse them all (the second insert of a refused move, the restore);
     * it can leave a record behind when it refuses ({@code partial}), or run a hook at the first refused insert, when
     * the entity is out of the index ({@code atFirstRefusal}).
     */
    private static final class RefusingIndex extends Tetree<StringEntityID, BubbleEntityStore.BubbleEntityData> {
        private volatile boolean refuse;
        private volatile boolean partial;
        private volatile Runnable atFirstRefusal;
        private volatile boolean failDiscard;       // after a refusal, removeEntity fails too
        private volatile boolean removeFails;

        RefusingIndex() {
            super(new StringEntityIDGenerator(), 10, (byte) 10);
        }

        @Override
        public boolean removeEntity(StringEntityID entityId) {
            if (removeFails) {
                throw new IllegalStateException("index refuses removal of " + entityId);
            }
            return super.removeEntity(entityId);
        }

        @Override
        public void insert(StringEntityID entityId, Point3f position, byte level,
                           BubbleEntityStore.BubbleEntityData content) {
            var hook = atFirstRefusal;
            if (hook != null) {
                atFirstRefusal = null;
                hook.run();
                throw new IllegalArgumentException("index refuses the new position of " + entityId);
            }
            if (refuse) {
                removeFails = failDiscard;
                if (partial) {
                    super.insert(entityId, position, level, content);   // registered, then refused
                }
                throw new IllegalStateException("index refuses insert of " + entityId);
            }
            super.insert(entityId, position, level, content);
        }
    }

    private static final class Events implements EntityChangeListener {
        final ArrayList<String> events = new ArrayList<>();

        @Override
        public void onEntityAdded(String entityId, Point3f position) {
            events.add("added " + entityId);
        }

        @Override
        public void onEntityRemoved(String entityId) {
            events.add("removed " + entityId);
        }

        @Override
        public void onEntityMoved(String entityId, Point3f oldPosition, Point3f newPosition) {
            events.add("moved " + entityId);
        }
    }

    private static void assertGoneAndTold(BubbleEntityStore store, Events listener, RuntimeException thrown,
                                          String refusalMessage) {
        assertFalse(store.hasEntity("e1"), "the id map must not hold an id the index lost");
        assertEquals(0, store.entityCount(), "the index no longer holds it");
        assertTrue(store.getAllEntityRecords().isEmpty());
        assertEquals(java.util.List.of("added e1", "removed e1"), listener.events, "the listener is told it is gone");
        assertEquals(refusalMessage, thrown.getMessage(), "the original refusal is what is thrown");
        assertEquals(1, thrown.getSuppressed().length, "with the restore failure attached");
        assertTrue(thrown.getSuppressed()[0].getMessage().startsWith("index refuses insert"));
    }

    @Test
    void aMoveWhoseRestoreFailsLeavesNoIdTheIndexLacks() {
        var index = new RefusingIndex();
        var store = new BubbleEntityStore((byte) 10, new RealTimeController(UUID.randomUUID(), "restore-fails", 100), index);
        var listener = new Events();
        store.addEntityChangeListener(listener);
        store.addEntity("e1", HOME, "content");
        index.refuse = true;

        // The index refuses the new position, and then the old one, which it has no reason to refuse
        var thrown = assertThrows(IllegalStateException.class, () -> store.updateEntityPosition("e1", OUTSIDE));

        assertGoneAndTold(store, listener, thrown, "index refuses insert of " + new StringEntityID("e1"));
    }

    @Test
    void anAddOfAHeldIdWhoseRestoreFailsLeavesNoIdTheIndexLacks() {
        var index = new RefusingIndex();
        var store = new BubbleEntityStore((byte) 10, new RealTimeController(UUID.randomUUID(), "restore-fails", 100), index);
        var listener = new Events();
        store.addEntityChangeListener(listener);
        store.addEntity("e1", HOME, "content");
        index.refuse = true;

        var thrown = assertThrows(IllegalStateException.class, () -> store.addEntity("e1", new Point3f(5f, 5f, 5f), "other"));

        assertGoneAndTold(store, listener, thrown, "index refuses insert of " + new StringEntityID("e1"));
    }

    /** If the index cannot take the record out either, the ERROR says so once; the id is gone from the maps. */
    @Test
    void anIndexThatKeepsTheRecordIsLoggedOnceAtError() {
        var ctx = (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        var logger = ctx.getLogger(BubbleEntityStore.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.setContext(ctx);
        appender.start();
        logger.addAppender(appender);
        try {
            var index = new RefusingIndex();
            var store = new BubbleEntityStore((byte) 10, new RealTimeController(UUID.randomUUID(), "stuck-record", 100), index);
            var longId = "e-" + "x".repeat(200);
            store.addEntity(longId, HOME, "content");
            index.refuse = true;
            index.failDiscard = true;

            var thrown = assertThrows(IllegalStateException.class, () -> store.updateEntityPosition(longId, OUTSIDE));

            assertFalse(store.hasEntity(longId));
            assertTrue(thrown.getSuppressed().length >= 2, "the restore failure and the removal failure are attached");
            var stuck = appender.list.stream()
                                .filter(e -> e.getFormattedMessage().contains("could not remove its record")).toList();
            assertEquals(1, stuck.size(), "logged once");
            assertEquals(ch.qos.logback.classic.Level.ERROR, stuck.get(0).getLevel());
            assertTrue(stuck.get(0).getFormattedMessage().length() < 200, "the id is bounded: " + stuck.get(0).getFormattedMessage());
        } finally {
            logger.detachAppender(appender);
        }
    }

    /** A refused restore may leave a record in the index; the store takes it out, so the index and the maps agree. */
    @Test
    void aRestoreThatLeavesARecordBehindIsCleanedOut() {
        var index = new RefusingIndex();
        var store = new BubbleEntityStore((byte) 10, new RealTimeController(UUID.randomUUID(), "restore-partial", 100), index);
        store.addEntity("e1", HOME, "content");
        index.refuse = true;
        index.partial = true;

        // The Tetree itself refuses the new position; the restore is the insert that files the entity and then refuses it
        var thrown = assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", OUTSIDE));

        assertEquals(1, thrown.getSuppressed().length);
        assertFalse(store.hasEntity("e1"));
        assertEquals(0, store.entityCount(), "no record left in the index for an id the store dropped");
        assertTrue(store.kNearestNeighbors(HOME, 5).isEmpty());
    }

    /**
     * A refused move takes the entity out of the index and puts it back. A reader that does not take the store's
     * lock can run between the two and miss the entity. The hook runs one reader per read (kNearestNeighbors,
     * queryRange, entityCount), each on its own thread, at that moment, with the entity out of the index. Each must
     * park on the lock the move holds, and after the move each sees the entity. A read that skips the lock finishes
     * inside the hook having seen no entity, so each of the three reads is held to the lock on its own.
     */
    @Test
    void aReaderNeverSeesTheEntityAbsentDuringARefusedMove() throws Exception {
        var index = new RefusingIndex();
        var store = new BubbleEntityStore((byte) 10, new RealTimeController(UUID.randomUUID(), "reader", 100), index);
        store.addEntity("e1", HOME, "content");
        var seen = new java.util.concurrent.atomic.AtomicIntegerArray(new int[]{-1, -1, -1});
        var readers = new Thread[]{
            new Thread(() -> seen.set(0, store.kNearestNeighbors(HOME, 1).size()), "reader-knn"),
            new Thread(() -> seen.set(1, store.queryRange(HOME, 10f).size()), "reader-range"),
            new Thread(() -> seen.set(2, store.entityCount()), "reader-count")
        };
        index.atFirstRefusal = () -> {
            for (var reader : readers) {
                reader.start();
                // Either the reader finishes (it did not wait for the lock: the entity is out of the index and it saw
                // none) or it parks on the lock held by the move
                var deadline = System.nanoTime() + 10_000_000_000L;
                while (reader.getState() != Thread.State.WAITING && reader.isAlive() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
            }
        };

        assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", OUTSIDE));
        for (var reader : readers) {
            reader.join(10_000);
            assertFalse(reader.isAlive(), reader.getName());
        }

        assertEquals(1, seen.get(0), "kNearestNeighbors found the entity");
        assertEquals(1, seen.get(1), "queryRange found the entity");
        assertEquals(1, seen.get(2), "entityCount counted the entity");
        assertStillAtHome(store, "e1");
    }

    @Test
    void rejectedMoveNotifiesNoListener() {
        var store = newStore();
        store.addEntity("e1", HOME, "content");
        var events = new ArrayList<String>();
        store.addEntityChangeListener(new EntityChangeListener() {
            @Override
            public void onEntityAdded(String entityId, Point3f position) {
                events.add("added " + entityId);
            }

            @Override
            public void onEntityRemoved(String entityId) {
                events.add("removed " + entityId);
            }

            @Override
            public void onEntityMoved(String entityId, Point3f oldPosition, Point3f newPosition) {
                events.add("moved " + entityId);
            }
        });

        assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", new Point3f(-1f, 5f, 5f)));
        assertThrows(IllegalArgumentException.class, () -> store.updateEntityPosition("e1", new Point3f(Float.NaN, 5f, 5f)));

        assertEquals(java.util.List.of(), events, "a refused move changes nothing, so nobody is told");
    }

    @Test
    void acceptedMoveStillWorks() {
        var store = newStore();
        store.addEntity("e1", HOME, "content");

        store.updateEntityPosition("e1", new Point3f(150f, 250f, 350f));

        assertEquals(new Point3f(150f, 250f, 350f), store.getAllEntityRecords().get(0).position());
        assertEquals(1, store.entityCount());
    }

    @Test
    void rejectedAddRegistersNothing() {
        var store = newStore();

        assertThrows(IllegalArgumentException.class, () -> store.addEntity("neg", new Point3f(-1f, 1f, 1f), "c"));
        assertThrows(IllegalArgumentException.class, () -> store.addEntity("nan", new Point3f(Float.NaN, 1f, 1f), "c"));
        assertThrows(IllegalArgumentException.class,
                     () -> store.addEntity("inf", new Point3f(1f, Float.POSITIVE_INFINITY, 1f), "c"));

        assertEquals(0, store.entityCount());
        assertTrue(store.getEntities().isEmpty(), "a refused add must leave no id in the maps");
        assertFalse(store.hasEntity("neg"));
        assertFalse(store.hasEntity("nan"));
        assertFalse(store.hasEntity("inf"));
        // The id is free: a valid add under the same id works.
        store.addEntity("neg", HOME, "c");
        assertEquals(1, store.entityCount());
    }

    @Test
    void rejectedPutRecordRegistersNothing() {
        var store = newStore();
        var record = new BubbleEntityStore.BubbleEntityRecord("r1", new Point3f(-3f, 1f, 1f), "c", 0L);

        assertThrows(IllegalArgumentException.class, () -> store.putRecord(record));

        assertFalse(store.hasEntity("r1"));
        assertEquals(0, store.entityCount());
    }

    @Test
    void enhancedBubbleBoundsIgnoreARejectedMove() {
        try (var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10)) {
            bubble.addEntity("e1", HOME, "content");
            var before = bubble.bounds();

            assertThrows(IllegalArgumentException.class,
                         () -> bubble.updateEntityPosition("e1", new Point3f(Float.NaN, 5f, 5f)));
            assertThrows(IllegalArgumentException.class, () -> bubble.updateEntityPosition("e1", new Point3f(-1f, 5f, 5f)));

            assertEquals(before, bubble.bounds(), "a rejected move must not reach the bounds tracker");
            assertTrue(bubble.bounds().contains(HOME));
            var centroid = bubble.centroid();
            assertEquals(HOME.x, centroid.x, 1e-3);
            assertEquals(HOME.y, centroid.y, 1e-3);
            assertEquals(HOME.z, centroid.z, 1e-3);
        }
    }
}
