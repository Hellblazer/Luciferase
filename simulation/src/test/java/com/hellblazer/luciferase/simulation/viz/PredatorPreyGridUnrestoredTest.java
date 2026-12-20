package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
            var hooks = new AtomicInteger();
            sim.setTopologyChangeHook(hooks::incrementAndGet);
            accountant.grid = sim.grid();
            accountant.initial = new ArrayList<>(sim.grid().getAllBubbles());

            // In this mode every split fails (SMALL proposes two on its first split tick), so nothing else changes the
            // grid on the tick of the failures and the hook count on that tick shows what the failed splits did.
            int hookFiresOnTheFailingTick = -1;
            for (int i = 0; i < 200 && sim.splitsFailed() == 0; i++) {
                int hooksBefore = hooks.get();
                sim.tick();
                hookFiresOnTheFailingTick = hooks.get() - hooksBefore;
            }

            assertTrue(accountant.failures >= 1, "the run must reach a split, or the test shows nothing");
            assertEquals(accountant.failures, sim.splitsFailed(), "every split the accountant failed is counted failed");
            assertEquals(0, sim.splitsSucceeded() + sim.collapsesSucceeded(),
                         "no split or collapse succeeded, so only the failed splits could have fired the hook");
            assertEquals(0, sim.entitiesUnrestored());
            assertEquals(0, hookFiresOnTheFailingTick,
                         "the failed splits left the grid as it was, and nothing else changed on that tick: no hook");
            assertTrue(sim.probe().accountantValid());
            var probe = sim.probe();
            assertEquals(probe.bubbleSideTotal(), probe.accountantTotal(), "a clean rollback: the totals are equal");
        }
    }

    /**
     * The failed split's rollback cannot put the source back (a foreign bubble holds its key), so the eight children
     * stay as the tiling. The split failed, but the geometry changed: the demo publishes it (the hook fires) and counts
     * no unrestored entity, because every record is in a child.
     */
    @Test
    void aFailedSplitThatLeavesTheChildrenAsTheTiling_firesTheTopologyHook() {
        var accountant = new FailingSplitAccountant();
        accountant.mode = FailingSplitAccountant.Mode.BLOCK_SOURCE_KEY;
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL, accountant)) {
            var hooks = new AtomicInteger();
            sim.setTopologyChangeHook(hooks::incrementAndGet);
            accountant.grid = sim.grid();
            accountant.initial = new ArrayList<>(sim.grid().getAllBubbles());
            for (var bubble : accountant.initial) {
                accountant.keys.put(bubble.id(), sim.grid().getKeyForBubble(bubble.id()));
            }
            // Each successful split adds seven bubbles and each successful collapse removes seven. In this mode the later
            // splits fail too (SMALL proposes a second split on the tick of the blocked one), so none should succeed.
            accountant.netSplits = () -> sim.splitsSucceeded() - sim.collapsesSucceeded();

            for (int i = 0; i < 200 && sim.splitsFailed() == 0; i++) {
                sim.tick();
            }

            assertEquals(1, accountant.plantings, "the run must reach a split, or the test shows nothing");
            assertEquals(accountant.failures, sim.splitsFailed(), "every split the accountant failed is counted failed");
            assertEquals(0, sim.splitsSucceeded() + sim.collapsesSucceeded(),
                         "no split or collapse succeeded, so only the kept tiling can fire the hook");
            assertEquals(0, sim.entitiesUnrestored(), "every record is in a child");
            var grid = sim.grid();
            assertNull(grid.getBubbleById(accountant.sourceAtFailure), "the source is gone");
            assertEquals(accountant.keys.get(accountant.sourceAtFailure), grid.getKeyForBubble(accountant.foreignAtFailure),
                         "the foreign bubble holds the source's key");
            assertEquals(8, accountant.childrenAtFailure.size(), "the split had added its eight children");
            for (var child : accountant.childrenAtFailure) {
                assertNotNull(grid.getBubbleById(child), "every child of the failed split stays in the grid: " + child);
            }
            int laterNetSplits = accountant.netSplits.getAsInt() - accountant.netSplitsAtFailure;
            assertEquals(accountant.bubblesAtFailure + 1 + 7 * laterNetSplits, grid.getBubbleCount(),
                         "the source is gone, its eight children and the foreign bubble are in the grid, and each later "
                         + "split or collapse of that run changed the count by seven");
            assertEquals(1, hooks.get(), "the geometry changed on that tick, so the demo publishes it once");
            assertTrue(sim.probe().accountantValid());
        }
    }

    /** Fails the first validation that finds a split's children in the grid; optionally plants a copy first. */
    private static final class FailingSplitAccountant extends EntityAccountant {
        TetreeBubbleGrid grid;
        List<EnhancedBubble> initial = List.of();
        enum Mode { PLANT_COPY, NONE, DROP_RECORD, BLOCK_SOURCE_KEY }

        int bubblesAtFailure;
        final Map<UUID, com.hellblazer.luciferase.lucien.tetree.TetreeKey<?>> keys = new HashMap<>();
        java.util.function.IntSupplier netSplits = () -> 0;
        int netSplitsAtFailure;
        UUID sourceAtFailure;
        UUID foreignAtFailure;
        final List<UUID> childrenAtFailure = new ArrayList<>();

        Mode mode = Mode.PLANT_COPY;
        int plantings;
        int failures;

        @Override
        public EntityValidationResult validate() {
            // NONE and BLOCK_SOURCE_KEY fail every split they see, so no split of that tick succeeds; the other modes
            // fail the first one only. The source whose key was blocked stays out of the grid and is not counted as a
            // split in progress.
            boolean everySplit = mode == Mode.NONE || mode == Mode.BLOCK_SOURCE_KEY;
            if (grid != null && (failures == 0 || everySplit) && !initial.isEmpty()) {
                var removed = initial.stream()
                                     .filter(b -> grid.getBubbleById(b.id()) == null && !b.id().equals(sourceAtFailure))
                                     .findFirst().orElse(null);
                if (removed != null) {
                    failures++;
                    if (mode == Mode.BLOCK_SOURCE_KEY && sourceAtFailure != null) {
                        return new EntityValidationResult(false, 1, List.of("injected validation failure"));
                    }
                    if (mode == Mode.BLOCK_SOURCE_KEY) {
                        // A foreign bubble takes the source's key: the rollback cannot put the source back.
                        var key = keys.get(removed.id());
                        bubblesAtFailure = grid.getBubbleCount();
                        netSplitsAtFailure = netSplits.getAsInt();
                        sourceAtFailure = removed.id();
                        for (var bubble : grid.getAllBubbles()) {
                            if (!initial.contains(bubble)) {
                                childrenAtFailure.add(bubble.id());   // the first split of the run: only its children
                            }
                        }
                        foreignAtFailure = UUID.randomUUID();
                        grid.addBubble(new EnhancedBubble(foreignAtFailure, (byte) key.getLevel(), 10L), key);
                        plantings++;
                    } else if (mode != Mode.NONE) {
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
