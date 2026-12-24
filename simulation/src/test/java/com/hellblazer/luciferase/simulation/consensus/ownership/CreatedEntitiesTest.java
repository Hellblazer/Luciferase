/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.*;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** How a node of a cluster creates an entity (RDR-025, "Entity identifiers"): the identifier is the minter's. */
class CreatedEntitiesTest {

    private static EntityIdMinter seeded(long seed) {
        var random = new Random(seed);
        return new RandomEntityIdMinter(() -> new UUID(random.nextLong(), random.nextLong()));
    }

    @Test
    void aNewEntityHasTheMintersIdentifierAndCountsAsCreatedHere() {
        var expected = new Random(7);
        var uuid = new UUID(expected.nextLong(), expected.nextLong());
        var created = new CreatedEntities(seeded(7));

        var id = created.create(new OwnershipMaps());

        assertEquals(uuid.toString(), id);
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
     * A restarted node builds a new object. Nothing public takes a minter, a seed or an identifier, so no caller can
     * make the new one give what the old one gave.
     */
    @Test
    void nothingPublicCanMakeAnIdentifierAgainAfterARebuild() {
        var constructors = CreatedEntities.class.getConstructors();
        assertEquals(1, constructors.length, () -> Arrays.toString(constructors));
        assertEquals(0, constructors[0].getParameterCount(), () -> Arrays.toString(constructors));
        assertEquals(List.of(), Arrays.stream(CreatedEntities.class.getMethods())
                                      .filter(m -> Modifier.isStatic(m.getModifiers()))
                                      .toList(), "a public factory");
        assertEquals(0, CreatedEntities.Snapshot.class.getConstructors().length, "a hand-filled set");
        assertFalse(Modifier.isPublic(EntityIdMinter.class.getModifiers()), "a caller's minter");
        assertFalse(Modifier.isPublic(RandomEntityIdMinter.class.getModifiers()), "a caller's seed");

        var maps = new OwnershipMaps();
        var all = new HashSet<String>();
        for (int life = 0; life < 100; life++) {
            var id = new CreatedEntities().create(maps);
            assertTrue(all.add(id), () -> "given twice: " + id);
        }
    }

    /** A restarted node has a new minter and reads nothing back: the two share nothing and give different ones. */
    @Test
    void twoMintersOfTheDefaultKindNeverGiveOneIdentifier() {
        var before = new RandomEntityIdMinter();
        var after = new RandomEntityIdMinter();
        var all = new HashSet<String>();
        for (int i = 0; i < 1_000; i++) {
            for (var minter : List.of(before, after)) {
                var id = minter.mint();
                assertEquals(id, UUID.fromString(id).toString());
                assertTrue(all.add(id), () -> "given twice: " + id);
            }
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
    void forgettingAnEntityNotCreatedHereIsRefused() {
        var created = new CreatedEntities(seeded(7));

        assertThrows(IllegalArgumentException.class,
                     () -> created.forget("e", new OwnershipMaps(), Outbox.start(1)));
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
