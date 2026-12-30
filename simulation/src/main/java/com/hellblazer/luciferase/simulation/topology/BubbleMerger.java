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
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Executes bubble merge operations with duplicate detection.
 * <p>
 * <b>RDR-018 AC-4 coverage fence:</b> the public {@link #execute(MergeProposal)} entry point
 * currently REJECTS every arbitrary two-bubble merge fail-loud. Removing one of two arbitrary
 * bubbles leaves its tetrahedral region untiled (a partition coverage hole, RDR-018 F4); the
 * only coverage-preserving merge under Option B is the inverse-Bey collapse of a complete
 * sibling-leaf set ({@link #executeCollapse}, driven by a {@link CollapseProposal}). The
 * entity-move machinery below survives as the package-private
 * {@link #executeMerge(MergeProposal)} and is exercised directly by unit tests.
 * <p>
 * The remainder of this contract describes the {@link #executeMerge(MergeProposal)} mechanism,
 * which merges two underpopulated bubbles (<500 entities each) by:
 * <ol>
 *   <li>Moving all entities from bubble2 to bubble1</li>
 *   <li>Transferring each entity through the EntityAccountant under both bubbles' mutation locks</li>
 *   <li>Detecting and preventing duplicate entities</li>
 *   <li>Validating the entity count and the accountant afterwards (a failure undoes the merge; a record that
 *       cannot be put back is kept in a bubble of the grid, or declared lost by the collapse path)</li>
 *   <li>Removing bubble2 from grid</li>
 * </ol>
 * <p>
 * <b>Safety Guarantees</b>:
 * <ul>
 *   <li>Duplicate detection: Entities already in bubble1 are not moved</li>
 *   <li>Transfer under both mutation locks; {@code validate()} then checks that no entity is listed in two bubbles</li>
 *   <li>Retention: every entity that is not a resolved duplicate is in bubble1 afterwards. A duplicate id (listed
 *       under both bubbles) is kept once, so {@code totalAfter == totalBefore - duplicatesFound}; the executor's
 *       count check subtracts the duplicates the result reports.</li>
 * </ul>
 * <p>
 * <b>Algorithm</b>:
 * <ol>
 *   <li>Get entities from both bubbles</li>
 *   <li>Identify entities unique to bubble2 (no duplicates)</li>
 *   <li>For each entity in bubble2:
 *     <ul>
 *       <li>Add entity to bubble1</li>
 *       <li>EntityAccountant.moveBetweenBubbles() (atomic)</li>
 *       <li>Remove from bubble2</li>
 *     </ul>
 *   </li>
 *   <li>Validate conservation: totalAfter == totalBefore - duplicatesFound (a duplicate id is kept once)</li>
 *   <li>Remove bubble2 from grid</li>
 * </ol>
 * <p>
 * Phase 9C: Topology Reorganization & Execution
 *
 * @author hal.hildebrand
 */
public class BubbleMerger {

    private static final Logger log = LoggerFactory.getLogger(BubbleMerger.class);

    private final TetreeBubbleGrid bubbleGrid;
    private final EntityAccountant accountant;
    private final OperationTracker operationTracker;
    private final TopologyMetrics metrics;

    /**
     * Creates a bubble merger.
     *
     * @param bubbleGrid        the bubble grid
     * @param accountant        the entity accountant for atomic transfers
     * @param operationTracker  the operation tracker for rollback support
     * @param metrics           the metrics tracker for operational monitoring
     * @throws NullPointerException if any parameter is null
     */
    public BubbleMerger(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, OperationTracker operationTracker,
                        TopologyMetrics metrics) {
        this.bubbleGrid = java.util.Objects.requireNonNull(bubbleGrid, "bubbleGrid must not be null");
        this.accountant = java.util.Objects.requireNonNull(accountant, "accountant must not be null");
        this.operationTracker = java.util.Objects.requireNonNull(operationTracker, "operationTracker must not be null");
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics must not be null");
    }

    /**
     * Executes a merge operation on two bubbles.
     * <p>
     * Moves all entities from bubble2 to bubble1, then removes bubble2.
     * <p>
     * <b>Concurrency</b>: acquires BOTH bubble mutation locks in UUID.compareTo() order
     * (smallest UUID first) before the entity snapshot and move loop.  This is the SAME
     * ordering convention used by {@code TetrahedralMigration.executeMigration}, so a
     * concurrent merge + migration on the same bubble pair is deadlock-free: both callers
     * contend on the same global total order and one wins, the other waits.
     *
     * @param proposal the merge proposal with two bubble IDs
     * @return execution result with success status and details
     * @throws NullPointerException if proposal is null
     */
    public MergeExecutionResult execute(MergeProposal proposal) {
        java.util.Objects.requireNonNull(proposal, "proposal must not be null");

        var bubble1Id = proposal.bubble1();
        var bubble2Id = proposal.bubble2();

        // Resolve both bubbles first so a malformed proposal still reports the precise
        // "not found" reason (these checks are part of the public contract and are
        // exercised independently of the coverage fence below).
        var bubble1 = bubbleGrid.getBubbleById(bubble1Id);
        var bubble2 = bubbleGrid.getBubbleById(bubble2Id);
        if (bubble1 == null) {
            return new MergeExecutionResult(false, "Bubble1 not found: " + bubble1Id, 0, 0, 0);
        }
        if (bubble2 == null) {
            return new MergeExecutionResult(false, "Bubble2 not found: " + bubble2Id, 0, 0, 0);
        }

        // RDR-018 AC-4 / F4 COVERAGE FENCE — fail-loud, NO mutation.
        //
        // An arbitrary two-bubble merge moves bubble2's entities into bubble1 and then
        // removes bubble2 from the grid (see executeMerge -> removeBubble). Because routing
        // is key-as-geometry — every bubble owns exactly its TetreeKey's tetrahedron and an
        // escaping entity is routed by locateTetrahedron(position, level) — removing bubble2
        // leaves bubble2's tetrahedral region UNTILED. Any entity that later escapes into
        // that region routes to a key with no owning bubble and is silently dropped: a
        // partition coverage hole.
        //
        // Under RDR-018 Option B the only coverage-preserving merge is the inverse-Bey
        // collapse of a COMPLETE set of sibling child leaves back into their parent leaf — now
        // implemented as executeCollapse(CollapseProposal) and driven via TopologyExecutor with a
        // CollapseProposal. THIS arbitrary two-bubble path is NOT coverage-safe (the two bubbles are
        // not a complete sibling set), so it remains a coverage-hole-punching operation and is
        // rejected here. Use a CollapseProposal for the coverage-preserving merge.
        //
        // NOTE: unlike the RDR-012 split fence, a documentation-only note is INSUFFICIENT for
        // merge (RDR-018 gate S5): merge is reachable independently of the live tick path and
        // actively removes coverage, so it must be hard-fenced in code. The entity-move
        // mechanism survives as the package-private executeMerge(), gated here; the
        // coverage-safe path is executeCollapse(CollapseProposal).
        // The result's entity-count fields carry no operational meaning on a rejected proposal
        // (nothing is mutated), so they are reported as 0 rather than reading the accountant
        // outside any lock — which would otherwise produce a stale count under concurrent
        // splits/migrations. Callers that need live counts query the accountant directly.
        log.warn("Rejecting arbitrary two-bubble merge {} + {} (RDR-018 AC-4 coverage fence): "
                 + "would leave bubble2 region untiled; use a CollapseProposal for the "
                 + "coverage-preserving merge", bubble1Id, bubble2Id);
        return new MergeExecutionResult(false,
                                        "RDR-018 AC-4 fence: arbitrary two-bubble merge rejected — removing bubble2 "
                                        + "would leave its tetrahedral region untiled (coverage hole); "
                                        + "the coverage-preserving merge is a CollapseProposal (sibling collapse)",
                                        0, 0, 0);
    }

    /**
     * The merge entity-move mechanism: relocate every non-duplicate entity from bubble2 into
     * bubble1 under both mutation locks, validate conservation, roll back atomically on any
     * failure, and remove the now-empty bubble2 from the grid.
     * <p>
     * <b>Package-private and intentionally NOT the public entry point.</b> On its own this
     * mechanism does NOT preserve partition coverage — its terminal {@code removeBubble(bubble2)}
     * leaves bubble2's tetrahedral region untiled (RDR-018 F4). It is gated behind
     * {@link #execute(MergeProposal)}'s coverage fence and is invoked directly only by unit
     * tests of the move/conservation/rollback machinery.
     *
     * @param proposal the merge proposal with two existing bubble IDs
     * @return execution result with success status and details
     * @throws NullPointerException if proposal is null
     */
    MergeExecutionResult executeMerge(MergeProposal proposal) {
        java.util.Objects.requireNonNull(proposal, "proposal must not be null");

        // Generate correlation ID for tracking this operation across log statements
        var correlationId = UUID.randomUUID().toString().substring(0, 8);
        var bubble1Id = proposal.bubble1();
        var bubble2Id = proposal.bubble2();

        log.debug("[{}] Executing merge mechanism: {} + {}", correlationId, bubble1Id, bubble2Id);

        // Get both bubbles
        var bubble1 = bubbleGrid.getBubbleById(bubble1Id);
        var bubble2 = bubbleGrid.getBubbleById(bubble2Id);

        if (bubble1 == null) {
            return new MergeExecutionResult(false, "Bubble1 not found: " + bubble1Id, 0, 0, 0);
        }
        if (bubble2 == null) {
            return new MergeExecutionResult(false, "Bubble2 not found: " + bubble2Id, 0, 0, 0);
        }

        // Hold BOTH bubble mutation locks via the shared MutationLocks protocol (ascending UUID order,
        // deadlock-free) before ANY snapshot or mutation. This is the one coherent mutation-lock protocol
        // shared by every multi-bubble writer (Luciferase-n7io1), so concurrent merge + migration + split
        // on overlapping pairs cannot form a lock-ordering cycle.
        try (var ignored = MutationLocks.lock(bubble1, bubble2)) {
            return executeUnderLocks(correlationId, bubble1Id, bubble2Id, bubble1, bubble2);
        }
    }

    /**
     * Inner merge body — called only while BOTH bubble mutation locks are held.
     * Isolation from {@code execute} keeps the locking contract readable.
     */
    private MergeExecutionResult executeUnderLocks(String correlationId,
                                                   UUID bubble1Id, UUID bubble2Id,
                                                   EnhancedBubble bubble1, EnhancedBubble bubble2) {
        // Capture entity counts before merge (under lock — snapshot is now authoritative)
        int entities1Before = accountant.entitiesInBubble(bubble1Id).size();
        int entities2Before = accountant.entitiesInBubble(bubble2Id).size();
        int totalBefore = entities1Before + entities2Before;

        log.debug("[{}] Merging bubbles: {} has {} entities, {} has {} entities (total: {})",
                 correlationId, bubble1Id, entities1Before, bubble2Id, entities2Before, totalBefore);

        // Get entities from bubble2 (under lock — consistent with snapshot above)
        var entities2 = new HashSet<>(accountant.entitiesInBubble(bubble2Id));
        var entities1 = accountant.entitiesInBubble(bubble1Id);

        // Detect duplicates: an id the accountant lists under both bubbles (register accepts one id under two
        // bubbles, so an earlier bug can leave it). Contract (Luciferase-fy4fu): the merged bubble keeps one copy,
        // the one bubble1 holds; bubble2's copy is dropped (logged at error with both records); the accountant ends
        // with the id under bubble1 only; the duplicate counts in duplicatesFound and not in entitiesMoved; the merge
        // goes on and succeeds. A duplicate whose record bubble1 does not hold keeps bubble2's record instead.
        var duplicates = new HashSet<>(entities2);
        duplicates.retainAll(entities1);
        if (!duplicates.isEmpty()) {
            log.warn("[{}] Found {} duplicate entities between bubbles {} and {}: {}",
                    correlationId, duplicates.size(), bubble1Id, bubble2Id, duplicates);
        }
        var droppedDuplicates = new ArrayList<DroppedDuplicate>();

        // Get entity records from bubble2 for positions/content (under lock — stable snapshot)
        var records2 = bubble2.getAllEntityRecords();

        // Move all entities from bubble2 to bubble1.
        //
        // INVARIANT: any moveBetweenBubbles failure is fatal for the whole merge.
        //
        // The old code used `continue` on failure, which silently skipped entities,
        // leaving them half-moved: present in bubble1's EnhancedBubble structure but
        // no longer in the accountant's source set — a form of the same TOCTOU
        // conservation bug fixed in BubbleSplitter (Luciferase-7wzml.70).
        //
        // The fix: on any failure, undo the entities already moved this invocation
        // (reverse accountant moves + bubble membership) and return failure.
        var movedRecords = new ArrayList<>(records2);
        movedRecords.clear(); // reuse var as accumulator of successfully-moved records
        int entitiesMoved = 0;
        // The record being moved when an exception strikes: in bubble1 and still in bubble2, perhaps already named
        // by the accountant for bubble1.
        EnhancedBubble.EntityRecord[] inFlight = new EnhancedBubble.EntityRecord[1];
        try {
        for (var record : records2) {
            var entityId = UUID.fromString(record.id());
            inFlight[0] = record;

            // A duplicate: keep bubble1's copy, drop bubble2's, and leave the accountant with the id under bubble1.
            if (entities1.contains(entityId)) {
                var kept = DuplicateCopies.recordOf(bubble1, record.id());
                var originalLocation = accountant.getLocationOfEntity(entityId);
                boolean adopted = false;
                try {
                    if (kept == null) {
                        bubble1.putRecord(record);   // bubble1 lists the id but holds no record: keep bubble2's
                        adopted = true;
                    } else {
                        DuplicateCopies.logDropped(log, "[" + correlationId + "] Merge:", record.id(), bubble1Id, kept,
                                                   bubble2Id, record, null);
                    }
                    // unregister clears the id's single location, register sets it to bubble1; bubble1's own set
                    // keeps the id.
                    accountant.unregister(bubble2Id, entityId);
                    accountant.register(bubble1Id, entityId);
                    bubble2.takeRecord(record.id());
                } catch (RuntimeException failed) {
                    log.error("[{}] Resolving duplicate entity {} threw — aborting merge", correlationId, entityId, failed);
                    droppedDuplicates.add(new DroppedDuplicate(record, originalLocation, adopted));
                    inFlight[0] = null;   // the duplicate resolution is undone with the dropped duplicates
                    throw failed;
                }
                droppedDuplicates.add(new DroppedDuplicate(record, originalLocation, adopted));
                inFlight[0] = null;
                continue;
            }

            // Put the whole record in bubble1 first (velocity, type and sensing radius travel with it).
            // bubble1 refuses an id it already holds, which only an earlier bug can cause (the accountant
            // does not list the id under bubble1). Nothing of this entity has moved yet, so undoing the
            // entities moved so far is the whole rollback (Luciferase-onv6v).
            try {
                bubble1.putRecord(record);
            } catch (IllegalStateException refused) {
                log.error("[{}] bubble {} refused entity {} (already holds that id) — aborting merge, rolling back {} partial moves",
                          correlationId, bubble1Id, entityId, entitiesMoved, refused);
                undoMerge(correlationId, movedRecords, droppedDuplicates, bubble1, bubble2, bubble1Id, bubble2Id);
                inFlight[0] = null;
                return new MergeExecutionResult(false,
                                               "bubble " + bubble1Id + " refused entity " + entityId
                                               + " (it already holds that id); merge aborted and rolled back",
                                               totalBefore, totalBefore, duplicates.size());
            }

            // Move in accountant (atomic under its internal lock)
            boolean moved = accountant.moveBetweenBubbles(entityId, bubble2Id, bubble1Id);
            if (!moved) {
                // FAIL FAST: undo all in-progress moves and abort the merge.
                log.error("[{}] Failed to move entity {} from {} to {} — aborting merge, rolling back {} partial moves",
                          correlationId, entityId, bubble2Id, bubble1Id, entitiesMoved);
                bubble1.takeRecord(record.id()); // undo bubble-side add for this entity
                inFlight[0] = null;
                undoMerge(correlationId, movedRecords, droppedDuplicates, bubble1, bubble2, bubble1Id, bubble2Id);
                return new MergeExecutionResult(false,
                                               "moveBetweenBubbles failed for entity " + entityId
                                               + "; merge aborted and rolled back",
                                               totalBefore, totalBefore, duplicates.size());
            }

            // Take from bubble2 only after accountant confirms the move
            bubble2.takeRecord(record.id());
            movedRecords.add(record);
            inFlight[0] = null;
            entitiesMoved++;
        }

        log.info("[{}] Merge: moved {} entities from bubble {} to bubble {}",
                correlationId, entitiesMoved, bubble2Id, bubble1Id);

        // Record entities moved in metrics
        metrics.recordEntitiesMoved(entitiesMoved);

        // Validate entity conservation using snapshot arithmetic — NOT two live reads.
        //
        // The old code read accountant.entitiesInBubble(bubble1Id).size() +
        // accountant.entitiesInBubble(bubble2Id).size() as two separate calls.
        // Under concurrent mutation those two reads could observe different views,
        // producing an inconsistent sum (the TOCTOU conservation check identified
        // in Luciferase-7wzml.183 — same class as BubbleSplitter Luciferase-7wzml.70).
        //
        // With BOTH locks held the conservation claim is now literally true: no other
        // writer can change either bubble's entity store until we release.
        // The deterministic check: bubble2 should be empty (every non-duplicate was
        // moved) and bubble1 should have entities1Before + entitiesMoved.
        // Total == totalBefore by construction.
        // by construction: conservation holds if the move loop completed. totalBefore counts a duplicate id once
        // per bubble that lists it, and the merged bubble holds it once, so each duplicate takes one off.
        int totalAfter = totalBefore - duplicates.size();
        int entities2AfterLive = accountant.entitiesInBubble(bubble2Id).size();

        if (entities2AfterLive != 0) {
            // Bubble2 still has entities — fall back to live sum for accurate reporting.
            int entities1AfterLive = accountant.entitiesInBubble(bubble1Id).size();
            totalAfter = entities1AfterLive + entities2AfterLive;
            log.error("[{}] Bubble2 still has {} entities after merge; total now {}; undoing the merge", correlationId,
                      entities2AfterLive, totalAfter);
            undoMerge(correlationId, movedRecords, droppedDuplicates, bubble1, bubble2, bubble1Id, bubble2Id);
            return new MergeExecutionResult(false,
                                           "Bubble2 still has entities: " + entities2AfterLive,
                                           totalBefore, totalAfter, duplicates.size());
        }

        // Validate no duplicates
        var validation = accountant.validate();
        if (!validation.success()) {
            log.error("[{}] Entity validation failed after merge: {}; undoing the merge", correlationId,
                      validation.details());
            undoMerge(correlationId, movedRecords, droppedDuplicates, bubble1, bubble2, bubble1Id, bubble2Id);
            return new MergeExecutionResult(false,
                                           "Entity validation failed: " + validation.details().get(0),
                                           totalBefore, totalAfter, duplicates.size());
        }

        // Record bubble removal for rollback BEFORE removing.
        //
        // Use the bubble's ACTUAL spatial-index registration key, not
        // bubble2.bounds().rootKey(): the latter is the level-root key tracked
        // from entity positions, not the key under which bubble2 is registered in
        // the grid. Rolling back with the root key would re-insert the bubble at
        // the wrong SFC position, leaving the spatial index inconsistent
        // (Luciferase-0frcy.122).
        var bubble2Key = bubbleGrid.getKeyForBubble(bubble2Id);
        if (bubble2Key != null) {
            operationTracker.recordBubbleRemoved(bubble2Id, bubble2, bubble2Key);
        } else {
            log.warn("[{}] No registration key found for bubble {}; skipping rollback record",
                     correlationId, bubble2Id);
        }

        // Remove bubble2 from grid (all entities now in bubble1).
        //
        // NOTE (RDR-018): THIS LINE IS THE COVERAGE HOLE (F4) for the ARBITRARY two-bubble mechanism.
        // Removing bubble2 untiles its tetrahedral region, which is why execute(MergeProposal)
        // hard-fences this path (AC-4) and it is reachable only via unit tests of the move machinery.
        // The coverage-PRESERVING merge now lives separately as executeCollapse(CollapseProposal)
        // (RDR-018 AC-3 prerequisite, Luciferase-q37mx): it collapses a COMPLETE sibling-leaf set into
        // the re-registered parent leaf so the region stays tiled. Do NOT un-fence
        // execute(MergeProposal) — arbitrary two-bubble merge stays a coverage-hole operation.
        boolean removed = bubbleGrid.removeBubble(bubble2Id);
        if (removed) {
            log.debug("Removed merged bubble {} from grid", bubble2Id);
        } else {
            log.warn("Bubble {} not found in grid during removal", bubble2Id);
        }

        log.info("[{}] Merge successful: bubble {} merged into {} ({} entities total)",
                correlationId, bubble2Id, bubble1Id, totalAfter);

        return new MergeExecutionResult(true, "Merge successful",
                                       totalBefore, totalAfter, duplicates.size(), entitiesMoved);
        } catch (RuntimeException failure) {
            // A put, a move, a take, the validation or the removal threw (a bubble's put throws for a bad position
            // since the store checks it). Undo the merge here, still under both locks, and rethrow: otherwise a
            // record sits in two bubbles and the accountant names the one that does not hold it. The executor counts
            // the failure.
            log.error("[{}] Merge threw after {} moves; undoing the merge", correlationId, movedRecords.size(), failure);
            try {
                undoInFlight(correlationId, inFlight[0], bubble1, bubble2, bubble1Id, bubble2Id);
                undoMerge(correlationId, movedRecords, droppedDuplicates, bubble1, bubble2, bubble1Id, bubble2Id);
            } catch (RuntimeException cleanup) {
                LostRecords.suppress(failure, cleanup);
            }
            throw failure;
        }
    }

    /**
     * Undoes the record that was being moved when an exception struck: bubble2 holds it again (or never lost it), the
     * accountant names bubble2, and bubble1's copy goes. Each step runs whatever the others did; the first failure is
     * logged and the record stays where it is (it is in a bubble of the grid, so it is not lost).
     */
    private void undoInFlight(String correlationId, EnhancedBubble.EntityRecord record, EnhancedBubble bubble1,
                              EnhancedBubble bubble2, UUID bubble1Id, UUID bubble2Id) {
        if (record == null) {
            return;
        }
        var id = UUID.fromString(record.id());
        try {
            if (bubble1Id.equals(accountant.getLocationOfEntity(id))) {
                accountant.moveBetweenBubbles(id, bubble1Id, bubble2Id);
            }
            if (DuplicateCopies.recordOf(bubble2, record.id()) == null) {
                bubble2.putRecord(record);
            }
            if (DuplicateCopies.recordOf(bubble1, record.id()) != null && bubble2.hasEntity(record.id())) {
                bubble1.takeRecord(record.id());
            }
        } catch (RuntimeException e) {
            log.error("[{}] Undoing the in-flight move of entity {} failed; record={}", correlationId, id, record, e);
        }
    }

    /** A duplicate the merge resolved: bubble2's copy and its accountant location are put back on an undo. */
    private record DroppedDuplicate(EnhancedBubble.EntityRecord record, UUID originalLocation, boolean adopted) {
    }

    /** Undoes the moves and the resolved duplicates of a merge that failed after it began to change things. */
    private void undoMerge(String correlationId, List<EnhancedBubble.EntityRecord> movedRecords,
                           List<DroppedDuplicate> droppedDuplicates, EnhancedBubble bubble1, EnhancedBubble bubble2,
                           UUID bubble1Id, UUID bubble2Id) {
        rollbackMergeMoves(correlationId, movedRecords, bubble1, bubble2, bubble1Id, bubble2Id);
        for (var dropped : droppedDuplicates) {
            var id = UUID.fromString(dropped.record().id());
            try {
                // Both bubbles list the id again; the single location is what it was before the merge.
                if (DuplicateCopies.recordOf(bubble2, dropped.record().id()) == null) {
                    bubble2.putRecord(dropped.record());   // before bubble1's copy goes: a throwing put loses nothing
                }
                if (dropped.adopted()) {
                    bubble1.takeRecord(dropped.record().id());
                }
                if (bubble1Id.equals(dropped.originalLocation())) {
                    accountant.register(bubble2Id, id);
                    accountant.register(bubble1Id, id);
                } else {
                    accountant.register(bubble1Id, id);
                    accountant.register(bubble2Id, id);
                }
            } catch (RuntimeException e) {
                log.error("[{}] Undoing the resolution of duplicate entity {} failed", correlationId, id, e);
            }
        }
    }

    /**
     * Undoes the entities already moved from bubble2 into bubble1: reverse accountant move, the record back
     * into bubble2, and out of bubble1 once bubble2 holds it. If bubble2 will not take a record the record stays in
     * bubble1, which is in the grid, and the accountant is moved back to bubble1: it is logged in full and not lost.
     * Rollback is best-effort: if a rollback move itself fails, the entity is logged as an orphan but we continue
     * reversing the rest.
     */
    private void rollbackMergeMoves(String correlationId, List<EnhancedBubble.EntityRecord> movedRecords,
                                    EnhancedBubble bubble1, EnhancedBubble bubble2, UUID bubble1Id, UUID bubble2Id) {
        for (var done : movedRecords) {
            var doneId = UUID.fromString(done.id());
            boolean rolledBack = accountant.moveBetweenBubbles(doneId, bubble1Id, bubble2Id);
            if (!rolledBack) {
                // The accountant still names bubble1, so bubble1 keeps the record: putting it into bubble2 and
                // taking it from bubble1 would leave the accountant naming a bubble that lacks it.
                log.error("[{}] Rollback move FAILED for entity {} (from bubble1 {} back to bubble2 {}); the record stays in "
                          + "bubble {}, which the accountant names; record={}",
                          correlationId, doneId, bubble1Id, bubble2Id, bubble1Id, done);
                continue;
            }
            try {
                bubble2.putRecord(done);
            } catch (IllegalStateException duplicate) {
                // bubble2 holds the id again (an unlocked writer added it). The accountant names bubble2 now, so
                // bubble2's copy stays and bubble1's copy goes, logged with both (Luciferase-onv6v).
                DuplicateCopies.logDropped(log, "[" + correlationId + "] Merge rollback:", done.id(), bubble2Id,
                                           DuplicateCopies.recordOf(bubble2, done.id()), bubble1Id, done, duplicate);
                bubble1.takeRecord(done.id());
            } catch (RuntimeException rollbackEx) {
                // bubble2 would not take the record. It is still in bubble1, which is in the grid, so it is not
                // lost: it stays there, the accountant entry follows it back to bubble1, and the whole record is
                // logged. Taking it from bubble1 here would destroy the only copy.
                log.error("[{}] MERGE-ROLLBACK-FAILED: bubble {} would not take the record of entity {} back; it stays in "
                          + "bubble {} and the accountant names bubble {} again; record={}",
                          correlationId, bubble2Id, done.id(), bubble1Id, bubble1Id, done, rollbackEx);
                if (!accountant.moveBetweenBubbles(doneId, bubble2Id, bubble1Id)) {
                    log.error("[{}] The accountant would not move entity {} back to bubble {}; it names bubble {}, which "
                              + "does not hold the record", correlationId, doneId, bubble1Id, bubble2Id);
                }
                continue;
            }
            bubble1.takeRecord(done.id());
        }
    }

    /**
     * Collapse a COMPLETE set of 8 sibling Bey child leaves back into their parent leaf — the
     * coverage-preserving inverse-Bey merge under RDR-018 Option B (AC-3 prerequisite).
     * <p>
     * This is the coverage-safe counterpart to {@link #executeMerge(MergeProposal)}: where an
     * arbitrary two-bubble merge untiles the removed bubble's region (F4 — hard-fenced at
     * {@link #execute(MergeProposal)}), a sibling collapse removes a full set of 8 level-{@code (L+1)}
     * children whose union is exactly their level-{@code L} parent tetrahedron, then re-registers
     * that parent. Coverage is preserved by construction. The 8 children's entities are moved into
     * the parent; the parent absorbs the entire region.
     * <p>
     * <b>Derivation.</b> The proposal carries one {@code anchorChild}; the parent and the full
     * sibling set are derived from its registration key
     * ({@code parent = Tet.tetrahedron(key).parent()}, {@code siblings = parent.geometricSubdivide()}).
     * The collapse is rejected fail-loud (NO mutation) unless ALL 8 siblings are registered and the
     * parent key is free.
     * <p>
     * <b>Re-tile atomicity (RDR-018 AC-2 carry-forward, surfaced by the pg344 router review).</b> The
     * up-walk router {@link TetreeBubbleGrid#resolveLeafKey} prefers the DEEPEST existing leaf and
     * reads {@code bubblesByKey} lock-free (the grid has no router-shared lock — see
     * {@link TetreeBubbleGrid#getMaxLeafLevel} tolerated-race note). The grid re-tile therefore removes
     * the 8 children FIRST and adds the parent LAST. The only transient a concurrent reader can observe
     * is "children gone, parent not yet present" → {@code resolveLeafKey} returns {@code null} → the
     * migration router treats the entity as staying (no relocation this tick), which is harmless. The
     * inverse order (add parent first) would expose a window where the up-walk still finds an
     * about-to-be-removed deeper child and routes an entity into it — the orphan-to-removed-bubble
     * class (Luciferase-c1ka5) — and is deliberately NOT used. The {@code maxLeafLevel} watermark is
     * monotonic-up and stays at {@code L+1} after collapse; the up-walk still resolves to the parent at
     * {@code L} because {@link TetreeBubbleGrid#removeBubble} purges the child keys from
     * {@code bubblesByKey}.
     *
     * @param proposal the collapse proposal carrying any one of the 8 sibling children
     * @return execution result with success status and details
     * @throws NullPointerException if proposal is null
     */
    CollapseExecutionResult executeCollapse(CollapseProposal proposal) {
        java.util.Objects.requireNonNull(proposal, "proposal must not be null");

        var correlationId = UUID.randomUUID().toString().substring(0, 8);
        var anchorChildId = proposal.anchorChild();

        // 1. Resolve the anchor child and its registration key.
        var anchorChild = bubbleGrid.getBubbleById(anchorChildId);
        if (anchorChild == null) {
            return CollapseExecutionResult.failure("Anchor child bubble not found: " + anchorChildId);
        }
        var anchorKey = bubbleGrid.getKeyForBubble(anchorChildId);
        if (anchorKey == null) {
            return CollapseExecutionResult.failure("No grid key for anchor child: " + anchorChildId);
        }

        // 2. Derive the parent tetrahedron and the full 8-sibling key set.
        var anchorTet = Tet.tetrahedron(anchorKey);
        var coarsest = CollapseProposal.coarsestLeafLevel(bubbleGrid);
        if (anchorTet.l() <= coarsest) {
            return CollapseExecutionResult.failure(
                "Anchor child at level " + anchorTet.l() + ": a collapse needs a cell below level " + coarsest);
        }
        var parentTet   = anchorTet.parent();
        var parentKey   = parentTet.tmIndex();
        byte parentLevel = parentTet.l();
        if (bubbleGrid.containsBubble(parentKey)) {
            return CollapseExecutionResult.failure(
                "Parent key already registered (" + parentKey + ") — not a collapsible refinement state");
        }

        // 3. Verify the COMPLETE sibling set is present and collect the child bubbles. An incomplete
        //    set cannot collapse without leaving the missing siblings' regions untiled (coverage hole).
        var siblings     = parentTet.geometricSubdivide();   // 8 children in TM order
        var childKeys    = new TetreeKey[8];
        var childBubbles = new EnhancedBubble[8];
        var childIds     = new UUID[8];
        for (int i = 0; i < 8; i++) {
            childKeys[i] = siblings[i].tmIndex();
            if (!bubbleGrid.containsBubble(childKeys[i])) {
                log.warn("[COLLAPSE-{}] Incomplete sibling set: child key {} not registered — rejecting collapse",
                         correlationId, childKeys[i]);
                return CollapseExecutionResult.failure(
                    "Incomplete sibling set: child key " + childKeys[i]
                    + " is not registered — cannot collapse without untiling its region");
            }
            childBubbles[i] = bubbleGrid.getBubble(childKeys[i]);
            childIds[i]     = childBubbles[i].id();
        }

        // 4. Create the parent bubble (NOT yet registered in the grid — registered last, after moves).
        var parentId     = UUID.randomUUID();
        long targetFrameMs = anchorChild.getTargetFrameMs();
        var parentBubble = newParentBubble(parentId, parentLevel, targetFrameMs);

        // 5. Acquire ascending-UUID locks across all 8 children + the parent (deadlock-free, n7io1).
        var allBubbles = new EnhancedBubble[9];
        System.arraycopy(childBubbles, 0, allBubbles, 0, 8);
        allBubbles[8] = parentBubble;

        // Track (record, sourceChildId) for fail-fast rollback of partial moves.
        var movedRecords   = new ArrayList<EnhancedBubble.EntityRecord>();
        var movedFromChild = new ArrayList<UUID>();
        int entitiesBefore = 0;
        int entitiesAfter  = 0;
        // The record being moved when an exception strikes: put in the parent, not yet taken from its child.
        EnhancedBubble.EntityRecord inFlight        = null;
        EnhancedBubble              inFlightChild   = null;
        UUID                        inFlightChildId = null;

        try (var ignored = MutationLocks.lock(allBubbles)) {
            try {
                for (int i = 0; i < 8; i++) {
                    entitiesBefore += accountant.entitiesInBubble(childIds[i]).size();
                }

                for (int i = 0; i < 8; i++) {
                    var childId = childIds[i];
                    var records = childBubbles[i].getAllEntityRecords();
                    for (var record : records) {
                        var entityId = UUID.fromString(record.id());

                        // Put in the parent first, then move in accountant, then take from the child. The parent
                        // refuses an id it already holds: two children held one id, and an earlier child's copy
                        // moved in first. Nothing of this entity has moved yet, so undoing the moves so far is the
                        // whole rollback (Luciferase-onv6v).
                        inFlight        = record;
                        inFlightChild   = childBubbles[i];
                        inFlightChildId = childId;
                        try {
                            parentBubble.putRecord(record);
                        } catch (IllegalStateException refused) {
                            log.error("[COLLAPSE-{}] parent {} refused entity {} (child {} → parent; another child held the same id) "
                                      + "— aborting collapse, rolling back {} moves",
                                      correlationId, parentId, entityId, childId, movedRecords.size(), refused);
                            var lost = rollbackCollapseMoves(correlationId, movedRecords, movedFromChild,
                                                             parentBubble, parentId, childBubbles, childIds);
                            return CollapseExecutionResult.failure(
                                "parent refused entity " + entityId + " (it already holds that id); collapse aborted and rolled back",
                                lost);
                        }
                        boolean moved = accountant.moveBetweenBubbles(entityId, childId, parentId);
                        if (!moved) {
                            log.error("[COLLAPSE-{}] moveBetweenBubbles failed for entity {} (child {} → parent {}) "
                                      + "— aborting collapse, rolling back {} moves",
                                      correlationId, entityId, childId, parentId, movedRecords.size());
                            parentBubble.takeRecord(record.id()); // undo this entity's parent-side add
                            var lost = rollbackCollapseMoves(correlationId, movedRecords, movedFromChild,
                                                             parentBubble, parentId, childBubbles, childIds);
                            return CollapseExecutionResult.failure(
                                "moveBetweenBubbles failed for entity " + entityId + "; collapse aborted and rolled back",
                                lost);
                        }
                        childBubbles[i].takeRecord(record.id());
                        movedRecords.add(record);
                        movedFromChild.add(childId);
                        inFlight = null;
                    }
                }

                // 6. Validate entity conservation (authoritative) — STILL UNDER the mutation locks so the
                //    rollback below cannot race a concurrent migration on one of the children/parent (H1).
                var validation = accountant.validate();
                if (!validation.success()) {
                    log.error("[COLLAPSE-{}] Entity validation failed after moves: {}", correlationId, validation.details());
                    // Moves completed but accountant is inconsistent: roll the moves back before any grid change.
                    var lost = rollbackCollapseMoves(correlationId, movedRecords, movedFromChild,
                                                     parentBubble, parentId, childBubbles, childIds);
                    return CollapseExecutionResult.failure(
                        "Entity validation failed after collapse moves: " + validation.details().get(0), lost);
                }

                // Measure the post-move parent count (still under lock — authoritative snapshot) rather
                // than aliasing entitiesBefore, so the result reports a real count (S2).
                entitiesAfter = accountant.entitiesInBubble(parentId).size();
            } catch (RuntimeException failure) {
                // An exception inside the moves (a child's store or the accountant throws) would leave records
                // accounted under the parent, which is not in the grid, and one record in two bubbles. Undo the
                // moves here, still under the locks, and rethrow; what the undo cannot do is added to the exception
                // as suppressed (Luciferase-fy4fu).
                log.error("[COLLAPSE-{}] Collapse threw after {} moves; rolling them back", correlationId,
                          movedRecords.size(), failure);
                try {
                    recoverCollapseAfterException(correlationId, movedRecords, movedFromChild, inFlight, inFlightChild,
                                                  inFlightChildId, parentBubble, parentId, childBubbles, childIds);
                } catch (RuntimeException cleanup) {
                    LostRecords.suppress(failure, cleanup);
                }
                throw failure;
            }
        }

        int entitiesMoved = movedRecords.size();

        // 7. SUCCESS grid re-tile. ORDER MATTERS (see javadoc): remove the 8 children FIRST, then
        //    register the parent LAST, so the only observable transient resolves to null ("stay"),
        //    never to an about-to-be-removed deeper child.
        //
        //    This step can throw: the free-parent-key check in step 2 ran before the locks and the grid has no lock
        //    that a concurrent writer at the parent key would respect, so addBubble can refuse the key; the spatial
        //    index insert inside addBubble can fail too. The children are out of the grid by then and their records
        //    are in the parent, so the failure is undone like the others (Luciferase-fy4fu): the parent leaves the
        //    grid if it got in, the children go back at their keys, the records go back to them, and the exception
        //    is rethrown (the executor turns it into a failed result and a failed event).
        try {
            for (int i = 0; i < 8; i++) {
                operationTracker.recordBubbleRemoved(childIds[i], childBubbles[i], childKeys[i]);
                boolean removed = bubbleGrid.removeBubble(childIds[i]);
                if (!removed) {
                    log.warn("[COLLAPSE-{}] Child bubble {} not found in grid during removal", correlationId, childIds[i]);
                }
            }
            bubbleGrid.addBubble(parentBubble, parentKey);
            operationTracker.recordBubbleAdded(parentId);
        } catch (RuntimeException failure) {
            log.error("[COLLAPSE-{}] Grid re-tile threw; restoring the children and their records", correlationId,
                      failure);
            try {
                recoverRetile(correlationId, movedRecords, movedFromChild, parentBubble, parentId,
                              childBubbles, childIds, childKeys, allBubbles);
            } catch (RuntimeException cleanup) {
                LostRecords.suppress(failure, cleanup);
            }
            throw failure;
        }

        // The grid is re-tiled: nothing below may throw, or the executor would take it for a failed collapse and sweep
        // the live parent.
        try {
            metrics.recordEntitiesMoved(entitiesMoved);
        } catch (RuntimeException e) {
            log.warn("[COLLAPSE-{}] Recording the {} moved entities failed; the collapse stands", correlationId,
                     entitiesMoved, e);
        }
        log.info("[COLLAPSE-{}] Collapse successful: 8 children → parent {} at level {} ({} entities absorbed)",
                 correlationId, parentId, parentLevel, entitiesMoved);

        var childIdList = new ArrayList<UUID>(8);
        for (var id : childIds) {
            childIdList.add(id);
        }
        return new CollapseExecutionResult(true, "Collapse successful", parentId, childIdList,
                                           entitiesBefore, entitiesAfter, entitiesMoved);
    }

    /** Creates the collapse's parent bubble; package-private so a test can substitute one that fails. */
    EnhancedBubble newParentBubble(UUID parentId, byte parentLevel, long targetFrameMs) {
        return new EnhancedBubble(parentId, parentLevel, targetFrameMs);
    }

    /**
     * Rolls back partial collapse moves: for each entity already moved into the parent, move it back
     * to its source child (accountant + bubble membership). No grid structural change has occurred at
     * the point this is called, so only entity distribution must be restored.
     * <p>
     * A record that cannot be put back is declared LOST (Luciferase-fy4fu, the owner's rule): the child will not take
     * it (an exception other than a duplicate), the accountant will not move the entry, or the child is not in the
     * grid. It is logged in full at error, its accountant entry is removed, it leaves the parent, and its id is
     * returned. The loop goes on with the other records, and the parent's accountant entry is purged at the end
     * whatever happened, so the accountant never names the parent.
     *
     * @param missingChildren children that are not in the grid and so cannot take a record back
     * @return the ids of the entities declared lost
     */
    private List<UUID> rollbackCollapseMoves(String correlationId,
                                             List<EnhancedBubble.EntityRecord> moved,
                                             List<UUID> movedFromChild,
                                             EnhancedBubble parentBubble, UUID parentId,
                                             EnhancedBubble[] childBubbles, UUID[] childIds,
                                             Set<UUID> missingChildren) {
        var lost = new ArrayList<UUID>();
        var site = "[COLLAPSE-" + correlationId + "] Rollback:";
        for (int j = moved.size() - 1; j >= 0; j--) {
            var record  = moved.get(j);
            var srcChild = movedFromChild.get(j);
            var entityId = UUID.fromString(record.id());
            EnhancedBubble child = null;
            for (int i = 0; i < childIds.length; i++) {
                if (childIds[i].equals(srcChild)) {
                    child = childBubbles[i];
                    break;
                }
            }
            boolean putDone = false;   // the child holds the record: an exception after it does not lose the record
            try {
                String cannot = null;
                if (child == null || missingChildren.contains(srcChild)) {
                    cannot = "child " + srcChild + " is not in the grid";
                } else if (!accountant.moveBetweenBubbles(entityId, parentId, srcChild)
                           && !srcChild.equals(accountant.getLocationOfEntity(entityId))) {
                    cannot = "the accountant will not move the entry from parent " + parentId + " to child " + srcChild;
                }
                if (cannot != null) {
                    var id = LostRecords.declare(log, accountant, site, record, cannot, null);
                    if (id != null) {
                        lost.add(id);
                    }
                    parentBubble.takeRecord(record.id());
                    continue;
                }
                try {
                    child.putRecord(record);
                    putDone = true;
                } catch (IllegalStateException refused) {
                    putDone = true;
                    // The child holds this id again (a writer that does not take the mutation lock added
                    // it). The accountant now names the child, so the child's copy stays whatever it is, and
                    // the parent's copy is dropped; the rollback goes on.
                    DuplicateCopies.logDropped(log, "[COLLAPSE-" + correlationId + "] Rollback:", record.id(), srcChild,
                                               DuplicateCopies.recordOf(child, record.id()), parentId, record, refused);
                }
                parentBubble.takeRecord(record.id());
            } catch (RuntimeException e) {
                if (putDone) {
                    // The child holds the record and the accountant names it; only the parent's copy could not be
                    // taken, and the parent is not in the grid. Nothing is lost.
                    log.error("{} child {} holds the record of entity {}; taking the copy from the parent {} failed",
                              site, srcChild, record.id(), parentId, e);
                    continue;
                }
                // The child's put threw for a reason other than a duplicate, or the accountant threw: the record is in
                // the parent, which is not in the grid, so it cannot stay there.
                var id = LostRecords.declare(log, accountant, site, record,
                                             "child " + srcChild + " would not take it (" + e + ")", e);
                if (id != null) {
                    lost.add(id);
                }
                try {
                    parentBubble.takeRecord(record.id());
                } catch (RuntimeException again) {
                    log.error("{} the parent would not release the lost record of entity {}", site, record.id(), again);
                }
            }
        }
        // Leaves no entry behind: the parent was never in the grid, and an empty accountant entry under its id would
        // be an accountant key for a bubble that does not exist (Luciferase-fy4fu).
        accountant.purgeBubble(parentId);
        for (var missing : missingChildren) {
            accountant.purgeBubble(missing);   // not in the grid: its entry is empty once its records are lost
        }
        return lost;
    }

    private List<UUID> rollbackCollapseMoves(String correlationId, List<EnhancedBubble.EntityRecord> moved,
                                             List<UUID> movedFromChild, EnhancedBubble parentBubble, UUID parentId,
                                             EnhancedBubble[] childBubbles, UUID[] childIds) {
        return rollbackCollapseMoves(correlationId, moved, movedFromChild, parentBubble, parentId, childBubbles,
                                     childIds, Set.of());
    }

    /**
     * Undoes a grid re-tile that threw, under the mutation locks. Every child that is not in the grid goes back at its
     * key first. If all eight are back, the parent leaves the grid if it got in and the records go back to the
     * children (the same undo as for a failed move). If a child cannot be put back and the parent is registered, the
     * parent stays registered with its records, the children that did go back (empty) leave again, and nothing
     * is held outside the grid. If a child cannot be put back and the parent is not registered, the records of that
     * child cannot go anywhere in the grid: they are declared lost (Luciferase-fy4fu), and the rest go back.
     * Each step runs whatever the others did; what fails is rethrown as one exception that carries the rest as
     * suppressed, with the ids of the lost records in a {@link RecordsLostException}.
     */
    private void recoverRetile(String correlationId, List<EnhancedBubble.EntityRecord> moved,
                               List<UUID> movedFromChild, EnhancedBubble parentBubble, UUID parentId,
                               EnhancedBubble[] childBubbles, UUID[] childIds,
                               TetreeKey<?>[] childKeys, EnhancedBubble[] allBubbles) {
        var failures = new ArrayList<RuntimeException>();
        var lost = new ArrayList<UUID>();
        boolean tilingChanged = false;
        try (var ignored = MutationLocks.lock(allBubbles)) {
            boolean parentIn = bubbleGrid.getBubbleById(parentId) != null;
            var missing = new HashSet<UUID>();
            var readded = new ArrayList<UUID>();
            for (int i = 0; i < 8; i++) {
                try {
                    if (bubbleGrid.getBubbleById(childIds[i]) == null) {
                        bubbleGrid.addBubble(childBubbles[i], childKeys[i]);
                        readded.add(childIds[i]);
                    }
                } catch (RuntimeException e) {
                    failures.add(e);
                    missing.add(childIds[i]);
                }
            }
            tilingChanged = !missing.isEmpty();   // a child's region is held by the parent, or by nothing
            if (!missing.isEmpty() && parentIn) {
                log.error("[COLLAPSE-{}] {} child bubble(s) cannot be put back in the grid; the parent {} stays registered "
                          + "with the records", correlationId, missing.size(), parentId);
                for (var childId : readded) {
                    try {
                        bubbleGrid.removeBubble(childId);   // empty: its records are in the parent
                    } catch (RuntimeException e) {
                        failures.add(e);
                    }
                }
            } else {
                try {
                    if (parentIn) {
                        bubbleGrid.removeBubble(parentId);
                    }
                } catch (RuntimeException e) {
                    failures.add(e);
                }
                try {
                    lost.addAll(rollbackCollapseMoves(correlationId, moved, movedFromChild, parentBubble, parentId,
                                                      childBubbles, childIds, missing));
                } catch (RuntimeException e) {
                    failures.add(e);
                }
            }
        }
        LostRecords.throwFirst(failures, lost, tilingChanged,
                               "collapse re-tile: a child bubble cannot be put back in the grid, so the tiling is not "
                               + "the one before the collapse");
    }

    /**
     * Undoes what an exception left inside the collapse's lock body: first the record that was being moved when it
     * struck (put in the parent, perhaps not yet taken from its child, perhaps already named by the accountant),
     * then every completed move. A record that cannot be put back is declared lost (Luciferase-fy4fu). Each step runs
     * whatever the others did; what fails is rethrown as one exception that carries the rest as suppressed, with
     * the ids of the lost records in a {@link RecordsLostException}.
     */
    private void recoverCollapseAfterException(String correlationId, List<EnhancedBubble.EntityRecord> moved,
                                               List<UUID> movedFromChild, EnhancedBubble.EntityRecord inFlight,
                                               EnhancedBubble inFlightChild, UUID inFlightChildId,
                                               EnhancedBubble parentBubble, UUID parentId,
                                               EnhancedBubble[] childBubbles, UUID[] childIds) {
        var failures = new ArrayList<RuntimeException>();
        var lost = new ArrayList<UUID>();
        if (inFlight != null) {
            boolean childHoldsIt = false;   // an exception after this does not lose the record
            try {
                var inFlightId = UUID.fromString(inFlight.id());
                if (parentId.equals(accountant.getLocationOfEntity(inFlightId))
                    && !accountant.moveBetweenBubbles(inFlightId, parentId, inFlightChildId)) {
                    log.error("[COLLAPSE-{}] Recovery: the accountant will not move entity {} from parent {} back to child {}",
                              correlationId, inFlightId, parentId, inFlightChildId);
                }
                if (DuplicateCopies.recordOf(inFlightChild, inFlight.id()) == null) {
                    inFlightChild.putRecord(inFlight);   // the child's take went through before the exception
                }
                childHoldsIt = true;
                parentBubble.takeRecord(inFlight.id());
            } catch (RuntimeException e) {
                failures.add(e);
                if (childHoldsIt) {
                    log.error("[COLLAPSE-{}] Recovery: child {} holds the record of entity {}; taking the copy from the "
                              + "parent {} failed", correlationId, inFlightChildId, inFlight.id(), parentId, e);
                } else {
                    var id = LostRecords.declare(log, accountant, "[COLLAPSE-" + correlationId + "] Recovery:", inFlight,
                                                 "child " + inFlightChildId + " would not take it (" + e + ")", e);
                    if (id != null) {
                        lost.add(id);
                    }
                    try {
                        parentBubble.takeRecord(inFlight.id());
                    } catch (RuntimeException again) {
                        failures.add(again);
                    }
                }
            }
        }
        try {
            lost.addAll(rollbackCollapseMoves(correlationId, moved, movedFromChild, parentBubble, parentId, childBubbles,
                                              childIds));
        } catch (RuntimeException e) {
            failures.add(e);
        }
        LostRecords.throwFirst(failures, lost, false, "");
    }
}

/**
 * Result of a merge operation execution.
 *
 * @param success          true if merge succeeded
 * @param message          description of result or error
 * @param entitiesBefore   total entity count before merge (bubble1 + bubble2)
 * @param entitiesAfter    entity count after merge (entitiesBefore minus duplicatesFound: a duplicate id is held once)
 * @param duplicatesFound  number of duplicate entities detected
 * @param entitiesMoved    number of entities relocated from bubble2 into bubble1
 */
record MergeExecutionResult(
    boolean success,
    String message,
    int entitiesBefore,
    int entitiesAfter,
    int duplicatesFound,
    int entitiesMoved
) {
    /**
     * Backward-compatible constructor that defaults {@code entitiesMoved} to 0.
     * Used by failure paths where no entities were relocated.
     */
    MergeExecutionResult(boolean success, String message, int entitiesBefore, int entitiesAfter, int duplicatesFound) {
        this(success, message, entitiesBefore, entitiesAfter, duplicatesFound, 0);
    }
}

/**
 * Result of a coverage-preserving sibling-collapse merge (RDR-018 AC-3 prerequisite).
 *
 * @param success         true if the collapse succeeded
 * @param message         description of result or error
 * @param parentBubbleId  the parent bubble re-registered by the collapse (null on failure)
 * @param childBubbleIds  the 8 child bubbles that were collapsed (empty on failure)
 * @param entitiesBefore  total entity count across the 8 children before the collapse
 * @param entitiesAfter   measured entity count in the parent after the collapse moves (under lock);
 *                        equals {@code entitiesBefore} for a conserving collapse
 * @param entitiesMoved   number of entities moved from the children into the parent
 * @param lostEntities    the entities whose records the merger's own undo could not put back and declared lost
 *                        (Luciferase-fy4fu); empty unless a failed collapse met such a record
 */
record CollapseExecutionResult(
    boolean success,
    String message,
    UUID parentBubbleId,
    List<UUID> childBubbleIds,
    int entitiesBefore,
    int entitiesAfter,
    int entitiesMoved,
    List<UUID> lostEntities
) {
    CollapseExecutionResult(boolean success, String message, UUID parentBubbleId, List<UUID> childBubbleIds,
                            int entitiesBefore, int entitiesAfter, int entitiesMoved) {
        this(success, message, parentBubbleId, childBubbleIds, entitiesBefore, entitiesAfter, entitiesMoved, List.of());
    }

    static CollapseExecutionResult failure(String reason) {
        return failure(reason, List.of());
    }

    static CollapseExecutionResult failure(String reason, List<UUID> lostEntities) {
        return new CollapseExecutionResult(false, reason, null, List.of(), 0, 0, 0, List.copyOf(lostEntities));
    }
}
