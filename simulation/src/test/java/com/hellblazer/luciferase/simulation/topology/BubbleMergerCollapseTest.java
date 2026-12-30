/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.topology.events.CollapseEvent;
import com.hellblazer.luciferase.simulation.topology.events.TopologyEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * TDD test for the coverage-preserving inverse-Bey sibling-collapse merge (RDR-018 AC-3
 * prerequisite, Luciferase-q37mx).
 * <p>
 * The collapse is the inverse of a Bey split: a COMPLETE set of 8 level-{@code (L+1)} sibling
 * children collapses back into their level-{@code L} parent leaf, which absorbs all their entities.
 * These tests pin: conservation (no entity dropped), coverage maintenance (the parent region stays
 * tiled — interior points resolve to the parent, not null and not a removed child), fail-loud on an
 * incomplete sibling set (no mutation), the never-lowered watermark with a still-correct up-walk
 * after collapse, and the un-fenced executor path firing a {@link CollapseEvent}.
 *
 * @author hal.hildebrand
 */
class BubbleMergerCollapseTest {

    private static final TestClock CLOCK = new TestClock(1_000L);
    private static final WorldBounds WORLD = new WorldBounds(0.0f, 100.0f);

    private TetreeBubbleGrid bubbleGrid;
    private EntityAccountant accountant;
    private TopologyMetrics  metrics;
    private BubbleMerger     merger;

