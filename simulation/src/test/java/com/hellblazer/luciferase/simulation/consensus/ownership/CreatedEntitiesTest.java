/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** How a node of a cluster creates an entity (RDR-025, "Entity identifiers"): the identifier is the minter's. */
class CreatedEntitiesTest {

    private static final long NOW = 1_800_000_000_000L;

    private static EntityIdMinter seeded(long seed) {
        return new RandomEntityIdMinter(new TestClock(NOW), new Random(seed));
    }

    @Test
    void aNewEntityHasTheMintersIdentifierAndCountsAsCreatedHere() {
        var expected = seeded(7).mint();
        var created = new CreatedEntities(seeded(7));

        var id = created.create(new OwnershipMaps());

        assertEquals(expected, id);
        assertTrue(created.contains(id));
        assertEquals(Set.of(id), created.snapshot().ids());
    }

    /** What the decision rule is given: the identifiers as they were, which no caller can add to. */
    @Test
    void aSnapshotStaysAsItWasTakenAndCannotBeChanged() {
        var created = new CreatedEntities(seeded(7));
        var maps = new OwnershipMaps();
        var first = created.create(maps);

        var snapshot = created.snapshot();
        var second = created.create(maps);

        assertEquals(Set.of(first), snapshot.ids());
        assertFalse(snapshot.contains(second), "the snapshot moved with a later creation");
        assertThrows(UnsupportedOperationException.class, () -> snapshot.ids().add("from-a-caller"),
                     "a caller added an identifier");
    }

    /**
     * A restarted node builds a new object. No public constructor takes a minter, a seed or an identifier, only a
     * clock, so no caller can make the new one give what the old one gave.
     */
    @Test
    void nothingPublicCanMakeAnIdentifierAgainAfterARebuild() {
        assertEquals(Set.of(List.of(), List.of(Clock.class)), Arrays.stream(CreatedEntities.class.getConstructors())
                                                                    .map(c -> List.of(c.getParameterTypes()))
                                                                    .collect(Collectors.toSet()));
        assertEquals(List.of(), Arrays.stream(CreatedEntities.class.getMethods())
                                      .filter(m -> Modifier.isStatic(m.getModifiers()))
                                      .toList(), "a public factory");
        assertEquals(0, CreatedEntities.Snapshot.class.getConstructors().length, "a hand-filled set");
        assertEquals(List.of(), Arrays.stream(CreatedEntities.Snapshot.class.getMethods())
                                      .filter(m -> Modifier.isStatic(m.getModifiers()))
                                      .toList(), "a public factory of sets");
        // A new public method is to be looked at here: none may take an identifier into the set, but for came(), which
        // takes those that another node's set had, with the region that the entities are in.
        assertEquals(Set.of("came", "clear", "contains", "create", "forget", "snapshot", "went"),
                     Arrays.stream(CreatedEntities.class.getDeclaredMethods())
                           .filter(m -> Modifier.isPublic(m.getModifiers()))
                           .map(Method::getName)
                           .collect(Collectors.toSet()));
        assertFalse(Modifier.isPublic(EntityIdMinter.class.getModifiers()), "a caller's minter");
        assertFalse(Modifier.isPublic(RandomEntityIdMinter.class.getModifiers()), "a caller's seed");

        var maps = new OwnershipMaps();
        var all = new HashSet<String>();
        var clock = new TestClock(NOW);
        for (int life = 0; life < 100; life++) {
            for (var created : List.of(new CreatedEntities(), new CreatedEntities(clock))) {
                var id = created.create(maps);
                assertEquals(7, UUID.fromString(id).version());
                assertTrue(all.add(id), () -> "given twice: " + id);
            }
        }
    }

    /**
     * What the uniqueness argument of {@link RandomEntityIdMinter} takes from the library: it draws when the clock
     * reads another millisecond, an earlier one included, keeps the top random bit clear, and otherwise adds one.
     */
    @Test
    void theGeneratorDrawsWhenTheClockReadsAnotherMillisecondAndAddsOneUntilThen() {
        var fill = new byte[1];
        var source = new Random() {
            @Override
            public void nextBytes(byte[] bytes) {
                Arrays.fill(bytes, fill[0]);
            }
        };
        var clock = new TestClock(0x0123_4567_89abL);
        var minter = new RandomEntityIdMinter(clock, source);

        assertEquals("01234567-89ab-7000-8000-000000000000", minter.mint());
        assertEquals("01234567-89ab-7000-8000-000000000001", minter.mint());

        clock.setTime(0x0123_4567_89aaL);
        fill[0] = -1;
        assertEquals("01234567-89aa-77ff-bfff-ffffffffffff", minter.mint(), "after the clock went back");
        assertEquals("01234567-89aa-7800-8000-000000000000", minter.mint());

        clock.setTime(0x0123_4567_89abL);
        assertEquals("01234567-89ab-77ff-bfff-ffffffffffff", minter.mint(), "back at a millisecond already used");
    }

