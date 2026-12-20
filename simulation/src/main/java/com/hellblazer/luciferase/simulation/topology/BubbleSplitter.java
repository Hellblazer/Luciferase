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

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Executes bubble split operations via TRUE Bey spatial refinement.
 * <p>
 * Replaces the source level-L leaf with its 8 level-(L+1) Bey children, assigns each entity to
 * the child that exactly contains it (via {@code contains12DOP}), and removes the parent leaf.
 * <p>
 * <b>Capacity model</b>: a bubble with {@code >5000} entities triggers a split. All 8 children
 * are created uniformly (RQ-6: ALL-8 uniform Bey refinement) to guarantee the leaf-partition
 * coverage invariant (8 children tile the parent exactly, no overlap, no parent left behind).
 * ALL 8 children are ALWAYS kept on the SUCCESS path — empty children are valid leaves that
 * migration may fill later. Only on the FAILURE/abort rollback paths are all 8 children removed.
 * <p>
 * Entities that do not pass {@code contains12DOP} for any child (FP rounding / boundary escapees)
 * are assigned to the geometrically NEAREST child (minimum Euclidean distance from entity position
 * to child centroid). This guarantees every still-present entity lands in a live child — no orphan.
 * <p>
 * Partial/density-driven refinement (RQ-6 alternative) is a deferred boundary tracked on
 * Luciferase-xtyki.
 * <p>
 * <b>Safety Guarantees</b>:
 * <ul>
 *   <li>Atomic entity transfer: All-or-nothing semantics via EntityAccountant</li>
 *   <li>100% retention validation: entityAccountant.validate() post-split</li>
 *   <li>No duplicates: EntityAccountant validates each entity in exactly one bubble</li>
 *   <li>Deadlock-free locking: ascending-UUID MutationLocks across source + all 8 children</li>
 *   <li>No orphans: outside-containment entities fall back to nearest child by Euclidean distance</li>
 *   <li>Arrivals into the source (Luciferase-uxgbi): the entity count, the snapshot and the grid removal of the
 *       source happen under one hold of the source and child locks. A writer that follows {@link MutationLocks}
 *       and has not yet resolved its target waits for the removal and then routes to a child. A writer that
 *       resolved the source before the split and queued on its lock must re-check, after it has the locks,
 *       that the source is still in the grid ({@code TetrahedralMigration} does). A writer that adds to the
 *       source without the lock is redistributed by the drain loop while the loop runs, and fails the split
 *       with a rollback when the source still holds entities after the last pass.</li>
 *   <li>Exceptions and arrivals in a child (Luciferase-vm9ja): an exception inside the drain or while the children
 *       are added is caught, the record being moved is finished or undone, the moved records go back, the children
 *       are removed and the exception is rethrown (counted as {@code EXCEPTION}). The children are in the grid from
 *       their creation, so a writer can have added an entity to one directly; every removal of a child moves such a
 *       record, with its accountant entry, to the source first. A child the accountant will not release stays in the
 *       grid, logged at error.</li>
 * </ul>
 * <p>
 * <b>Not covered</b> (open, so splits are not yet safe on a live tick path):
 * <ul>
 *   <li>An unlocked add to the source after the drained check and before {@code removeBubble} is not caught
 *       and strands the entity. {@code EntityPhysicsManager.updateBubbleEntities} writes without the lock
 *       (Luciferase-pwhyp).</li>
 *   <li>A duplicate id (two bubbles hold one id, which only an earlier bug can cause) fails the split with
 *       {@code RECORD_REFUSED}, or, when a rollback meets it, keeps the copy the source holds and drops the child's;
 *       the drop is logged at error with both records. Backing off and retrying does not clear a persistent
 *       duplicate: the same id is refused again.</li>
 * </ul>
 * <p>
 * <b>Clearance (RDR-024 step 4).</b> A split whose children would have a clearance (cube edge over the square
 * root of 3) at or below R_max is refused before anything changes, and counted in
 * {@link TopologyMetrics#splitsRefusedByClearance()}. R_max is fixed at construction; the default 0 refuses
 * nothing. The check is here because this is the only code that performs a split: the executor and a splitter
 * used directly both run through {@link #execute}. {@link SplitProposal#validate(TetreeBubbleGrid)} does not see R_max;
 * {@link SplitProposal#validate(TetreeBubbleGrid, float)} does, and {@link TopologyConsensusCoordinator} uses it with the
 * radius set by {@code setMaxSensingRadius}, so a doomed split is rejected before the vote when that radius matches this
 * splitter's. The coordinator is constructed nowhere in {@code src/main} yet.
 * <p>
 * The 8 children are in the grid from step 4, before any lock is taken, so a writer can already route to and
 * add to them while the split runs.
 * <p>
 * Phase B-core (RDR-018 AC-2.5): Bey-refinement geometry.
 *
 * @author hal.hildebrand
 */
public class BubbleSplitter {

    private static final Logger log = LoggerFactory.getLogger(BubbleSplitter.class);

    /** Maximum tetree refinement level; cannot subdivide further. */
    private static final byte MAX_LEVEL = 21;

    /** Snapshot-and-redistribute passes under the lock before a source that keeps refilling fails the split. */
    private static final int MAX_DRAIN_PASSES = 4;

    private final TetreeBubbleGrid  bubbleGrid;
    private final EntityAccountant  accountant;
    private final OperationTracker  operationTracker;
    private final TopologyMetrics   metrics;
    private final SplitPlaneStrategy strategy;   // retained for backward compat; not consulted for geometry

    // Pluggable UUID supplier for deterministic testing - defaults to random UUIDs
    private volatile Supplier<UUID> uuidSupplier = UUID::randomUUID;

    // R_max, the run's largest sensing radius (RDR-024 step 4); fixed at construction. 0 means no behaviour senses
    private final float maxSensingRadius;

    /**
     * Creates a bubble splitter with default LongestAxisStrategy.
     * <p>
     * Backward-compatible constructor - preserves existing behavior. The maximum sensing radius is 0: no
     * behaviour senses, so no split is refused for clearance.
     *
     * @param bubbleGrid        the bubble grid
     * @param accountant        the entity accountant for atomic transfers
     * @param operationTracker  the operation tracker for rollback support
     * @param metrics           the metrics tracker for operational monitoring
     * @throws NullPointerException if any parameter is null
     */
    public BubbleSplitter(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, OperationTracker operationTracker,
                          TopologyMetrics metrics) {
        this(bubbleGrid, accountant, operationTracker, metrics, SplitPlaneStrategies.longestAxis(), 0f);
    }

    /**
     * Creates a bubble splitter with default LongestAxisStrategy that refuses a split whose children would have
     * a clearance at or below {@code maxSensingRadius} (RDR-024 step 4).
     *
     * @param bubbleGrid        the bubble grid
     * @param accountant        the entity accountant for atomic transfers
     * @param operationTracker  the operation tracker for rollback support
     * @param metrics           the metrics tracker for operational monitoring
     * @param maxSensingRadius  R_max, zero or positive; 0 means no behaviour senses, so no split is refused
     * @throws NullPointerException     if any reference parameter is null
     * @throws IllegalArgumentException if {@code maxSensingRadius} is NaN or negative
     */
    public BubbleSplitter(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, OperationTracker operationTracker,
                          TopologyMetrics metrics, float maxSensingRadius) {
        this(bubbleGrid, accountant, operationTracker, metrics, SplitPlaneStrategies.longestAxis(), maxSensingRadius);
    }

    /**
     * Creates a bubble splitter with custom split plane strategy.
     * <p>
     * The strategy is retained for backward compatibility but is no longer consulted
     * for geometry in the Bey-refinement path; child bubble keys come from
     * {@link Tet#geometricSubdivide()} and containment from {@link Tet#contains12DOP}.
     *
     * @param bubbleGrid        the bubble grid
     * @param accountant        the entity accountant for atomic transfers
     * @param operationTracker  the operation tracker for rollback support
     * @param metrics           the metrics tracker for operational monitoring
     * @param strategy          the split plane calculation strategy (legacy; unused for keys)
     * @throws NullPointerException if any parameter is null
     */
    public BubbleSplitter(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, OperationTracker operationTracker,
                          TopologyMetrics metrics, SplitPlaneStrategy strategy) {
        this(bubbleGrid, accountant, operationTracker, metrics, strategy, 0f);
    }

    /**
     * Creates a bubble splitter with custom split plane strategy and a maximum sensing radius.
     *
     * @param bubbleGrid        the bubble grid
     * @param accountant        the entity accountant for atomic transfers
     * @param operationTracker  the operation tracker for rollback support
     * @param metrics           the metrics tracker for operational monitoring
     * @param strategy          the split plane calculation strategy (legacy; unused for keys)
     * @param maxSensingRadius  R_max, zero or positive; 0 means no behaviour senses, so no split is refused
     * @throws NullPointerException     if any reference parameter is null
     * @throws IllegalArgumentException if {@code maxSensingRadius} is NaN or negative
     */
    public BubbleSplitter(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, OperationTracker operationTracker,
                          TopologyMetrics metrics, SplitPlaneStrategy strategy, float maxSensingRadius) {
        if (!(maxSensingRadius >= 0f)) {
            throw new IllegalArgumentException("maxSensingRadius must be zero or positive, got " + maxSensingRadius);
        }
        this.maxSensingRadius = maxSensingRadius;
        this.bubbleGrid       = Objects.requireNonNull(bubbleGrid,       "bubbleGrid must not be null");
        this.accountant       = Objects.requireNonNull(accountant,       "accountant must not be null");
        this.operationTracker = Objects.requireNonNull(operationTracker, "operationTracker must not be null");
        this.metrics          = Objects.requireNonNull(metrics,          "metrics must not be null");
        this.strategy         = Objects.requireNonNull(strategy,         "strategy must not be null");
    }

    /**
     * Sets the UUID supplier to use for generating new bubble IDs.
     * <p>
     * For deterministic testing, inject a {@link com.hellblazer.luciferase.simulation.distributed.integration.SeededUuidSupplier}
     * to ensure reproducible UUID generation.
     *
     * @param uuidSupplier the UUID supplier to use (must not be null)
     * @throws NullPointerException if uuidSupplier is null
     */
    public void setUuidSupplier(Supplier<UUID> uuidSupplier) {
        this.uuidSupplier = Objects.requireNonNull(uuidSupplier, "uuidSupplier must not be null");
    }

    /** R_max, fixed at construction; 0 when none was given (no split is refused for clearance). */
    public float maxSensingRadius() {
        return maxSensingRadius;
    }

    /**
     * Executes a split operation on a bubble using TRUE Bey spatial refinement.
     * <p>
     * Replaces the source level-L leaf with its 8 level-(L+1) Bey children.
     * Entities are assigned to children by exact {@code contains12DOP} containment;
     * boundary/FP-rounding escapees are assigned to the nearest child by Euclidean distance
     * from entity position to child centroid (no orphan path).
     * <p>
     * ALL 8 children are kept on the SUCCESS path (empty children are valid leaves for migration).
     * On FAILURE/abort paths all 8 children are removed and the parent is preserved.
     * <p>
     * Failure modes, each reported through {@link SplitExecutionResult#success()} and a
     * {@code recordSplitFailure} reason: {@code NOT_PARTITION_GRID}, {@code SOURCE_BUBBLE_NOT_FOUND}, {@code NO_GRID_KEY},
     * {@code MAX_LEVEL_EXCEEDED}, {@code CLEARANCE_REFUSED}, {@code CHILD_KEY_COLLISION}, {@code MOVE_FAILED},
     * {@code ALL_CHILDREN_EMPTY}, {@code RECORD_REFUSED} and {@code SOURCE_NOT_DRAINED}. {@code RECORD_REFUSED}
     * means a child already held an id the split was moving into it (a duplicate id; an earlier bug, or an
     * unlocked writer that re-added an id after it was moved). It is not cleared by backing off and retrying:
     * a persistent duplicate is refused on every attempt, so the caller must not loop on it. {@code SOURCE_NOT_DRAINED} means writers kept adding to the
     * source faster than the {@code MAX_DRAIN_PASSES} (4) drain passes emptied it, or the accountant lists an
     * entity under the source that its store does not hold. The splitter has then rolled itself back
     * ({@link SplitExecutionResult#stateRestored()} is true). <b>Caller contract</b>: back off and retry
     * later; do not treat it as a permanent refusal, and do not replay a pre-split snapshot of the accountant
     * over it.
     * <p>
     * The {@link SplitProposal}'s embedded {@link SplitPlane} is no longer consulted for
     * geometry or key selection; it may remain present in the proposal for consensus
     * compatibility but is ignored by this method.
     *
     * @param proposal the split proposal with source bubble id
     * @return execution result with success status, childBubbleIds, and entity counts
     * @throws NullPointerException if proposal is null
     */
    public SplitExecutionResult execute(SplitProposal proposal) {
        Objects.requireNonNull(proposal, "proposal must not be null");

        var correlationId  = UUID.randomUUID().toString().substring(0, 8);
        var sourceBubbleId = proposal.sourceBubble();

        metrics.recordSplitAttempt();
        log.debug("[SPLIT-{}] Bubble {}: Starting Bey-refinement split", correlationId, sourceBubbleId);

        // 1. Resolve source bubble
        var sourceBubble = bubbleGrid.getBubbleById(sourceBubbleId);
        if (sourceBubble == null) {
            log.error("[SPLIT-{}] Source bubble {} not found", correlationId, sourceBubbleId);
            metrics.recordSplitFailure("SOURCE_BUBBLE_NOT_FOUND");
            return SplitExecutionResult.failure("Source bubble not found: " + sourceBubbleId);
        }

        // 1b. A split needs a partition grid (RDR-018): the up-walk router and the leaf-partition invariants are
        // stated for a grid with a base level. A legacy mixed-level grid (createBubbles(int, byte, long)) routes
        // by a coarse-to-fine scan and has none of them, so the split is refused before anything is read or
        // changed (Luciferase-czarw).
        if (bubbleGrid.getBaseLevel() <= 0) {
            log.error("[SPLIT-{}] Bubble {}: the grid is not a partition grid (base level {}); a split needs one",
                      correlationId, sourceBubbleId, bubbleGrid.getBaseLevel());
            metrics.recordSplitFailure("NOT_PARTITION_GRID");
            return SplitExecutionResult.failure("Split needs a partition grid (createBubbles(int, WorldBounds, long) or "
                                                + "createOneCubeBubbles); this grid has base level "
                                                + bubbleGrid.getBaseLevel() + "; source=" + sourceBubbleId);
        }

        // 2. Resolve parent Tet and check max-level guard
        var parentKey = bubbleGrid.getKeyForBubble(sourceBubbleId);
        if (parentKey == null) {
            log.error("[SPLIT-{}] No grid key for source bubble {}", correlationId, sourceBubbleId);
            metrics.recordSplitFailure("NO_GRID_KEY");
            return SplitExecutionResult.failure("No grid key for source bubble: " + sourceBubbleId);
        }
        var parentTet = Tet.tetrahedron(parentKey);
        byte parentLevel = parentTet.l();
        if (parentLevel >= MAX_LEVEL) {
            log.error("[SPLIT-{}] Cannot refine at max level {} for bubble {}", correlationId, parentLevel,
                      sourceBubbleId);
            metrics.recordSplitFailure("MAX_LEVEL_EXCEEDED");
            return SplitExecutionResult.failure(
                "cannot refine at max level " + parentLevel + " for bubble " + sourceBubbleId);
        }

        // 2b. Clearance check (RDR-024 step 4): the children's clearance must stay above R_max. Nothing has
        // changed yet, so the failure leaves the grid and the accountant as they were.
        byte childLevelForClearance = (byte) (parentLevel + 1);
        float childClearance = Clearance.ofLevel(childLevelForClearance);
        float rMax = maxSensingRadius;
        if (!Clearance.allows(rMax, childClearance)) {
            log.warn("[SPLIT-{}] Bubble {} split refused: children at level {} have clearance {} and R_max is {}",
                     correlationId, sourceBubbleId, childLevelForClearance, childClearance, rMax);
            metrics.recordSplitFailure(TopologyMetrics.SPLIT_REFUSED_CLEARANCE);
            return SplitExecutionResult.refusal(
                "split refused: R_max " + rMax + " is not below the clearance " + childClearance
                + " of the children at level " + childLevelForClearance + " (cube edge "
                + Constants.lengthAtLevel(childLevelForClearance) + ", clearance = edge / sqrt(3)); source="
                + sourceBubbleId);
        }

        // 3. Compute 8 Bey children and their TetreeKeys
        var children    = parentTet.geometricSubdivide();   // guaranteed 8 children in TM order
        var childKeys   = new TetreeKey[8];
        for (int i = 0; i < 8; i++) {
            childKeys[i] = children[i].tmIndex();
            if (bubbleGrid.containsBubble(childKeys[i])) {
                log.error("[SPLIT-{}] Child key {} already in grid — fresh refinement expected", correlationId,
                          childKeys[i]);
                metrics.recordSplitFailure("CHILD_KEY_COLLISION");
                return SplitExecutionResult.failure(
                    "Child key already in grid: " + childKeys[i] + " (source=" + sourceBubbleId + ")");
            }
        }

        byte childLevel = (byte) (parentLevel + 1);
        long targetFrameMs = sourceBubble.getTargetFrameMs();

        // 4. Create 8 EnhancedBubble children and add to grid BEFORE moves
        var childBubbles = new EnhancedBubble[8];
        var childIds     = new UUID[8];
        int created      = 0;
        try {
            for (int i = 0; i < 8; i++) {
                childIds[i]    = uuidSupplier.get();
                childBubbles[i] = new EnhancedBubble(childIds[i], childLevel, targetFrameMs);
                bubbleGrid.addBubble(childBubbles[i], childKeys[i]);
                created++;
                operationTracker.recordBubbleAdded(childIds[i]);
                log.debug("[SPLIT-{}] Added child bubble {} at key {}", correlationId, childIds[i], childKeys[i]);
            }
        } catch (RuntimeException failure) {
            // Some children are in the grid, visible to writers, and the source is untouched: take the children
            // out again (a child a writer has already added to is drained into the source first), then rethrow.
            // The child that was being added may be in the grid without being counted: remove it by id too.
            log.error("[SPLIT-{}] Adding the children of {} failed after {}; removing them", correlationId,
                      sourceBubbleId, created, failure);
            metrics.recordSplitFailure("EXCEPTION");
            try {
                for (int i = 0; i <= created && i < 8; i++) {
                    if (childBubbles[i] != null && bubbleGrid.getBubbleById(childIds[i]) != null) {
                        drainAndRemoveChild(correlationId, sourceBubble, sourceBubbleId, childBubbles[i], childIds[i]);
                    }
                }
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }

        // 5. Acquire ascending-UUID locks: source + all 8 children (deadlock-free, n7io1).
        //
        // The children are already in the grid (step 4), so writers can route to them while the split
        // runs; their locks are taken with the source so that a writer that does is serialized with the
        // redistribution.
        //
        // The lock is held from the snapshot to the source's removal from the grid (Luciferase-uxgbi).
        // Taking the snapshot before the lock, or releasing the lock before removeBubble, left a window in
        // which an entity migrating INTO the source was never redistributed and stayed in the accountant
        // under a bubble that no longer existed. A writer that follows the MutationLocks protocol now waits
        // for the removal. A writer that resolved the source before the split and queued on its lock must
        // re-check the grid once it has the lock (TetrahedralMigration does). A writer that adds without the
        // lock is redistributed by the drain loop, or fails the split in the drained check; an unlocked add
        // after the drained check and before removeBubble is still not caught (Luciferase-pwhyp).
        var allBubbles = new EnhancedBubble[9];
        allBubbles[0] = sourceBubble;
        System.arraycopy(childBubbles, 0, allBubbles, 1, 8);

        var movedRecords    = new ArrayList<EnhancedBubble.EntityRecord>();
        int skippedEscaped  = 0;
        int nearestFallback = 0;
        int recordsSeen     = 0;
        int entitiesBefore;
        // The record being moved when an exception strikes: put in a child, not yet taken from the source.
        EnhancedBubble.EntityRecord inFlight        = null;
        EnhancedBubble              inFlightChild   = null;
        UUID                        inFlightChildId = null;

        try (var ignored = MutationLocks.lock(allBubbles)) {
            try {
                // NOTE: operationTracker.recordBubbleRemoved is called ONLY on the SUCCESS path
                // immediately before bubbleGrid.removeBubble, so failed splits never record removal
                // (FIX 3: avoids LIFO rollback collision when source was never removed).
                entitiesBefore = accountant.entitiesInBubble(sourceBubbleId).size();

                // Snapshot under the lock, redistribute, and re-snapshot until the source store is empty.
                // A second pass only has work when an unlocked writer added to the source meanwhile.
                var pass = sourceBubble.getAllEntityRecords();
                log.debug("[SPLIT-{}] Source has {} entity records", correlationId, pass.size());
                for (int passNo = 0; !pass.isEmpty() && passNo < MAX_DRAIN_PASSES; passNo++) {
                    recordsSeen += pass.size();
                    for (var entityRecord : pass) {
                        var entityId = UUID.fromString(entityRecord.id());

                        // Skip an entity an unlocked writer removed since the snapshot (hvjdj guard)
                        if (!sourceBubble.getEntities().contains(entityRecord.id())) {
                            log.debug("[SPLIT-{}] Entity {} escaped source after snapshot — skipping", correlationId,
                                      entityId);
                            skippedEscaped++;
                            continue;
                        }

                        var pos = entityRecord.position();

                        // Find the first child that contains this entity (boundary ties → first-child-wins)
                        EnhancedBubble assignedChild   = null;
                        UUID            assignedChildId = null;
                        for (int i = 0; i < 8; i++) {
                            if (children[i].contains12DOP(pos.x, pos.y, pos.z)) {
                                assignedChild   = childBubbles[i];
                                assignedChildId = childIds[i];
                                break;
                            }
                        }

                        if (assignedChild == null) {
                            // FIX 1: Entity position not contained by any child (FP rounding / boundary escapee).
                            // NEVER orphan: assign to the geometrically nearest child by Euclidean distance
                            // from entity position to child centroid (average of 4 Tet vertices).
                            int nearestIdx = nearestChildIndex(children, pos);
                            assignedChild   = childBubbles[nearestIdx];
                            assignedChildId = childIds[nearestIdx];
                            log.warn("[SPLIT-{}] Entity {} at {} outside all children (FP rounding/escapee?); "
                                     + "assigned to nearest child {}", correlationId, entityId, pos, assignedChildId);
                            nearestFallback++;
                        }

                        // Put the whole record (velocity, type and sensing radius included) in the assigned child.
                        // The child refuses an id it already holds: an unlocked writer re-added an id that an earlier
                        // pass moved. Nothing of this entity has moved yet, so the rollback of the moves made so far
                        // is the whole undo (Luciferase-onv6v).
                        inFlight        = entityRecord;
                        inFlightChild   = assignedChild;
                        inFlightChildId = assignedChildId;
                        try {
                            assignedChild.putRecord(entityRecord);
                        } catch (IllegalStateException refused) {
                            log.error("[SPLIT-{}] child {} refused entity {} (already holds it) — aborting split, rolling back {} moves",
                                      correlationId, assignedChildId, entityId, movedRecords.size(), refused);
                            rollbackMovedRecords(correlationId, movedRecords, sourceBubble, sourceBubbleId,
                                                childBubbles, childIds);
                            drainAndRemoveChildren(correlationId, sourceBubble, sourceBubbleId, childBubbles, childIds);
                            metrics.recordSplitFailure("RECORD_REFUSED");
                            return SplitExecutionResult.failure(
                                "child " + assignedChildId + " refused entity " + entityId
                                + " (it already holds that id); split aborted and rolled back");
                        }

                        // Move in accountant (atomic under its internal lock)
                        boolean moved = accountant.moveBetweenBubbles(entityId, sourceBubbleId, assignedChildId);
                        if (!moved) {
                            // FAIL FAST: undo all in-progress moves and abort the split
                            log.error("[SPLIT-{}] moveBetweenBubbles failed for entity {} — aborting split, rolling back {} moves",
                                      correlationId, entityId, movedRecords.size());
                            assignedChild.takeRecord(entityRecord.id()); // undo bubble-side add for this entity
                            rollbackMovedRecords(correlationId, movedRecords, sourceBubble, sourceBubbleId,
                                                childBubbles, childIds);
                            drainAndRemoveChildren(correlationId, sourceBubble, sourceBubbleId, childBubbles, childIds);
                            metrics.recordSplitFailure("MOVE_FAILED");
                            return SplitExecutionResult.failure(
                                "moveBetweenBubbles failed for entity " + entityId + "; split aborted and rolled back");
                        }

                        // Take from source after accountant confirms the move
                        sourceBubble.takeRecord(entityRecord.id());
                        movedRecords.add(entityRecord);
                        inFlight = null;
                    }
                    pass = sourceBubble.getAllEntityRecords();
                }

                // Drained check: the source may be removed only when neither its store nor the accountant
                // lists an entity under it. Otherwise the entity would stay accounted under a removed bubble.
                // That happens when arrivals outrun the drain loop, or when one is registered with the
                // accountant but has not reached the store yet. Roll back and fail; the caller can retry.
                int leftInStore      = sourceBubble.entityCount();
                int leftInAccountant = accountant.entitiesInBubble(sourceBubbleId).size();
                if (leftInStore > 0 || leftInAccountant > 0) {
                    log.error("[SPLIT-{}] Source {} not drained (store={}, accountant={}) — aborting, rolling back {} moves",
                              correlationId, sourceBubbleId, leftInStore, leftInAccountant, movedRecords.size());
                    rollbackMovedRecords(correlationId, movedRecords, sourceBubble, sourceBubbleId,
                                        childBubbles, childIds);
                    drainAndRemoveChildren(correlationId, sourceBubble, sourceBubbleId, childBubbles, childIds);
                    metrics.recordSplitFailure("SOURCE_NOT_DRAINED");
                    return SplitExecutionResult.failure(
                        "Source " + sourceBubbleId + " not drained (store=" + leftInStore + ", accountant="
                        + leftInAccountant + "); split aborted and rolled back");
                }

                int entitiesRedistributed = movedRecords.size();
                if (skippedEscaped > 0) {
                    log.info("[SPLIT-{}] {} of {} entities escaped source after snapshot; skipped", correlationId,
                             skippedEscaped, recordsSeen);
                }
                if (nearestFallback > 0) {
                    log.info("[SPLIT-{}] {} entities assigned to nearest child (FP rounding/boundary)",
                             correlationId, nearestFallback);
                }

                // 6. All-empty abort: only happens when 0 entities remained in source (all escaped).
                //    After FIX 1 every still-present entity is assigned to a child, so all-empty means
                //    entitiesRedistributed == 0.  In that case ABORT: remove all 8 children, keep parent.
                //    Coverage is preserved by the surviving parent.
                if (entitiesRedistributed == 0) {
                    log.error("[SPLIT-{}] No entities redistributed (all escaped) — aborting", correlationId);
                    drainAndRemoveChildren(correlationId, sourceBubble, sourceBubbleId, childBubbles, childIds);
                    metrics.recordSplitFailure("ALL_CHILDREN_EMPTY");
                    return SplitExecutionResult.failure("No entities redistributed; all escaped before lock — split aborted");
                }

                // 7. SUCCESS PATH: record source removal and remove parent leaf from grid, still under the lock.
                //    recordBubbleRemoved is called HERE (not before the move loop) so it is NEVER
                //    recorded when the split fails (FIX 3).
                operationTracker.recordBubbleRemoved(sourceBubbleId, sourceBubble, parentKey);
                bubbleGrid.removeBubble(sourceBubbleId);
            } catch (RuntimeException failure) {
                // An exception inside the drain (a record id that is not a UUID, a store or accountant that
                // throws) would leave the children and the source in the grid with partial moves. Undo them
                // here, still under the locks, and rethrow (Luciferase-vm9ja).
                log.error("[SPLIT-{}] Split of {} threw after {} moves; rolling back and removing the children",
                          correlationId, sourceBubbleId, movedRecords.size(), failure);
                metrics.recordSplitFailure("EXCEPTION");
                try {
                    recoverAfterException(correlationId, sourceBubble, sourceBubbleId, childBubbles, childIds, movedRecords,
                                          inFlight, inFlightChild, inFlightChildId);
                } catch (RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        int entitiesRedistributed = movedRecords.size();

        // FIX 2: Keep ALL 8 children — empty children are valid leaves (migration may fill them).
        // Do NOT drop empty children on the success path.  The leaf-partition coverage invariant
        // requires that the 8 children tile the parent with no uncovered region.
        // Net result: exactly 8 children replace the parent (+7 net bubbles on success).
        var allChildIds = new ArrayList<UUID>(8);
        for (UUID childId : childIds) {
            allChildIds.add(childId);
        }

        // 8. Validate entity conservation
        var validation = accountant.validate();
        if (!validation.success()) {
            log.error("[SPLIT-{}] Entity validation failed: {}", correlationId, validation.details());
            return new SplitExecutionResult(false,
                                            "Entity validation failed: " + validation.details().get(0),
                                            allChildIds, entitiesBefore, entitiesBefore, 0, false, false);
        }

        log.info("[SPLIT-{}] Bey split successful: {} redistributed across 8 children "
                 + "(escaped={}, nearestFallback={})",
                 correlationId, entitiesRedistributed, skippedEscaped, nearestFallback);

        metrics.recordEntitiesMoved(entitiesRedistributed);
        metrics.recordSplitSuccess();

        return new SplitExecutionResult(true, "Bey split successful",
                                        allChildIds, entitiesBefore, entitiesBefore, entitiesRedistributed, false, false);
    }

    // -----------------------------------------------------------------------
    // Private helpers
    // -----------------------------------------------------------------------

    /**
     * Returns the index (0..7) of the child whose centroid is nearest to {@code pos} by
     * squared Euclidean distance.  Used as fallback when {@code contains12DOP} misses all
     * children (FP rounding / boundary escapee).
     *
     * @param children 8-element Tet array from geometricSubdivide()
     * @param pos      entity position
     * @return index in [0,7] of the nearest child
     */
    private static int nearestChildIndex(Tet[] children, Point3f pos) {
        int   bestIdx   = 0;
        float bestDist2 = Float.MAX_VALUE;
        for (int i = 0; i < 8; i++) {
            var verts = children[i].coordinates();
            float cx  = (verts[0].x + verts[1].x + verts[2].x + verts[3].x) / 4.0f;
            float cy  = (verts[0].y + verts[1].y + verts[2].y + verts[3].y) / 4.0f;
            float cz  = (verts[0].z + verts[1].z + verts[2].z + verts[3].z) / 4.0f;
            float dx  = pos.x - cx;
            float dy  = pos.y - cy;
            float dz  = pos.z - cz;
            float d2  = dx * dx + dy * dy + dz * dz;
            if (d2 < bestDist2) {
                bestDist2 = d2;
                bestIdx   = i;
            }
        }
        return bestIdx;
    }

    /** Rolls back already-moved records: reverse accountant + bubble membership. */
    private void rollbackMovedRecords(String correlationId,
                                      List<EnhancedBubble.EntityRecord> moved,
                                      EnhancedBubble sourceBubble, UUID sourceBubbleId,
                                      EnhancedBubble[] childBubbles, UUID[] childIds) {
        for (var done : moved) {
            var doneId = UUID.fromString(done.id());
            // Find which child currently holds this entity, and take its record from there
            UUID currentChild = null;
            EnhancedBubble.EntityRecord held = null;
            for (int i = 0; i < childIds.length; i++) {
                if (accountant.entitiesInBubble(childIds[i]).contains(doneId)) {
                    currentChild = childIds[i];
                    held = childBubbles[i].takeRecord(done.id());
                    break;
                }
            }
            if (currentChild == null) {
                log.error("[SPLIT-{}] Rollback: entity {} not found in any child", correlationId, doneId);
                continue;
            }
            boolean ok = accountant.moveBetweenBubbles(doneId, currentChild, sourceBubbleId);
            if (!ok) {
                log.error("[SPLIT-{}] Rollback: moveBetweenBubbles({}, {} → {}) FAILED — entity may be orphaned",
                          correlationId, doneId, currentChild, sourceBubbleId);
            }
            // The child's record is the current one; the snapshot record is the same unless the child lost it.
            var taken = held != null ? held : done;
            try {
                sourceBubble.putRecord(taken);
            } catch (IllegalStateException refused) {
                // The source holds a copy of this id already (a writer that does not take the mutation lock
                // added it again after the split moved it). The accountant now names the source, so the source's
                // copy stays whatever it is, and the taken copy is dropped; the rollback goes on with the others
                // (Luciferase-onv6v).
                DuplicateCopies.logDropped(log, "[SPLIT-" + correlationId + "] Rollback:", done.id(), sourceBubbleId,
                                           DuplicateCopies.recordOf(sourceBubble, done.id()), currentChild, taken, refused);
            }
        }
    }

    /**
     * Undoes what an exception left, under the locks the split holds (Luciferase-vm9ja): finishes or undoes the
     * record that was being moved, puts back every record already moved, and removes the children.
     */
    private void recoverAfterException(String correlationId, EnhancedBubble sourceBubble, UUID sourceBubbleId,
                                       EnhancedBubble[] childBubbles, UUID[] childIds,
                                       List<EnhancedBubble.EntityRecord> movedRecords,
                                       EnhancedBubble.EntityRecord inFlight, EnhancedBubble inFlightChild,
                                       UUID inFlightChildId) {
        if (inFlight != null) {
            // The record sits in a child and still in the source. The accountant says which move it was: if it
            // already names the child, finish the move (take the source's copy) so the rollback below reverses it
            // with the others; if it names the source, drop the child's copy.
            var inFlightId = UUID.fromString(inFlight.id());
            if (inFlightChildId.equals(accountant.getLocationOfEntity(inFlightId))) {
                sourceBubble.takeRecord(inFlight.id());
                movedRecords.add(inFlight);
            } else {
                inFlightChild.takeRecord(inFlight.id());
            }
        }
        rollbackMovedRecords(correlationId, movedRecords, sourceBubble, sourceBubbleId, childBubbles, childIds);
        drainAndRemoveChildren(correlationId, sourceBubble, sourceBubbleId, childBubbles, childIds);
    }

    /**
     * Removes the 8 children from the grid (cleanup on failure). The children are in the grid from their creation, so
     * a writer can have added an entity to one directly; such a record is moved to the source, with its accountant
     * entry, before the child goes (Luciferase-vm9ja). A child that cannot be emptied (the accountant refuses the
     * move) stays in the grid, logged at error, so the entity is not stranded in a bubble nothing can find.
     *
     * @return the number of children left in the grid
     */
    private int drainAndRemoveChildren(String correlationId, EnhancedBubble sourceBubble, UUID sourceBubbleId,
                                       EnhancedBubble[] childBubbles, UUID[] childIds) {
        int left = 0;
        for (int i = 0; i < childIds.length; i++) {
            if (childBubbles[i] != null
                && !drainAndRemoveChild(correlationId, sourceBubble, sourceBubbleId, childBubbles[i], childIds[i])) {
                left++;
            }
        }
        return left;
    }

    /** @return true if the child is out of the grid (it was empty or was emptied) */
    private boolean drainAndRemoveChild(String correlationId, EnhancedBubble sourceBubble, UUID sourceBubbleId,
                                        EnhancedBubble child, UUID childId) {
        for (var record : child.getAllEntityRecords()) {
            UUID entityId = null;
            try {
                entityId = UUID.fromString(record.id());
            } catch (IllegalArgumentException notAUuid) {
                // The accountant keys entities by UUID, so it holds nothing for this id; the record moves alone.
            }
            if (entityId != null && childId.equals(accountant.getLocationOfEntity(entityId))
                && !accountant.moveBetweenBubbles(entityId, childId, sourceBubbleId)) {
                log.error("[SPLIT-{}] Child {} holds entity {}, which arrived after the split began, and the accountant "
                          + "will not move it to source {}; the child stays in the grid", correlationId, childId,
                          record.id(), sourceBubbleId);
                continue;
            }
            var taken = child.takeRecord(record.id());
            if (taken == null) {
                continue;
            }
            try {
                sourceBubble.putRecord(taken);
            } catch (IllegalStateException refused) {
                DuplicateCopies.logDropped(log, "[SPLIT-" + correlationId + "] Drain:", record.id(), sourceBubbleId,
                                           DuplicateCopies.recordOf(sourceBubble, record.id()), childId, taken, refused);
            }
            log.warn("[SPLIT-{}] Entity {} arrived in child {} during the split; moved it to source {}", correlationId,
                     record.id(), childId, sourceBubbleId);
        }
        if (child.entityCount() > 0) {
            log.error("[SPLIT-{}] Child {} still holds {} entities; it is not removed from the grid", correlationId, childId,
                      child.entityCount());
            return false;
        }
        bubbleGrid.removeBubble(childId);
        accountant.purgeBubble(childId);   // the empty entry a failed move or a drain leaves under the child's id
        return true;
    }

    // -----------------------------------------------------------------------
    // Inner types
    // -----------------------------------------------------------------------

    /**
     * Result of a Bey-refinement split operation.
     *
     * @param success               true if split succeeded
     * @param message               description of result or error
     * @param childBubbleIds        IDs of the newly created child bubbles (empty if failed)
     * @param entitiesBefore        entity count in source before split
     * @param entitiesAfter         total entity count snapshot after split (== entitiesBefore for a conserving split)
     * @param entitiesRedistributed number of entities actually moved into child bubbles
     * @param stateRestored         true when the splitter has itself left the grid and the accountant as it found
     *                              them (success is always false then): the failure happened before any change, or
     *                              the splitter rolled back every change it made. A caller that keeps its own
     *                              pre-operation snapshot must then not replay it: entities that other writers moved
     *                              after the snapshot would be reverted in the accountant but not in the stores.
     *                              False on success, and on the failure after the source was removed, which leaves
     *                              the grid changed and needs the caller's rollback.
     * @param refused               true only for a clearance refusal: the split was declined before anything
     *                              was read or changed, so there is nothing to roll back and a caller can
     *                              return the result as it is
     */
    public record SplitExecutionResult(
        boolean success,
        String message,
        List<UUID> childBubbleIds,
        int entitiesBefore,
        int entitiesAfter,
        int entitiesRedistributed,
        boolean stateRestored,
        boolean refused
    ) {
        /** Failure that changed nothing, or that the splitter rolled back completely. */
        static SplitExecutionResult failure(String reason) {
            return new SplitExecutionResult(false, reason, List.of(), 0, 0, 0, true, false);
        }

        /** The clearance refusal: nothing was read or changed. */
        static SplitExecutionResult refusal(String reason) {
            return new SplitExecutionResult(false, reason, List.of(), 0, 0, 0, true, true);
        }
    }
}
