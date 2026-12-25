// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.EntityDynamics;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.occlusion.DeferredMoveScene;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write of one entity that throws, for a change listener or for a failure of the index itself, such as a box it
 * rejects, leaves the index as it was or with the write made, never in between: every entity is found where it is, and
 * removing everything leaves no node listing anything (Luciferase-yzrg0). What a listener throws leaves the write made
 * ({@code EntityListenerFailureTest}); an insert that the index itself fails is undone.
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

    /** What an entity's dynamics hold. */
    private record Motion(Vector3f velocity, Vector3f acceleration, Vector3f average, int samples, Point3f latest,
                          long at) {
        private static Motion of(EntityDynamics dynamics) {
            return new Motion(dynamics.getVelocity(), dynamics.getAcceleration(), dynamics.getAverageVelocity(),
                              dynamics.getHistoryCount(), dynamics.getCurrentPosition(),
                              dynamics.getCurrentTimestamp());
        }
    }

    private static final class Fixture<K extends SpatialKey<K>> {
        private final AbstractSpatialIndex<K, LongEntityID, String> index;
        private final List<LongEntityID>                            held = new ArrayList<>();
        private       int                                           countdown;
        private       boolean                                       fired;
        // the index's own fault: at which of its looks for a split node it fails, and what to see when it does
        private       int                                           indexCountdown;
        private       boolean                                       indexFired;
        private       Runnable                                      atIndexFault = () -> {
        };

        @SuppressWarnings("unchecked")
        private Fixture(IndexKind kind) {
            index = (AbstractSpatialIndex<K, LongEntityID, String>) kind.create(new SequentialLongIDGenerator(), () -> {
            }, () -> {
                if (indexCountdown > 0 && --indexCountdown == 0) {
                    indexFired = true;
                    atIndexFault.run();
                    throw new IllegalStateException("index fault");
                }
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

        /**
         * Give the held entity that the writes write a history of moves, more than its dynamics keep, ending where it
         * started.
         */
        private EntityDynamics moveToAndFro(TestClock clock) {
            var id = held.get(2);
            var manager = index.getEntityManager();
            manager.setAutoDynamicsEnabled(true);
            manager.setClock(clock);
            var dynamics = manager.getOrCreateDynamics(id);
            for (var i = 0; i < 12; i++) {
                clock.advance(100 + 10 * i);
                index.updateEntity(id, i % 2 == 0 ? new Point3f(10 + i, 1_600, 10) : HELD.get(2), LEVEL);
            }
            return dynamics;
        }

        private BoxRecords boxRecords(LongEntityID id, Point3f far) {
            var manager = index.getEntityManager();
            var spanning = new TreeSet<String>();
            for (var key : manager.getEntityLocations(id)) {
                if (index.spatialIndex.get(key).isSpanning(id)) {
                    spanning.add(key.toString());
                }
            }
            return new BoxRecords(manager.getEntityPosition(id), manager.getEntityBounds(id), manager.getSpanLevel(id),
                                  manager.entitiesAwayFromNodes().contains(id), spanning,
                                  index.lookup(far, LEVEL).contains(id));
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

    static Stream<Arguments> kindsAndHeldInserts() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> Stream.of(Write.INSERT_HELD_SAME, Write.INSERT_HELD_MOVED,
                                                Write.INSERT_HELD_SPANNING)
                                            .map(write -> Arguments.of(kind, write)));
    }

    @ParameterizedTest
    @MethodSource("kindsAndHeldInserts")
    void anUndoneInsertOfAHeldIdTakesBackItsVelocitySample(IndexKind kind, Write write) {
        var completed = new Fixture<>(kind);
        var clock = new TestClock(1_000);
        var sampled = completed.moveToAndFro(clock);
        var unwritten = Motion.of(sampled);
        clock.advance(500);
        completed.write(write);
        assertNotEquals(unwritten, Motion.of(sampled), "a completed write is a sample");

        var sampledAtAFault = new boolean[1];
        for (var at = 1; at <= 60; at++) {
            var fixture = new Fixture<>(kind);
            clock = new TestClock(1_000);
            var dynamics = fixture.moveToAndFro(clock);
            var before = Motion.of(dynamics);
            clock.advance(500);
            fixture.atIndexFault = () -> sampledAtAFault[0] |= !before.equals(Motion.of(dynamics));
            fixture.indexCountdown = at;
            try {
                fixture.write(write);
            } catch (IllegalStateException forced) {
                assertEquals("index fault", forced.getMessage());
            }
            if (!fixture.indexFired) {
                break;
            }
            fixture.indexCountdown = 0;
            assertEquals(before, Motion.of(dynamics), "the index failing at its look " + at);

            // and the next sample follows on from the last one before the write
            clock.advance(500);
            fixture.index.updateEntity(fixture.held.get(2), FAR, LEVEL);
            var seconds = (clock.currentTimeMillis() - before.at()) / 1000.0f;
            var expected = new Vector3f(FAR);
            expected.sub(before.latest());
            expected.scale(1.0f / seconds);
            assertEquals(expected, dynamics.getVelocity());
        }
        assertTrue(sampledAtAFault[0], "a fault came after the sample was taken");
    }

    /** A batch that fails after it has written a held id takes back that write's sample too. */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void anUndoneBatchTakesBackTheVelocitySampleOfAHeldId(IndexKind kind) {
        var fixture = new Fixture<>(kind);
        var clock = new TestClock(1_000);
        var dynamics = fixture.moveToAndFro(clock);
        var before = Motion.of(dynamics);
        var state = fixture.state();
        clock.advance(500);
        fixture.index.getEntityManager().addChangeListener(id -> {
            if (FRESH.equals(id)) {
                throw new IllegalStateException("forced");
            }
        });

        var batch = List.of(new EntityData<>(fixture.held.get(2), FAR, LEVEL, "held"),
                            new EntityData<>(FRESH, new Point3f(20, 20, 20), LEVEL, "new"));
        assertThrows(IllegalStateException.class, () -> fixture.index.insertAllOrNothing(batch));

        assertEquals(state, fixture.state());
        assertEquals(before, Motion.of(dynamics));
    }

    static Stream<Arguments> deferredScenes() {
        var either = List.of(false, true);
        return IntStream.range(0, DeferredMoveScene.KINDS)
                        .boxed()
                        .flatMap(kind -> either.stream()
                                               .flatMap(batched -> either.stream()
                                                                         .map(over -> Arguments.of(kind, batched,
                                                                                                   over))));
    }

    /**
     * A write of a held id drops its deferred move, with what DSOC holds about the deferral, and gives its dynamics a
     * sample. When the write is undone, alone or with its batch, all of it is back: {@code over} says the deferral had
     * ended and the move was still to be applied.
     */
    @ParameterizedTest
    @MethodSource("deferredScenes")
    void anUndoneWriteOfAHeldIdKeepsItsDeferredMove(int kind, boolean batched, boolean over) throws Exception {
        var faults = 0;
        for (var at = 1; at <= 60; at++) {
            var scene = new DeferredMoveScene(kind, over);
            var index = scene.index();
            var id = scene.entity();
            var dynamics = index.getEntityManager().getDynamics(id);
            var before = Motion.of(dynamics);
            var held = scene.dsocState();
            assertTrue(held.startsWith("pending=1 over=" + over) && held.endsWith("needsUpdate=" + over), held);
            var countdown = new int[] { at };
            var fired = new boolean[1];
            if (batched) {
                index.getEntityManager().addChangeListener(changed -> {
                    // the batch fails at its second entry, once the held id is written
                    if (countdown[0] > 0 && FRESH.equals(changed) && --countdown[0] == 0) {
                        fired[0] = true;
                        throw new IllegalStateException("forced");
                    }
                });
            } else {
                // read for the sample of the write, once the deferred move is dropped and the position written
                index.getEntityManager().setClock(new TestClock(1_000) {
                    @Override
                    public long currentTimeMillis() {
                        if (countdown[0] > 0 && --countdown[0] == 0) {
                            fired[0] = true;
                            assertEquals(0, scene.pendingMoves(), "the write has dropped the move");
                            throw new IllegalStateException("forced");
                        }
                        return super.currentTimeMillis();
                    }
                });
            }

            try {
                if (batched) {
                    index.insertAllOrNothing(List.of(new EntityData<>(id, scene.elsewhere(), scene.level(), "held"),
                                                     new EntityData<>(FRESH, scene.elsewhere(), scene.level(),
                                                                      "new")));
                } else {
                    index.insert(id, scene.elsewhere(), scene.level(), "held");
                }
            } catch (IllegalStateException forced) {
                assertEquals("forced", forced.getMessage());
            }
            if (!fired[0]) {
                assertEquals(0, scene.pendingMoves(), "a completed write drops the move");
                break;
            }
            faults++;
            countdown[0] = 0;
            var message = (batched ? "the listener" : "the clock") + " failing at its call " + at;
            assertEquals(scene.stored(), index.getEntityPosition(id), message);
            assertEquals(before, Motion.of(dynamics), message);
            assertEquals(held, scene.dsocState(), message);

            if (!over) {
                scene.cullNextFrame();
                assertEquals(1, scene.pendingMoves(), message + ": still deferred after a cull");
            }
            scene.applyDeferred();
            assertEquals(scene.target(), index.getEntityPosition(id), message + ": the move is still the entity's");
        }
        assertTrue(faults > 0, batched ? "the batch tells the listeners something" : "the write reads the clock");
    }

    /** A move that stands although a listener threw has told DSOC, as one that did not throw. */
    @ParameterizedTest
    @MethodSource("deferredKinds")
    void aMoveMadeAlthoughAListenerThrewIsMadeForDsocToo(int kind) throws Exception {
        var quiet = new DeferredMoveScene(kind, false);
        quiet.applyDeferred();
        var scene = new DeferredMoveScene(kind, false);
        var index = scene.index();
        var fired = new boolean[1];
        index.getEntityManager().addChangeListener(changed -> {
            if (!fired[0]) {
                fired[0] = true;
                throw new IllegalStateException("forced");
            }
        });

        scene.applyDeferred(); // the apply logs what the listener threw

        assertTrue(fired[0]);
        assertEquals(scene.target(), index.getEntityPosition(scene.entity()));
        assertEquals(quiet.dsocState(), scene.dsocState());
    }

    static IntStream deferredKinds() {
        return IntStream.range(0, DeferredMoveScene.KINDS);
    }

    /** What the index and its manager hold of an entity for its box, and whether its box still finds it. */
    private record BoxRecords(Point3f position, EntityBounds bounds, byte spanLevel, boolean away,
                              Set<String> spanning, boolean foundFarFromItsPosition) {
    }

    /**
     * A held entity that the index spanned, or looks up by its box, is all of that again after a write of it is undone:
     * the level it was spanned at, the nodes that hold it for its box, and a point of the box far from its position that
     * finds it. A prism does not span: it files a box at its position alone, and no other cell finds it.
     */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void anUndoneInsertOfAHeldIdGivesBackWhatItsBoxDid(IndexKind kind) {
        var spanned = new EntityBounds(new Point3f(3_000, 3_000, 9_000), 2_500f);
        // over MAX_SPANNING_CELLS: filed in one node, and looked up by its box
        var overTheCap = new EntityBounds(new Point3f(300_000, 300_000, 600_000), 150_000f);
        for (var box : List.of(spanned, overTheCap)) {
            var centre = box.getCenter();
            var far = new Point3f(centre.x + 200, centre.y - 100, box.getMaxZ() - 10);
            for (var write : List.of(Write.INSERT_HELD_SAME, Write.INSERT_HELD_MOVED, Write.INSERT_HELD_SPANNING)) {
                var faults = 0;
                for (var at = 1; at <= 60; at++) {
                    var fixture = new Fixture<>(kind);
                    var id = fixture.held.get(2);
                    fixture.index.insert(id, centre, LEVEL, "held", box);
                    var before = fixture.boxRecords(id, far);
                    assertEquals(kind != IndexKind.PRISM, before.foundFarFromItsPosition(), "the box finds it: " + box);
                    fixture.indexCountdown = at;
                    try {
                        fixture.write(write);
                    } catch (IllegalStateException forced) {
                        assertEquals("index fault", forced.getMessage());
                    }
                    if (!fixture.indexFired) {
                        break;
                    }
                    faults++;
                    fixture.indexCountdown = 0;
                    var message = write + " of " + box + ", the index failing at its look " + at;
                    var after = fixture.boxRecords(id, far);
                    assertTrue(after.spanning().containsAll(before.spanning()),
                               message + ": held for its box in " + after.spanning() + ", was " + before.spanning());
                    assertEquals(new BoxRecords(before.position(), before.bounds(), before.spanLevel(), before.away(),
                                                after.spanning(), before.foundFarFromItsPosition()), after,
                                 message);
                    fixture.assertSound(message);
                    IndexKind.assertRemovable(fixture.index);
                }
                assertTrue(faults > 0, write + " looks for a split node");
            }
        }
    }

    /** A new id whose insert the index fails is not stored: there is nothing half written for a caller to clean up. */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void anInsertOfANewIdThatThrowsStoresNothing(IndexKind kind) {
        for (var write : List.of(Write.INSERT_NEW, Write.INSERT_SPANNING)) {
            var faults = 0;
            for (var at = 1; at <= 60; at++) {
                var fixture = new Fixture<>(kind);
                var before = fixture.state();
                fixture.indexCountdown = at;
                try {
                    fixture.write(write);
                } catch (IllegalStateException forced) {
                    assertEquals("index fault", forced.getMessage());
                }
                if (!fixture.indexFired) {
                    break;
                }
                faults++;
                fixture.indexCountdown = 0;
                var message = write + ", the index failing at its look " + at;
                assertEquals(before, fixture.state(), message);
                fixture.assertSound(message);
                IndexKind.assertRemovable(fixture.index);
            }
            assertTrue(faults > 0, write + " looks for a split node");
        }
    }

    /**
     * A write of a box that crosses the domain's edge, which every index files: one it fails to file stores nothing, and
     * a held entity is as it was. No index refuses such a box itself, so the fault is forced.
     */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aBoxAcrossTheEdgeThatTheIndexFailsToFileStoresNothing(IndexKind kind) {
        var p = new Point3f(1_862.6f, 188.4f, 548.9f);
        var box = new EntityBounds(p, 2_500f);
        List<Consumer<Fixture<?>>> writes = List.of(f -> f.index.insert(FRESH, p, LEVEL, "new", box),
                                                    f -> f.index.insert(f.held.get(2), p, LEVEL, "held", box),
                                                    f -> f.index.insertBatchWithSpanning(List.of(box), List.of("new"),
                                                                                         LEVEL));
        for (var write = 0; write < writes.size(); write++) {
            var faults = 0;
            for (var at = 1; at <= 60; at++) {
                var fixture = new Fixture<>(kind);
                var before = fixture.state();
                fixture.indexCountdown = at;
                try {
                    writes.get(write).accept(fixture);
                } catch (IllegalStateException forced) {
                    assertEquals("index fault", forced.getMessage());
                }
                if (!fixture.indexFired) {
                    break;
                }
                faults++;
                fixture.indexCountdown = 0;
                var message = "write " + write + " of a box across the edge, the index failing at its look " + at;
                assertEquals(before, fixture.state(), message);
                fixture.assertSound(message);
                IndexKind.assertRemovable(fixture.index);
            }
            assertTrue(faults > 0, "write " + write + " looks for a split node");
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