    @Test
    void identifiersOfOneMillisecondAreDistinctAndSortInTheOrderTheyWereMade() {
        var minter = new RandomEntityIdMinter(new TestClock(NOW));
        var previous = minter.mint();
        for (int i = 0; i < 10_000; i++) {
            var id = minter.mint();
            var before = previous;
            assertTrue(before.compareTo(id) < 0, () -> before + " was minted before " + id);
            previous = id;
        }
    }

    @Test
    void theTimeFieldIsTheClocksTimeWhenTheIdentifierIsMinted() {
        var clock = new TestClock(NOW);
        var created = new CreatedEntities(clock);
        var maps = new OwnershipMaps();

        for (long time : new long[] { NOW, NOW + 1, NOW + 86_400_000 }) {
            clock.setTime(time);
            var uuid = UUID.fromString(created.create(maps));

            assertEquals(7, uuid.version());
            assertEquals(2, uuid.variant());
            assertEquals(time, uuid.getMostSignificantBits() >>> 16);
        }
    }

    /** Two nodes whose clocks agree and stand still: each drew its own start. */
    @Test
    void twoMintersOnOneFrozenClockNeverGiveOneIdentifier() {
        var clock = new TestClock(NOW);
        var one = new RandomEntityIdMinter(clock);
        var other = new RandomEntityIdMinter(clock);
        var all = new HashSet<String>();
        for (int i = 0; i < 30_000; i++) {
            for (var minter : List.of(one, other)) {
                var id = minter.mint();
                assertTrue(all.add(id), () -> "given twice: " + id);
            }
        }
    }

    @Test
    void aClockThatGoesBackAndForthGivesNoIdentifierTwice() {
        var clock = new TestClock(NOW);
        var minter = new RandomEntityIdMinter(clock);
        var all = new HashSet<String>();
        for (int round = 0; round < 1_000; round++) {
            for (long time : new long[] { NOW, NOW - 1_000, NOW, NOW - 1 }) {
                clock.setTime(time);
                for (int i = 0; i < 5; i++) {
                    var id = minter.mint();
                    assertTrue(all.add(id), () -> "given twice: " + id);
                }
            }
        }
    }

    /** The maps order identifiers as strings; across milliseconds that is the order they were minted in. */
    @Test
    void identifiersOfLaterMillisecondsSortLater() {
        var clock = new TestClock(NOW);
        var minter = new RandomEntityIdMinter(clock);
        var previous = minter.mint();
        for (int i = 0; i < 1_000; i++) {
            clock.advance(1);
            var id = minter.mint();
            var before = previous;
            assertTrue(before.compareTo(id) < 0, () -> before + " was minted before " + id);
            previous = id;
        }
    }

    @Test
    void aCreationIsRefusedForAnIdentifierThatTheMapHolds() {
        var world = World.open();
        world.moveToB();
        var held = world.a().maps.ownership().entities().firstKey();
        var created = new CreatedEntities(() -> held);

        assertThrows(IllegalStateException.class, () -> created.create(world.a().maps));
        assertEquals(Set.of(), created.snapshot().ids());
    }

    @Test
    void aCreationIsRefusedForAnIdentifierThatTheMapHasATombstoneFor() {
        var world = World.open();
        var id = world.moveToB();
        world.b().remove(id);
        decideRemoval(world);
        assertTrue(world.a().maps.ownership().tombstone(id).isPresent(), "no tombstone to refuse for");
        var created = new CreatedEntities(() -> id);

        assertThrows(IllegalStateException.class, () -> created.create(world.a().maps));
        assertEquals(Set.of(), created.snapshot().ids());
    }

    @Test
    void aCreationIsRefusedForAnIdentifierOfAnotherEntityCreatedHereUntilThatOneIsForgotten() {
        var created = new CreatedEntities(() -> "again");
        var maps = new OwnershipMaps();
        assertEquals("again", created.create(maps));

        assertThrows(IllegalStateException.class, () -> created.create(maps));
        assertEquals(Set.of("again"), created.snapshot().ids());

        created.forget("again", maps, Outbox.start(1));
        assertEquals(Set.of(), created.snapshot().ids());
        assertEquals("again", created.create(maps));
    }

    @Test
    void forgettingSaysWhetherTheIdentifierWasHeld() {
        var created = new CreatedEntities(seeded(7));
        var maps = new OwnershipMaps();
        var id = created.create(maps);

        assertFalse(created.forget("another", maps, Outbox.start(1)));
        assertTrue(created.forget(id, maps, Outbox.start(1)));
        assertFalse(created.forget(id, maps, Outbox.start(1)));
    }

