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

import com.hellblazer.luciferase.common.time.TestClock;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.topology.BubbleMerger;
import com.hellblazer.luciferase.simulation.topology.MergeProposal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import org.mockito.Mockito;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;

/**
 * Tests for the BubbleMerger entity-move <em>mechanism</em> (move + duplicate detection +
 * conservation + atomic rollback + mutation-lock protocol).
 * <p>
 * <b>RDR-018 AC-4:</b> the public {@link BubbleMerger#execute} entry point now hard-fences every
 * arbitrary two-bubble merge (it would punch a partition coverage hole — see
 * {@link BubbleMergerCoverageFenceTest}). The move machinery these tests exercise is still
 * correct. The merge that preserves coverage is {@code CollapseProposal} ({@code executeCollapse});
 * these tests drive the two-bubble mechanism directly through the package-private {@link BubbleMerger#executeMerge} seam.
 * Tests of the public contract that survive unchanged (null proposal, "not found") still call
 * {@link BubbleMerger#execute}.
 *
 * @author hal.hildebrand
 */
class BubbleMergerTest {
    private static final TestClock JC1KH_CLOCK = new TestClock(1_000L); // determinism mandate (Luciferase-jc1kh)

    private TetreeBubbleGrid bubbleGrid;
    private EntityAccountant accountant;
    private TopologyMetrics metrics;
    private BubbleMerger merger;

    @BeforeEach
    void setUp() {
        bubbleGrid = new TetreeBubbleGrid((byte) 2);
        accountant = new EntityAccountant();
        metrics = new TopologyMetrics();
        merger = new BubbleMerger(bubbleGrid, accountant, OperationTracker.NOOP, metrics);
    }

    @Test
    void testMergeWithNoDuplicates() {
        // Create 2 bubbles with distinct entities
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        addEntities(bubble1, 300);
        addEntities(bubble2, 200);

        int totalBefore = accountant.entitiesInBubble(bubble1.id()).size() +
                         accountant.entitiesInBubble(bubble2.id()).size();
        assertEquals(500, totalBefore, "Should have 500 total entities");

        // Create merge proposal
        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        // Execute the merge mechanism directly (public execute() is fenced — AC-4)
        var result = merger.executeMerge(proposal);

        // Verify result
        assertTrue(result.success(), "Merge should succeed: " + result.message());
        assertEquals(500, result.entitiesBefore(), "Entities before should be 500");
        assertEquals(500, result.entitiesAfter(), "Entities after should be 500");
        assertEquals(0, result.duplicatesFound(), "Should have no duplicates");

        // Verify all entities moved to bubble1
        int bubble1Entities = accountant.entitiesInBubble(bubble1.id()).size();
        int bubble2Entities = accountant.entitiesInBubble(bubble2.id()).size();
        assertEquals(500, bubble1Entities, "Bubble1 should have all 500 entities");
        assertEquals(0, bubble2Entities, "Bubble2 should be empty");

        // Verify no duplicates
        var validation = accountant.validate();
        assertTrue(validation.success(), "Entity validation should pass: " + validation.details());
    }

    /**
     * The same id is registered under both bubbles (the accountant's register accepts that). Contract: the merged bubble
     * keeps the id once, bubble2's copy is dropped, the accountant ends with every id under exactly one bubble, the
     * duplicates are counted, and the merge succeeds (Luciferase-fy4fu).
     */
    @Test
    void testMergeDetectsDuplicates() {
        // Create 2 bubbles
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        // Add 200 unique entities to bubble1 and 100 to bubble2
        addEntities(bubble1, 200);
        addEntities(bubble2, 100);

        // 50 duplicates: the same UUID in both bubbles, registered under both. Half are registered bubble1 last, so the
        // accountant's single location names bubble1 for them, and bubble2 last for the others.
        var duplicateIds = new java.util.ArrayList<UUID>();
        for (int i = 0; i < 50; i++) {
            var entityId = UUID.randomUUID();
            duplicateIds.add(entityId);

            bubble1.addEntity(entityId.toString(), new Point3f(i * 0.01f, 0.0f, 0.0f), null);
            bubble2.addEntity(entityId.toString(), new Point3f(i * 0.01f, 0.0f, 0.0f), null);
            if (i % 2 == 0) {
                accountant.register(bubble1.id(), entityId);
                accountant.register(bubble2.id(), entityId);
            } else {
                accountant.register(bubble2.id(), entityId);
                accountant.register(bubble1.id(), entityId);
            }
        }
        var allIds = new java.util.HashSet<String>();
        for (var b : java.util.List.of(bubble1, bubble2)) {
            allIds.addAll(b.getEntities());
        }
        assertEquals(350, allIds.size(), "200 + 100 + 50 distinct ids");
        // Before: each duplicate is listed under both bubbles, so the accountant is invalid.
        assertFalse(accountant.validate().success());
        int totalBefore = accountant.entitiesInBubble(bubble1.id()).size() +
                         accountant.entitiesInBubble(bubble2.id()).size();
        assertEquals(400, totalBefore);

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = merger.executeMerge(proposal);

        assertTrue(result.success(), "Merge should succeed even with duplicates: " + result.message());
        assertEquals(50, result.duplicatesFound(), "Should detect 50 duplicates");
        assertEquals(100, result.entitiesMoved(), "only the unique entities of bubble2 are moved");
        assertEquals(400, result.entitiesBefore());
        assertEquals(350, result.entitiesAfter(), "each duplicate is held once");

        // Conservation: every distinct id is in the merged bubble's store and in the accountant under bubble1 only.
        assertNull(bubbleGrid.getBubbleById(bubble2.id()), "bubble2 is gone");
        assertEquals(350, bubble1.entityCount());
        assertEquals(allIds, new java.util.HashSet<>(bubble1.getEntities()), "no id is lost or added");
        assertEquals(350, accountant.entitiesInBubble(bubble1.id()).size());
        assertTrue(accountant.entitiesInBubble(bubble2.id()).isEmpty(), "nothing is left under bubble2");
        for (var id : allIds) {
            assertEquals(bubble1.id(), accountant.getLocationOfEntity(UUID.fromString(id)), "id " + id);
        }
        for (var id : duplicateIds) {
            assertEquals(bubble1.id(), accountant.getLocationOfEntity(id));
        }
        assertTrue(accountant.validate().success(), "every id is under exactly one bubble: " + accountant.validate().details());
    }

