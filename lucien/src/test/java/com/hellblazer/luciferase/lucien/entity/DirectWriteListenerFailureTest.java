// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Listeners that throw during a write made directly through an {@link EntityManager}, where no index holds back what
 * the change listeners throw.
 */
@Timeout(60)
class DirectWriteListenerFailureTest {

    private static final LongEntityID FIRST  = new LongEntityID(1);
    private static final LongEntityID SECOND = new LongEntityID(2);
    private static final Point3f      AT     = new Point3f(100, 100, 100);
    private static final MortonKey    ONE    = new MortonKey(1L, (byte) 3);
    private static final MortonKey    TWO    = new MortonKey(2L, (byte) 3);

    /** Two entities, the first with a location. */
    private static EntityManager<MortonKey, LongEntityID, String> manager() {
        var manager = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        manager.createOrUpdateEntity(FIRST, "first", AT, null);
        manager.createOrUpdateEntity(SECOND, "second", AT, null);
        manager.addEntityLocation(FIRST, ONE);
        return manager;
    }

    @Test
    void removingNoEntityAtAllTellsNobodyAndKeepsThemAll() {
        var manager = manager();
        var told = new ArrayList<LongEntityID>();
        manager.addChangeListener(told::add);
        var count = manager.modificationCount();

        assertThrows(NullPointerException.class, () -> manager.removeEntity(null));

        assertTrue(told.isEmpty(), "told " + told);
        assertEquals(count, manager.modificationCount());
        assertEquals(2, manager.getEntityCount());
    }

    /** The writes that tell a listener before they tell the change listeners. */
    private enum Write {
        BOUNDS, ADD_LOCATION, REMOVE_LOCATION, CLEAR_LOCATIONS, REMOVE_ENTITY, CLEAR
    }

    private static void make(Write write, EntityManager<MortonKey, LongEntityID, String> manager) {
        switch (write) {
            case BOUNDS -> manager.setEntityBounds(FIRST, new EntityBounds(AT, 10f));
            case ADD_LOCATION -> manager.addEntityLocation(FIRST, TWO);
            case REMOVE_LOCATION -> manager.removeEntityLocation(FIRST, ONE);
            case CLEAR_LOCATIONS -> manager.clearEntityLocations(FIRST);
            case REMOVE_ENTITY -> manager.removeEntity(FIRST);
            case CLEAR -> manager.clear();
        }
    }

    /** Have the listener that {@code write} tells before the change listeners throw {@code thrown}. */
    private static void failFirst(Write write, EntityManager<MortonKey, LongEntityID, String> manager,
                                  RuntimeException thrown) {
        switch (write) {
            case BOUNDS -> manager.addBoundsListener(id -> {
                throw thrown;
            });
            case ADD_LOCATION -> manager.addRecordedLocationListener((id, key) -> {
                throw thrown;
            });
            default -> manager.addForgottenLocationListener((id, key) -> {
                throw thrown;
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void theFirstFailureIsThrownAndTheChangeListenersIsSuppressedInIt(Write write) {
        var manager = manager();
        var first = new IllegalStateException("first");
        var second = new IllegalStateException("second");
        failFirst(write, manager, first);
        manager.addChangeListener(id -> {
            throw second;
        });
        var count = manager.modificationCount();

        var thrown = assertThrows(IllegalStateException.class, () -> make(write, manager));

        assertSame(first, thrown);
        assertArrayEquals(new Throwable[] { second }, thrown.getSuppressed());
        assertTrue(manager.modificationCount() > count, "the change is counted");
    }

    /** A throwable cannot be suppressed in itself. */
    @Test
    void oneFailureThrownByBothListenersIsThrownAsItIs() {
        var manager = manager();
        var same = new IllegalStateException("both");
        failFirst(Write.BOUNDS, manager, same);
        manager.addChangeListener(id -> {
            throw same;
        });

        var thrown = assertThrows(IllegalStateException.class, () -> make(Write.BOUNDS, manager));

        assertSame(same, thrown);
        assertEquals(0, thrown.getSuppressed().length);
    }

    @Test
    void aRestoreIsFinishedThoughARecordedLocationListenerThrows() {
        var manager = manager();
        manager.addEntityLocation(FIRST, TWO);
        manager.markAwayFromNodes(FIRST);
        var records = manager.recordsOf(FIRST);
        manager.clearEntityLocations(FIRST);
        manager.moveWithNodes(FIRST, new Point3f(500, 500, 500), false); // no longer away
        var told = new ArrayList<LongEntityID>();
        manager.addRecordedLocationListener((id, key) -> {
            throw new IllegalStateException("forced");
        });
        manager.addChangeListener(told::add);
        var count = manager.modificationCount();

        manager.restoreEntity(FIRST, records);

        assertEquals(records, manager.recordsOf(FIRST));
        assertEquals(Set.of(ONE, TWO), manager.getEntityLocations(FIRST));
        assertTrue(manager.modificationCount() > count, "the change is counted");
        assertEquals(List.of(FIRST), told);
    }
}