    /** The removal reaches a creator that no longer holds the identifier: nothing is refused on the apply path. */
    @Test
    void theRemovalOfAnEntityCreatedBeforeARestartIsNoRefusal() {
        var world = World.open();
        var id = world.moveToB();
        world.a().crash();
        world.a().restart();
        world.settle();
        assertFalse(world.a().creations.contains(id));

        world.b().remove(id);
        world.settle();

        assertNull(world.a().failure);
        assertTrue(world.a().maps.ownership().owned(id).isEmpty(), "not removed");
    }

    @Test
    void forgettingAnEntityThatTheMapGivesAnOwnerIsRefused() {
        var world = World.open();
        var id = world.moveToB();
        var a = world.a();

        assertThrows(IllegalStateException.class, () -> a.creations.forget(id, a.maps, a.outbox));
        assertTrue(a.creations.contains(id));
    }

    /** The map has no entry yet: only the outbox shows that the entity is not the node's to delete. */
    @Test
    void forgettingAnEntityWhoseFirstMoveWaitsForTheLogIsRefused() {
        var world = World.open();
        var a = world.a();
        var id = a.create(cell(1));
        a.cross(id, BUBBLE_B);
        a.tick();
        assertTrue(a.maps.ownership().owned(id).isEmpty(), "the move has been applied");

        assertThrows(IllegalStateException.class, () -> a.creations.forget(id, a.maps, a.outbox));
        assertTrue(a.creations.contains(id));
    }

    /** By whichever node: the one that holds it, or the creator itself after the entity has come back. */
    @Test
    void theCreatorForgetsAnEntityOnceItsRemovalIsApplied() {
        var world = World.open();
        var away = world.moveToB();
        var back = world.moveToB();
        world.b().cross(back, BUBBLE_A);
        world.settle();
        assertTrue(world.a().creations.contains(away) && world.a().creations.contains(back));

        world.b().remove(away);
        world.a().remove(back);
        world.settle();

        var ownership = world.a().maps.ownership();
        assertTrue(ownership.owned(away).isEmpty() && ownership.owned(back).isEmpty(), "not removed");
        assertEquals(Set.of(), world.a().creations.snapshot().ids());
    }

    /** A restore delivers no effects: the tombstone in the restored maps is what tells the creator. */
    @Test
    void theCreatorForgetsAnEntityThatARestoredCheckpointHasRemoved() {
        var world = World.open();
        var id = world.moveToB();
        var a = world.a();
        world.b().remove(id);
        world.b().tick();
        world.decide(world.only(B));
        world.catchUp(world.b());
        assertTrue(a.creations.contains(id) && a.maps.ownership().owned(id).isPresent(), "A has heard of it already");

        a.restartFrom(world.b().maps.checkpoint(), world.b().log.height());

        assertTrue(a.maps.ownership().tombstone(id).isPresent(), "no tombstone in the checkpoint");
        assertFalse(a.creations.contains(id));
    }

    /**
     * The library's generator takes a first reading of -1 without a draw, so two of them on such a clock would give the
     * same identifiers. No reading outside version 7's 48 unsigned bits is taken.
     */
    @Test
    void aClockThatReadsNoVersion7TimeMintsNothing() {
        var maps = new OwnershipMaps();
        for (long time : new long[] { -1, Long.MIN_VALUE, 1L << 48 }) {
            var clock = new TestClock(time);
            for (var created : List.of(new CreatedEntities(clock), new CreatedEntities(clock))) {
                var refused = assertThrows(IllegalStateException.class, () -> created.create(maps), "at " + time);
                assertTrue(refused.getMessage().contains(time + " ms"), refused::getMessage);
                assertEquals(Set.of(), created.snapshot().ids());
            }
        }
    }

    @Test
    void twoNodesOnAClockAtTheStartOrEndOfTheRangeGiveDifferentIdentifiers() {
        var maps = new OwnershipMaps();
        var all = new HashSet<String>();
        for (long time : new long[] { 0, 1, (1L << 48) - 1 }) {
            var clock = new TestClock(time);
            var one = new CreatedEntities(clock);
            var other = new CreatedEntities(clock);
            for (int i = 0; i < 100; i++) {
                for (var created : List.of(one, other)) {
                    var id = created.create(maps);
                    assertEquals(time, UUID.fromString(id).getMostSignificantBits() >>> 16);
                    assertTrue(all.add(id), () -> "given twice: " + id);
                }
            }
        }
    }

    @Test
    void aCreationIsRefusedForAnIdentifierThatCannotGoOnTheLog() {
        var created = new CreatedEntities(() -> "");

        assertThrows(IllegalArgumentException.class, () -> created.create(new OwnershipMaps()));
        assertEquals(Set.of(), created.snapshot().ids());
    }

    private static void decideRemoval(World world) {
        world.b().tick();
        world.decide(world.only(B));
        world.catchUp(world.a());
    }
}
