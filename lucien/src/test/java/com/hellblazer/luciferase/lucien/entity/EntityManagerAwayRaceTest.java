// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A direct write of a position holds no index lock, so it can come between the steps of an index move or a removal.
 * The record of entities away from their nodes has to come out right either way. The other writer is run from inside
 * the step it interrupts, which fixes the order.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class EntityManagerAwayRaceTest {

    private static final LongEntityID ID = new LongEntityID(1);

    private static final Point3f FIRST  = new Point3f(1, 1, 1);
    private static final Point3f FILED  = new Point3f(2, 2, 2);
    private static final Point3f DIRECT = new Point3f(3, 3, 3);

    /** Runs a hook once, when the entity is next looked up, or before or after its position is next written. */
    private static final class Interleaving extends ConcurrentHashMap<LongEntityID, Entity<MortonKey, String>> {
        private Runnable afterLookup;
        private Runnable beforePositionWrite;
        private Runnable afterPositionWrite;

        @Override
        public Entity<MortonKey, String> get(Object key) {
            var entity = super.get(key);
            var hook = afterLookup;
            afterLookup = null;
            if (hook != null) {
                hook.run();
            }
            return entity;
        }

        @Override
        public Entity<MortonKey, String> put(LongEntityID key, Entity<MortonKey, String> value) {
            return super.put(key, new Entity<MortonKey, String>(value.getContent(), value.getPosition()) {
                @Override
                public void setPosition(Point3f position) {
                    var before = beforePositionWrite;
                    beforePositionWrite = null;
                    if (before != null) {
                        before.run();
                    }
                    super.setPosition(position);
                    var hook = afterPositionWrite;
                    afterPositionWrite = null;
                    if (hook != null) {
                        hook.run();
                    }
                }
            });
        }
    }

    private static EntityManager<MortonKey, LongEntityID, String> manager(Interleaving storage) {
        var manager = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator(), storage);
        manager.createOrUpdateEntity(ID, "e", FIRST, null);
        return manager;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aDirectWriteDuringAnIndexWriteStaysRecorded(boolean insert) {
        var storage = new Interleaving();
        var manager = manager(storage);
        storage.afterPositionWrite = () -> manager.updateEntityPosition(ID, DIRECT);

        if (insert) {
            manager.fileEntity(ID, "e", FILED, null);
        } else {
            manager.moveWithNodes(ID, FILED, false);
        }

        assertEquals(DIRECT, manager.getEntityPosition(ID));
        assertEquals(Set.of(ID), manager.entitiesAwayFromNodes());
    }

    @Test
    void aDirectWriteThatRacesARemovalLeavesNoRecord() {
        var storage = new Interleaving();
        var manager = manager(storage);
        storage.afterLookup = () -> manager.removeEntity(ID);

        manager.updateEntityPosition(ID, DIRECT);

        assertEquals(Set.of(), manager.entitiesAwayFromNodes());
    }

    /**
     * A rewrite of the position the entity has records nothing. An index move between its read of that position and its
     * write would leave the entity unrecorded where the index did not file it.
     */
    @Test
    void anIndexMoveBesideARewriteInPlaceLeavesNoEntityUnrecordedOffItsNodes() {
        var storage = new Interleaving();
        var manager = manager(storage);
        var move = new Thread(() -> manager.moveWithNodes(ID, FILED, false));
        storage.beforePositionWrite = () -> runUntilDoneOrBlocked(move);

        manager.createOrUpdateEntity(ID, "e", FIRST, null);
        join(move);

        assertTrue(FILED.equals(manager.getEntityPosition(ID)) || manager.entitiesAwayFromNodes().contains(ID),
                   "at " + manager.getEntityPosition(ID) + ", filed at " + FILED + " and not recorded");
    }

    /** The record a rewrite makes holds from before its position is written, whatever index move runs beside it. */
    @Test
    void anIndexMoveBesideARewriteNeverDropsItsRecord() {
        var storage = new Interleaving();
        var manager = manager(storage);
        var move = new Thread(() -> manager.moveWithNodes(ID, FILED, false));
        var recordedAtTheWrite = new AtomicBoolean();
        storage.beforePositionWrite = () -> {
            runUntilDoneOrBlocked(move);
            storage.afterPositionWrite = () -> recordedAtTheWrite.set(manager.entitiesAwayFromNodes().contains(ID));
        };

        manager.createOrUpdateEntity(ID, "e", DIRECT, null);
        join(move);

        assertTrue(recordedAtTheWrite.get(), "recorded when the new position was written");
    }

    private static void runUntilDoneOrBlocked(Thread thread) {
        thread.start();
        while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED) {
            Thread.yield();
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join(TimeUnit.SECONDS.toMillis(30));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        assertFalse(thread.isAlive(), "the other writer finished");
    }
}
