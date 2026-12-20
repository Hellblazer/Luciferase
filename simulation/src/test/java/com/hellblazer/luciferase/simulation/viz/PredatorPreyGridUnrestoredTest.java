package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Luciferase-fy4fu: the demo reads {@code TopologyExecutionResult.unrestoredEntities()}. A split whose validation
 * fails while an unlocked writer has put one moved id back into the removed source rolls back with one record it
 * cannot move (the source keeps its copy), and the demo counts that entity and does not count a clean failure.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridUnrestoredTest {

    @Test
    void aFailedSplitWhoseRollbackLeavesARecord_isCountedByTheDemo() {
        var accountant = new FailingSplitAccountant();
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL, accountant)) {
            accountant.grid = sim.grid();
            accountant.initial = new ArrayList<>(sim.grid().getAllBubbles());

            for (int i = 0; i < 200 && sim.splitsFailed() == 0; i++) {
                sim.tick();
            }

            assertEquals(1, accountant.plantings, "the run must reach a split, or the test shows nothing");
            assertEquals(1, sim.splitsFailed(), "the split failed");
            assertEquals(1, sim.entitiesUnrestored(), "the demo counted the entity the rollback could not restore");
            assertTrue(sim.probe().accountantValid());
            var probe = sim.probe();
            assertEquals(probe.bubbleSideTotal(), probe.accountantTotal(),
                         "a duplicate keeps one copy: the totals stay equal");
        }
    }

    /**
     * The rollback finds no record to move: the accountant names a child for an entity whose record is gone from every
     * bubble. This is the case where the accountant's total exceeds the bubbles' total, and the demo counts it.
     */
    @Test
    void aFailedSplitWhoseRollbackFindsNoRecord_isCountedAndIsTheOnlyCaseTheTotalsDiffer() {
        var accountant = new FailingSplitAccountant();
        accountant.mode = FailingSplitAccountant.Mode.DROP_RECORD;
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL, accountant)) {
            accountant.grid = sim.grid();
            accountant.initial = new ArrayList<>(sim.grid().getAllBubbles());

            for (int i = 0; i < 200 && sim.splitsFailed() == 0; i++) {
                sim.tick();
            }

            assertEquals(1, accountant.plantings, "the run must reach a split, or the test shows nothing");
            assertEquals(1, sim.splitsFailed());
            assertEquals(1, sim.entitiesUnrestored(), "no record to move is counted");
            var probe = sim.probe();
            assertEquals(probe.bubbleSideTotal() + 1, probe.accountantTotal(),
                         "the accountant names the entity, no bubble holds it");
        }
    }

    @Test
    void aCleanFailedSplit_isNotCounted() {
        var accountant = new FailingSplitAccountant();
        accountant.mode = FailingSplitAccountant.Mode.NONE;
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL, accountant)) {
            accountant.grid = sim.grid();
            accountant.initial = new ArrayList<>(sim.grid().getAllBubbles());

            for (int i = 0; i < 200 && sim.splitsFailed() == 0; i++) {
                sim.tick();
            }

            assertEquals(1, accountant.failures, "the run must reach a split, or the test shows nothing");
            assertEquals(1, sim.splitsFailed());
            assertEquals(0, sim.entitiesUnrestored());
            assertTrue(sim.probe().accountantValid());
            var probe = sim.probe();
            assertEquals(probe.bubbleSideTotal(), probe.accountantTotal(), "a clean rollback: the totals are equal");
        }
    }

    /** Fails the first validation that finds a split's children in the grid; optionally plants a copy first. */
    private static final class FailingSplitAccountant extends EntityAccountant {
        TetreeBubbleGrid grid;
        List<EnhancedBubble> initial = List.of();
        enum Mode { PLANT_COPY, NONE, DROP_RECORD }

        Mode mode = Mode.PLANT_COPY;
        int plantings;
        int failures;

        @Override
        public EntityValidationResult validate() {
            if (grid != null && failures == 0 && !initial.isEmpty()) {
                var removed = initial.stream().filter(b -> grid.getBubbleById(b.id()) == null).findFirst().orElse(null);
                if (removed != null) {
                    failures++;
                    if (mode != Mode.NONE) {
                        for (var bubble : grid.getAllBubbles()) {
                            if (!initial.contains(bubble) && bubble.entityCount() > 0) {
                                var record = bubble.getAllEntityRecords().get(0);
                                if (mode == Mode.PLANT_COPY) {
                                    removed.putRecord(record);   // the removed source holds a copy: a duplicate
                                } else {
                                    bubble.takeRecord(record.id());   // the child's record is gone: nothing to move
                                }
                                plantings++;
                                break;
                            }
                        }
                    }
                    return new EntityValidationResult(false, 1, List.of("injected validation failure"));
                }
            }
            return super.validate();
        }
    }
}
