/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.distributed.migration;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.distributed.migration.EntityStoreOperations.Holding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Settles the migrations a crash or a failed WAL write left open in the {@link MigrationLogPersistence} WAL
 * (Luciferase-jv5rh). It is the consumer of {@link MigrationLogPersistence#loadIncomplete()} that the
 * coordinator's tombstones were waiting for.
 * <p>
 * The WAL says where the migration stopped, not where the entity is, so for each open transaction recovery asks
 * <em>every</em> local bubble's store whether it holds the entity, under the same per-entity hold that a
 * migration takes and under the mutation lock of every bubble in the stores map, for each transaction, not only the
 * source and the destination (so a grid migration, a split or a merge of the entity cannot be half done while it
 * looks), and acts on the answers. The WAL write that settles the transaction is an fsync'd append and happens inside
 * that hold, so store operations on those bubbles wait for it; a migration's own WAL write can in turn wait behind a
 * pass that is scanning the whole file (the WAL has no compaction):
 * <ul>
 *   <li>the transaction already has a resolution record (another pass or the migration itself wrote it since this
 *       pass read the WAL): nothing is done, the outcome is ALREADY_RESOLVED</li>
 *   <li>a migration of the entity is in flight: nothing is written, the outcome is IN_FLIGHT</li>
 *   <li>a store cannot be asked, or cannot say (UNKNOWN), or the transaction's source or destination is not among
 *       the stores: nothing is written and the transaction is ESCALATED; run recovery again when they can</li>
 *   <li>two or more stores hold it: ORPHANED (TWO_COPIES), for an operator</li>
 *   <li>only the destination holds it: COMMIT</li>
 *   <li>only the source holds it: ABORT</li>
 *   <li>only another bubble holds it: SUPERSEDED, a later move took it on, and nothing is rebuilt</li>
 *   <li>no store holds it: the entity is rebuilt from the PREPARE record's snapshot and added to the source (the
 *       re-rollback); on success ABORT, on failure or an unusable snapshot ORPHANED</li>
 * </ul>
 * Before it reads the WAL, recovery asks the coordinator to retry the resolution records it could not write, so a
 * migration that completed with its COMMIT record refused is closed by a COMMIT and not mistaken for a lost entity
 * that despawned later.
 * <p>
 * Passes do not overlap: {@link #recover(int)}, {@link #retryOrphaned(int)} and {@link #pass(int)} take one lock, so
 * each reads the WAL after the previous one finished and never acts on a list that a pass before it already settled.
 * <p>
 * The stores supplier must name every bubble in this process that can hold the entity. A bubble outside this
 * process cannot be asked; the entity may be there, and recovery cannot know. The bubble stores in this tree
 * ({@code BubbleEntityStore}) are in memory, so after a process restart no store holds anything, and a rebuild from
 * the PREPARE snapshot repopulates the source and nothing else; recovery after a restart is meaningful only for a
 * store that survived it. For the same reason {@link #retryOrphaned} cannot tell, once the process has restarted, an
 * entity that was lost from one that despawned after the orphaning: both look like "no store holds it" and the
 * entity is rebuilt.
 * <p>
 * Each pass reads the whole WAL once ({@link #pass}) and the WAL has no compaction: the per-pass limit bounds the
 * transactions processed, not the I/O.
 * <p>
 * Stores must answer {@link EntityStoreOperations#holding} truthfully; a store that does not track entity state
 * answers UNKNOWN, and recovery then leaves the transaction open.
 * <p>
 * <h2>A bubble outside this process</h2>
 * A bubble in another process has no store in this process, and nothing here can ask it whether it holds the entity.
 * A transaction whose source or destination is such a bubble is ESCALATED on every pass and nothing is written: it
 * stays open in the WAL, and it is never guessed. What an operator sees, on each pass that reaches the transaction
 * (with no more stuck transactions than the per-pass limit that is every pass; with more, each is reported once per
 * rotation):
 * <ul>
 *   <li>a WARN line from this class for each such transaction on each pass:
 *       {@code Recovery: transaction <txn> entity <id> left open: no entity store in this process for ... bubble
 *       <uuid>}</li>
 *   <li>a WARN line from {@link CrossProcessMigration}'s maintenance pass, once per pass:
 *       {@code Migration recovery: <n> transaction(s) need attention}</li>
 *   <li>the gauge {@link MigrationMetrics#getRecoveryEscalated()}, set to the number of distinct transactions the
 *       last pass looked at and could not settle (zero when none). A non-zero gauge means a transaction is open in
 *       the WAL or recorded ORPHANED and needs a store that is not here or an operator; it does not say that the
 *       bubble is outside this process (a store that cannot answer, or two copies, also count). A migration that
 *       was running at the pass is not counted: see {@link MigrationMetrics#getRecoveryInFlight()}</li>
 * </ul>
 * It is resolved by making the answer available: host that bubble's store in this process (the stores supplier names
 * it), after which the next pass settles the transaction from the stores; or an operator checks the other process by
 * hand and writes the resolution into this process's WAL with {@code MigrationLogPersistence.recordCommit} or
 * {@code recordAbort}. The gauge returns to zero on the pass after that.
 *
 * @author hal.hildebrand
 */
public final class MigrationRecovery {

    private static final Logger log = LoggerFactory.getLogger(MigrationRecovery.class);

    /** How one transaction was settled. */
    public enum Outcome {
        /** Only the destination held the entity; COMMIT written. */
        COMMITTED_AT_DESTINATION,
        /** Only the source held the entity; ABORT written. */
        ALREADY_AT_SOURCE,
        /** Another bubble held the entity, a later move had taken it on; SUPERSEDED written, nothing rebuilt. */
        SUPERSEDED_BY_LATER_MOVE,
        /** No bubble held the entity; it was rebuilt from the WAL and added to the source; ABORT written. */
        RESTORED_TO_SOURCE,
        /** Needs an operator or a store that is not here yet; see {@link Resolution#detail()}. */
        ESCALATED,
        /** A migration of the entity was running at the pass; nothing was written and the next pass looks again. */
        IN_FLIGHT,
        /** The transaction was resolved by another pass or by its migration since this pass read the WAL; nothing was done. */
        ALREADY_RESOLVED
    }

    /**
     * @param transactionId the transaction
     * @param entityId      the entity
     * @param outcome       how it was settled
     * @param detail        for ESCALATED, why; otherwise empty
     */
    public record Resolution(UUID transactionId, String entityId, Outcome outcome, String detail) {
    }

    /** What recovery needs from the coordinator that runs the migrations in this process. */
    public interface Coordinator {
        /**
         * Hold the entity against new migrations while recovery decides.
         *
         * @return a handle to close when done, or {@code null} when a migration of the entity is in flight
         */
        AutoCloseable tryHold(String entityId);

        /**
         * Retry the resolution records the coordinator could not write.
         *
         * @return true when none is left
         */
        boolean retryUnresolvedWal();

        /** Recovery wrote the resolution of this transaction; the coordinator stops counting it unresolved. */
        void markWalResolved(UUID transactionId);
    }

    private final MigrationLogPersistence                  wal;
    private final Supplier<Map<UUID, EntityStoreOperations>> stores;
    private final Coordinator                              coordinator;
    // Where the next bounded pass starts, so that transactions that cannot be settled do not starve the others
    private final AtomicInteger                            openCursor      = new AtomicInteger();
    private final AtomicInteger                            orphanedCursor  = new AtomicInteger();
    // One pass at a time: a pass reads the WAL after the one before it finished
    private final ReentrantLock                            passLock        = new ReentrantLock();

    /**
     * @param wal         the WAL to read and to write resolution records to
     * @param stores      every bubble store in this process, by bubble id; asked afresh for each recovery pass
     * @param coordinator the coordinator whose migrations may be in flight, normally the
     *                    {@link CrossProcessMigration} that wrote the WAL
     */
    public MigrationRecovery(MigrationLogPersistence wal, Supplier<Map<UUID, EntityStoreOperations>> stores,
                             Coordinator coordinator) {
        this.wal = Objects.requireNonNull(wal, "wal");
        this.stores = Objects.requireNonNull(stores, "stores");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    /**
     * Settle every transaction that has a PREPARE record and no COMMIT, ABORT, SUPERSEDED or ORPHANED record.
     *
     * @return one resolution per transaction
     * @throws IOException if the WAL cannot be read
     */
    public List<Resolution> recover() throws IOException {
        return recover(Integer.MAX_VALUE);
    }

    /**
     * Like {@link #recover()}, for at most {@code limit} transactions. The next call starts where this one stopped,
     * so a transaction that cannot be settled does not keep the others from being looked at.
     *
     * @param limit the most transactions to look at
     * @return one resolution per transaction looked at
     * @throws IOException if the WAL cannot be read
     */
    public List<Resolution> recover(int limit) throws IOException {
        passLock.lock();
        try {
            coordinator.retryUnresolvedWal();
            var resolutions = new ArrayList<Resolution>();
            for (var state : window(wal.loadIncomplete(), limit, openCursor)) {
                resolutions.add(resolveOne(state, true));
            }
            return resolutions;
        } finally {
            passLock.unlock();
        }
    }

    /**
     * One maintenance pass: {@link #recover(int)} and {@link #retryOrphaned(int)} from a single read of the WAL,
     * each transaction looked at once. A transaction that the open half orphans is not met again by the orphaned
     * half in the same pass, so it is reported once.
     *
     * @param limit the most transactions of each kind to look at
     * @return one resolution per transaction looked at
     * @throws IOException if the WAL cannot be read
     */
    public List<Resolution> pass(int limit) throws IOException {
        passLock.lock();
        try {
            coordinator.retryUnresolvedWal();
            var view = wal.loadRecoveryView();
            var resolutions = new ArrayList<Resolution>();
            for (var state : window(view.incomplete(), limit, openCursor)) {
                resolutions.add(resolveOne(state, true));
            }
            for (var orphan : window(view.orphaned(), limit, orphanedCursor)) {
                resolutions.add(resolveOne(orphan.state(), false));
            }
            return resolutions;
        } finally {
            passLock.unlock();
        }
    }

    private static <T> List<T> window(List<T> all, int limit, AtomicInteger cursor) {
        if (limit <= 0 || all.isEmpty()) {
            return List.of();
        }
        if (limit >= all.size()) {
            return all;
        }
        var start = Math.floorMod(cursor.getAndAdd(limit), all.size());
        var chosen = new ArrayList<T>(limit);
        for (int i = 0; i < limit; i++) {
            chosen.add(all.get((start + i) % all.size()));
        }
        return chosen;
    }

    /**
     * Try again on the transactions recorded ORPHANED, for when the bubble that was missing is there or an
     * operator has changed what the stores hold. A transaction that settles gets its resolution record and
     * leaves {@link MigrationLogPersistence#loadOrphaned()}.
     *
     * @return one resolution per orphaned transaction
     * @throws IOException if the WAL cannot be read
     */
    public List<Resolution> retryOrphaned() throws IOException {
        return retryOrphaned(Integer.MAX_VALUE);
    }

    /**
     * Like {@link #retryOrphaned()}, for at most {@code limit} transactions, starting where the last bounded call
     * stopped.
     *
     * @param limit the most transactions to look at
     * @return one resolution per transaction looked at
     * @throws IOException if the WAL cannot be read
     */
    public List<Resolution> retryOrphaned(int limit) throws IOException {
        passLock.lock();
        try {
            coordinator.retryUnresolvedWal();
            var resolutions = new ArrayList<Resolution>();
            for (var orphan : window(wal.loadOrphaned(), limit, orphanedCursor)) {
                resolutions.add(resolveOne(orphan.state(), false));
            }
            return resolutions;
        } finally {
            passLock.unlock();
        }
    }

    /** One transaction; a failure in it never stops the others. */
    private Resolution resolveOne(TransactionState state, boolean recordOrphan) {
        var txn = state.transactionId();
        var entityId = state.entityId();
        AutoCloseable hold;
        try {
            hold = coordinator.tryHold(entityId);
        } catch (RuntimeException e) {
            return escalate(txn, entityId, "could not hold the entity: " + e, e);
        }
        if (hold == null) {
            log.debug("Recovery: transaction {} entity {} skipped: a migration of the entity is running", txn,
                      entityId);
            return new Resolution(txn, entityId, Outcome.IN_FLIGHT, "a migration of the entity is running");
        }
        try {
            return resolveHeld(state, recordOrphan);
        } catch (IOException | RuntimeException e) {
            return escalate(txn, entityId, "recovery failed: " + e, e);
        } finally {
            try {
                hold.close();
            } catch (Exception e) {
                log.warn("Recovery: could not release the hold on entity {}", entityId, e);
            }
        }
    }

    private Resolution resolveHeld(TransactionState state, boolean recordOrphan) throws IOException {
        var txn = state.transactionId();
        var entityId = state.entityId();

        // The pass read the WAL before it took the entity; a migration or another pass may have resolved the
        // transaction since, and then the stores no longer say what this transaction's PREPARE did. An open
        // transaction that has any resolution is done; an orphaned one is done unless it is still ORPHANED.
        var recorded = wal.resolutionOf(txn);
        if (recorded != null && (recordOrphan || recorded != TransactionState.MigrationPhase.ORPHANED)) {
            log.info("Recovery: transaction {} entity {} was resolved ({}) since the pass read the WAL; left alone",
                     txn, entityId, recorded);
            return new Resolution(txn, entityId, Outcome.ALREADY_RESOLVED, "recorded " + recorded);
        }

        Map<UUID, EntityStoreOperations> all;
        try {
            all = stores.get();
        } catch (RuntimeException e) {
            return escalate(txn, entityId, "store lookup failed: " + e, e);
        }
        var source = all.get(state.sourceBubble());
        var dest = all.get(state.destBubble());
        if (source == null || dest == null) {
            return escalate(txn, entityId, "no entity store in this process for "
                                           + (source == null ? "source bubble " + state.sourceBubble() : "")
                                           + (source == null && dest == null ? " and " : "")
                                           + (dest == null ? "destination bubble " + state.destBubble() : ""), null);
        }

        // Every store's bubble is locked while recovery asks and acts, in the helper's ascending order: a grid
        // migration, split or merge of the entity (which takes the entity out of one bubble before it puts it in
        // the next) is finished or not started, so "no store holds it" is never a move caught half way. No path
        // that holds a bubble lock waits for the per-entity hold, which is only ever tried.
        var bubbles = new ArrayList<EnhancedBubble>();
        for (var store : all.values()) {
            var scope = store.mutationScope();
            if (scope != null) {
                bubbles.add(scope);
            }
        }
        try (var ignored = MutationLocks.lock(bubbles)) {
            return resolveLocked(state, recordOrphan, all, source);
        }
    }

    private Resolution resolveLocked(TransactionState state, boolean recordOrphan,
                                     Map<UUID, EntityStoreOperations> all, EntityStoreOperations source)
    throws IOException {
        var txn = state.transactionId();
        var entityId = state.entityId();

        // Ask every store; an answer that is missing is not a "no"
        var holders = new ArrayList<UUID>();
        for (var entry : all.entrySet()) {
            Holding holding;
            try {
                holding = entry.getValue().holding(entityId);
            } catch (RuntimeException e) {
                return escalate(txn, entityId, "bubble " + entry.getKey() + " could not be asked: " + e, e);
            }
            if (holding == null || holding == Holding.UNKNOWN) {
                return escalate(txn, entityId, "bubble " + entry.getKey() + " cannot say whether it holds the entity",
                                null);
            }
            if (holding == Holding.HELD) {
                holders.add(entry.getKey());
            }
        }

        if (holders.size() > 1) {
            return orphan(txn, entityId, "TWO_COPIES: bubbles " + holders + " hold the entity", recordOrphan);
        }
        if (holders.size() == 1) {
            var holder = holders.getFirst();
            if (holder.equals(state.destBubble())) {
                wal.recordCommit(txn);
                resolved(txn);
                log.info("Recovery: transaction {} entity {} is at the destination; COMMIT recorded", txn, entityId);
                return new Resolution(txn, entityId, Outcome.COMMITTED_AT_DESTINATION, "");
            }
            if (holder.equals(state.sourceBubble())) {
                wal.recordAbort(txn);
                resolved(txn);
                log.info("Recovery: transaction {} entity {} is at the source; ABORT recorded", txn, entityId);
                return new Resolution(txn, entityId, Outcome.ALREADY_AT_SOURCE, "");
            }
            wal.recordSuperseded(txn, "entity found in bubble " + holder);
            resolved(txn);
            log.info("Recovery: transaction {} entity {} is in bubble {}, a later move; SUPERSEDED recorded", txn,
                     entityId, holder);
            return new Resolution(txn, entityId, Outcome.SUPERSEDED_BY_LATER_MOVE, "");
        }

        // No store holds it: the re-rollback, from the snapshot the PREPARE record kept
        EntitySnapshot snapshot;
        try {
            snapshot = state.snapshot() == null ? null : state.snapshot().toEntitySnapshot();
        } catch (RuntimeException e) {
            return orphan(txn, entityId, "SNAPSHOT_INCOMPLETE: " + e, recordOrphan);
        }
        if (snapshot == null) {
            return orphan(txn, entityId, "SNAPSHOT_INCOMPLETE: the PREPARE record cannot rebuild the entity",
                          recordOrphan);
        }
        boolean restored;
        try {
            restored = source.addEntity(snapshot);
        } catch (RuntimeException e) {
            return orphan(txn, entityId, "RESTORE_THREW: " + e, recordOrphan);
        }
        if (!restored) {
            return orphan(txn, entityId, "RESTORE_REFUSED: the source did not take the entity back", recordOrphan);
        }
        wal.recordAbort(txn);
        resolved(txn);
        log.info("Recovery: transaction {} entity {} rebuilt from the WAL and restored to the source; ABORT recorded",
                 txn, entityId);
        return new Resolution(txn, entityId, Outcome.RESTORED_TO_SOURCE, "");
    }

    private void resolved(UUID txn) {
        try {
            coordinator.markWalResolved(txn);
        } catch (RuntimeException e) {
            log.warn("Recovery: coordinator could not mark transaction {} resolved", txn, e);
        }
    }

    private Resolution orphan(UUID txn, String entityId, String reason, boolean record) throws IOException {
        log.error("Recovery: transaction {} entity {} needs an operator: {}", txn, entityId, reason);
        if (record) {
            wal.recordOrphaned(txn, reason);
            resolved(txn);
        }
        return new Resolution(txn, entityId, Outcome.ESCALATED, reason);
    }

    private Resolution escalate(UUID txn, String entityId, String reason, Exception cause) {
        if (cause == null) {
            log.warn("Recovery: transaction {} entity {} left open: {}", txn, entityId, reason);
        } else {
            log.warn("Recovery: transaction {} entity {} left open: {}", txn, entityId, reason, cause);
        }
        return new Resolution(txn, entityId, Outcome.ESCALATED, reason);
    }
}
