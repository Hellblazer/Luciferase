/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The executor's sweep of the bubbles a failed operation added (Luciferase-fy4fu): it takes the mutation locks in the
 * one order every writer uses, and it never unregisters the accountant entry of a record that another bubble of the
 * grid holds.
 */
class TopologyExecutorSweepTest {

    private TetreeBubbleGrid grid;
    private EntityAccountant accountant;
    private TopologyExecutor executor;
    private List<Tet>        cells;

    @BeforeEach
    void setUp() {
        grid = new TetreeBubbleGrid((byte) 5);
        accountant = new EntityAccountant();
        executor = new TopologyExecutor(grid, accountant, new TopologyMetrics());
        var t = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        for (byte l = 1; l <= 2; l++) {
            t = t.child(0);
        }
        cells = List.of(t.geometricSubdivide());
    }

    private EnhancedBubble bubbleAt(int cell, UUID id) {
        var bubble = new EnhancedBubble(id, (byte) 3, 10L);
        grid.addBubble(bubble, cells.get(cell).tmIndex());
        return bubble;
    }

    private static void hold(EnhancedBubble bubble, UUID entity) {
        bubble.putRecord(new EnhancedBubble.EntityRecord(entity.toString(), new Point3f(1f, 1f, 1f), "e", 2L));
    }

    /**
     * The sweeper finds the holder of a copy of its record and must lock it together with the swept bubble, in
     * ascending UUID order. A migration holds the lower bubble and then asks for the higher one: with the sweep holding
     * the higher bubble and asking for the lower one, the two wait for each other. The migration here takes the lower
     * lock first, waits until the sweep queues on it, and then must get the higher one inside five seconds.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void sweep_locksTheSweptBubbleAndTheHolderInUuidOrder_soAMigrationHoldingTheLowerOneDoesNotDeadlock() throws Exception {
        var holder = bubbleAt(1, new UUID(1L, 0L));   // the lower id
        var swept = bubbleAt(0, new UUID(2L, 0L));    // the higher id
        var entity = UUID.randomUUID();
        hold(holder, entity);
        hold(swept, entity);
        accountant.register(swept.id(), entity);
        accountant.register(holder.id(), entity);     // the accountant names the holder

        var sweeper = new Thread(() -> executor.sweepBubbles(List.of(swept.id())), "sweeper");
        var lower = holder.getMutationLock();
        lower.lock();
        try {
            sweeper.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!lower.hasQueuedThreads()) {
                assertTrue(System.nanoTime() < deadline, "the sweep never asked for the holder's lock");
                Thread.onSpinWait();
            }
            // A migration of (holder, swept) now needs the higher lock. It is free unless the sweep holds it while it
            // waits for the lower one.
            var higher = swept.getMutationLock();
            assertTrue(higher.tryLock(5, TimeUnit.SECONDS),
                       "the sweep holds the higher bubble's lock while it waits for the lower one: lock-order inversion");
            higher.unlock();
        } finally {
            lower.unlock();
        }
        sweeper.join(30_000);
        assertFalse(sweeper.isAlive(), "the sweep finished");
        assertNull(grid.getBubbleById(swept.id()), "the swept bubble is out of the grid");
    }

    /**
     * The accountant names the swept bubble for a record that a live bubble also holds. The record is not lost: the
     * swept copy is dropped, the entry moves to the holder, and nothing is unregistered.
     */
    @Test
    void sweep_keepsTheEntryOfARecordALiveBubbleHolds_evenWhenTheAccountantNamesTheSweptBubble() {
        var holder = bubbleAt(1, UUID.randomUUID());
        var swept = bubbleAt(0, UUID.randomUUID());
        var entity = UUID.randomUUID();
        hold(holder, entity);
        hold(swept, entity);
        accountant.register(holder.id(), entity);
        accountant.register(swept.id(), entity);      // the accountant names the swept bubble

        try (var log = new RollbackAsserts.ExecutorLog()) {
            var unrestored = executor.sweepBubbles(List.of(swept.id()));

            assertEquals(List.of(entity), unrestored, "the dropped copy is listed");
            assertEquals(holder.id(), accountant.getLocationOfEntity(entity), "the entry follows the record that stays");
            assertTrue(holder.hasEntity(entity.toString()), "the holder still holds it");
            assertNull(grid.getBubbleById(swept.id()));
            RollbackAsserts.assertPurged(grid, accountant);
            assertFalse(log.hasError("declared LOST"), "nothing is declared lost");
            assertTrue(log.hasError("is dropped", entity.toString()), "the dropped copy is logged with both records");
        }
    }