    /**
     * A move fails after the duplicates were resolved. The merge reports failure and puts everything back: bubble2 holds
     * its records again (the duplicates' too), both bubbles list each duplicate as before, and each id has the location it
     * had (Luciferase-fy4fu).
     */
    @Test
    void testMergeWithDuplicates_whenAMoveFails_restoresTheDuplicatesToo() {
        var failing = new EntityAccountant() {
            private int moves;

            @Override
            public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
                return ++moves != 3 && super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            }
        };
        var failingMerger = new BubbleMerger(bubbleGrid, failing, OperationTracker.NOOP, metrics);
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);
        for (int i = 0; i < 20; i++) {
            var id = UUID.randomUUID();
            bubble1.addEntity(id.toString(), new Point3f(i * 0.01f, 0.0f, 0.0f), null);
            failing.register(bubble1.id(), id);
        }
        for (int i = 0; i < 10; i++) {
            var id = UUID.randomUUID();
            bubble2.addEntity(id.toString(), new Point3f(i * 0.01f, 0.1f, 0.0f), null);
            failing.register(bubble2.id(), id);
        }
        for (int i = 0; i < 5; i++) {
            var id = UUID.randomUUID();
            bubble1.addEntity(id.toString(), new Point3f(i * 0.01f, 0.2f, 0.0f), null);
            bubble2.addEntity(id.toString(), new Point3f(i * 0.01f, 0.2f, 0.0f), null);
            if (i % 2 == 0) {
                failing.register(bubble1.id(), id);
                failing.register(bubble2.id(), id);
            } else {
                failing.register(bubble2.id(), id);
                failing.register(bubble1.id(), id);
            }
        }
        var in1 = new java.util.HashSet<>(failing.entitiesInBubble(bubble1.id()));
        var in2 = new java.util.HashSet<>(failing.entitiesInBubble(bubble2.id()));
        var store1 = new java.util.HashSet<>(bubble1.getEntities());
        var store2 = new java.util.HashSet<>(bubble2.getEntities());
        var location = new java.util.HashMap<UUID, UUID>();
        for (var id : in1) location.put(id, failing.getLocationOfEntity(id));
        for (var id : in2) location.put(id, failing.getLocationOfEntity(id));

        var result = failingMerger.executeMerge(new MergeProposal(UUID.randomUUID(), bubble1.id(), bubble2.id(),
                                                                  DigestAlgorithm.DEFAULT.getOrigin(),
                                                                  JC1KH_CLOCK.currentTimeMillis()));

        assertFalse(result.success(), result.message());
        assertSame(bubble2, bubbleGrid.getBubbleById(bubble2.id()), "bubble2 stays in the grid");
        assertEquals(in1, failing.entitiesInBubble(bubble1.id()));
        assertEquals(in2, failing.entitiesInBubble(bubble2.id()));
        assertEquals(store1, bubble1.getEntities());
        assertEquals(store2, bubble2.getEntities());
        for (var entry : location.entrySet()) {
            assertEquals(entry.getValue(), failing.getLocationOfEntity(entry.getKey()), "location of " + entry.getKey());
        }
    }

    /**
     * A move fails and bubble2 will not take back the first record that moved (its put throws for a reason other than
     * a duplicate). The record is still in bubble1, which is in the grid, so it stays there: the accountant names bubble1
     * for it again, the whole record is logged, and nothing is taken from bubble1 (the old code took it and destroyed the
     * only copy).
     */
    @Test
    void testMergeRollback_whenBubble2WillNotTakeARecordBack_keepsItInBubble1() {
        var victim = new java.util.concurrent.atomic.AtomicReference<String>();
        var failing = new EntityAccountant() {
            private int moves;

            @Override
            public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
                victim.compareAndSet(null, entityId.toString());
                return ++moves != 4 && super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            }
        };
        var failingMerger = new BubbleMerger(bubbleGrid, failing, OperationTracker.NOOP, metrics);
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var realBubble2 = bubbles.get(1);
        var key2 = bubbleGrid.getKeyForBubble(realBubble2.id());
        bubbleGrid.removeBubble(realBubble2.id());
        var bubble2 = Mockito.spy(realBubble2);
        bubbleGrid.addBubble(bubble2, key2);
        for (int i = 0; i < 4; i++) {
            var id = UUID.randomUUID();
            bubble1.addEntity(id.toString(), new Point3f(i * 0.01f, 0.0f, 0.0f), null);
            failing.register(bubble1.id(), id);
        }
        for (int i = 0; i < 6; i++) {
            var id = UUID.randomUUID();
            bubble2.addEntity(id.toString(), new Point3f(i * 0.01f, 0.1f, 0.0f), null);
            failing.register(bubble2.id(), id);
        }
        // the forward path never puts into bubble2; only the rollback does
        Mockito.doThrow(new RuntimeException("bubble2 refuses"))
               .when(bubble2).putRecord(org.mockito.ArgumentMatchers.argThat(r -> r != null && r.id().equals(victim.get())));
        var beforeRecords = new java.util.HashMap<String, EnhancedBubble.EntityRecord>();
        for (var b : List.of(bubble1, bubble2)) {
            b.getAllEntityRecords().forEach(r -> beforeRecords.put(r.id(), r));
        }

        try (var log = new RollbackAsserts.ExecutorLog(BubbleMerger.class)) {
            var result = failingMerger.executeMerge(new MergeProposal(UUID.randomUUID(), bubble1.id(), bubble2.id(),
                                                                      DigestAlgorithm.DEFAULT.getOrigin(),
                                                                      JC1KH_CLOCK.currentTimeMillis()));

            assertFalse(result.success(), result.message());
            assertNotNull(victim.get());
            var victimId = UUID.fromString(victim.get());
            assertTrue(bubble1.getEntities().contains(victim.get()), "the record stays in bubble1");
            assertFalse(bubble2.getEntities().contains(victim.get()));
            assertEquals(bubble1.id(), failing.getLocationOfEntity(victimId), "the accountant names bubble1 for it again");
            int held = 0;
            for (var b : List.of(bubble1, bubble2)) {
                held += b.entityCount();
            }
            assertEquals(10, held, "no record is destroyed");
            assertEquals(5, bubble2.entityCount(), "the other moved records are back in bubble2");
            assertTrue(failing.validate().success(), "every id is held once and named once");
            assertTrue(log.hasError("MERGE-ROLLBACK-FAILED", victim.get(), beforeRecords.get(victim.get()).toString()),
                       "the whole record is logged");
        }
    }

    /**
     * Through the executor a successful merge that resolved duplicate ids is not a count mismatch: the executor's check
     * expects the accountant total to fall by one for each duplicate the merge reports. The public merge entry is fenced,
     * so the test merger runs the package-private mechanism.
     */
    @Test
    void testExecutor_aSuccessfulMergeThatResolvedDuplicates_isNotACountMismatch() {
        var executor = new TopologyExecutor(bubbleGrid, accountant, metrics, 0f,
                                            e -> new BubbleMerger(bubbleGrid, accountant, e, metrics) {
                                                @Override
                                                public MergeExecutionResult execute(MergeProposal proposal) {
                                                    return executeMerge(proposal);
                                                }
                                            });
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);
        addEntities(bubble1, 6);
        addEntities(bubble2, 4);
        for (int i = 0; i < 3; i++) {
            var id = UUID.randomUUID();
            bubble1.addEntity(id.toString(), new Point3f(i * 0.01f, 0.2f, 0.0f), null);
            bubble2.addEntity(id.toString(), new Point3f(i * 0.01f, 0.2f, 0.0f), null);
            accountant.register(bubble2.id(), id);
            accountant.register(bubble1.id(), id);
        }

        var result = executor.execute(new MergeProposal(UUID.randomUUID(), bubble1.id(), bubble2.id(),
                                                        DigestAlgorithm.DEFAULT.getOrigin(),
                                                        JC1KH_CLOCK.currentTimeMillis()));

        assertTrue(result.success(), result.message());
        assertEquals(16, result.entitiesBefore(), "each duplicate is listed under both bubbles");
        assertEquals(13, result.entitiesAfter(), "and is held once afterwards");
        assertTrue(result.unrestoredEntities().isEmpty());
        assertNull(bubbleGrid.getBubbleById(bubble2.id()), "the merge went through: bubble2 is gone");
        assertEquals(13, bubble1.entityCount());
    }

    // -----------------------------------------------------------------------
    // An exception inside the merge undoes it (the put, the move, the take, the validation and the removal can throw)
    // -----------------------------------------------------------------------

    private record Books(java.util.Set<String> store1, java.util.Set<String> store2, java.util.Set<UUID> acct1,
                         java.util.Set<UUID> acct2) {
    }

    private static Books books(EnhancedBubble b1, EnhancedBubble b2, EntityAccountant acct) {
        return new Books(new java.util.HashSet<>(b1.getEntities()), new java.util.HashSet<>(b2.getEntities()),
                         new java.util.HashSet<>(acct.entitiesInBubble(b1.id())),
                         new java.util.HashSet<>(acct.entitiesInBubble(b2.id())));
    }

    private void fill(EnhancedBubble bubble, EntityAccountant acct, int count, float y) {
        for (int i = 0; i < count; i++) {
            var id = UUID.randomUUID();
            bubble.addEntity(id.toString(), new Point3f(i * 0.01f, y, 0.0f), null);
            acct.register(bubble.id(), id);
        }
    }

    private MergeProposal mergeOf(EnhancedBubble b1, EnhancedBubble b2) {
        return new MergeProposal(UUID.randomUUID(), b1.id(), b2.id(), DigestAlgorithm.DEFAULT.getOrigin(),
                                 JC1KH_CLOCK.currentTimeMillis());
    }

    private void assertMergeUndone(TetreeBubbleGrid grid, EnhancedBubble b1, EnhancedBubble b2, EntityAccountant acct,
                                   Books before) {
        assertEquals(before, books(b1, b2, acct), "every record and every entry is where it was");
        assertSame(b2, grid.getBubbleById(b2.id()), "bubble2 is in the grid");
        assertTrue(acct.validate().success(), "no id is held twice");
    }

    @Test
    void testMerge_whenAMoveThrows_undoesTheMergeAndRethrows() {
        var failing = new EntityAccountant() {
            private int moves;

            @Override
            public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
                if (++moves == 3) {
                    throw new IllegalStateException("injected move");
                }
                return super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            }
        };
        var failingMerger = new BubbleMerger(bubbleGrid, failing, OperationTracker.NOOP, metrics);
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        fill(bubbles.get(0), failing, 4, 0.0f);
        fill(bubbles.get(1), failing, 6, 0.1f);
        var before = books(bubbles.get(0), bubbles.get(1), failing);

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> failingMerger.executeMerge(mergeOf(bubbles.get(0), bubbles.get(1))));

        assertEquals("injected move", thrown.getMessage());
        assertMergeUndone(bubbleGrid, bubbles.get(0), bubbles.get(1), failing, before);
    }

    @Test
    void testMerge_whenBubble1sPutThrows_undoesTheMergeAndRethrows() {
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var real1 = bubbles.get(0);
        var key1 = bubbleGrid.getKeyForBubble(real1.id());
        bubbleGrid.removeBubble(real1.id());
        var bubble1 = Mockito.spy(real1);
        bubbleGrid.addBubble(bubble1, key1);
        var bubble2 = bubbles.get(1);
        fill(bubble1, accountant, 4, 0.0f);
        fill(bubble2, accountant, 6, 0.1f);
        var victim = bubble2.getAllEntityRecords().get(2).id();
        Mockito.doThrow(new IllegalArgumentException("bad position")).when(bubble1)
               .putRecord(org.mockito.ArgumentMatchers.argThat(r -> r != null && r.id().equals(victim)));
        var before = books(bubble1, bubble2, accountant);

        var thrown = assertThrows(IllegalArgumentException.class,
                                  () -> merger.executeMerge(mergeOf(bubble1, bubble2)));

        assertEquals("bad position", thrown.getMessage());
        assertMergeUndone(bubbleGrid, bubble1, bubble2, accountant, before);
    }

    @Test
    void testMerge_whenBubble2sTakeThrows_undoesTheMergeAndRethrows() {
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var real2 = bubbles.get(1);
        var key2 = bubbleGrid.getKeyForBubble(real2.id());
        bubbleGrid.removeBubble(real2.id());
        var bubble2 = Mockito.spy(real2);
        bubbleGrid.addBubble(bubble2, key2);
        fill(bubble1, accountant, 4, 0.0f);
        fill(bubble2, accountant, 6, 0.1f);
        var victim = bubble2.getAllEntityRecords().get(2).id();
        Mockito.doThrow(new IllegalStateException("take fails")).when(bubble2).takeRecord(victim);
        var before = books(bubble1, bubble2, accountant);

        // the record is in bubble1, named by the accountant for bubble1, and still in bubble2 when the take throws
        var thrown = assertThrows(IllegalStateException.class,
                                  () -> merger.executeMerge(mergeOf(bubble1, bubble2)));

        assertEquals("take fails", thrown.getMessage());
        assertMergeUndone(bubbleGrid, bubble1, bubble2, accountant, before);
    }

    @Test
    void testMerge_whenTheValidationThrows_undoesTheMergeAndRethrows() {
        var failing = new EntityAccountant() {
            @Override
            public com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult validate() {
                throw new IllegalStateException("validate throws");
            }
        };
        var failingMerger = new BubbleMerger(bubbleGrid, failing, OperationTracker.NOOP, metrics);
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        fill(bubbles.get(0), failing, 4, 0.0f);
        fill(bubbles.get(1), failing, 6, 0.1f);
        var before = books(bubbles.get(0), bubbles.get(1), failing);

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> failingMerger.executeMerge(mergeOf(bubbles.get(0), bubbles.get(1))));

        assertEquals("validate throws", thrown.getMessage());
        assertEquals(before, books(bubbles.get(0), bubbles.get(1), failing));
        assertSame(bubbles.get(1), bubbleGrid.getBubbleById(bubbles.get(1).id()));
    }

    @Test
    void testMerge_whenTheGridThrowsOnTheRemoval_undoesTheMergeAndRethrows() {
        var grid = new TetreeBubbleGrid((byte) 2) {
            @Override
            public boolean removeBubble(UUID bubbleId) {
                throw new IllegalStateException("removal fails");
            }
        };
        var acct = new EntityAccountant();
        var gridMerger = new BubbleMerger(grid, acct, OperationTracker.NOOP, metrics);
        grid.createBubbles(2, (byte) 1, 10);
        var bubbles = grid.getAllBubbles().stream().toList();
        fill(bubbles.get(0), acct, 4, 0.0f);
        fill(bubbles.get(1), acct, 6, 0.1f);
        var before = books(bubbles.get(0), bubbles.get(1), acct);

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> gridMerger.executeMerge(mergeOf(bubbles.get(0), bubbles.get(1))));

        assertEquals("removal fails", thrown.getMessage());
        assertMergeUndone(grid, bubbles.get(0), bubbles.get(1), acct, before);
    }

    private TopologyExecutor executorWithTestMerger(TetreeBubbleGrid grid, EntityAccountant acct, TopologyMetrics m) {
        return new TopologyExecutor(grid, acct, m, 0f,
                                    e -> new BubbleMerger(grid, acct, e, m) {
                                        @Override
                                        public MergeExecutionResult execute(MergeProposal proposal) {
                                            return executeMerge(proposal);
                                        }
                                    });
    }

    private static long mergesFailed(TopologyMetrics m) {
        return m.getMetrics().get("topology_merges_failed_total");
    }

    /** The executor turns the merge's exception into a failed result and a failed event, and counts it once. */
    @Test
    void testExecutor_whenTheMergeThrows_isAFailedResultCountedOnce() {
        var failing = new EntityAccountant() {
            private int moves;

            @Override
            public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
                if (++moves == 3) {
                    throw new IllegalStateException("injected move");
                }
                return super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            }
        };
        var executor = executorWithTestMerger(bubbleGrid, failing, metrics);
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        fill(bubbles.get(0), failing, 4, 0.0f);
        fill(bubbles.get(1), failing, 6, 0.1f);
        var before = books(bubbles.get(0), bubbles.get(1), failing);
        long failedBefore = mergesFailed(metrics);

        var result = executor.execute(mergeOf(bubbles.get(0), bubbles.get(1)));

        assertFalse(result.success());
        assertTrue(result.message().contains("Merge threw"), result.message());
        assertTrue(result.lostEntities().isEmpty());
        assertEquals(failedBefore + 1, mergesFailed(metrics), "counted once");
        assertMergeUndone(bubbleGrid, bubbles.get(0), bubbles.get(1), failing, before);
    }

    @Test
    void testExecutor_whenTheMergeReturnsAFailure_isCountedOnce() {
        var failing = new EntityAccountant() {
            private int moves;

            @Override
            public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
                return ++moves != 3 && super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            }
        };
        var executor = executorWithTestMerger(bubbleGrid, failing, metrics);
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        fill(bubbles.get(0), failing, 4, 0.0f);
        fill(bubbles.get(1), failing, 6, 0.1f);
        long failedBefore = mergesFailed(metrics);

        var result = executor.execute(mergeOf(bubbles.get(0), bubbles.get(1)));

        assertFalse(result.success());
        assertEquals(failedBefore + 1, mergesFailed(metrics), "counted once");
    }

    /**
     * The merge succeeds and the executor's validation then fails; the rollback's accountant move for one entity fails.
     * The entity was not put back, so the result lists it.
     */
    @Test
    void testExecutor_aFailedRollbackMoveListsTheEntityAsUnrestored() {
        var victim = new java.util.concurrent.atomic.AtomicReference<UUID>();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var validates = new java.util.concurrent.atomic.AtomicInteger();
        var failing = new EntityAccountant() {
            @Override
            public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
                return !(armed.get() && entityId.equals(victim.get())) && super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            }

            @Override
            public com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult validate() {
                if (validates.incrementAndGet() == 2) {   // the merger's was the first
                    armed.set(true);
                    return new com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult(
                        false, 1, List.of("injected validation failure"));
                }
                return super.validate();
            }
        };
        var executor = executorWithTestMerger(bubbleGrid, failing, metrics);
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        fill(bubbles.get(0), failing, 4, 0.0f);
        fill(bubbles.get(1), failing, 6, 0.1f);
        victim.set(UUID.fromString(bubbles.get(1).getAllEntityRecords().get(0).id()));

        var result = executor.execute(mergeOf(bubbles.get(0), bubbles.get(1)));

        assertFalse(result.success(), result.message());
        assertEquals(List.of(victim.get()), result.unrestoredEntities(), "the entity the accountant would not move back");
        assertTrue(result.lostEntities().isEmpty(), "its record is in a bubble of the grid");
    }

    @Test
    void testMergeValidatesEntityConservation() {
        // Create 2 bubbles
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        addEntities(bubble1, 250);
        addEntities(bubble2, 250);

        int totalBefore = accountant.entitiesInBubble(bubble1.id()).size() +
                         accountant.entitiesInBubble(bubble2.id()).size();

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = merger.executeMerge(proposal);

        // Verify conservation
        assertTrue(result.success(), "Merge should succeed");
        assertEquals(totalBefore, result.entitiesAfter(), "Total entities should be conserved");

        // Verify Accountant validation passes
        var validation = accountant.validate();
        assertTrue(validation.success(), "Entity validation should pass");
        assertEquals(0, validation.errorCount(), "Should have no validation errors");
    }

    @Test
    void testMergeRejectsNonexistentBubble1() {
        bubbleGrid.createBubbles(1, (byte) 1, 10);
        var bubble2 = bubbleGrid.getAllBubbles().iterator().next();

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            UUID.randomUUID(), // Non-existent bubble1
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = merger.execute(proposal);

        assertFalse(result.success(), "Should reject non-existent bubble1");
        assertTrue(result.message().contains("not found"), "Should mention bubble not found");
    }

    @Test
    void testMergeRejectsNonexistentBubble2() {
        bubbleGrid.createBubbles(1, (byte) 1, 10);
        var bubble1 = bubbleGrid.getAllBubbles().iterator().next();

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            UUID.randomUUID(), // Non-existent bubble2
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = merger.execute(proposal);

        assertFalse(result.success(), "Should reject non-existent bubble2");
        assertTrue(result.message().contains("not found"), "Should mention bubble not found");
    }

    @Test
    void testMergeEmptyBubble() {
        // Create 2 bubbles, only populate bubble1
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        addEntities(bubble1, 300);
        // bubble2 has no entities

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = merger.executeMerge(proposal);

        // Should succeed (merging empty bubble is valid)
        assertTrue(result.success(), "Merge should succeed even with empty bubble2");
        assertEquals(300, result.entitiesBefore(), "Should have 300 entities before");
        assertEquals(300, result.entitiesAfter(), "Should have 300 entities after");
    }

    @Test
    void testMergeNullProposalThrows() {
        assertThrows(NullPointerException.class, () -> {
            merger.execute(null);
        }, "Should reject null proposal");
    }

    @Test
    void testConstructorNullBubbleGridThrows() {
        assertThrows(NullPointerException.class, () -> {
            new BubbleMerger(null, accountant, OperationTracker.NOOP, metrics);
        }, "Should reject null bubble grid");
    }

    @Test
    void testConstructorNullAccountantThrows() {
        assertThrows(NullPointerException.class, () -> {
            new BubbleMerger(bubbleGrid, null, OperationTracker.NOOP, metrics);
        }, "Should reject null accountant");
    }

    @Test
    void testConstructorNullMetricsThrows() {
        assertThrows(NullPointerException.class, () -> {
            new BubbleMerger(bubbleGrid, accountant, OperationTracker.NOOP, null);
        }, "Should reject null metrics");
    }

    /**
     * Verifies that a moveBetweenBubbles failure aborts the entire merge atomically —
     * no entities are stranded or lost.  After the partial-failure the accountant must
     * report that:
     * <ul>
     *   <li>Every entity is still in exactly one bubble (no orphans)</li>
     *   <li>bubble2 entity count == entities2Before (full rollback to source)</li>
     *   <li>bubble1 entity count == entities1Before (no net change)</li>
     *   <li>accountant.validate() passes</li>
     * </ul>
     */
    @Test
    void testPartialMergeFailureRollsBackNoEntitiesStranded() {
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        int entities1Before = 30;
        int entities2Before = 60;
        addEntities(bubble1, entities1Before);
        addEntities(bubble2, entities2Before);

        // Fail forward moves from bubble2→bubble1 after 20 successes.
        // Rollback moves (bubble1→bubble2) pass through to the delegate.
        var failingAccountant = new FailAfterNForwardMovesAccountant(accountant, 20, bubble2.id(), bubble1.id());
        var failingMerger = new BubbleMerger(bubbleGrid, failingAccountant, OperationTracker.NOOP, metrics);

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = failingMerger.executeMerge(proposal);

        // Merge must fail
        assertFalse(result.success(), "Merge must fail when a forward move fails");

        // No entities must be stranded — both bubbles should be at their pre-merge counts
        int b1After = accountant.entitiesInBubble(bubble1.id()).size();
        int b2After = accountant.entitiesInBubble(bubble2.id()).size();

        assertEquals(entities1Before, b1After,
                     "bubble1 entity count must be restored to pre-merge value after rollback");
        assertEquals(entities2Before, b2After,
                     "bubble2 entity count must be restored to pre-merge value after rollback — no entities stranded");
        assertEquals(entities1Before + entities2Before, b1After + b2After,
                     "Total entity count must be conserved after rollback");

        // Accountant must be fully consistent
        var validation = accountant.validate();
        assertTrue(validation.success(),
                   "Accountant must be consistent after failed merge rollback: " + validation.details());
    }

    /**
     * Verifies that conservation is checked against the snapshot captured at merge
     * start plus {@code entitiesMoved}, NOT via two separate live accountant reads
     * that could race with concurrent mutations.
     * <p>
     * Runs a normal successful merge and checks that the result reports the correct
     * snapshot-derived conservation figures.
     */
    @Test
    void testConservationDerivedFromSnapshotNotLiveReads() {
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        addEntities(bubble1, 150);
        addEntities(bubble2, 100);

        int snapshotBefore = accountant.entitiesInBubble(bubble1.id()).size()
                           + accountant.entitiesInBubble(bubble2.id()).size();
        assertEquals(250, snapshotBefore);

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        var result = merger.executeMerge(proposal);

        assertTrue(result.success(), "Merge should succeed: " + result.message());

        // entitiesBefore must reflect the snapshot captured at the start of the merge
        assertEquals(snapshotBefore, result.entitiesBefore(),
                     "entitiesBefore must equal the snapshot taken at start of merge");
        // entitiesAfter must equal the snapshot (no leak, no duplication)
        assertEquals(snapshotBefore, result.entitiesAfter(),
                     "entitiesAfter must equal entitiesBefore (conservation)");

        // Live counts must also agree
        int b1After = accountant.entitiesInBubble(bubble1.id()).size();
        int b2After = accountant.entitiesInBubble(bubble2.id()).size();
        assertEquals(snapshotBefore, b1After + b2After,
                     "Live entity counts must also sum to the snapshot");

        var validation = accountant.validate();
        assertTrue(validation.success(), "Accountant must be valid after merge");
    }

    /**
     * Verifies that when BOTH the forward merge move AND the corresponding rollback move
     * fail, the merger:
     * <ul>
     *   <li>does NOT throw</li>
     *   <li>returns a failure result</li>
     *   <li>continues the rollback loop for remaining entities (best-effort)</li>
     * </ul>
     * The orphaned-entity log.error is the diagnosability contract; we cannot assert
     * log output without a capturing appender, so we assert no-throw + failure result.
     */
    @Test
    void testRollbackMoveFailureLogsAndContinues() {
        bubbleGrid.createBubbles(2, (byte) 1, 10);
        var bubbles = bubbleGrid.getAllBubbles().stream().toList();
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        addEntities(bubble1, 20);
        addEntities(bubble2, 60);

        // Fail forward moves from bubble2→bubble1 after 20 successes, AND fail rollbacks.
        var failBoth = new FailBothMovesAccountant(accountant, 20, bubble2.id(), bubble1.id());
        var failingMerger = new BubbleMerger(bubbleGrid, failBoth, OperationTracker.NOOP, metrics);

        var proposal = new MergeProposal(
            UUID.randomUUID(),
            bubble1.id(),
            bubble2.id(),
            DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis()
        );

        // Must NOT throw even though rollback moves also fail.
        var result = assertDoesNotThrow(() -> failingMerger.executeMerge(proposal),
            "Merger must not throw when rollback moves fail");

        assertFalse(result.success(), "Merge must report failure when forward move fails");
    }

    /**
     * Bead Luciferase-7wzml.20 — BubbleMerger mutation-lock protocol.
     * <p>
     * A concurrent merge and a simulated migration on the SAME bubble pair must:
     * <ol>
     *   <li>Not deadlock (bounded by a 10-second timeout)</li>
     *   <li>Conserve entity count — no entity is lost or duplicated</li>
     * </ol>
     * The "migration" thread simulates {@code TetrahedralMigration.executeMigration} by
     * acquiring BOTH mutation locks in the same UUID.compareTo() order.  Both callers
     * use the same total order, so no lock-ordering cycle is possible.
     */
    @Test
    void concurrentMergeAndMigration_entityCountConserved() throws InterruptedException {
        // Two real bubbles
        var srcId = UUID.randomUUID();
        var dstId = UUID.randomUUID();
        var srcCtrl = new RealTimeController(srcId, "src");
        var dstCtrl = new RealTimeController(dstId, "dst");
        var srcBubble = new EnhancedBubble(srcId, (byte) 1, 16, srcCtrl);
        var dstBubble = new EnhancedBubble(dstId, (byte) 1, 16, dstCtrl);

        // Seed entities into srcBubble and register in the accountant
        int N = 20;
        var entityIds = new ArrayList<String>(N);
        for (int i = 0; i < N; i++) {
            var eid = UUID.randomUUID();
            entityIds.add(eid.toString());
            srcBubble.addEntity(eid.toString(), new Point3f(i, i, i), null);
            accountant.register(srcId, eid);
        }

        // Spy on the real grid so getBubbleById returns our real bubbles
        var grid = new TetreeBubbleGrid((byte) 1);
        grid.createBubbles(2, (byte) 1, 10);

        var spyGrid = Mockito.spy(grid);
        doReturn(srcBubble).when(spyGrid).getBubbleById(srcId);
        doReturn(dstBubble).when(spyGrid).getBubbleById(dstId);

        // BubbleMerger using our spy grid + the shared accountant
        var concurrentMerger = new BubbleMerger(spyGrid, accountant, OperationTracker.NOOP, metrics);

        // Merge proposal: merge srcBubble into dstBubble
        var proposal = new MergeProposal(
            UUID.randomUUID(), srcId, dstId,
            com.hellblazer.delos.cryptography.DigestAlgorithm.DEFAULT.getOrigin(),
            JC1KH_CLOCK.currentTimeMillis());

        // Concurrent: merge thread + simulated-migration thread, released simultaneously.
        // The migration thread acquires BOTH locks in UUID.compareTo() order (same order as
        // BubbleMerger.execute) then moves one entity src→dst under lock — exactly what
        // TetrahedralMigration.executeMigration does.
        var migratingEid = entityIds.get(0);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<Throwable>();
        var pool   = Executors.newFixedThreadPool(2);

        pool.submit(() -> {
            ready.countDown();
            try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            try { concurrentMerger.executeMerge(proposal); }
            catch (Throwable t) { errors.add(t); }
        });

        pool.submit(() -> {
            ready.countDown();
            try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            try {
                // Simulate migration: acquire BOTH locks in UUID.compareTo() order, move entity under lock
                int cmp = srcId.compareTo(dstId);
                var firstLock  = cmp <= 0 ? srcBubble.getMutationLock() : dstBubble.getMutationLock();
                var secondLock = cmp <= 0 ? dstBubble.getMutationLock() : srcBubble.getMutationLock();
                firstLock.lock();
                try {
                    secondLock.lock();
                    try {
                        // Move entity if it still exists in srcBubble
                        var records = srcBubble.getAllEntityRecords();
                        var toMove = records.stream()
                                           .filter(r -> r.id().equals(migratingEid))
                                           .findFirst().orElse(null);
                        if (toMove != null) {
                            dstBubble.addEntity(toMove.id(), toMove.position(), toMove.content());
                            srcBubble.removeEntity(toMove.id());
                            accountant.moveBetweenBubbles(UUID.fromString(migratingEid), srcId, dstId);
                        }
                    } finally {
                        secondLock.unlock();
                    }
                } finally {
                    firstLock.unlock();
                }
            } catch (Throwable t) { errors.add(t); }
        });

        assertTrue(ready.await(60, TimeUnit.SECONDS), "all threads must reach the start gate");
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS),
                   "Deadlock detected: threads did not finish within 10 seconds");

        assertTrue(errors.isEmpty(), "Concurrent threads threw: " + errors);

        // Conservation: total entities across both bubbles must equal N
        int srcCount = srcBubble.entityCount();
        int dstCount = dstBubble.entityCount();
        assertEquals(N, srcCount + dstCount,
                     "Entity count must be conserved (src=" + srcCount + " dst=" + dstCount + ")");
    }

    // Helper method

    private void addEntities(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble, int count) {
        for (int i = 0; i < count; i++) {
            var entityId = UUID.randomUUID();
            bubble.addEntity(
                entityId.toString(),
                new Point3f(i * 0.01f, i * 0.01f, i * 0.01f),
                null
            );
            accountant.register(bubble.id(), entityId);
        }
    }

    /**
     * Delegating wrapper that fails forward moves (from {@code forwardFrom} to
     * {@code forwardTo}) after {@code failAfter} successes.  Rollback moves
     * (from {@code forwardTo} back to {@code forwardFrom}) always delegate faithfully
     * so the rollback path can clean up properly.
     */
    static final class FailAfterNForwardMovesAccountant extends EntityAccountant {

        private final EntityAccountant delegate;
        private final int              failAfter;
        private final UUID             forwardFrom;
        private final UUID             forwardTo;
        private final AtomicInteger    successCount = new AtomicInteger(0);

        FailAfterNForwardMovesAccountant(EntityAccountant delegate, int failAfter,
                                        UUID forwardFrom, UUID forwardTo) {
            this.delegate    = delegate;
            this.failAfter   = failAfter;
            this.forwardFrom = forwardFrom;
            this.forwardTo   = forwardTo;
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            boolean isForward = forwardFrom.equals(fromBubble) && forwardTo.equals(toBubble);
            if (isForward && successCount.get() >= failAfter) {
                return false; // inject failure
            }
            boolean result = delegate.moveBetweenBubbles(entityId, fromBubble, toBubble);
            if (result && isForward) {
                successCount.incrementAndGet();
            }
            return result;
        }

        @Override
        public void register(UUID bubbleId, UUID entityId) {
            delegate.register(bubbleId, entityId);
        }

        @Override
        public java.util.Set<UUID> entitiesInBubble(UUID bubbleId) {
            return delegate.entitiesInBubble(bubbleId);
        }

        @Override
        public com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult validate() {
            return delegate.validate();
        }
    }

    /**
     * Delegating wrapper that fails forward moves (from bubble2 to bubble1) after
     * {@code failAfter} successes AND fails all rollback moves (from bubble1 back to
     * bubble2).  Used to exercise the "rollback itself fails" diagnostic path.
     */
    static final class FailBothMovesAccountant extends EntityAccountant {

        private final EntityAccountant delegate;
        private final int              failAfter;
        private final UUID             forwardFrom;
        private final UUID             forwardTo;
        private final AtomicInteger    successCount = new AtomicInteger(0);

        FailBothMovesAccountant(EntityAccountant delegate, int failAfter, UUID forwardFrom, UUID forwardTo) {
            this.delegate    = delegate;
            this.failAfter   = failAfter;
            this.forwardFrom = forwardFrom;
            this.forwardTo   = forwardTo;
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            boolean isForward  = forwardFrom.equals(fromBubble) && forwardTo.equals(toBubble);
            boolean isRollback = forwardTo.equals(fromBubble) && forwardFrom.equals(toBubble);
            // Fail forward moves once threshold reached.
            if (isForward && successCount.get() >= failAfter) {
                return false;
            }
            // Fail rollback moves (simulates rollback-of-move failure).
            if (isRollback) {
                return false;
            }
            boolean result = delegate.moveBetweenBubbles(entityId, fromBubble, toBubble);
            if (result && isForward) {
                successCount.incrementAndGet();
            }
            return result;
        }

        @Override
        public void register(UUID bubbleId, UUID entityId) {
            delegate.register(bubbleId, entityId);
        }

        @Override
        public java.util.Set<UUID> entitiesInBubble(UUID bubbleId) {
            return delegate.entitiesInBubble(bubbleId);
        }

        @Override
        public com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult validate() {
            return delegate.validate();
        }
    }
}
