package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.topology.CollapseProposal;
import com.hellblazer.luciferase.simulation.topology.SplitPlane;
import com.hellblazer.luciferase.simulation.topology.SplitProposal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 1b (Luciferase-rfxk9.2): in the predator/prey demo the bubble's record is the only home of an
 * entity's velocity, type and sensing radius. Velocity is not kept in a simulation-wide map any more, and an
 * entity that changes owner moves its record whole.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridRecordTest {

    /** The small configuration with the topology check pushed out of the run, so only entity moves happen. */
    private static final PredatorPreyGridSimulation.Config NO_TOPOLOGY =
        new PredatorPreyGridSimulation.Config(7L, 512f, 2, 80, 0.05f, 20, 6, 40, 16, 1_000_000, 20, 1);

    private static void assertEveryRecordIsComplete(PredatorPreyGridSimulation sim) {
        int seen = 0;
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                seen++;
                assertNotNull(r.type(), "type of " + r.id());
                assertEquals(r.content(), r.type(), "the demo's content is the entity's type");
                assertEquals(r.type() == EntityType.PREY ? 52.786312f : 73.90083f, r.sensingRadius(), 1e-4f,
                             "sensing radius of " + r.type() + " " + r.id());
                assertTrue(Float.isFinite(r.velocity().length()), "velocity of " + r.id());
            }
        }
        assertEquals(sim.probe().accountantTotal(), seen);
    }

    /** Through splits and collapses the records keep their type, sensing radius and a real velocity. */
    @Test
    void recordsKeepTypeRadiusAndVelocityThroughSplitsAndCollapses() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            assertEveryRecordIsComplete(sim);
            for (int i = 0; i < 400; i++) {
                sim.tick();
                if (i % 20 == 0) {
                    assertEveryRecordIsComplete(sim);
                }
            }
            assertEveryRecordIsComplete(sim);
            assertTrue(sim.splitsSucceeded() > 0, "the run must include splits");
            assertTrue(sim.collapsesSucceeded() > 0, "the run must include collapses");
        }
    }

    /**
     * Velocity is exact through a split and a collapse. The check is made directly on the demo's grid and executor,
     * after tick 9 and before any tick that could draw a fresh velocity: the next tick's moves would otherwise
     * regenerate a velocity lost in the topology change, so a check made after another tick proves nothing.
     * Position, type and sensing radius are compared too.
     */
    @Test
    void velocitiesAreExactThroughASplitAndACollapse() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            for (int i = 0; i < 9; i++) {
                sim.tick();   // the first topology check is at tick 10
            }
            var before = recordsById(sim);
            assertEquals(186, before.size());

            var busiest = sim.grid().getAllBubbles().stream()
                             .max(Comparator.comparingInt(EnhancedBubble::entityCount)).orElseThrow();
            var split = sim.executor().execute(new SplitProposal(UUID.randomUUID(), busiest.id(),
                                                                 new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                                                 DigestAlgorithm.DEFAULT.getOrigin(), 0L));
            assertTrue(split.success(), split.message());
            assertEquals(13, sim.grid().getBubbleCount(), "six leaves, one replaced by its eight children");
            assertSameRecords(before, recordsById(sim), "after the split");
            assertNull(sim.grid().getBubbleById(busiest.id()), "the split replaced the leaf");

            var anchor = sim.grid().getAllBubbles().stream()
                            .filter(b -> Tet.tetrahedron(sim.grid().getKeyForBubble(b.id())).l() > sim.grid().getBaseLevel())
                            .findFirst().orElseThrow();
            var collapse = sim.executor().execute(new CollapseProposal(UUID.randomUUID(), anchor.id(),
                                                                       DigestAlgorithm.DEFAULT.getOrigin(), 0L));
            assertTrue(collapse.success(), collapse.message());
            assertEquals(6, sim.grid().getBubbleCount(), "the children are one leaf again");
            assertSameRecords(before, recordsById(sim), "after the collapse");
        }
    }

    private static Map<String, EnhancedBubble.EntityRecord> recordsById(PredatorPreyGridSimulation sim) {
        var map = new HashMap<String, EnhancedBubble.EntityRecord>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                assertNull(map.put(r.id(), r), "entity " + r.id() + " is held twice");
            }
        }
        return map;
    }

    private static void assertSameRecords(Map<String, EnhancedBubble.EntityRecord> want,
                                          Map<String, EnhancedBubble.EntityRecord> got, String when) {
        assertEquals(want.keySet(), got.keySet(), when);
        for (var e : want.entrySet()) {
            var w = e.getValue();
            var g = got.get(e.getKey());
            assertEquals(w.velocity(), g.velocity(), "velocity of " + w.id() + " " + when);
            assertEquals(w.position(), g.position(), "position of " + w.id() + " " + when);
            assertEquals(w.type(), g.type(), "type of " + w.id() + " " + when);
            assertEquals(w.sensingRadius(), g.sensingRadius(), "sensing radius of " + w.id() + " " + when);
        }
    }

    /**
     * S-B: the demo asks the accountant first. When it refuses, the record stays in the source bubble with the
     * position and velocity it had; nothing is taken out and nothing is lost.
     */
    @Test
    void aRefusedMove_leavesTheRecordInTheSourceWithItsVelocity() {
        var accountant = new RefusingAccountant();
        try (var sim = new PredatorPreyGridSimulation(NO_TOPOLOGY, accountant)) {
            accountant.grid = sim.grid();
            int entities = sim.probe().accountantTotal();

            for (int tick = 0; tick < 150; tick++) {
                accountant.refusals.clear();
                sim.tick();
                for (var refusal : accountant.refusals) {
                    var source = sim.grid().getBubbleById(refusal.from);
                    var now = source.getAllEntityRecords().stream()
                                    .filter(r -> r.id().equals(refusal.before.id())).findFirst().orElse(null);
                    assertNotNull(now, "a refused entity stays in the source, tick " + sim.currentTick());
                    assertEquals(refusal.before.position(), now.position(), "position of a refused entity");
                    assertEquals(refusal.before.velocity(), now.velocity(), "velocity of a refused entity");
                    assertEquals(refusal.before.type(), now.type());
                    assertEquals(refusal.before.sensingRadius(), now.sensingRadius());
                }
                assertEquals(entities + sim.births() - sim.catches() - sim.starved(), sim.probe().bubbleSideTotal(),
                             "nothing is lost, tick " + sim.currentTick());
            }

            assertTrue(accountant.totalRefusals > 0, "the run must include refused moves, or the test shows nothing");
            assertTrue(sim.probe().consistent());
        }
    }

    /** Refuses every move and remembers the entity's record as it was at the time of the refusal. */
    private static final class RefusingAccountant extends EntityAccountant {
        record Refusal(UUID from, EnhancedBubble.EntityRecord before) {}

        final java.util.List<Refusal> refusals = new ArrayList<>();
        TetreeBubbleGrid grid;
        int totalRefusals;

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            var source = grid.getBubbleById(fromBubble);
            var before = source.getAllEntityRecords().stream()
                               .filter(r -> r.id().equals(entityId.toString())).findFirst().orElseThrow();
            refusals.add(new Refusal(fromBubble, before));
            totalRefusals++;
            return false;
        }
    }
}