    @BeforeEach
    void setUp() {
        bubbleGrid = new TetreeBubbleGrid((byte) 5);
        accountant = new EntityAccountant();
        metrics    = new TopologyMetrics();
        merger     = new BubbleMerger(bubbleGrid, accountant, OperationTracker.NOOP, metrics);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** Centroid of a tet (average of 4 vertices) — strictly interior, never on a face. */
    private static Point3f centroid(Tet tet) {
        var v = tet.coordinates();
        return new Point3f((v[0].x + v[1].x + v[2].x + v[3].x) / 4f,
                           (v[0].y + v[1].y + v[2].y + v[3].y) / 4f,
                           (v[0].z + v[1].z + v[2].z + v[3].z) / 4f);
    }

    /**
     * Refine a level-{@code parentLevel} tet (descend child(0) from root) into its 8 Bey children,
     * register each child bubble in the grid, and place {@code perChild} entities at each child's
     * centroid (registered in the accountant). Returns the 8 child bubbles. The parent is NOT
     * registered (a refined leaf set has no parent — exactly the collapsible state).
     */
    private List<EnhancedBubble> refineWithEntities(byte parentLevel, int perChild) {
        var parentTet = parentTetAtLevel(parentLevel);
        var children  = parentTet.geometricSubdivide();
        var result    = new ArrayList<EnhancedBubble>(8);
        byte childLevel = (byte) (parentLevel + 1);
        for (var child : children) {
            var bubble = new EnhancedBubble(UUID.randomUUID(), childLevel, 10L);
            bubbleGrid.addBubble(bubble, child.tmIndex());
            var here = centroid(child);
            for (int e = 0; e < perChild; e++) {
                var id = UUID.randomUUID();
                bubble.addEntity(id.toString(), here, null);
                accountant.register(bubble.id(), id);
            }
            result.add(bubble);
        }
        return result;
    }

    /** A valid tet at {@code level} obtained by descending child(0) from the S0 root. */
    private static Tet parentTetAtLevel(byte level) {
        var t = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        for (byte l = 1; l <= level; l++) {
            t = t.child(0);
        }
        return t;
    }

    private CollapseProposal proposalAnchoredOn(UUID anchorChildId) {
        return new CollapseProposal(UUID.randomUUID(), anchorChildId,
                                    DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis());
    }

    // -----------------------------------------------------------------------
    // A. Conservation: all 8 children's entities absorbed by the parent
    // -----------------------------------------------------------------------

    @Test
    void collapse_conservation_allChildEntitiesAbsorbedByParent() {
        var children = refineWithEntities((byte) 2, 7);  // 8 children × 7 = 56 entities
        var parentTet = parentTetAtLevel((byte) 2);
        var parentKey = parentTet.tmIndex();
        int totalBefore = children.stream().mapToInt(b -> accountant.entitiesInBubble(b.id()).size()).sum();
        assertEquals(56, totalBefore);

        var anchorId = children.get(0).id();
        var result = merger.executeCollapse(proposalAnchoredOn(anchorId));

        assertTrue(result.success(), "Collapse must succeed: " + result.message());
        assertEquals(56, result.entitiesMoved(), "all 56 entities must move into the parent");
        assertEquals(8, result.childBubbleIds().size(), "result must report the 8 collapsed children");

        // Parent now registered, all 8 children gone.
        assertTrue(bubbleGrid.containsBubble(parentKey), "parent key must be registered after collapse");
        var parentId = result.parentBubbleId();
        assertNotNull(bubbleGrid.getBubbleById(parentId), "parent bubble must be live in grid");
        for (var child : children) {
            assertNull(bubbleGrid.getBubbleById(child.id()), "child " + child.id() + " must be removed");
            assertEquals(0, accountant.entitiesInBubble(child.id()).size(),
                         "no entity may remain mapped to a removed child");
        }
        // Every entity now lives in the parent.
        assertEquals(56, accountant.entitiesInBubble(parentId).size(),
                     "all 56 entities must be accounted in the parent");
        assertTrue(accountant.validate().success(), "accountant must be valid after collapse");
    }

    // -----------------------------------------------------------------------
    // B. Incomplete sibling set → fail-loud, NO mutation
    // -----------------------------------------------------------------------

    @Test
    void collapse_incompleteSiblingSet_failsLoud_noMutation() {
        var children = refineWithEntities((byte) 2, 3);
        var parentKey = parentTetAtLevel((byte) 2).tmIndex();

        // Remove ONE child so the sibling set is incomplete (its region would be left untiled).
        var dropped = children.get(3);
        bubbleGrid.removeBubble(dropped.id());

        int before = accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum();

        var anchorId = children.get(0).id();
        var result = merger.executeCollapse(proposalAnchoredOn(anchorId));

        assertFalse(result.success(), "collapse of an incomplete sibling set must fail");
        assertTrue(result.message().contains("Incomplete sibling set"),
                   "failure must name the incomplete set; got: " + result.message());

        // NO mutation: the remaining 7 children survive, the parent is NOT registered, counts unchanged.
        assertFalse(bubbleGrid.containsBubble(parentKey), "parent must NOT be registered on failure");
        int survivors = 0;
        for (var child : children) {
            if (bubbleGrid.getBubbleById(child.id()) != null) {
                survivors++;
            }
        }
        assertEquals(7, survivors, "the 7 still-registered children must be untouched");
        int after = accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum();
        assertEquals(before, after, "entity distribution must be unchanged after a rejected collapse");
        assertTrue(accountant.validate().success(), "accountant must remain valid after a rejected collapse");
    }

    // -----------------------------------------------------------------------
    // C. Coverage maintained — interior points resolve to the parent (partition grid)
    // -----------------------------------------------------------------------

    @Test
    void collapse_coverageMaintained_interiorResolvesToParent() {
        var grid = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(8, WORLD, 10L);
        var acc = new EntityAccountant();
        var mrg = new BubbleMerger(grid, acc, OperationTracker.NOOP, new TopologyMetrics());
        var tetree = grid.getSpatialIndex();
        byte base = grid.getBaseLevel();
        assertTrue(base > 0, "must be a single-level partition");

        // Refine one base cell into 8 children (empty), mirroring a Bey split.
        var parentKey = grid.getBubblesWithKeys().keySet().iterator().next();
        var parentTet = Tet.tetrahedron(parentKey);
        var children  = parentTet.geometricSubdivide();
        grid.removeBubble(grid.getBubble(parentKey).id());
        var childIds = new ArrayList<UUID>(8);
        for (int i = 0; i < 8; i++) {
            var b = new EnhancedBubble(UUID.randomUUID(), (byte) (base + 1), 10L);
            grid.addBubble(b, children[i].tmIndex());
            childIds.add(b.id());
        }

        // Before collapse: interior points resolve to the deep child leaves.
        for (int i = 0; i < 8; i++) {
            assertEquals(children[i].tmIndex(), grid.resolveLeafKey(tetree, centroid(children[i])),
                         "pre-collapse: interior point must resolve to its deep child leaf");
        }

        var result = mrg.executeCollapse(new CollapseProposal(
            UUID.randomUUID(), childIds.get(0), DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis()));
        assertTrue(result.success(), "collapse must succeed: " + result.message());

        // After collapse: the parent key is back, and EVERY interior point of the (former) children
        // now resolves to the PARENT leaf — coverage is preserved, no untiled hole, no orphan child.
        assertTrue(grid.containsBubble(parentKey), "parent key must be re-registered");
        for (int i = 0; i < 8; i++) {
            var resolved = grid.resolveLeafKey(tetree, centroid(children[i]));
            assertEquals(parentKey, resolved,
                         "post-collapse: interior point of former child " + i + " must resolve to the parent");
            assertFalse(grid.containsBubble(children[i].tmIndex()),
                        "former child key " + i + " must be gone from the grid");
        }
    }

    // -----------------------------------------------------------------------
    // D. Watermark is never lowered; the up-walk still resolves to the parent after collapse
    // -----------------------------------------------------------------------

    @Test
    void collapse_watermarkStaysHigh_upWalkStillResolves() {
        var grid = new TetreeBubbleGrid((byte) 21);
        grid.createBubbles(8, WORLD, 10L);
        var acc = new EntityAccountant();
        var mrg = new BubbleMerger(grid, acc, OperationTracker.NOOP, new TopologyMetrics());
        var tetree = grid.getSpatialIndex();
        byte base = grid.getBaseLevel();

        var parentKey = grid.getBubblesWithKeys().keySet().iterator().next();
        var parentTet = Tet.tetrahedron(parentKey);
        var children  = parentTet.geometricSubdivide();
        grid.removeBubble(grid.getBubble(parentKey).id());
        var childIds = new ArrayList<UUID>(8);
        for (int i = 0; i < 8; i++) {
            var b = new EnhancedBubble(UUID.randomUUID(), (byte) (base + 1), 10L);
            grid.addBubble(b, children[i].tmIndex());
            childIds.add(b.id());
        }
        assertEquals((byte) (base + 1), grid.getMaxLeafLevel(), "watermark raised to base+1 by refinement");

        var result = mrg.executeCollapse(new CollapseProposal(
            UUID.randomUUID(), childIds.get(0), DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis()));
        assertTrue(result.success(), "collapse must succeed: " + result.message());

        // The watermark is monotonic-up: it STAYS at base+1 after collapse (never lowered).
        assertEquals((byte) (base + 1), grid.getMaxLeafLevel(),
                     "watermark must NOT be lowered after collapse (monotonic-up)");

        // Despite locating at base+1 (one level too deep), the up-walk still resolves correctly because
        // removeBubble purged the child keys: locate at base+1 → child key absent → walk to parent.
        for (int i = 0; i < 8; i++) {
            assertEquals(parentKey, grid.resolveLeafKey(tetree, centroid(children[i])),
                         "up-walk must resolve to the parent even with the watermark left at base+1");
        }
    }

    // -----------------------------------------------------------------------
    // E. Executor path: CollapseProposal is NOT fenced; fires a CollapseEvent
    // -----------------------------------------------------------------------

    @Test
    void collapse_viaExecutor_notFenced_firesCollapseEvent() {
        var children = refineWithEntities((byte) 2, 4);  // 32 entities
        var parentKey = parentTetAtLevel((byte) 2).tmIndex();
        var executor = new TopologyExecutor(bubbleGrid, accountant, metrics);
        executor.setClock(CLOCK);
        var captured = new CopyOnWriteArrayList<TopologyEvent>();
        executor.addListener(captured::add);

        var proposal = proposalAnchoredOn(children.get(0).id());
        var execResult = executor.execute(proposal);

        assertTrue(execResult.success(), "executor must run the collapse (not fenced): " + execResult.message());
        assertEquals(execResult.entitiesBefore(), execResult.entitiesAfter(), "conservation: before == after");

        var collapseEvents = captured.stream().filter(e -> e instanceof CollapseEvent).toList();
        assertEquals(1, collapseEvents.size(), "exactly one CollapseEvent must be fired");
        var event = (CollapseEvent) collapseEvents.get(0);
        assertTrue(event.success(), "CollapseEvent must report success");
        assertEquals(8, event.childBubbleIds().size(), "event must carry the 8 collapsed children");
        assertEquals(32, event.entitiesMoved(), "event must report 32 entities moved");

        assertTrue(bubbleGrid.containsBubble(parentKey), "parent must be registered after executor collapse");
        assertTrue(accountant.validate().success(), "accountant valid after executor collapse");
    }

    // -----------------------------------------------------------------------
    // F. Round trip: split then collapse conserves entities and restores a single leaf
    // -----------------------------------------------------------------------

    @Test
    void collapse_inverseOfSplit_roundTripConservesEntities() {
        // Build a level-2 source leaf with entities at its child centroids, split it into 8, then
        // collapse the 8 back — the AC-3 split→merge composition in miniature.
        // The split needs a partition grid (Luciferase-czarw): the source is a leaf of a one-cube partition.
        bubbleGrid = new TetreeBubbleGrid((byte) 21);
        bubbleGrid.createOneCubeBubbles(512f, 10L);
        merger = new BubbleMerger(bubbleGrid, accountant, OperationTracker.NOOP, metrics);
        var source = bubbleGrid.getAllBubbles().iterator().next();
        var sourceKey = bubbleGrid.getKeyForBubble(source.id());
        var sourceTet = Tet.tetrahedron(sourceKey);
        var splitChildren = sourceTet.geometricSubdivide();
        for (int i = 0; i < 5100; i++) {
            var here = centroid(splitChildren[i % 8]);
            var id = UUID.randomUUID();
            source.addEntity(id.toString(), here, null);
            accountant.register(source.id(), id);
        }
        int totalEntities = accountant.entitiesInBubble(source.id()).size();
        assertEquals(5100, totalEntities);

        var splitter = new BubbleSplitter(bubbleGrid, accountant, OperationTracker.NOOP, metrics);
        var plane = new SplitPlane(new Point3f(1f, 0f, 0f), 0f);
        var splitResult = splitter.execute(new SplitProposal(
            UUID.randomUUID(), source.id(), plane, DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis()));
        assertTrue(splitResult.success(), "split must succeed: " + splitResult.message());
        assertEquals(8, splitResult.childBubbleIds().size());
        assertFalse(bubbleGrid.containsBubble(sourceKey), "source leaf gone after split");

        // Now collapse the 8 split children back into the parent.
        var anchorId = splitResult.childBubbleIds().get(0);
        var collapseResult = merger.executeCollapse(proposalAnchoredOn(anchorId));
        assertTrue(collapseResult.success(), "collapse must succeed: " + collapseResult.message());

        // The parent leaf is restored, the 8 children are gone, and all 5100 entities are conserved.
        assertTrue(bubbleGrid.containsBubble(sourceKey), "parent (== original source) key restored after collapse");
        var parentId = collapseResult.parentBubbleId();
        assertEquals(5100, accountant.entitiesInBubble(parentId).size(), "all 5100 entities conserved in the parent");
        assertEquals(5100, collapseResult.entitiesMoved(), "collapse moved all 5100 entities");
        for (var childId : splitResult.childBubbleIds()) {
            assertNull(bubbleGrid.getBubbleById(childId), "split child must be gone after collapse");
        }
        assertTrue(accountant.validate().success(), "accountant valid after split→collapse round trip");
    }

    // -----------------------------------------------------------------------
    // A collapse never goes below the grid's base level
    // -----------------------------------------------------------------------

    /** The parent of a level 1 cell is the whole root cube, of 48 cells: eight of them cannot collapse into it. */
    @Test
    void collapse_levelOneCellsOfAPartition_rejected() {
        bubbleGrid = new TetreeBubbleGrid((byte) 21);
        bubbleGrid.createBubbles(1, new WorldBounds(0f, 1 << 20), 10L);
        merger = new BubbleMerger(bubbleGrid, accountant, OperationTracker.NOOP, metrics);
        assertEquals(1, bubbleGrid.getBaseLevel());
        var anchor = bubbleGrid.getBubble(new Tet(0, 0, 0, (byte) 1, (byte) 3).tmIndex());

        assertCollapseRefused(anchor.id(), 48);
    }

    /** Eight base cells under one parent cell are refused too: the leaf would be below the partition's level. */
    @Test
    void collapse_baseLevelCellsOfAPartition_rejected() {
        bubbleGrid = new TetreeBubbleGrid((byte) 21);
        var base = bubbleGrid.createBubbles(8, new WorldBounds(0f, 100f), 10L);
        merger = new BubbleMerger(bubbleGrid, accountant, OperationTracker.NOOP, metrics);
        var parent = new com.hellblazer.luciferase.lucien.tetree.Tetree<com.hellblazer.luciferase.lucien.entity.LongEntityID, Object>(
        new com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator()).locateTetrahedron(
        new Point3f(40, 45, 50), (byte) (base - 1));
        for (var sibling : parent.geometricSubdivide()) {
            assertTrue(bubbleGrid.containsBubble(sibling.tmIndex()), "the whole sibling set is registered");
        }
        var anchor = bubbleGrid.getBubble(parent.child(0).tmIndex());

        assertCollapseRefused(anchor.id(), bubbleGrid.getAllBubbles().size());
    }

    private void assertCollapseRefused(UUID anchorId, int leaves) {
        var proposal = proposalAnchoredOn(anchorId);

        var validation = proposal.validate(bubbleGrid);
        var result = merger.executeCollapse(proposal);

        assertFalse(validation.isValid(), "validation: " + validation);
        assertFalse(result.success(), "execution: " + result.message());
        assertEquals(leaves, bubbleGrid.getAllBubbles().size(), "no leaf changed");
    }

    // -----------------------------------------------------------------------
    // G. Move-failure mid-loop → fail-fast rollback, NO grid change, conservation restored
    // -----------------------------------------------------------------------

    @Test
    void collapse_moveFailureMidLoop_rollsBackEntities_noGridChange() {
        // Wire an accountant that fails the 11th child→parent move so the move loop aborts partway.
        var childIds = new java.util.HashSet<UUID>();
        var failingAcc = new FailAfterNCollapseMovesAccountant(11, childIds);
        var grid = new TetreeBubbleGrid((byte) 5);
        var mrg = new BubbleMerger(grid, failingAcc, OperationTracker.NOOP, new TopologyMetrics());

        var parentTet = parentTetAtLevel((byte) 2);
        var parentKey = parentTet.tmIndex();
        var children  = parentTet.geometricSubdivide();
        var childBubbles = new ArrayList<EnhancedBubble>(8);
        for (var child : children) {
            var b = new EnhancedBubble(UUID.randomUUID(), (byte) 3, 10L);
            grid.addBubble(b, child.tmIndex());
            childIds.add(b.id());
            childBubbles.add(b);
            var here = centroid(child);
            for (int e = 0; e < 4; e++) {                  // 8 × 4 = 32 entities; failure at move #11
                var id = UUID.randomUUID();
                b.addEntity(id.toString(), here, null);
                failingAcc.register(b.id(), id);
            }
        }
        int totalBefore = failingAcc.getDistribution().values().stream().mapToInt(Integer::intValue).sum();
        assertEquals(32, totalBefore);
        var perChildBefore = new ArrayList<Integer>();
        for (var b : childBubbles) {
            perChildBefore.add(failingAcc.entitiesInBubble(b.id()).size());
        }

        var result = mrg.executeCollapse(new CollapseProposal(
            UUID.randomUUID(), childBubbles.get(0).id(), DigestAlgorithm.DEFAULT.getOrigin(),
            CLOCK.currentTimeMillis()));

        assertFalse(result.success(), "collapse must fail when a move fails");
        assertTrue(result.message().contains("moveBetweenBubbles failed"),
                   "failure must name the move failure; got: " + result.message());

        // NO grid structural change: the parent is NOT registered, all 8 children still present.
        assertFalse(grid.containsBubble(parentKey), "parent must NOT be registered after a failed collapse");
        for (var b : childBubbles) {
            assertNotNull(grid.getBubbleById(b.id()), "child " + b.id() + " must still be in the grid");
        }
        // Conservation restored: every child's accountant count is back to its original value,
        // total unchanged, and the accountant is valid (no orphan stranded on the parent).
        int totalAfter = failingAcc.getDistribution().values().stream().mapToInt(Integer::intValue).sum();
        assertEquals(totalBefore, totalAfter, "total entity count must be unchanged after rollback");
        for (int i = 0; i < 8; i++) {
            assertEquals(perChildBefore.get(i), failingAcc.entitiesInBubble(childBubbles.get(i).id()).size(),
                         "child " + i + " entity count must be restored after rollback");
        }
        assertTrue(failingAcc.validate().success(), "accountant must be valid after move-failure rollback");
        // No accountant entry is left under the parent id (Luciferase-fy4fu): the keys are exactly the 8 children.
        assertEquals(childIds, failingAcc.getDistribution().keySet(),
                     "the accountant holds the 8 children and no entry for the unregistered parent");
    }

    // -----------------------------------------------------------------------
    // F1. A child's takeRecord throws mid-collapse: the merger restores, then rethrows
    // -----------------------------------------------------------------------

    /** The 8 children of a level-2 parent, 4 entities each; the child at {@code spyIndex} is a spy whose takeRecord throws. */
    private List<EnhancedBubble> refineWithThrowingChild(TetreeBubbleGrid grid, EntityAccountant acct, int spyIndex) {
        var children = parentTetAtLevel((byte) 2).geometricSubdivide();
        var result = new ArrayList<EnhancedBubble>(8);
        for (int i = 0; i < 8; i++) {
            var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 3, 10L);
            var here = centroid(children[i]);
            for (int e = 0; e < 4; e++) {
                var id = UUID.randomUUID();
                bubble.addEntity(id.toString(), here, null);
                acct.register(bubble.id(), id);
            }
            var registered = i == spyIndex ? spy(bubble) : bubble;
            if (i == spyIndex) {
                doThrow(new IllegalStateException("injected take")).when(registered).takeRecord(anyString());
            }
            grid.addBubble(registered, children[i].tmIndex());
            result.add(registered);
        }
        return result;
    }

