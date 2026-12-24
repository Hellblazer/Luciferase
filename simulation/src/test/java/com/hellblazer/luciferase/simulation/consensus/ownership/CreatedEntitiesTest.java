/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;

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
        assertEquals(Set.of(id), created.ids());
        assertThrows(UnsupportedOperationException.class, () -> created.ids().add("from-a-caller"),
                     "a caller added an identifier");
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
        assertEquals(Set.of(), created.ids());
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
        assertEquals(Set.of(), created.ids());
    }

    @Test
    void aCreationIsRefusedForAnIdentifierOfAnotherEntityCreatedHereUntilThatOneIsForgotten() {
        var created = new CreatedEntities(() -> "again");
        var maps = new OwnershipMaps();
        assertEquals("again", created.create(maps));

        assertThrows(IllegalStateException.class, () -> created.create(maps));
        assertEquals(Set.of("again"), created.ids());

        created.forget("again");
        assertEquals(Set.of(), created.ids());
    }

    @Test
    void aCreationIsRefusedForAnIdentifierThatCannotGoOnTheLog() {
        var created = new CreatedEntities(() -> "");

        assertThrows(IllegalArgumentException.class, () -> created.create(new OwnershipMaps()));
        assertEquals(Set.of(), created.ids());
    }

    private static void decideRemoval(World world) {
        world.b().tick();
        world.decide(world.only(B));
        world.catchUp(world.a());
    }
}
