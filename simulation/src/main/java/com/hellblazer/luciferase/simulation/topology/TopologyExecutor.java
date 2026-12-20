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

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityValidationResult;
import com.hellblazer.luciferase.simulation.topology.events.*;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Orchestrates topology change execution with snapshot/rollback capability.
 * <p>
 * Coordinates split, merge, and move operations with:
 * <ul>
 *   <li><b>Sequential execution</b>: One topology change at a time (lock-based)</li>
 *   <li><b>Snapshot/rollback</b>: Captures state before operation, restores on failure</li>
 *   <li><b>Retention</b>: validates entity conservation pre/post operation. A successful operation keeps every
 *       entity. A failed operation's rollback restores every record it can; a record it cannot put back is logged in
 *       full at error, declared lost, its accountant entry removed, and listed in
 *       {@link TopologyExecutionResult#lostEntities()} (Luciferase-fy4fu)</li>
 *   <li><b>No proposal validation here</b>: {@code proposal.validate()} is called by
 *       {@code TopologyConsensusCoordinator}, not by this class; a caller that bypasses consensus
 *       bypasses validation</li>
 * </ul>
 * <p>
 * <b>Execution Flow</b>:
 * <ol>
 *   <li>Acquire lock (prevents concurrent topology changes)</li>
 *   <li>Take entity distribution snapshot</li>
 *   <li>Delegate to BubbleSplitter/Merger/Mover (tracks operations)</li>
 *   <li>Validate entity conservation (totalAfter == totalBefore, less the records declared lost and the duplicate
 *       ids a merge resolved)</li>
 *   <li>On failure: Rollback tracked operations in reverse order</li>
 *   <li>Release lock</li>
 * </ol>
 * <p>
 * <b>Snapshot/Rollback Strategy</b>:
 * <ul>
 *   <li>Snapshot: Capture entity-to-bubble mapping before operation</li>
 *   <li>Operation Tracking: Record grid structural changes (add/remove bubble)</li>
 *   <li>Rollback: Undo operations in reverse order to restore grid structure</li>
 *   <li>Entity records and their accountant entries are moved back to the bubbles of the snapshot. What is not
 *       reversed: a record that cannot be put back (declared lost), and a move that another writer made after the
 *       snapshot (the splitter and merger undo their own moves under their locks, and the executor does not replay
 *       the snapshot over a splitter that restored itself)</li>
 * </ul>
 * <p>
 * <b>Lock-Based Serialization</b>:
 * <ul>
 *   <li>ReentrantLock ensures sequential execution</li>
 *   <li>Simpler than conflict resolution for concurrent changes</li>
 *   <li>Consensus voting parallelizes, execution serializes</li>
 * </ul>
 * <p>
 * <b>Operations (RDR-018).</b> {@link SplitProposal} runs the Bey-refinement splitter: the source
 * leaf is replaced by its 8 children, each entity goes to the child whose tet contains it. The
 * arbitrary two-bubble {@link MergeProposal} is rejected permanently inside
 * {@link BubbleMerger#execute} (AC-4: removing one of two arbitrary bubbles leaves its region
 * untiled); the coverage-preserving merge is {@link CollapseProposal}, the inverse-Bey collapse of
 * a complete sibling set. Move is not yet implemented and returns a failure.
 * <p>
 * <b>Partition grids only (Luciferase-czarw).</b> A {@link SplitProposal} on a grid that is not a partition grid
 * ({@link TetreeBubbleGrid#getBaseLevel()} is not above 0, as after {@code createBubbles(int, byte, long)}) fails with
 * reason {@code NOT_PARTITION_GRID} before anything changes: the router's invariants (RDR-018) are stated for a grid with a
 * base level. Build the grid with {@code createBubbles(int, WorldBounds, long)} or {@code createOneCubeBubbles}.
 * <p>
 * <b>Clearance (RDR-024 step 4).</b> The splitter refuses a {@link SplitProposal} whose children would have a
 * clearance at or below R_max (fixed at construction). The check is in {@link BubbleSplitter#execute}, the
 * one place a split runs, so it covers this executor and a splitter used directly. A refusal changes nothing
 * and is counted in {@link TopologyMetrics#splitsRefusedByClearance()}.
 * <p>
 * Phase 9C: Topology Reorganization & Execution
 *
 * @author hal.hildebrand
 */
public class TopologyExecutor implements OperationTracker {

    private static final Logger log = LoggerFactory.getLogger(TopologyExecutor.class);

    private final BubbleSplitter splitter;
    private final BubbleMerger merger;
    private final BubbleMover mover;
    private final EntityAccountant accountant;
    private final TetreeBubbleGrid bubbleGrid;
    private final TopologyMetrics metrics;
    private final Lock executionLock;
    private final Set<TopologyEventListener> listeners = ConcurrentHashMap.newKeySet();

    // Pluggable clock for deterministic testing - defaults to system time
    private volatile Clock clock = Clock.system();

    // Pluggable UUID supplier for deterministic event IDs - defaults to random UUIDs
    private volatile Supplier<UUID> uuidSupplier = UUID::randomUUID;

    // Thread-local operation history for tracking grid changes during execution
    // Using ThreadLocal since executionLock ensures single-threaded execution
    private final ThreadLocal<List<GridOperation>> operationHistory = ThreadLocal.withInitial(ArrayList::new);

    // The entities this execution declared lost (Luciferase-fy4fu); written under executionLock, cleared at its start
    private final Set<UUID> lostEntities = new LinkedHashSet<>();

    /**
     * Creates a topology executor with no sensing-radius limit: R_max is 0 (no behaviour senses), so no split
     * is refused for clearance. A production construction passes its run's R_max through
     * {@link #TopologyExecutor(TetreeBubbleGrid, EntityAccountant, TopologyMetrics, float)}; this constructor refuses
     * nothing, whatever the behaviours sense.
     *
     * @param bubbleGrid the bubble grid
     * @param accountant the entity accountant for atomic transfers
     * @param metrics    the metrics tracker for operational monitoring
     * @throws NullPointerException if any parameter is null
     */
    public TopologyExecutor(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, TopologyMetrics metrics) {
        this(bubbleGrid, accountant, metrics, 0f);
    }

    /**
     * Creates a topology executor that refuses a split whose children would have a clearance at or below
     * {@code maxSensingRadius} (RDR-024 step 4). The limit is fixed for the life of the executor. A non-zero
     * limit is checked against the grid now, so an executor is never built over a grid whose smallest leaf
     * already violates the bound.
     *
     * @param bubbleGrid       the bubble grid
     * @param accountant       the entity accountant for atomic transfers
     * @param metrics          the metrics tracker for operational monitoring
     * @param maxSensingRadius R_max, zero or positive; 0 means no behaviour senses, so no split is refused
     * @throws NullPointerException     if any reference parameter is null
     * @throws IllegalArgumentException if {@code maxSensingRadius} is NaN or negative, or is not below the
     *                                  clearance of the grid's smallest leaf (the message names both numbers)
     */
    public TopologyExecutor(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, TopologyMetrics metrics,
                            float maxSensingRadius) {
        this(bubbleGrid, accountant, metrics, maxSensingRadius, null);
    }

    /**
     * As {@link #TopologyExecutor(TetreeBubbleGrid, EntityAccountant, TopologyMetrics, float)}, with the merger
     * built by {@code mergerFactory} from this executor as its operation tracker; {@code null} builds the default
     * {@link BubbleMerger}. A test seam: the public merge entry is fenced, so a test that needs the executor to run
     * the merge mechanism passes a merger whose {@code execute} calls {@code executeMerge}.
     */
    TopologyExecutor(TetreeBubbleGrid bubbleGrid, EntityAccountant accountant, TopologyMetrics metrics,
                     float maxSensingRadius, java.util.function.Function<TopologyExecutor, BubbleMerger> mergerFactory) {
        this.bubbleGrid = java.util.Objects.requireNonNull(bubbleGrid, "bubbleGrid must not be null");
        this.accountant = java.util.Objects.requireNonNull(accountant, "accountant must not be null");
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics must not be null");
        if (!(maxSensingRadius >= 0f)) {
            throw new IllegalArgumentException("maxSensingRadius must be zero or positive, got " + maxSensingRadius);
        }
        if (maxSensingRadius > 0f) {
            Clearance.require(bubbleGrid, maxSensingRadius);
        }

        this.splitter = new BubbleSplitter(bubbleGrid, accountant, this, metrics, maxSensingRadius);
        this.merger = mergerFactory == null ? new BubbleMerger(bubbleGrid, accountant, this, metrics)
                                            : mergerFactory.apply(this);
        this.mover = new BubbleMover(bubbleGrid, accountant, metrics);
        this.executionLock = new ReentrantLock();
    }

    /**
     * Get the metrics tracker for this executor.
     *
     * @return topology metrics
     */
    public TopologyMetrics getMetrics() {
        return metrics;
    }

    /** R_max, fixed at construction; 0 when none was given (no split is refused for clearance). */
    public float maxSensingRadius() {
        return splitter.maxSensingRadius();
    }

    /**
     * Sets the clock to use for event timestamps.
     * <p>
     * For deterministic testing, inject a {@link com.hellblazer.luciferase.common.time.TestClock}
     * to control time progression.
     *
     * @param clock the clock to use (must not be null)
     * @throws NullPointerException if clock is null
     */
    public void setClock(Clock clock) {
        this.clock = java.util.Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Sets the UUID supplier to use for generating event IDs.
     * <p>
     * For deterministic testing, inject a {@link com.hellblazer.luciferase.simulation.distributed.integration.SeededUuidSupplier}
     * to ensure reproducible event ID generation.
     *
     * @param uuidSupplier the UUID supplier to use (must not be null)
     * @throws NullPointerException if uuidSupplier is null
     */
    public void setUuidSupplier(Supplier<UUID> uuidSupplier) {
        this.uuidSupplier = java.util.Objects.requireNonNull(uuidSupplier, "uuidSupplier must not be null");
    }

    /**
     * Add a topology event listener.
     *
     * @param listener the listener to add
     */
    public void addListener(TopologyEventListener listener) {
        listeners.add(listener);
    }

    /**
     * Remove a topology event listener.
     *
     * @param listener the listener to remove
     */
    public void removeListener(TopologyEventListener listener) {
        listeners.remove(listener);
    }

    /**
     * Fire a topology event to all registered listeners.
     *
     * @param event the event to fire
     */
    private void fireEvent(TopologyEvent event) {
        for (var listener : listeners) {
            try {
                listener.onTopologyEvent(event);
            } catch (Exception e) {
                log.warn("Topology event listener threw exception: {}", e.getMessage(), e);
            }
        }
    }

    @Override
    public void recordBubbleAdded(UUID bubbleId) {
        operationHistory.get().add(new BubbleAdded(bubbleId));
        log.debug("Recorded operation: Added bubble {}", bubbleId);
    }

    @Override
    public void recordBubbleRemoved(UUID bubbleId, EnhancedBubble bubbleSnapshot, TetreeKey<?> key) {
        operationHistory.get().add(new BubbleRemoved(bubbleId, bubbleSnapshot, key));
        log.debug("Recorded operation: Removed bubble {} at key {}", bubbleId, key);
    }

    /**
     * Executes a topology change proposal with snapshot/rollback.
     * <p>
     * Delegates to the split/merge/move executor by proposal type, validates conservation, rolls
     * back on failure, and fires the deferred event. Guarantees sequential execution. A successful operation
     * retains every entity; a failed one retains every entity except a record its rollback could not put back,
     * which is declared lost and listed in {@link TopologyExecutionResult#lostEntities()}.
     * <p>
     * A {@link SplitProposal} runs the Bey-refinement splitter (RDR-018 AC-2.5): each entity goes
     * to the first child whose tet contains it, or to the nearest child when none does, and the
     * proposal's {@code SplitPlane} is not used. A
     * {@link MergeProposal} (arbitrary two-bubble merge) is rejected by {@link BubbleMerger#execute}
     * (RDR-018 AC-4); the coverage-preserving merge is a {@link CollapseProposal}. Move returns its
     * not-yet-implemented failure.
     *
     * @param proposal the topology change proposal
     * @return execution result with success status and details
     * @throws NullPointerException if proposal is null
     */
    public TopologyExecutionResult execute(TopologyProposal proposal) {
        java.util.Objects.requireNonNull(proposal, "proposal must not be null");

        executionLock.lock();
        try {
            // Clear operation history from any previous execution
            operationHistory.get().clear();
            lostEntities.clear();

            log.info("Executing topology change: type={}, proposalId={}",
                    proposal.getClass().getSimpleName(), proposal.proposalId());

            // Take snapshot of entity distribution
            var snapshot = takeSnapshot();
            // Entities whose record a rollback could not move back (Luciferase-onv6v); surfaced in the result.
            var unrestored = new LinkedHashSet<UUID>();
            int totalBefore = snapshot.values().stream().mapToInt(Set::size).sum();
            log.debug("Snapshot captured: {} entities across {} bubbles",
                     totalBefore, snapshot.size());

            // Execute based on proposal type.
            //
            // Metrics ownership (Luciferase-0frcy.42/.45): operation-level split metrics
            // (recordSplitSuccess/recordSplitFailure) are recorded by BubbleSplitter, the
            // owner of the split's categorized failure reasons. The executor must NOT record
            // them again or every split counter doubles. Merge/move success/failure are NOT
            // recorded by their executors, so the executor records those.
            //
            // Event ordering (Luciferase-0frcy.47): events are NOT fired inside this switch.
            // We compute a deferred event factory and fire it only AFTER the post-operation
            // conservation/validation checks decide the final committed/rolled-back outcome.
            // Firing here would broadcast success=true to listeners before a possible rollback,
            // leaving downstream consumers diverged from the actual grid state.
            boolean success;
            // Duplicate ids a successful merge resolved: held once afterwards, so the accountant total falls by one each.
            int resolvedDuplicates = 0;
            String message;
            // Factory takes the FINAL success flag (post-validation) and produces the event.
            java.util.function.Function<Boolean, TopologyEvent> eventFactory;

            switch (proposal) {
                case SplitProposal split -> {
                    BubbleSplitter.SplitExecutionResult result;
                    try {
                        result = splitter.execute(split);
                    } catch (RuntimeException thrown) {
                        // The splitter undoes its own changes under its locks before it rethrows (Luciferase-vm9ja), so
                        // there is no snapshot to replay. It reports what it could not undo as suppressed exceptions,
                        // and a child that still holds records stays in the grid: those entities are listed here.
                        // An exception after the lock body (the post-check) never reaches this catch: the splitter
                        // returns it as a failure with stateRestored false, and the rollback below runs.
                        noteLost(LostRecords.idsIn(thrown), unrestored);   // records its own undo declared lost
                        // If the source could not be put back, the children hold the records and are the tiling:
                        // sweeping them would declare every record lost.
                        boolean sourceBack = bubbleGrid.getBubbleById(split.sourceBubble()) != null;
                        var stranded = sourceBack ? sweepAddedBubbles(operationHistory.get()) : List.<UUID>of();
                        unrestored.addAll(stranded);
                        boolean undone = thrown.getSuppressed().length == 0 && stranded.isEmpty();
                        if (!sourceBack) {
                            log.error("Split of bubble {} threw and the source could not be put back in the grid; the "
                                      + "children hold the records and stay as the tiling ({} suppressed failure(s))",
                                      split.sourceBubble(), thrown.getSuppressed().length, thrown);
                        } else if (undone) {
                            log.error("Split of bubble {} threw; the splitter rolled itself back", split.sourceBubble(),
                                      thrown);
                        } else {
                            log.error("Split of bubble {} threw and its undo failed ({} suppressed failure(s)); {} "
                                      + "entit{} not restored, declared lost where a bubble held the record: {}",
                                      split.sourceBubble(), thrown.getSuppressed().length, unrestored.size(),
                                      unrestored.size() == 1 ? "y" : "ies", unrestored, thrown);
                        }
                        fireEvent(new SplitEvent(uuidSupplier.get(), clock.currentTimeMillis(), split.sourceBubble(),
                                                 List.of(), 0, false));
                        return newResult(false,
                                                           withUnrestored("Split threw " + thrown
                                                                          + (undone ? "" : "; the splitter's undo failed ("
                                                                                            + thrown.getSuppressed().length
                                                                                            + " suppressed)")
                                                                          + (sourceBack ? "" : "; the source could not be "
                                                                             + "put back, so the children stay as the tiling"),
                                                                          unrestored),
                                                           totalBefore, getTotalEntityCount(), List.copyOf(unrestored));
                    }
                    if (result.refused()) {
                        // Declined before anything was read or changed: no rollback, no snapshot replay.
                        fireEvent(new SplitEvent(uuidSupplier.get(), clock.currentTimeMillis(), split.sourceBubble(),
                                                 result.childBubbleIds(), 0, false));
                        return newResult(false, result.message(), totalBefore, totalBefore,
                                                           List.of());
                    }
                    success = result.success();
                    message = result.message();
                    if (!success) {
                        // A splitter that restored its own changes (every failure before the source was
                        // removed) leaves the accountant and the stores in step. Replaying our snapshot
                        // on top would move the accountant entry of every entity that another writer
                        // moved after the snapshot back to its old bubble, while its store entry stays
                        // put (Luciferase-uxgbi). So the structural undo still runs, the entity restore
                        // does not. A failure after the source was removed leaves the grid changed and
                        // takes the full rollback.
                        noteLost(result.lostEntities(), unrestored);   // records its own undo declared lost
                        unrestored.addAll(rollback(snapshot, "Split failed: " + message, !result.stateRestored()));
                    }
                    // entitiesRedistributed is the actual relocation count, not
                    // (after - before): a conserving split has after == before, so that
                    // difference is always zero (Luciferase-0frcy.46).
                    int entitiesMoved = result.entitiesRedistributed();
                    var childBubbleIds = result.childBubbleIds();
                    eventFactory = committed -> new SplitEvent(
                        uuidSupplier.get(),
                        clock.currentTimeMillis(),
                        split.sourceBubble(),
                        childBubbleIds,
                        entitiesMoved,
                        committed
                    );
                }
                case MergeProposal merge -> {
                    var result = merger.execute(merge);
                    success = result.success();
                    message = result.message();
                    if (success) {
                        // A duplicate id the merge resolved is held once afterwards, so the accountant total falls by one
                        // for each; the count check below expects that.
                        resolvedDuplicates = result.duplicatesFound();
                        metrics.recordMergeSuccess();
                    } else {
                        // RDR-018 AC-4 interim: BubbleMerger.execute() hard-fences every arbitrary
                        // two-bubble merge fail-loud WITHOUT mutating state. On that path this
                        // rollback is a benign no-op (empty operationHistory, unchanged
                        // distribution) and rollback() will emit "No grid operations to rollback"
                        // at WARN — that log line is EXPECTED for a fenced merge, not an error.
                        // Stage-2 observability (separating fence-rejection from attempt-failure in
                        // the event/metric schema) is tracked as an explicit boundary, see
                        // Luciferase-xtyki / RDR-018 AC-2.5.
                        metrics.recordMergeFailure();
                        unrestored.addAll(rollback(snapshot, "Merge failed: " + message));
                    }
                    // Use the merger's actual relocation count, not (after - before)
                    // (Luciferase-0frcy.46).
                    int entitiesMoved = result.entitiesMoved();
                    eventFactory = committed -> new MergeEvent(
                        uuidSupplier.get(),
                        clock.currentTimeMillis(),
                        merge.bubble1(),
                        merge.bubble2(),
                        entitiesMoved,
                        committed
                    );
                }
                case CollapseProposal collapse -> {
                    // RDR-018 AC-3 prerequisite: coverage-preserving inverse-Bey sibling-collapse.
                    // Unlike MergeProposal (hard-fenced in BubbleMerger.execute — F4 coverage hole),
                    // a sibling collapse preserves coverage by construction (8 children whose union is
                    // their parent → re-registered parent), so it is NOT fenced and runs the real
                    // mechanism here.
                    CollapseExecutionResult result;
                    try {
                        result = merger.executeCollapse(collapse);
                    } catch (RuntimeException thrown) {
                        // The merger restores what it changed, under its locks, before it rethrows (Luciferase-fy4fu
                        // F1), as the splitter does. What it could not restore is listed.
                        noteLost(LostRecords.idsIn(thrown), unrestored);   // records its own undo declared lost
                        var stranded = sweepAddedBubbles(operationHistory.get());
                        unrestored.addAll(stranded);
                        if (thrown.getSuppressed().length == 0 && unrestored.isEmpty()) {
                            log.error("Collapse anchored at {} threw; the merger rolled itself back", collapse.anchorChild(),
                                      thrown);
                        } else {
                            log.error("Collapse anchored at {} threw and its undo failed ({} suppressed failure(s)); {} "
                                      + "entit{} not restored, declared lost where a bubble held the record: {}",
                                      collapse.anchorChild(), thrown.getSuppressed().length, unrestored.size(),
                                      unrestored.size() == 1 ? "y" : "ies", unrestored, thrown);
                        }
                        // the merger has counted the failure
                        fireEvent(new CollapseEvent(uuidSupplier.get(), clock.currentTimeMillis(),
                                                    null, List.of(), 0, false));
                        return newResult(false,
                                                           withUnrestored("Collapse threw " + thrown
                                                                          + (thrown.getSuppressed().length == 0 ? ""
                                                                             : "; its undo failed ("
                                                                               + thrown.getSuppressed().length
                                                                               + " suppressed)"), unrestored),
                                                           totalBefore, getTotalEntityCount(), List.copyOf(unrestored));
                    }
                    success = result.success();
                    message = result.message();
                    if (success) {
                        metrics.recordMergeSuccess();
                    } else {
                        metrics.recordMergeFailure();
                        noteLost(result.lostEntities(), unrestored);   // records its own undo declared lost
                        unrestored.addAll(rollback(snapshot, "Collapse failed: " + message));
                    }
                    int entitiesMoved = result.entitiesMoved();
                    var parentId = result.parentBubbleId();
                    var childBubbleIds = result.childBubbleIds();
                    eventFactory = committed -> new CollapseEvent(
                        uuidSupplier.get(),
                        clock.currentTimeMillis(),
                        parentId,
                        childBubbleIds,
                        entitiesMoved,
                        committed
                    );
                }
                case MoveProposal move -> {
                    var result = mover.execute(move);
                    success = result.success();
                    message = result.message();
                    if (success) {
                        metrics.recordMoveSuccess();
                    } else {
                        metrics.recordMoveFailure();
                        unrestored.addAll(rollback(snapshot, "Move failed: " + message));
                    }
                    // Capture the centroid defensively: on a failed move the source bubble may
                    // be absent (getBubbleById returns null) or have no bounds (Luciferase-0frcy.48).
                    var bubble = bubbleGrid.getBubbleById(move.sourceBubble());
                    float cx = 0f, cy = 0f, cz = 0f;
                    UUID eventBubbleId = move.sourceBubble();
                    if (bubble != null && bubble.bounds() != null) {
                        var centroid = bubble.bounds().centroid();
                        cx = (float) centroid.getX();
                        cy = (float) centroid.getY();
                        cz = (float) centroid.getZ();
                        eventBubbleId = bubble.id();
                    }
                    final float fcx = cx, fcy = cy, fcz = cz;
                    final UUID fBubbleId = eventBubbleId;
                    // Note: We don't have the old centroid, so using current for both (visualization will handle)
                    eventFactory = committed -> new MoveEvent(
                        uuidSupplier.get(),
                        clock.currentTimeMillis(),
                        fBubbleId,
                        fcx, fcy, fcz,
                        fcx, fcy, fcz,
                        committed
                    );
                }
                default -> throw new IllegalStateException("Unknown proposal type: " + proposal.getClass());
            }

            // Validate entity conservation. If validation fails we roll back and fire the event
            // with success=false so listeners observe the actual (reverted) outcome.
            var validation = accountant.validate();
            if (!validation.success()) {
                unrestored.addAll(rollback(snapshot, "Entity validation failed: " + validation.details()));
                fireEvent(eventFactory.apply(false));
                return newResult(false,
                                                  withUnrestored("Entity validation failed: " + validation.details().get(0),
                                                                 unrestored),
                                                  totalBefore, getTotalEntityCount(), List.copyOf(unrestored));
            }

            int totalAfter = getTotalEntityCount();
            // An entity declared lost is gone from the accountant on purpose; one that was not in the snapshot (an
            // arrival in a child) does not change the expected total. A duplicate id the merge resolved is held once.
            int expected = totalBefore - resolvedDuplicates - (int) lostEntities.stream()
                                                          .filter(id -> snapshot.values().stream().anyMatch(set -> set.contains(id)))
                                                          .count();
            if (totalAfter != expected) {
                unrestored.addAll(rollback(snapshot, "Entity count mismatch: before=" + totalBefore + ", after=" + totalAfter
                                                     + ", expected=" + expected));
                fireEvent(eventFactory.apply(false));
                return newResult(false,
                                                  withUnrestored("Entity count mismatch: before=" + totalBefore
                                                                 + ", after=" + totalAfter, unrestored),
                                                  totalBefore, totalAfter, List.copyOf(unrestored));
            }

            // Conservation holds and no rollback occurred: the operation outcome is now committed.
            // Fire the event with the operation's own success flag (Luciferase-0frcy.47).
            fireEvent(eventFactory.apply(success));

            if (success) {
                log.info("Topology change successful: {} entities retained", totalAfter);
            } else {
                log.warn("Topology change failed and rolled back: {}; {} entities retained", message, totalAfter);
            }
            return newResult(success, withUnrestored(message, unrestored), totalBefore, totalAfter,
                                               List.copyOf(unrestored));

        } finally {
            // Luciferase-zwyf2: drop the thread-local operation history so the list (and the
            // GridOperation snapshots it holds) is not retained on the calling thread after the
            // execution completes — important when execute() runs on a pooled thread.
            operationHistory.remove();
            executionLock.unlock();
        }
    }

    /**
     * Takes a snapshot of current entity distribution.
     * <p>
     * Captures entity-to-bubble mapping for rollback.
     *
     * @return map of bubble ID to set of entity IDs
     */
    private Map<UUID, Set<UUID>> takeSnapshot() {
        var snapshot = new HashMap<UUID, Set<UUID>>();
        var distribution = accountant.getDistribution();

        for (var bubbleId : distribution.keySet()) {
            snapshot.put(bubbleId, accountant.entitiesInBubble(bubbleId));
        }

        return snapshot;
    }

    /**
     * Rolls back to a previous snapshot on failure.
     * <p>
     * Performs two complementary restores:
     * <ol>
     *   <li><b>Grid structure</b>: Undoes all tracked {@link GridOperation}s in LIFO order
     *       (BubbleAdded → remove bubble, BubbleRemoved → re-add bubble). Grid undo runs
     *       first so that snapshot bubble IDs (e.g. bubble2 removed by a merge) are live
     *       again before any entity move targets them.</li>
     *   <li><b>Entity distribution</b>: Iterates the snapshot and, for every entity whose
     *       current accountant location differs from its snapshot location, issues a
     *       {@code moveBetweenBubbles} call. This is general: it covers splits (entity on
     *       transient newBubble → restored to sourceBubble), merges (entity moved from
     *       bubble2 to bubble1 → restored to bubble2 after grid undo re-adds bubble2), and
     *       any future operation. After entity moves, any bubble that is still absent from
     *       the snapshot is purged.</li>
     * </ol>
     *
     * @param snapshot the pre-operation entity distribution (bubble → entity-set)
     * @param reason   human-readable reason for the rollback
     * @return the entities whose record could not be moved back with the accountant entry (see
     *         {@link #moveRecord}); empty when every record went back
     */
    private List<UUID> rollback(Map<UUID, Set<UUID>> snapshot, String reason) {
        return rollback(snapshot, reason, true);
    }

    /** The message, with the entities a rollback could not restore appended when there are any. */
    private String withUnrestored(String message, Set<UUID> unrestored) {
        if (unrestored.isEmpty()) {
            return message;
        }
        return message + "; rollback could not move back the record of "
               + unrestored.size() + " entit" + (unrestored.size() == 1 ? "y" : "ies") + ": " + unrestored
               + (lostEntities.isEmpty() ? "" : "; declared lost (record and accountant entry removed): " + lostEntities);
    }

    /** Builds a result with the entities this execution declared lost. */
    private TopologyExecutionResult newResult(boolean success, String message, int before, int after,
                                              List<UUID> unrestored) {
        return new TopologyExecutionResult(success, message, before, after, unrestored, List.copyOf(lostEntities));
    }

    /**
     * @param restoreEntities false skips Step 2 (the entity restore) for an operation that has already
     *                        put the accountant back itself; grid undo and the purge of empty transient
     *                        bubbles still run
     */
    private List<UUID> rollback(Map<UUID, Set<UUID>> snapshot, String reason, boolean restoreEntities) {
        log.warn("ROLLBACK TRIGGERED: {}", reason);
        log.warn("Snapshot state: {} bubbles with {} total entities",
                snapshot.size(),
                snapshot.values().stream().mapToInt(Set::size).sum());

        // The bubbles that hold entity records, by id, taken BEFORE the grid undo: it removes the transient
        // bubbles (a split's children, a collapse's parent) from the grid, and Step 2 must still reach their
        // records to move them back with the accountant entries.
        var holders = restoreEntities ? bubblesHoldingRecords(operationHistory.get()) : Map.<UUID, EnhancedBubble>of();

        var unrestored = new LinkedHashSet<UUID>();

        // --- Step 1: undo grid structural changes (LIFO) ---
        // Must run BEFORE entity restore so that snapshot bubble IDs removed by the
        // operation (e.g. bubble2 in a merge) are present in the grid when entity
        // moveBetweenBubbles targets them.
        var operations = operationHistory.get();
        if (operations.isEmpty()) {
            log.warn("No grid operations to rollback - operation may have failed early");
        } else {
            log.warn("Rolling back {} grid operations in reverse order", operations.size());
            for (int i = operations.size() - 1; i >= 0; i--) {
                var operation = operations.get(i);
                try {
                    log.debug("Undoing operation {}/{}: {}",
                             operations.size() - i, operations.size(), operation.description());
                    operation.undo(bubbleGrid);
                } catch (Exception e) {
                    log.error("Failed to undo operation '{}': {}",
                             operation.description(), e.getMessage(), e);
                    // Continue with remaining rollback operations despite failure
                }
            }
            log.warn("Grid structure restored ({} operations undone)", operations.size());
        }

        // --- Step 2: restore accountant entity distribution to match snapshot ---
        //
        // For every entity in the snapshot, if its current accountant location differs
        // from the snapshot location, move it back.  This is O(all snapshot entities)
        // and handles both:
        //   - SPLIT: entities on the transient newBubble → moved back to sourceBubble
        //   - MERGE: entities moved from bubble2 to bubble1 → moved back to bubble2
        //     (bubble2 was re-added by grid undo in Step 1 above)
        int restored = 0;
        int failed = 0;

        var toRestore = restoreEntities ? snapshot : Map.<UUID, Set<UUID>>of();
        for (var entry : toRestore.entrySet()) {
            var snapBubble = entry.getKey();
            for (var entityId : entry.getValue()) {
                if (lostEntities.contains(entityId)) {
                    continue;   // the splitter or merger declared its record lost, and removed the accountant entry
                }
                var current = accountant.getLocationOfEntity(entityId);
                if (current == null) {
                    log.error("ROLLBACK: entity {} has no bubble assignment — cannot restore (potential orphan)",
                             entityId);
                    failed++;
                    unrestored.add(entityId);   // the accountant holds nothing for it: the totals can differ
                    continue;
                }
                if (!current.equals(snapBubble)) {
                    boolean moved = accountant.moveBetweenBubbles(entityId, current, snapBubble);
                    if (moved) {
                        // Count the entity restored only once its record has moved too.
                        var outcome = moveRecord(entityId, current, holders.get(current), snapBubble, holders.get(snapBubble));
                        if (outcome.moved) {
                            restored++;
                        } else {
                            failed++;
                            if (outcome.reported) {
                                unrestored.add(entityId);
                            }
                            if (outcome == RecordMove.REFUSED) {
                                // The record is in the bubble it came from (Luciferase-fy4fu): the accountant
                                // entry follows it, so the accountant names the bubble that holds the record. If that
                                // bubble was added by the failed operation (a split child, a collapse parent), the
                                // sweep below declares the record lost and removes the bubble, so the entry does not
                                // outlive it. If it is a bubble of the restored grid, the record stays there and the
                                // entity is listed as unrestored only.
                                if (!accountant.moveBetweenBubbles(entityId, snapBubble, current)) {
                                    log.error("ROLLBACK: the record of entity {} is in bubble {} but the accountant would not "
                                              + "move its entry back from bubble {}", entityId, current, snapBubble);
                                }
                            } else if (outcome == RecordMove.LOST) {
                                // No bubble holds the record (already logged in full): the accountant entry goes too,
                                // so it does not name an entity that exists nowhere.
                                accountant.unregister(snapBubble, entityId);
                                lostEntities.add(entityId);
                            }
                        }
                    } else {
                        log.error("ROLLBACK: moveBetweenBubbles({}, {} → {}) failed — entity may be orphaned",
                                 entityId, current, snapBubble);
                        failed++;
                    }
                }
            }
        }

        // Sweep the bubbles this operation added: one the grid undo skipped because it held records is removed now
        // if Step 2 emptied it. One that still holds records holds records the rollback could not put back (a
        // destination that refused, a split source whose put threw): they are declared lost and the bubble is removed,
        // so that the grid ends as a clean partition (Luciferase-fy4fu).
        unrestored.addAll(sweepAddedBubbles(operations));

        // Purge any bubbles that are still present in the accountant but were not in
        // the snapshot (transient bubbles that should no longer exist after rollback).
        for (var bubbleId : new HashSet<>(accountant.getDistribution().keySet())) {
            if (!snapshot.containsKey(bubbleId)) {
                accountant.purgeBubble(bubbleId);
            }
        }

        log.warn("Accountant distribution restored: {} entities moved back to snapshot bubbles, {} failed",
                restored, failed);
        if (!unrestored.isEmpty()) {
            log.error("ROLLBACK: {} entit{} not restored, each logged above: a record the destination refused (declared "
                      + "lost if a bubble the operation added still held it), a duplicate at the destination (the "
                      + "destination's copy stays), a record no bubble would take (declared lost), or a failed move: {}",
                      unrestored.size(), unrestored.size() == 1 ? "y" : "ies", unrestored);
        }
        return List.copyOf(unrestored);
    }

    /** Lists entities a splitter or merger declared lost as unrestored and lost. */
    private void noteLost(Collection<UUID> ids, Set<UUID> unrestored) {
        lostEntities.addAll(ids);
        unrestored.addAll(ids);
    }

    /**
     * Removes the bubbles this operation added from the grid. An empty one just goes. One that still holds records
     * holds records the undo could not put back (the destination refused them, or the splitter's own put-back threw).
     * Its entities are declared LOST (Luciferase-fy4fu): each record is logged in full at error, its accountant entry
     * is removed, and the bubble is removed from the grid and the accountant, so that no id points at an unregistered
     * bubble and the grid is the restored source with no child of it.
     * <p>
     * Each bubble is swept under its mutation lock (a writer that follows the protocol and has added to it waits, and
     * its record is then swept too, not lost unlogged). The accountant entry is removed only when it names the swept
     * bubble or when no other bubble in the grid holds the record: if another bubble holds a copy and the accountant
     * names that one, the swept copy is a duplicate, dropped and logged with both records, and the entry stays. The
     * entity is listed as unrestored either way, and as lost only when no bubble holds it afterwards.
     *
     * @return the entities listed as unrestored by the sweep (lost ones and dropped duplicates)
     */
    private List<UUID> sweepAddedBubbles(List<GridOperation> operations) {
        var unrestoredByTheSweep = new LinkedHashSet<UUID>();
        for (var operation : operations) {
            if (!(operation instanceof BubbleAdded added)) {
                continue;
            }
            var bubble = bubbleGrid.getBubbleById(added.bubbleId());
            if (bubble == null) {
                continue;
            }
            try (var ignored = MutationLocks.lock(bubble)) {
                for (var record : bubble.getAllEntityRecords()) {
                    UUID id;
                    try {
                        id = UUID.fromString(record.id());
                    } catch (IllegalArgumentException notAUuid) {
                        log.error("ROLLBACK: the record of entity {} is declared LOST: bubble {} (added by the failed "
                                  + "operation) still holds it and its id is not a UUID, so the accountant holds nothing "
                                  + "for it; record={}", record.id(), bubble.id(), record);
                        continue;
                    }
                    unrestoredByTheSweep.add(id);
                    var location = accountant.getLocationOfEntity(id);
                    var other = location == null || location.equals(bubble.id()) ? null : otherHolder(bubble, record.id());
                    if (other != null) {
                        DuplicateCopies.logDropped(log, "ROLLBACK:", record.id(), location,
                                                   DuplicateCopies.recordOf(other, record.id()), bubble.id(), record, null);
                        continue;
                    }
                    log.error("ROLLBACK: the record of entity {} is declared LOST: bubble {} (added by the failed "
                              + "operation) still holds it and no bubble would take it back; record={}",
                              record.id(), bubble.id(), record);
                    if (location != null) {
                        accountant.unregister(location, id);
                    }
                    lostEntities.add(id);
                }
                bubbleGrid.removeBubble(added.bubbleId());
                accountant.purgeBubble(added.bubbleId());
            }
        }
        return List.copyOf(unrestoredByTheSweep);
    }

    /** A bubble in the grid other than {@code except} that holds a record with this id, or null. */
    private EnhancedBubble otherHolder(EnhancedBubble except, String recordId) {
        for (var candidate : bubbleGrid.getAllBubbles()) {
            if (candidate != except && DuplicateCopies.recordOf(candidate, recordId) != null) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Every bubble that can hold an entity record at the start of a rollback, by id: the bubbles in the grid,
     * the bubbles the operation added (a split's children, a collapse's parent; the grid undo is about to drop
     * them) and the bubbles it removed (the split's source, the collapse's children; the grid undo is about to
     * put them back).
     */
    private Map<UUID, EnhancedBubble> bubblesHoldingRecords(List<GridOperation> operations) {
        var holders = new HashMap<UUID, EnhancedBubble>();
        for (var bubble : bubbleGrid.getAllBubbles()) {
            holders.put(bubble.id(), bubble);
        }
        for (var operation : operations) {
            if (operation instanceof BubbleRemoved removed) {
                holders.put(removed.bubbleId(), removed.bubbleSnapshot());
            }
        }
        return holders;
    }

    /** What {@link #moveRecord} did. {@code reported} outcomes are listed in the executor's result. */
    enum RecordMove {
        /** The record is in the destination (or was already there). */
        MOVED(true, false),
        /**
         * The source bubble holds no record of the entity: nothing to move (an entity known only to the accountant).
         * Listed in {@code unrestoredEntities}: the accountant keeps naming a bubble for an entity no bubble holds,
         * so the accountant's total exceeds the bubbles' total.
         */
        NO_RECORD(false, true),
        /** A bubble object is missing, so nothing could be moved; listed in {@code unrestoredEntities}. */
        NO_BUBBLE(false, true),
        /**
         * The destination already holds the id (an earlier bug left two copies). It keeps the copy it holds, which
         * is the one the accountant now names, and the copy taken from the source is dropped. The two may differ;
         * the drop is logged at error with both records.
         */
        DUPLICATE_AT_DESTINATION(false, true),
        /**
         * The destination refused the record for another reason. The record went back into the bubble it came from and
         * the accountant entry follows it (Luciferase-fy4fu). When that bubble is a split child or collapse parent (the
         * restored bubble refused the record), the sweep at the end of the rollback DECLARES THE ENTITY LOST: the record
         * is logged in full at error, the accountant entry is removed, the bubble is removed from the grid, and the
         * entity is listed in both {@code unrestoredEntities} and {@code lostEntities}. The grid ends as the restored
         * bubbles with no child of them, and no id points at an unregistered bubble.
         */
        REFUSED(false, true),
        /** The destination refused the record and the bubble it came from would not take it back: no bubble holds it. */
        LOST(false, true),
        /** The move failed with an unexpected error. */
        FAILED(false, true);

        final boolean moved;
        final boolean reported;

        RecordMove(boolean moved, boolean reported) {
            this.moved = moved;
            this.reported = reported;
        }
    }

    /**
     * Moves an entity's record from the bubble the accountant had it in to the bubble the rollback put it back
     * in, so that the stores follow the accountant. Without it a failure after a split or collapse changed the
     * grid left every record in a discarded bubble (positions, velocities and types) while the accountant said
     * the entities were back.
     * <p>
     * It never throws: the rollback goes on with the remaining entities whatever happens here.
     *
     * @return true if the record is now in {@code to} (or was already there); false if it could not be moved
     */
    boolean moveRecordBack(UUID entityId, UUID fromId, EnhancedBubble from, UUID toId, EnhancedBubble to) {
        return moveRecord(entityId, fromId, from, toId, to).moved;
    }

    /**
     * {@link #moveRecordBack} with the reason it did not move the record. If the destination already holds the id,
     * the taken copy is dropped. If it refuses the record for another reason the record goes back into the bubble
     * it came from ({@link RecordMove#REFUSED}), and the caller moves the accountant entry there; if that bubble
     * will not take it back either, the record is {@link RecordMove#LOST}. Both are reported.
     */
    RecordMove moveRecord(UUID entityId, UUID fromId, EnhancedBubble from, UUID toId, EnhancedBubble to) {
        if (from == null || to == null) {
            log.error("ROLLBACK: cannot move the record of entity {} from bubble {} to bubble {}: no bubble object for {}",
                      entityId, fromId, toId, from == null ? "the first" : "the second");
            return RecordMove.NO_BUBBLE;
        }
        if (from == to) {
            return RecordMove.MOVED;
        }
        try (var ignored = MutationLocks.lock(from, to)) {
            var record = from.takeRecord(entityId.toString());
            if (record == null) {
                log.warn("ROLLBACK: bubble {} holds no record of entity {}; nothing to move back to bubble {}",
                         fromId, entityId, toId);
                return RecordMove.NO_RECORD;
            }
            try {
                to.putRecord(record);
                return RecordMove.MOVED;
            } catch (IllegalStateException duplicate) {
                // putRecord refuses an id the bubble already holds. The accountant names the destination, so the
                // destination's copy stays, whatever it is, and the taken copy is dropped: the entity is held
                // once, where the accountant says. The copies may differ, so the drop is logged with both.
                DuplicateCopies.logDropped(log, "ROLLBACK:", entityId.toString(), toId,
                                           DuplicateCopies.recordOf(to, entityId.toString()), fromId, record, duplicate);
                return RecordMove.DUPLICATE_AT_DESTINATION;
            } catch (RuntimeException e) {
                log.error("ROLLBACK: bubble {} refused the record of entity {} from bubble {}; putting it back",
                          toId, entityId, fromId, e);
                try {
                    from.putRecord(record);
                } catch (RuntimeException again) {
                    log.error("ROLLBACK: the record of entity {} is declared LOST: neither bubble {} nor bubble {} would take it; "
                              + "record={}", entityId, toId, fromId, record, again);
                    return RecordMove.LOST;
                }
                return RecordMove.REFUSED;
            }
        } catch (RuntimeException e) {
            log.error("ROLLBACK: moving the record of entity {} from bubble {} to bubble {} failed", entityId, fromId,
                      toId, e);
            return RecordMove.FAILED;
        }
    }

    /**
     * Gets the total entity count across all bubbles.
     *
     * @return total entity count
     */
    private int getTotalEntityCount() {
        return accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum();
    }
}