    /** No bubble holds the record but the swept one: it is declared lost, logged whole, and unregistered. */
    @Test
    void sweep_declaresALostRecordWhenNoOtherBubbleHoldsIt() {
        var other = bubbleAt(1, UUID.randomUUID());
        var swept = bubbleAt(0, UUID.randomUUID());
        var entity = UUID.randomUUID();
        hold(swept, entity);
        accountant.register(swept.id(), entity);
        var record = swept.getAllEntityRecords().get(0);

        try (var log = new RollbackAsserts.ExecutorLog()) {
            var unrestored = executor.sweepBubbles(List.of(swept.id()));

            assertEquals(List.of(entity), unrestored);
            assertNull(accountant.getLocationOfEntity(entity), "its entry is removed");
            assertNull(grid.getBubbleById(swept.id()));
            assertEquals(0, other.entityCount());
            RollbackAsserts.assertPurged(grid, accountant);
            assertTrue(log.declaredLost(entity.toString(), record.toString()), "logged whole at error");
        }
    }

    /**
     * A migration between two bubbles of the grid that is between its take and its put leaves the record in no store
     * while the accountant already names the destination. The vanish check must wait for the migration's locks and see
     * the record in its destination, not list it as vanished.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void vanishCheck_waitsForAMigrationBetweenTwoBubbles_andDoesNotListTheRecordInFlight() throws Exception {
        var from = bubbleAt(0, new UUID(1L, 0L));
        var to = bubbleAt(1, new UUID(2L, 0L));
        var entity = UUID.randomUUID();
        hold(from, entity);
        accountant.register(from.id(), entity);
        var record = from.getAllEntityRecords().get(0);
        var heldBefore = java.util.Set.of(entity);

        var migration = MutationLocks.lock(from, to);
        java.util.concurrent.CompletableFuture<List<UUID>> check;
        try {
            // Half a migration: the accountant names the destination and the record is in no store yet.
            assertTrue(accountant.moveBetweenBubbles(entity, from.id(), to.id()));
            from.takeRecord(record.id());
            check = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> executor.vanishedFrom(heldBefore, java.util.Set.of()));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!from.getMutationLock().hasQueuedThreads() && !to.getMutationLock().hasQueuedThreads()) {
                assertFalse(check.isDone(), "the check returned without waiting for the migration: " + check.getNow(null));
                assertTrue(System.nanoTime() < deadline, "the check never asked for a bubble's lock");
                Thread.onSpinWait();
            }
            to.putRecord(record);
        } finally {
            migration.close();
        }

        assertEquals(List.of(), check.get(30, TimeUnit.SECONDS), "the record arrived in its destination");
    }

    /** A record that is in no store once the locks are held is vanished. */
    @Test
    void vanishCheck_listsARecordThatIsInNoStore() {
        var bubble = bubbleAt(0, UUID.randomUUID());
        bubbleAt(1, UUID.randomUUID());
        var entity = UUID.randomUUID();
        hold(bubble, entity);
        accountant.register(bubble.id(), entity);
        bubble.takeRecord(entity.toString());

        assertEquals(List.of(entity), executor.vanishedFrom(java.util.Set.of(entity), java.util.Set.of()));
    }
}
