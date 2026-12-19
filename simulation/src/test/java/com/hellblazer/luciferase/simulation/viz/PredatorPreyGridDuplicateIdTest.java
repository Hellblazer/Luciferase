package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Luciferase-onv6v: in the demo's move the accountant agrees, the record is taken from the source, and the
 * destination refuses it because it already holds the id (planted here through the store, in the middle of the
 * move). The record goes back into the source as it was, and the accountant follows it: the entity does not
 * vanish and the accountant does not name a bubble that lacks its record.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridDuplicateIdTest {

    /** The small configuration with the topology check pushed out of the run, so only entity moves happen. */
    private static final PredatorPreyGridSimulation.Config NO_TOPOLOGY =
        new PredatorPreyGridSimulation.Config(7L, 512f, 2, 80, 20, 6, 40, 16, 1_000_000, 20, 1, 40);

    @Test
    void aMoveWhoseDestinationAlreadyHoldsTheId_keepsTheRecordInTheSourceAndTheAccountantFollows() {
        var accountant = new PlantingAccountant();
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            int entities = sim.probe().accountantTotal();

            for (int tick = 0; tick < 150 && accountant.entityId == null; tick++) {
                sim.tick();
            }

            assertNotNull(accountant.entityId, "the run must include a move, or the test shows nothing");
            var id = accountant.entityId.toString();
            var from = sim.grid().getBubbleById(accountant.from);
            var to = sim.grid().getBubbleById(accountant.to);
            var inFrom = from.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
            assertNotNull(inFrom, "the record is back in the source");
            assertEquals(accountant.before, inFrom, "whole: position, velocity, type and sensing radius as they were");
            assertEquals(1, to.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).count(),
                         "the destination still holds the copy that was planted");
            assertEquals(accountant.from, accountant.getLocationOfEntity(accountant.entityId),
                         "the accountant names the bubble that holds the record");

            var probe = sim.probe();
            assertEquals(entities, probe.accountantTotal());
            assertEquals(entities + 1, probe.bubbleSideTotal(), "the only extra record is the planted copy");
            assertEquals(entities, probe.distinctIds(), "no entity was lost");
            assertTrue(probe.accountantValid());
        }
    }

    /** On its first move, puts a copy of the entity's record into the destination bubble, then agrees to the move. */
    private static final class PlantingAccountant extends EntityAccountant {
        TetreeBubbleGrid grid;
        UUID entityId;
        UUID from;
        UUID to;
        EnhancedBubble.EntityRecord before;

        @Override
        public boolean moveBetweenBubbles(UUID entity, UUID fromBubble, UUID toBubble) {
            if (grid != null && entityId == null) {
                entityId = entity;
                from = fromBubble;
                to = toBubble;
                before = grid.getBubbleById(fromBubble).getAllEntityRecords().stream()
                             .filter(r -> r.id().equals(entity.toString())).findFirst().orElseThrow();
                grid.getBubbleById(toBubble).putRecord(before);
                return super.moveBetweenBubbles(entity, fromBubble, toBubble);
            }
            return super.moveBetweenBubbles(entity, fromBubble, toBubble);
        }
    }
}