    private void assertCollapseUndone(TetreeBubbleGrid grid, EntityAccountant acct, List<EnhancedBubble> children,
                                      TetreeKey<?> parentKey) {
        assertFalse(grid.containsBubble(parentKey), "the parent is not registered");
        var held = new java.util.HashSet<String>();
        int records = 0;
        for (var child : children) {
            assertSame(child, grid.getBubbleById(child.id()), "the child is still in the grid");
            assertEquals(4, child.entityCount(), "the child holds its four records");
            assertEquals(4, acct.entitiesInBubble(child.id()).size(), "and the accountant names it for four");
            for (var record : child.getAllEntityRecords()) {
                held.add(record.id());
                records++;
            }
        }
        assertEquals(32, records);
        assertEquals(32, held.size(), "no record is held twice");
        assertEquals(children.stream().map(EnhancedBubble::id).collect(java.util.stream.Collectors.toSet()),
                     acct.getDistribution().keySet(), "the accountant has no entry for the parent");
        assertTrue(acct.validate().success());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_whenAChildsTakeRecordThrows_restoresEverythingAndRethrows() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new EntityAccountant();
        var mrg = new BubbleMerger(grid, acct, OperationTracker.NOOP, new TopologyMetrics());
        var children = refineWithThrowingChild(grid, acct, 3);   // 3 children and part of a 4th have moved

        var thrown = assertThrows(IllegalStateException.class, () -> mrg.executeCollapse(
            new CollapseProposal(UUID.randomUUID(), children.get(0).id(), DigestAlgorithm.DEFAULT.getOrigin(),
                                 CLOCK.currentTimeMillis())));

        assertEquals("injected take", thrown.getMessage());
        assertCollapseUndone(grid, acct, children, parentTetAtLevel((byte) 2).tmIndex());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_viaExecutor_whenAChildsTakeRecordThrows_isAFailedResultAndAFailedEvent() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new EntityAccountant();
        var executor = new TopologyExecutor(grid, acct, new TopologyMetrics());
        executor.setClock(CLOCK);
        var children = refineWithThrowingChild(grid, acct, 3);
        var events = new CopyOnWriteArrayList<TopologyEvent>();
        executor.addListener(events::add);

        var result = executor.execute(new CollapseProposal(UUID.randomUUID(), children.get(0).id(),
                                                           DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis()));

        assertFalse(result.success(), result.message());
        assertTrue(result.message().contains("Collapse threw"), result.message());
        assertEquals(32, result.entitiesBefore());
        assertEquals(32, result.entitiesAfter());
        assertTrue(result.unrestoredEntities().isEmpty());
        assertEquals(1, events.size());
        assertTrue(events.get(0) instanceof CollapseEvent collapse && !collapse.success(), "one failed CollapseEvent");
        assertCollapseUndone(grid, acct, children, parentTetAtLevel((byte) 2).tmIndex());
    }

