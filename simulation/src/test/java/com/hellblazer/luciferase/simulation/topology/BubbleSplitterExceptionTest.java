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

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * Luciferase-vm9ja: an exception inside {@link BubbleSplitter#execute} (the drain, or the adding of the children)
 * leaves nothing behind: the children are out of the grid, every record is back in the source, the accountant agrees
 * with the stores, and the exception reaches the caller. A child that a writer added an entity to directly is drained
 * into the source before it is removed, on every failure path.
 * <p>
 * Each exception is injected through a seam: an accountant that throws at its n-th move, a spy source whose
 * {@code takeRecord} throws once, a grid whose {@code addBubble} throws at the n-th child. Nothing is timed.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class BubbleSplitterExceptionTest {

    private static final int ENTITIES = 24;

    private ThrowingGrid         grid;
    private ScriptedAccountant   accountant;
    private TopologyMetrics      metrics;
    private BubbleSplitter       splitter;
    private EnhancedBubble       source;
    private Tet                  sourceCell;
    private int                  baseBubbles;
    private final Random         rnd = new Random(0x5E1ECL);

    @BeforeEach
    void setUp() {
        grid = new ThrowingGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        accountant = new ScriptedAccountant();
        metrics = new TopologyMetrics();
        splitter = new BubbleSplitter(grid, accountant, OperationTracker.NOOP, metrics);
        baseBubbles = grid.getBubbleCount();
        var first = grid.getBubblesWithKeys().entrySet().iterator().next();
        source = first.getValue();
        sourceCell = Tet.tetrahedron(first.getKey());
        populate(source, ENTITIES);
    }

    @AfterEach
    void tearDown() {
        for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
            bubble.close();
        }
    }

    /** The accountant throws at the n-th move: the record is in a child and still in the source. */
    @Test
    void exceptionAtAMove_putsEveryRecordBackAndRemovesTheChildren() {
        var before = snapshot();
        accountant.throwAtMove(ENTITIES / 2);

        var thrown = assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals("injected", thrown.getMessage());
        assertBack(before);
        assertEquals(1L, metrics.getSplitMetrics().failuresByReason().get("EXCEPTION"));
    }

    /** The first move throws: nothing had moved yet. */
    @Test
    void exceptionAtTheFirstMove_leavesTheGridAsItWas() {
        var before = snapshot();
        accountant.throwAtMove(1);

        assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertBack(before);
    }

    /**
     * The accountant has moved the entity to the child, and taking the record from the source throws: the record is
     * in both stores and the accountant names the child. The move is finished and then undone with the others.
     */
    @Test
    void exceptionAfterTheAccountantMoved_leavesTheRecordInOneStoreOnly() {
        var key = grid.getKeyForBubble(source.id());
        grid.removeBubble(source.id());
        var spySource = spy(source);
        grid.addBubble(spySource, key);
        source = spySource;
        var before = snapshot();
        // takeRecord is called by the split once per moved record: the 5th throws, once.
        doCallRealMethod().doCallRealMethod().doCallRealMethod().doCallRealMethod()
            .doThrow(new IllegalStateException("injected")).doCallRealMethod().when(spySource).takeRecord(argThat(id -> true));

        assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertBack(before);
    }

    /** An unlocked writer adds an entity to a child during the split, and a later move fails: the entity is not stranded. */
    @Test
    void entityAddedToAChildDuringTheSplit_isDrainedIntoTheSourceWhenTheSplitFails() {
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        var arrivalRecord = new AtomicRecord();
        accountant.onMove((n, id) -> {
            if (n == 3) {
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && !before.stores().containsKey(bubble.id())) {
                        arrivalRecord.record = new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell),
                                                                              "arrival", 1L);
                        bubble.putRecord(arrivalRecord.record);
                        accountant.register(bubble.id(), arrival);
                        return;
                    }
                }
                fail("no child in the grid");
            }
        });
        before = snapshot();
        accountant.refuseMove(ENTITIES / 2);

        var result = splitter.execute(splitProposal());

        assertFalse(result.success(), result.message());
        assertTrue(result.stateRestored());
        assertEquals(baseBubbles, grid.getBubbleCount(), "every child is out of the grid");
        assertNotNull(arrivalRecord.record, "the arrival was planted");
        assertEquals(ENTITIES + 1, source.entityCount(), "the arrival is in the source with the others");
        assertEquals(arrivalRecord.record, DuplicateCopies.recordOf(source, arrival.toString()), "whole");
        assertEquals(source.id(), accountant.getLocationOfEntity(arrival));
        assertEquals(ENTITIES + 1, accountant.entitiesInBubble(source.id()).size());
        assertTrue(accountant.validate().success());
    }

    /** The same drain on the exception path: the arrival reaches the source and the exception propagates. */
    @Test
    void entityAddedToAChildDuringTheSplit_isDrainedIntoTheSourceWhenTheSplitThrows() {
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        accountant.onMove((n, id) -> {
            if (n == 3) {
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && !before.stores().containsKey(bubble.id())) {
                        bubble.putRecord(new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell),
                                                                         "arrival", 1L));
                        accountant.register(bubble.id(), arrival);
                        return;
                    }
                }
                fail("no child in the grid");
            }
        });
        before = snapshot();
        accountant.throwAtMove(ENTITIES / 2);

        assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals(baseBubbles, grid.getBubbleCount(), "every child is out of the grid");
        assertEquals(ENTITIES + 1, source.entityCount());
        assertEquals(source.id(), accountant.getLocationOfEntity(arrival));
        assertTrue(accountant.validate().success());
    }

    /**
     * Used without an executor, a child the accountant will not release stays in the grid, so the entity it holds is
     * still reachable. Through the executor the child is swept and its record is declared lost (see the executor test).
     */
    @Test
    void childThatCannotBeDrained_staysInTheGrid() {
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        var holder = new java.util.concurrent.atomic.AtomicReference<EnhancedBubble>();
        accountant.onMove((n, id) -> {
            if (n == 3) {
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && !before.stores().containsKey(bubble.id())) {
                        bubble.putRecord(new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell),
                                                                         "arrival", 1L));
                        accountant.register(bubble.id(), arrival);
                        holder.set(bubble);
                        accountant.refuseAllMovesOf(arrival);
                        return;
                    }
                }
            }
        });
        before = snapshot();
        accountant.refuseMove(ENTITIES / 2);

        var result = splitter.execute(splitProposal());

        assertFalse(result.success(), result.message());
        assertEquals(baseBubbles + 1, grid.getBubbleCount(), "only the child that holds the arrival is left");
        assertSame(holder.get(), grid.getBubbleById(holder.get().id()));
        assertEquals(1, holder.get().entityCount());
        assertEquals(ENTITIES, source.entityCount(), "the split's own records are back");
        assertTrue(accountant.validate().success());
    }

    /** The grid refuses the fourth child: the three already added are removed and the exception reaches the caller. */
    @Test
    void exceptionWhileAddingTheChildren_removesTheOnesAdded() {
        var before = snapshot();
        grid.throwAtAdd(4);

        var thrown = assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals("injected add", thrown.getMessage());
        assertBack(before);
    }

    /** Through the executor the exception becomes a failed result: the caller's tick is not unwound. */
    @Test
    void executor_reportsAnExceptionAsAFailedSplit() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var before = snapshot();
        accountant.throwAtMove(ENTITIES / 2);

        var result = executor.execute(splitProposal());

        assertFalse(result.success());
        assertTrue(result.message().contains("injected"), result.message());
        assertEquals(ENTITIES, result.entitiesBefore());
        assertEquals(ENTITIES, result.entitiesAfter());
        assertBack(before);
    }

    // ---- helpers ----

    /**
     * The source refuses the put-back of one record with an exception that is not a duplicate. Today's order (the
     * accountant first, then the put) would lose that record; the put comes first now. The record goes back into the
     * child it came from, the accountant keeps naming that child, the splitter leaves the child in the grid, every
     * other record is back in the source, and the failure travels on the exception as a suppressed one. What
     * becomes of that child is the executor's decision (the next test): the record is declared lost.
     */
    @Test
    void sourcePutThrowsDuringRecovery_keepsTheRecordInItsChildAndTheChildInTheGrid() {
        var victim = new AtomicReference<String>();
        var spySource = spyOnSource();
        accountant.onMove((n, id) -> victim.compareAndSet(null, id.toString()));
        doThrow(new RuntimeException("source refuses")).when(spySource)
            .putRecord(argThat(r -> r != null && r.id().equals(victim.get())));
        accountant.throwAtMove(ENTITIES / 2);

        var thrown = assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals("injected", thrown.getMessage());
        assertTrue(java.util.Arrays.stream(thrown.getSuppressed()).anyMatch(t -> "source refuses".equals(t.getMessage())),
                   "the failed put-back is reported: " + java.util.Arrays.toString(thrown.getSuppressed()));
        assertVictimStaysInItsChild(victim.get());
    }

    /**
     * The same failure through the executor, the splitter's only caller. The splitter leaves the record in its child
     * with the source registered next to it; the executor then declares the record LOST (Luciferase-fy4fu): it logs
     * the whole record at error, removes the accountant entry and the child, and lists the entity as unrestored and
     * as lost. The put threw for a reason other than a duplicate, so the source's state is unknown and the record
     * is not kept in a half-registered child.
     */
    @Test
    void executor_sourcePutThrowsDuringRecovery_declaresTheRecordLostAndRemovesItsChild() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var victim = new AtomicReference<String>();
        var spySource = spyOnSource();
        accountant.onMove((n, id) -> victim.compareAndSet(null, id.toString()));
        doThrow(new RuntimeException("source refuses")).when(spySource)
            .putRecord(argThat(r -> r != null && r.id().equals(victim.get())));
        accountant.throwAtMove(ENTITIES / 2);
        var baseIds = RollbackAsserts.bubbleIds(grid);
        var sourceKey = grid.getKeyForBubble(source.id());

        try (var log = new RollbackAsserts.ExecutorLog()) {
            var result = executor.execute(splitProposal());

            assertFalse(result.success());
            assertEquals(List.of(UUID.fromString(victim.get())), result.unrestoredEntities());
            assertEquals(List.of(UUID.fromString(victim.get())), result.lostEntities());
            assertTrue(result.message().contains(victim.get()), result.message());
            assertTrue(result.message().contains("suppressed"), result.message());
            assertEquals(baseBubbles, grid.getBubbleCount(), "the child that held the record is out of the grid");
            assertEquals(sourceKey, grid.getKeyForBubble(source.id()), "the source is at its key");
            assertNull(accountant.getLocationOfEntity(UUID.fromString(victim.get())), "its accountant entry is removed");
            assertEquals(ENTITIES - 1, source.entityCount(), "every other record is back in the source");
            assertEquals(ENTITIES - 1, result.entitiesAfter());
            RollbackAsserts.assertPartition(grid, accountant, baseIds);
            RollbackAsserts.assertPurged(grid, accountant);
            var wholeRecord = before.stores().get(source.id()).get(victim.get()).toString();
            assertTrue(log.declaredLost(victim.get(), wholeRecord), "the whole record is logged at error");
        }
    }

    /**
     * The source's put and the child's own put-back both throw for one record: nothing holds it. The splitter declares
     * it lost (Luciferase-fy4fu): it logs the whole record, removes the accountant entry, and reports the id to the
     * executor on the exception; the child is empty and goes. The executor lists the entity as unrestored and lost, and
     * the grid is the restored source with no child of it.
     */
    @Test
    void executor_sourceAndChildBothRefuseARecord_declaresItLostAndTheGridIsAPartition() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var victim = new AtomicReference<String>();
        var spySource = spyOnSource();
        grid.spyOnChildren();
        var stubbed = new java.util.HashSet<EnhancedBubble>();
        accountant.onMove((n, id) -> {
            victim.compareAndSet(null, id.toString());
            for (var bubble : grid.getAllBubbles()) {
                if (bubble != spySource && org.mockito.Mockito.mockingDetails(bubble).isSpy() && stubbed.add(bubble)) {
                    doThrow(new RuntimeException("child refuses")).when(bubble)
                        .putRecord(argThat(r -> r != null && r.id().equals(victim.get())));
                }
            }
        });
        doThrow(new RuntimeException("source refuses")).when(spySource)
            .putRecord(argThat(r -> r != null && r.id().equals(victim.get())));
        accountant.throwAtMove(ENTITIES / 2);
        var baseIds = RollbackAsserts.bubbleIds(grid);

        try (var log = new RollbackAsserts.ExecutorLog(BubbleSplitter.class);
             var executorLog = new RollbackAsserts.ExecutorLog()) {
            var result = executor.execute(splitProposal());

            assertFalse(result.success());
            var id = UUID.fromString(victim.get());
            assertEquals(List.of(id), result.lostEntities());
            assertEquals(List.of(id), result.unrestoredEntities());
            assertTrue(result.message().contains("Split threw"), result.message());
            assertEquals(ENTITIES - 1, source.entityCount(), "every other record is back in the source");
            assertEquals(ENTITIES - 1, result.entitiesAfter());
            assertNull(accountant.getLocationOfEntity(id), "the accountant entry is removed");
            RollbackAsserts.assertPartition(grid, accountant, baseIds);
            RollbackAsserts.assertPurged(grid, accountant);
            var wholeRecord = before.stores().get(source.id()).get(victim.get()).toString();
            assertTrue(log.hasError("declared LOST", victim.get(), wholeRecord)
                       || executorLog.hasError("declared LOST", victim.get(), wholeRecord),
                       "the whole record is logged at error");
        }
    }

    /**
     * removeBubble(source) removes the source and throws, and the source cannot be put back. The children are then the
     * only tiling: the splitter leaves them in the grid with their records (draining them into a bubble that is
     * outside the grid would strand every record), and says so on the exception.
     */
    @Test
    void sourceCannotBePutBack_theChildrenStayAsTheTilingWithTheirRecords() {
        grid.throwAfterRemoving(source.id());
        grid.refuseAdd(source.id());

        var thrown = assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals("injected remove", thrown.getMessage());
        assertTrue(java.util.Arrays.stream(thrown.getSuppressed()).anyMatch(t -> "injected re-add".equals(t.getMessage())),
                   "the failed re-add is reported: " + java.util.Arrays.toString(thrown.getSuppressed()));
        assertChildrenAreTheTiling();
    }

    @Test
    void executor_sourceCannotBePutBack_keepsTheChildrenAndDoesNotDeclareAnythingLost() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        grid.throwAfterRemoving(source.id());
        grid.refuseAdd(source.id());

        var result = executor.execute(splitProposal());

        assertFalse(result.success());
        assertTrue(result.message().contains("the children stay as the tiling"), result.message());
        assertTrue(result.tilingChanged(), "the failed split changed the tiling");
        assertTrue(result.unrestoredEntities().isEmpty(), "no record is outside the grid: " + result.unrestoredEntities());
        assertTrue(result.lostEntities().isEmpty());
        assertEquals(ENTITIES, result.entitiesAfter());
        assertChildrenAreTheTiling();
        RollbackAsserts.assertPartition(grid, accountant, RollbackAsserts.bubbleIds(grid));
        RollbackAsserts.assertPurged(grid, accountant);
    }

    /** The source is gone, the eight children are in the grid, and between them they hold every record once. */
    private void assertChildrenAreTheTiling() {
        assertNull(grid.getBubbleById(source.id()), "the source is out of the grid");
        assertEquals(baseBubbles - 1 + 8, grid.getBubbleCount(), "the eight children replace it");
        var held = new java.util.HashSet<String>();
        int total = 0;
        for (var bubble : grid.getAllBubbles()) {
            if (bubble.id().equals(source.id())) {
                continue;
            }
            for (var record : bubble.getAllEntityRecords()) {
                held.add(record.id());
                total++;
            }
        }
        assertEquals(ENTITIES, total, "every record is in a bubble that is in the grid");
        assertEquals(ENTITIES, held.size(), "and is held once");
        assertEquals(0, source.entityCount(), "none is left in the bubble that is outside the grid");
        assertTrue(accountant.validate().success());
    }

    /**
     * The split succeeds and the executor's own validation then fails. Its rollback cannot re-add the source (the grid
     * refuses its key): the eight children stay as the tiling with their records, nothing is swept or moved into the
     * source, and the result reports the changed tiling.
     */
    @Test
    void executor_lateRollback_whenTheSourceCannotBeReAdded_theChildrenStayAsTheTiling() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        accountant.failValidateAt(2, () -> grid.refuseAdd(source.id()));

        var result = executor.execute(splitProposal());

        assertFalse(result.success(), result.message());
        assertTrue(result.tilingChanged());
        assertTrue(result.message().contains("tiling"), result.message());
        assertTrue(result.lostEntities().isEmpty(), "every record is in a child: " + result.lostEntities());
        assertTrue(result.unrestoredEntities().isEmpty(), result.unrestoredEntities().toString());
        assertEquals(ENTITIES, result.entitiesAfter());
        assertChildrenAreTheTiling();
        RollbackAsserts.assertPartition(grid, accountant, RollbackAsserts.bubbleIds(grid));
        RollbackAsserts.assertPurged(grid, accountant);
    }

    /**
     * A record the source still holds (its take threw after the accountant moved the entry) is also in a child, and the
     * drain cannot move the entry back (the accountant refuses). The executor's sweep must not declare the child's copy
     * lost: the source holds it. The swept copy is dropped, the entry names the source, nothing is unregistered.
     */
    @Test
    void executor_aRecordTheSourceStillHolds_isNotDeclaredLostWhenTheChildCannotBeDrained() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var spySource = spyOnSource();
        var victim = new AtomicReference<String>();
        int k = 5;
        accountant.onMove((n, id) -> {
            if (n == k) {
                victim.set(id.toString());
            }
        });
        doThrow(new IllegalStateException("source take fails")).when(spySource)
            .takeRecord(argThat(id -> id != null && id.equals(victim.get())));
        accountant.refuseMove(2 * k);   // k forward moves, k - 1 reverse moves, then the drain's move of the victim
        var baseIds = RollbackAsserts.bubbleIds(grid);

        var result = executor.execute(splitProposal());

        assertFalse(result.success(), result.message());
        var id = UUID.fromString(victim.get());
        assertTrue(result.lostEntities().isEmpty(), "the source holds it: " + result.lostEntities());
        assertEquals(List.of(id), result.unrestoredEntities(), "the dropped copy is listed");
        assertEquals(ENTITIES, source.entityCount(), "every record is in the source");
        assertEquals(source.id(), accountant.getLocationOfEntity(id), "the entry names the bubble that holds it");
        RollbackAsserts.assertPartition(grid, accountant, baseIds);
        RollbackAsserts.assertPurged(grid, accountant);
    }

    /**
     * The same exception instance is thrown by the accountant (the original failure) and by the source and the child
     * on the put-back. Adding an exception to itself as suppressed throws, which used to abort the undo before the lost
     * ids were reported.
     */
    @Test
    void executor_aReusedExceptionInstance_doesNotKeepTheLostIdsFromTheExecutor() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var shared = new RuntimeException("shared");
        var victim = new AtomicReference<String>();
        var spySource = spyOnSource();
        grid.spyOnChildren();
        var stubbed = new java.util.HashSet<EnhancedBubble>();
        accountant.onMove((n, id) -> {
            victim.compareAndSet(null, id.toString());
            for (var bubble : grid.getAllBubbles()) {
                if (bubble != spySource && org.mockito.Mockito.mockingDetails(bubble).isSpy() && stubbed.add(bubble)) {
                    doThrow(shared).when(bubble).putRecord(argThat(r -> r != null && r.id().equals(victim.get())));
                }
            }
        });
        doThrow(shared).when(spySource).putRecord(argThat(r -> r != null && r.id().equals(victim.get())));
        accountant.throwInstance(shared);
        accountant.throwAtMove(ENTITIES / 2);
        var baseIds = RollbackAsserts.bubbleIds(grid);

        var result = executor.execute(splitProposal());

        assertFalse(result.success());
        var id = UUID.fromString(victim.get());
        assertEquals(List.of(id), result.lostEntities(), "the lost id reached the executor");
        assertEquals(List.of(id), result.unrestoredEntities());
        RollbackAsserts.assertPartition(grid, accountant, baseIds);
        RollbackAsserts.assertPurged(grid, accountant);
    }

    /**
     * A record vanishes from a child's store after the split while its accountant entry stays: the accountant's count
     * and its validation pass. The executor counts the records in the bubbles as well, so the split fails and rolls
     * back, and the entity is listed because the rollback finds no record to move.
     */
    @Test
    void executor_aRecordThatVanishesFromAStore_failsTheSplit() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var vanished = new AtomicReference<String>();
        accountant.onValidate(n -> {
            if (n == 2) {   // the splitter has validated; the executor is about to
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && bubble.entityCount() > 0) {
                        var record = bubble.getAllEntityRecords().get(0);
                        bubble.takeRecord(record.id());
                        vanished.set(record.id());
                        return;
                    }
                }
            }
        });

        var result = executor.execute(splitProposal());

        assertFalse(result.success(), result.message());
        assertTrue(result.message().contains("Store count mismatch"), result.message());
        assertEquals(List.of(UUID.fromString(vanished.get())), result.unrestoredEntities(),
                     "the rollback finds no record to move and lists the entity");
        assertEquals(baseBubbles, grid.getBubbleCount(), "the split was rolled back");
        assertEquals(ENTITIES - 1, source.entityCount());
    }

    /** removeBubble(source) removes the source and then throws: the source is put back at its key. */
    @Test
    void removeOfTheSourceThrowsAfterRemovingIt_putsTheSourceBackWithItsRecords() {
        var before = snapshot();
        var sourceKey = grid.getKeyForBubble(source.id());
        grid.throwAfterRemoving(source.id());

        var thrown = assertThrows(IllegalStateException.class, () -> splitter.execute(splitProposal()));

        assertEquals("injected remove", thrown.getMessage());
        assertBack(before);
        assertEquals(sourceKey, grid.getKeyForBubble(source.id()), "the source is back at its key");
    }

    /** A writer holds a child's lock while the add-children cleanup starts: the cleanup waits, then drains its arrival. */
    @Test
    void exceptionWhileAddingTheChildren_cleansUpUnderTheMutationLocks() throws Exception {
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        before = snapshot();
        var hookReached = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        grid.beforeThrow(() -> {
            hookReached.countDown();
            await(proceed);
        });
        grid.throwAtAdd(4);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var splitThread = new AtomicReference<Thread>();
            var future = pool.submit(() -> {
                splitThread.set(Thread.currentThread());
                splitter.execute(splitProposal());
                return null;
            });
            await(hookReached);
            var child = grid.getAllBubbles().stream().filter(b -> !before.stores().containsKey(b.id())).findFirst()
                            .orElseThrow();
            var lock = child.getMutationLock();
            lock.lock();
            try {
                proceed.countDown();
                // The cleanup queues on the lock we hold; without the locks it would not queue.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!lock.hasQueuedThreads()) {
                    assertTrue(System.nanoTime() < deadline, "the cleanup never waited for the child's lock");
                    Thread.onSpinWait();
                }
                child.putRecord(new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell), "arrival", 1L));
                accountant.register(child.id(), arrival);
            } finally {
                lock.unlock();
            }

            var thrown = assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS));
            assertEquals("injected add", thrown.getCause().getMessage());
        } finally {
            pool.shutdownNow();
        }

        assertEquals(baseBubbles, grid.getBubbleCount(), "every child is out of the grid");
        assertEquals(ENTITIES + 1, source.entityCount(), "the arrival was drained into the source");
        assertEquals(source.id(), accountant.getLocationOfEntity(arrival));
        assertTrue(accountant.validate().success());
    }

    /**
     * The splitter's own undo leaves a child that holds an arrival it cannot move (the accountant refuses). Through
     * the executor, the grid undo keeps that child, and the sweep then declares the arrival's record lost
     * (Luciferase-fy4fu): the child and its accountant entry go, and the result lists the entity as unrestored and
     * as lost.
     */
    @Test
    void executor_childThatCannotBeDrained_isRemovedAndItsRecordIsDeclaredLost() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var arrival = new UUID(rnd.nextLong(), rnd.nextLong());
        var holder = new AtomicReference<EnhancedBubble>();
        accountant.onMove((n, id) -> {
            if (n == 3) {
                for (var bubble : grid.getAllBubbles()) {
                    if (bubble != source && !before.stores().containsKey(bubble.id())) {
                        bubble.putRecord(new EnhancedBubble.EntityRecord(arrival.toString(), interiorPoint(sourceCell),
                                                                         "arrival", 1L));
                        accountant.register(bubble.id(), arrival);
                        holder.set(bubble);
                        accountant.refuseAllMovesOf(arrival);
                        return;
                    }
                }
            }
        });
        before = snapshot();
        accountant.refuseMove(ENTITIES / 2);
        var baseIds = RollbackAsserts.bubbleIds(grid);

        try (var log = new RollbackAsserts.ExecutorLog()) {
            var result = executor.execute(splitProposal());

            assertFalse(result.success(), result.message());
            assertEquals(List.of(arrival), result.unrestoredEntities(), "the entity the child held is listed: " + result.message());
            assertEquals(List.of(arrival), result.lostEntities());
            assertNull(grid.getBubbleById(holder.get().id()), "the child that held it is out of the grid");
            assertNull(accountant.getLocationOfEntity(arrival), "its accountant entry is removed");
            assertEquals(ENTITIES, source.entityCount(), "the split's own records are back");
            assertEquals(baseBubbles, grid.getBubbleCount(), "no child is left");
            assertEquals(ENTITIES, result.entitiesAfter());
            RollbackAsserts.assertPartition(grid, accountant, baseIds);
            RollbackAsserts.assertPurged(grid, accountant);
            assertTrue(log.declaredLost(arrival.toString(), "arrival"), "the record is logged at error");
        }
    }

    /**
     * validate() throws after the split has been applied. The splitter reports a failure that did NOT restore its
     * state, so the executor's full rollback runs: the source is back, no child is left, every record is held once.
     * It is not reported as a failed split that changed nothing.
     */
    @Test
    void validateThrowsAfterTheSplit_isAFailureTheExecutorRollsBack() {
        var executor = new TopologyExecutor(grid, accountant, metrics);
        var before = snapshot();
        accountant.throwOnNextValidate();

        var result = executor.execute(splitProposal());

        assertFalse(result.success(), result.message());
        assertTrue(result.message().contains("post-check threw"), result.message());
        assertEquals(ENTITIES, result.entitiesAfter());
        assertTrue(result.unrestoredEntities().isEmpty(), "every record went back: " + result.unrestoredEntities());
        assertBack(before);
    }

    /** At the splitter alone the same exception comes back as a failure with stateRestored false, children listed. */
    @Test
    void validateThrowsAfterTheSplit_splitterReportsItNotRestored() {
        accountant.throwOnNextValidate();

        var result = splitter.execute(splitProposal());

        assertFalse(result.success());
        assertFalse(result.stateRestored(), "the grid has the children and not the source");
        assertEquals(8, result.childBubbleIds().size());
        assertNull(grid.getBubbleById(source.id()));
    }

    // ---- helpers for the put-back tests ----

    /** Replaces the source in the grid with a Mockito spy that shares its store, and returns it. */
    private EnhancedBubble spyOnSource() {
        var key = grid.getKeyForBubble(source.id());
        grid.removeBubble(source.id());
        var spySource = spy(source);
        grid.addBubble(spySource, key);
        source = spySource;
        before = snapshot();
        return spySource;
    }

    /** The victim is in exactly one child, the accountant names that child, and everything else is in the source. */
    private void assertVictimStaysInItsChild(String victim) {
        var now = snapshot();
        assertEquals(1, now.holders(victim), "the victim is held once");
        var holders = grid.getAllBubbles().stream().filter(b -> b != source && b.getEntities().contains(victim)).toList();
        assertEquals(1, holders.size(), "the victim is in a child that is still in the grid");
        assertEquals(holders.get(0).id(), accountant.getLocationOfEntity(UUID.fromString(victim)));
        assertEquals(baseBubbles + 1, grid.getBubbleCount(), "only that child is left");
        assertEquals(ENTITIES - 1, source.entityCount(), "every other record is back in the source");
        assertTrue(accountant.validate().success());
        assertEquals(ENTITIES, now.stores().values().stream().mapToInt(Map::size).sum(), "no record is lost");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "latch not released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Snapshot before;

    private void assertBack(Snapshot expected) {
        assertEquals(baseBubbles, grid.getBubbleCount(), "no child is left in the grid");
        assertSame(source, grid.getBubbleById(source.id()), "the source is in the grid");
        assertEquals(expected.stores(), snapshot().stores(), "every record is where it was, whole");
        assertEquals(expected.accounted(), snapshot().accounted(), "the accountant holds what it held");
        assertTrue(accountant.validate().success());
        var now = snapshot();
        for (var accountedHere : now.accounted().values()) {
            for (var id : accountedHere) {
                assertEquals(1, now.holders(id.toString()), "entity " + id + " is held by exactly one bubble");
            }
        }
        assertEquals(ENTITIES, now.stores().values().stream().mapToInt(Map::size).sum(), "no record is lost or doubled");
    }

    private void populate(EnhancedBubble bubble, int count) {
        var cell = Tet.tetrahedron(grid.getKeyForBubble(bubble.id()));
        for (int i = 0; i < count; i++) {
            var uuid = new UUID(rnd.nextLong(), rnd.nextLong());
            bubble.putRecord(new EnhancedBubble.EntityRecord(uuid.toString(), interiorPoint(cell), "e" + i, 3L));
            accountant.register(bubble.id(), uuid);
        }
    }

    private Point3f interiorPoint(Tet cell) {
        var v = cell.coordinates();
        var w = new double[4];
        double sum = 0;
        for (int k = 0; k < 4; k++) {
            w[k] = 0.05 + rnd.nextDouble();
            sum += w[k];
        }
        double x = 0, y = 0, z = 0;
        for (int k = 0; k < 4; k++) {
            x += w[k] / sum * v[k].x;
            y += w[k] / sum * v[k].y;
            z += w[k] / sum * v[k].z;
        }
        return new Point3f((float) x, (float) y, (float) z);
    }

    private SplitProposal splitProposal() {
        return new SplitProposal(UUID.randomUUID(), source.id(), new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                 DigestAlgorithm.DEFAULT.getOrigin(), 1_000L);
    }

    private Snapshot snapshot() {
        var stores = new HashMap<UUID, Map<String, EnhancedBubble.EntityRecord>>();
        for (var bubble : grid.getAllBubbles()) {
            var records = new HashMap<String, EnhancedBubble.EntityRecord>();
            for (var r : bubble.getAllEntityRecords()) {
                records.put(r.id(), r);
            }
            stores.put(bubble.id(), records);
        }
        var accounted = new HashMap<UUID, Set<UUID>>();
        for (var bubbleId : accountant.getDistribution().keySet()) {
            accounted.put(bubbleId, new HashSet<>(accountant.entitiesInBubble(bubbleId)));
        }
        return new Snapshot(stores, accounted);
    }

    private record Snapshot(Map<UUID, Map<String, EnhancedBubble.EntityRecord>> stores, Map<UUID, Set<UUID>> accounted) {
        int holders(String id) {
            return (int) stores.values().stream().filter(m -> m.containsKey(id)).count();
        }
    }

    private static final class AtomicRecord {
        EnhancedBubble.EntityRecord record;
    }

    /** An accountant that runs a hook before each move, and throws at, or refuses, the n-th. */
    private static final class ScriptedAccountant extends EntityAccountant {
        private int throwAt = -1;
        private int refuseAt = -1;
        private int moves;
        private UUID refuseAll;
        private boolean throwOnNextValidate;
        private RuntimeException throwInstance;
        private int validates;
        private int failValidateAt = -1;
        private Runnable beforeFailedValidate = () -> { };
        private java.util.function.IntConsumer onValidate = n -> { };

        /** The injected exception at {@link #throwAtMove} is this instance (a reused or cached exception). */
        void throwInstance(RuntimeException instance) {
            throwInstance = instance;
        }

        /** The n-th validation (the splitter's is the first, the executor's the second) reports a failure. */
        void failValidateAt(int n, Runnable before) {
            failValidateAt = n;
            beforeFailedValidate = before;
        }

        /** Runs before every validation, with its number. */
        void onValidate(java.util.function.IntConsumer hook) {
            onValidate = hook;
        }
        private BiConsumer<Integer, UUID> onMove = (n, id) -> { };

        void throwOnNextValidate() {
            throwOnNextValidate = true;
        }

        @Override
        public com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult validate() {
            if (throwOnNextValidate) {
                throwOnNextValidate = false;
                throw new IllegalStateException("injected validate");
            }
            validates++;
            onValidate.accept(validates);
            if (validates == failValidateAt) {
                beforeFailedValidate.run();
                return new com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult(
                    false, 1, List.of("injected validation failure"));
            }
            return super.validate();
        }

        void onMove(BiConsumer<Integer, UUID> hook) {
            onMove = hook;
        }

        void throwAtMove(int n) {
            throwAt = n;
        }

        void refuseMove(int n) {
            refuseAt = n;
        }

        void refuseAllMovesOf(UUID id) {
            refuseAll = id;
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            moves++;
            onMove.accept(moves, entityId);
            if (moves == throwAt) {
                throw throwInstance != null ? throwInstance : new IllegalStateException("injected");
            }
            if (moves == refuseAt || entityId.equals(refuseAll)) {
                return false;
            }
            return super.moveBetweenBubbles(entityId, fromBubble, toBubble);
        }
    }

    /** A grid whose n-th addBubble, counted from {@link #throwAtAdd}, throws. */
    private static final class ThrowingGrid extends TetreeBubbleGrid {
        private int throwAt = -1;
        private int adds;
        private UUID throwAfterRemoving;
        private Runnable beforeThrow = () -> { };
        private UUID refuseAdd;
        private boolean spyOnChildren;

        /** addBubble of this id throws (a re-add of the source that cannot happen). */
        void refuseAdd(UUID id) {
            refuseAdd = id;
        }

        /** Every bubble added from now on that is not already a spy is added as a spy of itself. */
        void spyOnChildren() {
            spyOnChildren = true;
        }

        ThrowingGrid(byte maxLevel) {
            super(maxLevel);
        }

        /** removeBubble of this id removes it and then throws. */
        void throwAfterRemoving(UUID id) {
            throwAfterRemoving = id;
        }

        /** Runs on the calling thread just before the throwing addBubble throws. */
        void beforeThrow(Runnable hook) {
            beforeThrow = hook;
        }

        @Override
        public boolean removeBubble(UUID bubbleId) {
            var removed = super.removeBubble(bubbleId);
            if (bubbleId.equals(throwAfterRemoving)) {
                throwAfterRemoving = null;
                throw new IllegalStateException("injected remove");
            }
            return removed;
        }

        void throwAtAdd(int n) {
            throwAt = n;
            adds = 0;
        }

        @Override
        public void addBubble(EnhancedBubble bubble, TetreeKey<?> key) {
            if (throwAt > 0 && ++adds == throwAt) {
                beforeThrow.run();
                throw new IllegalStateException("injected add");
            }
            if (bubble.id().equals(refuseAdd)) {
                throw new IllegalStateException("injected re-add");
            }
            super.addBubble(spyOnChildren && !org.mockito.Mockito.mockingDetails(bubble).isSpy()
                            ? org.mockito.Mockito.spy(bubble) : bubble, key);
        }
    }
}
