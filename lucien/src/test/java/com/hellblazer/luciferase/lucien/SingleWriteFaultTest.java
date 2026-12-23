// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write of one entity that throws, for a change listener or for a box the index rejects, leaves the index as it was
 * or with the write made, never in between: every entity is found where it is, and removing everything leaves no node
 * listing anything (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SingleWriteFaultTest {

    private static final byte          LEVEL = IndexKind.LEVEL;
    private static final LongEntityID  FRESH = new LongEntityID(99);
    private static final Point3f       FAR   = new Point3f(300_000, 1_000, 1_000);
    private static final List<Point3f> HELD  = List.of(new Point3f(10, 10, 10), new Point3f(1_500, 10, 10),
                                                       new Point3f(10, 1_500, 10));

    enum Write { INSERT_NEW, INSERT_HELD_SAME, INSERT_HELD_MOVED, INSERT_SPANNING, INSERT_HELD_SPANNING, UPDATE, REMOVE }

    private record State(Point3f position, EntityBounds bounds) {
    }

    private static final class Fixture<K extends SpatialKey<K>> {
        private final AbstractSpatialIndex<K, LongEntityID, String> index;
        private final List<LongEntityID>                            held = new ArrayList<>();
        private       int                                           countdown;
        private       boolean                                       fired;

        @SuppressWarnings("unchecked")
        private Fixture(IndexKind kind) {
            index = (AbstractSpatialIndex<K, LongEntityID, String>) kind.create(new SequentialLongIDGenerator(),
                                                                                () -> {
                                                                                });
            HELD.forEach(p -> held.add(index.insert(p, LEVEL, "held")));
            index.getEntityManager().addChangeListener(id -> {
                if (countdown > 0 && --countdown == 0) {
                    fired = true;
                    throw new IllegalStateException("forced");
                }
            });
        }

        private void write(Write write) {
            // the third held entity: inserting under its id again splits the node the three are in
            var id = held.get(2);
            switch (write) {
                case INSERT_NEW -> index.insert(FRESH, new Point3f(20, 20, 20), LEVEL, "new");
                case INSERT_HELD_SAME -> index.insert(id, HELD.get(2), LEVEL, "held");
                case INSERT_HELD_MOVED -> index.insert(id, FAR, LEVEL, "held");
                case INSERT_SPANNING -> index.insert(FRESH, new Point3f(3_000, 3_000, 3_000), LEVEL, "new",
                                                     new EntityBounds(new Point3f(3_000, 3_000, 3_000), 2_500f));
                case INSERT_HELD_SPANNING -> index.insert(id, new Point3f(3_000, 3_000, 3_000), LEVEL, "held",
                                                          new EntityBounds(new Point3f(3_000, 3_000, 3_000), 2_500f));
                case UPDATE -> index.updateEntity(id, FAR, LEVEL);
                case REMOVE -> index.removeEntity(id);
            }
        }

        private Map<LongEntityID, State> state() {
            var state = new TreeMap<LongEntityID, State>();
            var manager = index.getEntityManager();
            manager.getAllEntityIds()
                   .forEach(id -> state.put(id, new State(manager.getEntityPosition(id), manager.getEntityBounds(id))));
            return state;
        }

        private void assertSound(String message) {
            try {
                IndexKind.assertFiled(index);
            } catch (AssertionError e) {
                throw new AssertionError(message + ": " + e.getMessage(), e);
            }
            var manager = index.getEntityManager();
            manager.getAllEntityIds().forEach(id -> assertTrue(
            index.kNearestNeighbors(manager.getEntityPosition(id), 10, 1f).contains(id), message + ": finds " + id));
        }
    }

    static Stream<Arguments> kindsAndWrites() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> Stream.of(Write.values()).map(write -> Arguments.of(kind, write)));
    }

    @ParameterizedTest
    @MethodSource("kindsAndWrites")
    void aWriteFailedByAListenerLeavesTheIndexBeforeOrAfterIt(IndexKind kind, Write write) {
        var unchanged = new Fixture<>(kind);
        var before = unchanged.state();
        unchanged.write(write);
        var after = unchanged.state();
        unchanged.assertSound("without a fault");

        var faults = 0;
        for (var at = 1; at <= 60; at++) {
            var fixture = new Fixture<>(kind);
            fixture.countdown = at;
            try {
                fixture.write(write);
            } catch (IllegalStateException forced) {
                assertEquals("forced", forced.getMessage());
            }
            if (!fixture.fired) {
                break;
            }
            faults++;
            fixture.countdown = 0;
            var message = "listener failing at its call " + at;
            var state = fixture.state();
            assertTrue(state.equals(before) || state.equals(after), message + ": " + state);
            fixture.assertSound(message);
            IndexKind.assertRemovable(fixture.index);
        }
        assertTrue(faults > 0, "the write tells the listeners something");
    }

    /** A new id whose insert fails is not stored: there is nothing half written for a caller to clean up. */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void anInsertOfANewIdThatThrowsStoresNothing(IndexKind kind) {
        for (var write : List.of(Write.INSERT_NEW, Write.INSERT_SPANNING)) {
            var fixture = new Fixture<>(kind);
            var before = fixture.state();
            fixture.countdown = 1;
            assertThrows(IllegalStateException.class, () -> fixture.write(write));
            assertEquals(before, fixture.state(), write.name());
        }
    }

    /**
     * A box that crosses the domain's edge is rejected by some indexes once the entity is filed. Whether an index takes
     * it or refuses it, it is found afterwards and nothing of a refused one stays.
     */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aBoxTheIndexRejectsStoresNothing(IndexKind kind) {
        var p = new Point3f(1_862.6f, 188.4f, 548.9f);
        var box = new EntityBounds(p, 2_500f);
        List<Consumer<Fixture<?>>> writes = List.of(f -> f.index.insert(FRESH, p, LEVEL, "new", box),
                                                    f -> f.index.insert(f.held.get(2), p, LEVEL, "held", box),
                                                    f -> f.index.insertBatchWithSpanning(List.of(box), List.of("new"),
                                                                                         LEVEL));
        for (var write : writes) {
            var fixture = new Fixture<>(kind);
            var before = fixture.state();
            try {
                write.accept(fixture);
            } catch (IllegalArgumentException | AssertionError rejected) { // Tet asserts its coordinates
                assertEquals(before, fixture.state(), rejected.getMessage());
            }
            fixture.assertSound("a box across the edge");
            IndexKind.assertRemovable(fixture.index);
        }
    }

    /** A removal tells the listeners once no node lists the entity, whichever of them throws. */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aRemovalWhoseResetListenerThrowsHasRemoved(IndexKind kind) {
        var fixture = new Fixture<>(kind);
        var manager = fixture.index.getEntityManager();
        manager.setEntityResetListener(id -> {
            throw new IllegalStateException("reset");
        });

        var thrown = assertThrows(IllegalStateException.class, () -> fixture.index.removeEntity(fixture.held.get(2)));

        assertEquals("reset", thrown.getMessage());
        assertEquals(2, fixture.index.entityCount());
        IndexKind.assertFiled(fixture.index);
        var removed = fixture.index.removeBatchParallel(List.of(fixture.held.get(0), fixture.held.get(1), FRESH))
                                   .join();
        assertEquals(2, removed, "both removed, though each removal threw");
        assertEquals(0, fixture.index.entityCount());
        IndexKind.assertFiled(fixture.index);
    }
}