    // -----------------------------------------------------------------------
    // F1b. The grid re-tile (step 7) throws after the lock body: restored, rethrown (Luciferase-fy4fu)
    // -----------------------------------------------------------------------

    /** A grid that refuses the parent: a writer registered a bubble at the parent's key after the merger checked it. */
    private static final class ParentRefusingGrid extends TetreeBubbleGrid {
        private final byte parentLevel;
        boolean armed;
        boolean refuseParent = true;
        UUID refuseChild;

        ParentRefusingGrid(byte parentLevel) {
            super((byte) 5);
            this.parentLevel = parentLevel;
        }

        @Override
        public void addBubble(EnhancedBubble bubble, TetreeKey<?> key) {
            if (armed && refuseParent && key.getLevel() == parentLevel) {
                throw new IllegalArgumentException("injected: bubble already exists at the parent key");
            }
            if (armed && bubble.id().equals(refuseChild)) {
                throw new IllegalStateException("injected: the child cannot be put back");
            }
            super.addBubble(bubble, key);
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_whenTheGridRefusesTheParent_putsTheChildrenAndTheirRecordsBackAndRethrows() {
        var grid = new ParentRefusingGrid((byte) 2);
        var acct = new EntityAccountant();
        var mrg = new BubbleMerger(grid, acct, OperationTracker.NOOP, new TopologyMetrics());
        var children = refineWithThrowingChild(grid, acct, -1);
        grid.armed = true;

        var thrown = assertThrows(IllegalArgumentException.class, () -> mrg.executeCollapse(
            new CollapseProposal(UUID.randomUUID(), children.get(0).id(), DigestAlgorithm.DEFAULT.getOrigin(),
                                 CLOCK.currentTimeMillis())));

        assertTrue(thrown.getMessage().startsWith("injected"), thrown.getMessage());
        assertEquals(0, thrown.getSuppressed().length, "the undo itself did not fail");
        assertCollapseUndone(grid, acct, children, parentTetAtLevel((byte) 2).tmIndex());
        assertEquals(8, grid.getBubbleCount(), "the grid holds the 8 children and nothing else");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_viaExecutor_whenTheGridRefusesTheParent_isAFailedResultAndAFailedEvent() {
        var grid = new ParentRefusingGrid((byte) 2);
        var acct = new EntityAccountant();
        var executor = new TopologyExecutor(grid, acct, new TopologyMetrics());
        executor.setClock(CLOCK);
        var children = refineWithThrowingChild(grid, acct, -1);
        grid.armed = true;
        var events = new CopyOnWriteArrayList<TopologyEvent>();
        executor.addListener(events::add);

        var result = executor.execute(new CollapseProposal(UUID.randomUUID(), children.get(0).id(),
                                                           DigestAlgorithm.DEFAULT.getOrigin(), CLOCK.currentTimeMillis()));

        assertFalse(result.success(), result.message());
        assertTrue(result.message().contains("Collapse threw"), result.message());
        assertEquals(32, result.entitiesBefore());
        assertEquals(32, result.entitiesAfter());
        assertTrue(result.unrestoredEntities().isEmpty());
        assertTrue(result.lostEntities().isEmpty());
        assertEquals(1, events.size());
        assertTrue(events.get(0) instanceof CollapseEvent collapse && !collapse.success(), "one failed CollapseEvent");
        assertFalse(result.tilingChanged(), "every child is back: the tiling is the one before");
        assertCollapseUndone(grid, acct, children, parentTetAtLevel((byte) 2).tmIndex());
    }

    // -----------------------------------------------------------------------
    // F1c. A rollback that cannot put a record back declares it lost (Luciferase-fy4fu, the owner's rule)
    // -----------------------------------------------------------------------

    /** The eight children of a level-2 parent and the record whose put into its child the test makes throw. */
    private record Refusing(List<EnhancedBubble> children, String victim, String victimRecord, EnhancedBubble victimChild) {
        UUID victimId() {
            return UUID.fromString(victim);
        }
    }

    /**
     * Eight children of a level-2 parent with four records each. The child at {@code refusingPut} is a spy whose
     * {@code putRecord} throws a non-duplicate exception for its first record (the victim); the child at
     * {@code throwingTake} (or -1) is a spy whose {@code takeRecord} throws, which fails the collapse in its lock body.
     */
    private Refusing refineWithRefusingChild(TetreeBubbleGrid grid, EntityAccountant acct, int refusingPut, int throwingTake) {
        var tets = parentTetAtLevel((byte) 2).geometricSubdivide();
        var children = new ArrayList<EnhancedBubble>(8);
        String victim = null;
        String victimRecord = null;
        EnhancedBubble victimChild = null;
        for (int i = 0; i < 8; i++) {
            var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 3, 10L);
            var here = centroid(tets[i]);
            for (int e = 0; e < 4; e++) {
                var id = UUID.randomUUID();
                bubble.addEntity(id.toString(), here, null);
                acct.register(bubble.id(), id);
            }
            var registered = (i == refusingPut || i == throwingTake) ? spy(bubble) : bubble;
            if (i == throwingTake) {
                doThrow(new IllegalStateException("injected take")).when(registered).takeRecord(anyString());
            }
            if (i == refusingPut) {
                var first = bubble.getAllEntityRecords().get(0);
                victim = first.id();
                victimRecord = first.toString();
                victimChild = registered;
                var id = victim;
                doThrow(new RuntimeException("child refuses")).when(registered)
                    .putRecord(org.mockito.ArgumentMatchers.argThat(r -> r != null && r.id().equals(id)));
            }
            grid.addBubble(registered, tets[i].tmIndex());
            children.add(registered);
        }
        return new Refusing(children, victim, victimRecord, victimChild);
    }

    /** Every child is in the grid with its records but the victim's, the victim is held and named by nothing. */
    private void assertUndoneExceptTheLostRecord(TetreeBubbleGrid grid, EntityAccountant acct, Refusing built) {
        assertFalse(grid.containsBubble(parentTetAtLevel((byte) 2).tmIndex()), "the parent is not registered");
        assertEquals(8, grid.getBubbleCount(), "the grid holds the 8 children and nothing else");
        for (var child : built.children()) {
            assertSame(child, grid.getBubbleById(child.id()), "the child is in the grid");
            int expected = child == built.victimChild() ? 3 : 4;
            assertEquals(expected, child.entityCount(), "the child holds its records but the lost one");
            assertEquals(expected, acct.entitiesInBubble(child.id()).size(), "and the accountant names it for the same");
        }
        assertTrue(grid.getAllBubbles().stream().noneMatch(b -> b.getEntities().contains(built.victim())),
                   "no bubble holds the lost record");
        assertNull(acct.getLocationOfEntity(built.victimId()), "the accountant holds nothing for the lost entity");
        assertEquals(built.children().stream().map(EnhancedBubble::id).collect(java.util.stream.Collectors.toSet()),
                     acct.getDistribution().keySet(), "the accountant names no bubble but the children");
        assertTrue(acct.validate().success());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_whenAChildRefusesTheRollbackAfterAFailedValidation_declaresTheRecordLostAndPurgesTheParent() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new FailOnNthValidateAccountant(1);   // the merger's own validation fails: it rolls the moves back
        var mrg = new BubbleMerger(grid, acct, OperationTracker.NOOP, new TopologyMetrics());
        var built = refineWithRefusingChild(grid, acct, 3, -1);

        try (var log = new RollbackAsserts.ExecutorLog(BubbleMerger.class)) {
            var result = mrg.executeCollapse(proposalAnchoredOn(built.children().get(0).id()));

            assertFalse(result.success(), result.message());
            assertEquals(List.of(built.victimId()), result.lostEntities());
            assertUndoneExceptTheLostRecord(grid, acct, built);
            assertTrue(log.hasError("declared LOST", built.victim(), built.victimRecord()), "the whole record is logged");
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_whenATakeThrowsAndAnEarlierChildRefusesTheRollback_rethrowsWithTheLostIdsAndDeclaresThemLost() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new EntityAccountant();
        var mrg = new BubbleMerger(grid, acct, OperationTracker.NOOP, new TopologyMetrics());
        // child 0 is emptied into the parent first; child 3's take then throws, and the rollback cannot put the
        // victim back into child 0
        var built = refineWithRefusingChild(grid, acct, 0, 3);

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> mrg.executeCollapse(proposalAnchoredOn(built.children().get(1).id())));

        assertEquals("injected take", thrown.getMessage());
        assertEquals(List.of(built.victimId()), LostRecords.idsIn(thrown), "the lost id travels on the exception");
        assertUndoneExceptTheLostRecord(grid, acct, built);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_viaExecutor_whenAChildRefusesTheRollbackAfterAFailedValidation_listsTheRecordAsLost() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new FailOnNthValidateAccountant(1);
        var executor = new TopologyExecutor(grid, acct, new TopologyMetrics());
        executor.setClock(CLOCK);
        var built = refineWithRefusingChild(grid, acct, 3, -1);
        var baseIds = RollbackAsserts.bubbleIds(grid);

        try (var log = new RollbackAsserts.ExecutorLog(BubbleMerger.class)) {
            var result = executor.execute(proposalAnchoredOn(built.children().get(0).id()));

            assertFalse(result.success(), result.message());
            assertEquals(List.of(built.victimId()), result.lostEntities());
            assertEquals(List.of(built.victimId()), result.unrestoredEntities());
            assertEquals(32, result.entitiesBefore());
            assertEquals(31, result.entitiesAfter());
            assertUndoneExceptTheLostRecord(grid, acct, built);
            RollbackAsserts.assertPartition(grid, acct, baseIds);
            RollbackAsserts.assertPurged(grid, acct);
            assertTrue(log.hasError("declared LOST", built.victim(), built.victimRecord()), "the whole record is logged");
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_viaExecutor_whenATakeThrowsAndAChildRefusesTheRollback_listsTheRecordAsLostAndSaysSo() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new EntityAccountant();
        var executor = new TopologyExecutor(grid, acct, new TopologyMetrics());
        executor.setClock(CLOCK);
        var built = refineWithRefusingChild(grid, acct, 0, 3);
        var baseIds = RollbackAsserts.bubbleIds(grid);
        var events = new CopyOnWriteArrayList<TopologyEvent>();
        executor.addListener(events::add);

        var result = executor.execute(proposalAnchoredOn(built.children().get(1).id()));

        assertFalse(result.success(), result.message());
        assertTrue(result.message().contains("Collapse threw"), result.message());
        assertTrue(result.message().contains("its undo failed"), "it does not claim a clean undo: " + result.message());
        assertEquals(List.of(built.victimId()), result.lostEntities());
        assertEquals(List.of(built.victimId()), result.unrestoredEntities());
        assertEquals(31, result.entitiesAfter());
        assertEquals(1, events.size());
        assertTrue(events.get(0) instanceof CollapseEvent collapse && !collapse.success(), "one failed CollapseEvent");
        assertUndoneExceptTheLostRecord(grid, acct, built);
        RollbackAsserts.assertPartition(grid, acct, baseIds);
        RollbackAsserts.assertPurged(grid, acct);
    }

    /**
     * The collapse succeeds inside the merger and the executor's own validation then fails, so the executor's rollback
     * moves the records back from the parent. A child refuses the victim's record, which goes back into the parent;
     * the parent was added by the operation, so the sweep declares the record lost and removes the parent.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_lateRollback_whenAChildRefusesARecord_theParentIsSweptAndTheRecordDeclaredLost() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new FailOnNthValidateAccountant(2);   // the merger's validation passes, the executor's fails
        var executor = new TopologyExecutor(grid, acct, new TopologyMetrics());
        executor.setClock(CLOCK);
        var built = refineWithRefusingChild(grid, acct, 3, -1);
        var baseIds = RollbackAsserts.bubbleIds(grid);

        try (var log = new RollbackAsserts.ExecutorLog()) {
            var result = executor.execute(proposalAnchoredOn(built.children().get(0).id()));

            assertFalse(result.success(), result.message());
            assertEquals(List.of(built.victimId()), result.lostEntities());
            assertEquals(List.of(built.victimId()), result.unrestoredEntities());
            assertUndoneExceptTheLostRecord(grid, acct, built);
            RollbackAsserts.assertPartition(grid, acct, baseIds);
            RollbackAsserts.assertPurged(grid, acct);
            assertTrue(log.hasError("declared LOST", built.victim(), built.victimRecord()), "the whole record is logged");
        }
    }

    // -----------------------------------------------------------------------
    // F1d. A failed re-add during the re-tile recovery leaves nothing in a bubble outside the grid
    // -----------------------------------------------------------------------

    /**
     * The grid refuses the parent and one child's re-add: the re-tile recovery cannot put that child back, so the
     * records that belong to it are declared lost, and the other seven children get theirs back.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_whenTheParentIsRefusedAndAChildCannotBeReAdded_declaresThatChildsRecordsLost() {
        var grid = new ParentRefusingGrid((byte) 2);
        var acct = new EntityAccountant();
        var mrg = new BubbleMerger(grid, acct, OperationTracker.NOOP, new TopologyMetrics());
        var children = refineWithThrowingChild(grid, acct, -1);
        var missing = children.get(5);
        var missingRecords = missing.getAllEntityRecords().stream().map(r -> UUID.fromString(r.id())).toList();
        grid.refuseChild = missing.id();
        grid.armed = true;

        var thrown = assertThrows(IllegalArgumentException.class,
                                  () -> mrg.executeCollapse(proposalAnchoredOn(children.get(0).id())));

        assertTrue(thrown.getMessage().startsWith("injected"), thrown.getMessage());
        assertEquals(new java.util.HashSet<>(missingRecords), new java.util.HashSet<>(LostRecords.idsIn(thrown)));
        assertEquals(7, grid.getBubbleCount(), "seven children are back; the eighth cannot be");
        assertNull(grid.getBubbleById(missing.id()));
        assertEquals(0, missing.entityCount(), "no record is left in the bubble that is outside the grid");
        for (var child : children) {
            if (child != missing) {
                assertEquals(4, child.entityCount());
                assertEquals(4, acct.entitiesInBubble(child.id()).size());
            }
        }
        for (var id : missingRecords) {
            assertNull(acct.getLocationOfEntity(id), "the accountant holds nothing for a lost entity");
        }
        var named = new java.util.HashSet<UUID>();
        acct.getDistribution().forEach((bubble, count) -> {
            if (count > 0) {
                named.add(bubble);
            }
        });
        assertEquals(grid.getAllBubbles().stream().map(EnhancedBubble::id).collect(java.util.stream.Collectors.toSet()),
                     named, "the accountant names only bubbles that are in the grid, for records");
        assertTrue(acct.validate().success());
    }

    /**
     * The parent is in the grid (the tracker threw after the grid took it) and one child cannot be re-added: the parent
     * stays registered with its records, the children that did go back leave again, and nothing is lost.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_whenAChildCannotBeReAdded_theRegisteredParentKeepsTheRecords() {
        var grid = new ParentRefusingGrid((byte) 2);
        grid.refuseParent = false;
        var acct = new EntityAccountant();
        var tracker = new OperationTracker() {
            @Override
            public void recordBubbleAdded(UUID bubbleId) {
                throw new IllegalStateException("injected tracker");
            }

            @Override
            public void recordBubbleRemoved(UUID bubbleId, EnhancedBubble snapshot, TetreeKey<?> key) {
            }
        };
        var mrg = new BubbleMerger(grid, acct, tracker, new TopologyMetrics());
        var children = refineWithThrowingChild(grid, acct, -1);
        grid.refuseChild = children.get(2).id();
        grid.armed = true;

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> mrg.executeCollapse(proposalAnchoredOn(children.get(0).id())));

        assertEquals("injected tracker", thrown.getMessage());
        assertTrue(LostRecords.idsIn(thrown).isEmpty(), "nothing is lost");
        assertEquals(1, grid.getBubbleCount(), "the parent is the only bubble in the grid");
        var parent = grid.getAllBubbles().iterator().next();
        assertEquals(32, parent.entityCount(), "it holds every record");
        assertEquals(32, acct.entitiesInBubble(parent.id()).size());
        acct.getDistribution().forEach((bubble, count) -> assertTrue(count == 0 || bubble.equals(parent.id()),
                                                                     "no record is named for " + bubble));
        for (var child : children) {
            assertEquals(0, child.entityCount(), "no child outside the grid holds a record");
        }
        assertTrue(acct.validate().success());
    }

    // -----------------------------------------------------------------------
    // F1e. The executor's late rollback when the grid will not take a removed child back
    // -----------------------------------------------------------------------

    /**
     * The collapse succeeds and the executor's validation then fails. The rollback cannot re-add one child (the grid
     * refuses its key). The parent is then the tiling: the seven children that did go back leave again, the parent is
     * not swept, no record moves into a bubble outside the grid, and the result says the tiling changed.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_lateRollback_whenAChildCannotBeReAdded_theParentStaysAsTheTiling() {
        var grid = new ParentRefusingGrid((byte) 2);
        grid.refuseParent = false;
        var acct = new FailOnNthValidateAccountant(2);
        var executor = new TopologyExecutor(grid, acct, new TopologyMetrics());
        executor.setClock(CLOCK);
        var children = refineWithThrowingChild(grid, acct, -1);
        acct.beforeFail = () -> {
            grid.refuseChild = children.get(2).id();
            grid.armed = true;
        };

        try (var log = new RollbackAsserts.ExecutorLog()) {
            var result = executor.execute(proposalAnchoredOn(children.get(0).id()));

            assertFalse(result.success(), result.message());
            assertTrue(result.tilingChanged(), "the tiling is not the one before the collapse");
            assertTrue(result.message().contains("tiling"), result.message());
            assertTrue(result.lostEntities().isEmpty(), "no record is lost: the parent holds them all");
            assertTrue(result.unrestoredEntities().isEmpty(), result.unrestoredEntities().toString());
            assertEquals(1, grid.getBubbleCount(), "the parent is the only bubble in the grid");
            var parent = grid.getAllBubbles().iterator().next();
            assertEquals(32, parent.entityCount());
            assertEquals(32, result.entitiesAfter());
            for (var child : children) {
                assertEquals(0, child.entityCount(), "no child outside the grid holds a record");
            }
            RollbackAsserts.assertPartition(grid, acct, java.util.Set.of(parent.id()));
            RollbackAsserts.assertPurged(grid, acct);
            assertTrue(log.hasError("cannot be put back in the grid"), "the failed re-add is logged at error");
        }
    }

    /**
     * Through the executor: the grid refuses the parent and one child's re-add during the merger's own recovery. The
     * child's region is untiled, its records are declared lost, the other seven go back, and the result reports the
     * changed tiling. The executor does not sweep.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_viaExecutor_whenAChildCannotBeReAdded_reportsTheChangedTilingAndListsItsRecordsLost() {
        var grid = new ParentRefusingGrid((byte) 2);
        var acct = new EntityAccountant();
        var executor = new TopologyExecutor(grid, acct, new TopologyMetrics());
        executor.setClock(CLOCK);
        var children = refineWithThrowingChild(grid, acct, -1);
        var missing = children.get(5);
        var missingRecords = missing.getAllEntityRecords().stream().map(r -> UUID.fromString(r.id())).toList();
        grid.refuseChild = missing.id();
        grid.armed = true;

        var result = executor.execute(proposalAnchoredOn(children.get(0).id()));

        assertFalse(result.success(), result.message());
        assertTrue(result.tilingChanged());
        assertEquals(new java.util.HashSet<>(missingRecords), new java.util.HashSet<>(result.lostEntities()));
        assertEquals(new java.util.HashSet<>(missingRecords), new java.util.HashSet<>(result.unrestoredEntities()));
        assertEquals(7, grid.getBubbleCount());
        RollbackAsserts.assertPartition(grid, acct, RollbackAsserts.bubbleIds(grid));
        RollbackAsserts.assertPurged(grid, acct);
    }

    // -----------------------------------------------------------------------
    // F1f. A failure is counted once, by the executor
    // -----------------------------------------------------------------------

    private static long mergesFailed(TopologyMetrics metrics) {
        return metrics.getMetrics().get("topology_merges_failed_total");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_aFailedResultIsCountedOnce() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new FailOnNthValidateAccountant(1);   // the merger's own validation fails
        var metrics = new TopologyMetrics();
        var executor = new TopologyExecutor(grid, acct, metrics);
        executor.setClock(CLOCK);
        var children = refineWithThrowingChild(grid, acct, -1);

        var result = executor.execute(proposalAnchoredOn(children.get(0).id()));

        assertFalse(result.success());
        assertEquals(1L, mergesFailed(metrics), "one failed collapse is one failure");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_aThrownFailureIsCountedOnce() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new EntityAccountant();
        var metrics = new TopologyMetrics();
        var executor = new TopologyExecutor(grid, acct, metrics);
        executor.setClock(CLOCK);
        var children = refineWithThrowingChild(grid, acct, 3);

        var result = executor.execute(proposalAnchoredOn(children.get(0).id()));

        assertFalse(result.success());
        assertEquals(1L, mergesFailed(metrics), "one thrown collapse is one failure");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_aFailureThatReachesTheMergerAlone_isNotCounted() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new FailOnNthValidateAccountant(1);
        var metrics = new TopologyMetrics();
        var mrg = new BubbleMerger(grid, acct, OperationTracker.NOOP, metrics);
        var children = refineWithThrowingChild(grid, acct, -1);

        assertFalse(mrg.executeCollapse(proposalAnchoredOn(children.get(0).id())).success());
        assertEquals(0L, mergesFailed(metrics), "the executor owns the count");
    }

    // -----------------------------------------------------------------------
    // F1g. An exception after the put does not lose the record: the child holds it
    // -----------------------------------------------------------------------

    /** A merger whose parent bubble refuses every take, as a store would that fails after the put. */
    private static BubbleMerger mergerWithParentThatCannotGiveRecordsUp(TetreeBubbleGrid grid, EntityAccountant acct,
                                                                       TopologyMetrics metrics) {
        return new BubbleMerger(grid, acct, OperationTracker.NOOP, metrics) {
            @Override
            EnhancedBubble newParentBubble(UUID parentId, byte parentLevel, long targetFrameMs) {
                var parent = spy(super.newParentBubble(parentId, parentLevel, targetFrameMs));
                doThrow(new IllegalStateException("parent take fails")).when(parent).takeRecord(anyString());
                return parent;
            }
        };
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_rollback_whenTheParentCannotGiveACopyUpAfterTheChildTookItBack_nothingIsLost() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new FailOnNthValidateAccountant(1);
        var mrg = mergerWithParentThatCannotGiveRecordsUp(grid, acct, new TopologyMetrics());
        var children = refineWithThrowingChild(grid, acct, -1);

        var result = mrg.executeCollapse(proposalAnchoredOn(children.get(0).id()));

        assertFalse(result.success(), result.message());
        assertTrue(result.lostEntities().isEmpty(), "the children hold every record: " + result.lostEntities());
        for (var child : children) {
            assertEquals(4, child.entityCount(), "the child holds its four records");
            assertEquals(4, acct.entitiesInBubble(child.id()).size(), "and the accountant names it for them");
        }
        assertTrue(acct.validate().success());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_recovery_whenTheParentCannotGiveACopyUpAfterTheChildTookItBack_nothingIsLost() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new EntityAccountant();
        var mrg = mergerWithParentThatCannotGiveRecordsUp(grid, acct, new TopologyMetrics());
        var children = refineWithThrowingChild(grid, acct, 3);   // its take throws: the exception path

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> mrg.executeCollapse(proposalAnchoredOn(children.get(0).id())));

        assertEquals("injected take", thrown.getMessage());
        assertTrue(LostRecords.idsIn(thrown).isEmpty(), "nothing is lost: " + LostRecords.idsIn(thrown));
        for (var child : children) {
            assertEquals(4, child.entityCount());
            assertEquals(4, acct.entitiesInBubble(child.id()).size());
        }
        assertTrue(acct.validate().success());
    }

    // -----------------------------------------------------------------------
    // F1h. After the re-tile nothing may make a successful collapse look failed
    // -----------------------------------------------------------------------

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void collapse_whenRecordingTheMovedEntitiesThrows_theCollapseStillSucceeds() {
        var grid = new TetreeBubbleGrid((byte) 5);
        var acct = new EntityAccountant();
        var metrics = new TopologyMetrics() {
            @Override
            public void recordEntitiesMoved(int count) {
                throw new IllegalStateException("metrics");
            }
        };
        var executor = new TopologyExecutor(grid, acct, metrics);
        executor.setClock(CLOCK);
        var children = refineWithThrowingChild(grid, acct, -1);

        var result = executor.execute(proposalAnchoredOn(children.get(0).id()));

        assertTrue(result.success(), result.message());
        assertEquals(1, grid.getBubbleCount(), "the parent is in the grid and was not swept");
        assertEquals(32, grid.getAllBubbles().iterator().next().entityCount());
        assertTrue(result.lostEntities().isEmpty());
    }

    // -----------------------------------------------------------------------
    // H. Executor LIFO rollback: collapse succeeds internally but executor-level validate fails
    // -----------------------------------------------------------------------

    @Test
    void collapse_executorValidateFailsAfterSuccess_lifoRollbackRestoresChildren() {
        // Accountant fails the 2nd validate() call: executeCollapse's internal validate is call #1
        // (passes), the executor's post-operation validate is call #2 (fails), triggering the
        // executor's LIFO rollback of the 8 BubbleRemoved + 1 BubbleAdded operations.
        var failingAcc = new FailOnNthValidateAccountant(2);
        var grid = new TetreeBubbleGrid((byte) 5);
        var executor = new TopologyExecutor(grid, failingAcc, metrics);
        executor.setClock(CLOCK);

        var parentTet = parentTetAtLevel((byte) 2);
        var parentKey = parentTet.tmIndex();
        var children  = parentTet.geometricSubdivide();
        var childBubbles = new ArrayList<EnhancedBubble>(8);
        var childKeys = new ArrayList<TetreeKey<?>>(8);
        for (var child : children) {
            var b = new EnhancedBubble(UUID.randomUUID(), (byte) 3, 10L);
            grid.addBubble(b, child.tmIndex());
            childBubbles.add(b);
            childKeys.add(child.tmIndex());
            var here = centroid(child);
            for (int e = 0; e < 3; e++) {
                var id = UUID.randomUUID();
                b.addEntity(id.toString(), here, null);
                failingAcc.register(b.id(), id);
            }
        }
        var snapshotBefore = new java.util.HashMap<UUID, java.util.Set<UUID>>();
        for (var bId : failingAcc.getDistribution().keySet()) {
            snapshotBefore.put(bId, failingAcc.entitiesInBubble(bId));
        }

        var result = executor.execute(new CollapseProposal(
            UUID.randomUUID(), childBubbles.get(0).id(), DigestAlgorithm.DEFAULT.getOrigin(),
            CLOCK.currentTimeMillis()));

        assertFalse(result.success(), "executor must return failure when post-operation validate fails");

        // LIFO rollback must have re-added the 8 children and removed the parent.
        assertFalse(grid.containsBubble(parentKey), "parent must be removed by LIFO rollback");
        for (int i = 0; i < 8; i++) {
            assertTrue(grid.containsBubble(childKeys.get(i)),
                       "child key " + i + " must be re-registered by LIFO rollback");
        }
        // Every entity resolves to a LIVE bubble (none stranded on the removed parent).
        var liveIds = grid.getAllBubbles().stream().map(EnhancedBubble::id)
                          .collect(java.util.stream.Collectors.toSet());
        for (var entry : snapshotBefore.entrySet()) {
            for (var entityId : entry.getValue()) {
                var loc = failingAcc.getLocationOfEntity(entityId);
                assertNotNull(loc, "entity " + entityId + " must have a bubble after rollback");
                assertTrue(liveIds.contains(loc),
                           "entity " + entityId + " must resolve to a live bubble, not the removed parent");
            }
        }
    }

    // -----------------------------------------------------------------------
    // Failure-injection accountants (delegating subclasses; state lives in super)
    // -----------------------------------------------------------------------

    /** Fails the child→parent forward move once {@code failAfter} forward moves have succeeded. */
    static final class FailAfterNCollapseMovesAccountant extends EntityAccountant {
        private final int failAfter;
        private final java.util.Set<UUID> childIds;          // populated by the test before executeCollapse
        private final java.util.concurrent.atomic.AtomicInteger forwardSuccesses =
            new java.util.concurrent.atomic.AtomicInteger(0);

        FailAfterNCollapseMovesAccountant(int failAfter, java.util.Set<UUID> childIds) {
            this.failAfter = failAfter;
            this.childIds  = childIds;
        }

        @Override
        public boolean moveBetweenBubbles(UUID entityId, UUID fromBubble, UUID toBubble) {
            // Forward (collapse) move: child → parent. Parent id is not in the child set.
            boolean forward = childIds.contains(fromBubble) && !childIds.contains(toBubble);
            if (forward && forwardSuccesses.get() >= failAfter) {
                return false; // inject failure
            }
            boolean ok = super.moveBetweenBubbles(entityId, fromBubble, toBubble);
            if (ok && forward) {
                forwardSuccesses.incrementAndGet();
            }
            return ok;
        }
    }

    /** Returns a synthetic validation failure on the {@code failOn}-th validate() call. */
    static final class FailOnNthValidateAccountant extends EntityAccountant {
        private final int failOn;
        private final java.util.concurrent.atomic.AtomicInteger calls =
            new java.util.concurrent.atomic.AtomicInteger(0);
        /** Runs just before the failing validation reports (the operation has finished by then). */
        Runnable beforeFail = () -> { };

        FailOnNthValidateAccountant(int failOn) {
            this.failOn = failOn;
        }

        @Override
        public com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult validate() {
            if (calls.incrementAndGet() == failOn) {
                beforeFail.run();
                return new com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult(
                    false, 1, List.of("synthetic collapse executor-level validate failure"));
            }
            return super.validate();
        }
    }
}
