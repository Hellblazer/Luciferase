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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * Settles the migrations a crash or a failed rollback left open in the {@link MigrationLogPersistence} WAL
 * (Luciferase-jv5rh). It is the consumer of {@link MigrationLogPersistence#loadIncomplete()} that the
 * coordinator's tombstones were waiting for.
 * <p>
 * The WAL says where the migration stopped, not where the entity is, so for each open transaction it asks
 * the two bubbles' entity stores:
 * <ul>
 *   <li>only the destination holds it: the add happened; a COMMIT record is written</li>
 *   <li>only the source holds it: the removal never happened or was rolled back; an ABORT record is written</li>
 *   <li>neither holds it: the entity is rebuilt from the PREPARE record's snapshot and added to the source
 *       (the re-rollback); on success an ABORT record is written, on failure the transaction is recorded
 *       ORPHANED for an operator</li>
 *   <li>both hold it: two copies, which no automatic step can choose between; recorded ORPHANED</li>
 *   <li>a bubble has no store here, or a store throws: nothing is written, the transaction stays open and
 *       is reported ESCALATED, to be run again when the store is there</li>
 * </ul>
 * Stores must answer {@link EntityStoreOperations#getEntitySnapshot} with {@code null} only for an entity
 * they do not hold; a store that does not track entity state would make "neither holds it" a guess, and
 * must not be passed in.
 * <p>
 * Remote bubbles have no entity store in this process (there is no remote participant that answers
 * "do you hold this entity"), so a transaction with a remote bubble is ESCALATED until one exists.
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
        /** No bubble held the entity; it was rebuilt from the WAL and added to the source; ABORT written. */
        RESTORED_TO_SOURCE,
        /** Needs an operator, or a store that is not here yet; see {@link Resolution#detail()}. */
        ESCALATED
    }

    /**
     * @param transactionId the transaction
     * @param entityId      the entity
     * @param outcome       how it was settled
     * @param detail        for ESCALATED, why; otherwise empty
     */
    public record Resolution(UUID transactionId, String entityId, Outcome outcome, String detail) {
    }

    private final MigrationLogPersistence      wal;
    private final Function<UUID, EntityStoreOperations> stores;

    /**
     * @param wal    the WAL to read and to write resolution records to
     * @param stores finds the entity store of a bubble by id; returns null when this process has none
     */
    public MigrationRecovery(MigrationLogPersistence wal, Function<UUID, EntityStoreOperations> stores) {
        this.wal = Objects.requireNonNull(wal, "wal");
        this.stores = Objects.requireNonNull(stores, "stores");
    }

    /**
     * Settle every transaction that has a PREPARE record and no COMMIT, ABORT or ORPHANED record.
     *
     * @return one resolution per transaction
     * @throws IOException if the WAL cannot be read
     */
    public List<Resolution> recover() throws IOException {
        var resolutions = new ArrayList<Resolution>();
        for (var state : wal.loadIncomplete()) {
            resolutions.add(resolve(state, true));
        }
        return resolutions;
    }

    /**
     * Try again on the transactions recorded ORPHANED, for when the bubble that was missing is there or an
     * operator has changed what the stores hold. A transaction that settles gets its COMMIT or ABORT record
     * and leaves {@link MigrationLogPersistence#loadOrphaned()}.
     *
     * @return one resolution per orphaned transaction
     * @throws IOException if the WAL cannot be read
     */
    public List<Resolution> retryOrphaned() throws IOException {
        var resolutions = new ArrayList<Resolution>();
        for (var orphan : wal.loadOrphaned()) {
            resolutions.add(resolve(orphan.state(), false));
        }
        return resolutions;
    }

    private Resolution resolve(TransactionState state, boolean recordOrphanOnFailure) throws IOException {
        var txn = state.transactionId();
        var entityId = state.entityId();
        EntityStoreOperations source;
        EntityStoreOperations dest;
        try {
            source = stores.apply(state.sourceBubble());
            dest = stores.apply(state.destBubble());
        } catch (RuntimeException e) {
            return escalate(txn, entityId, "store lookup failed: " + e, e);
        }
        if (source == null || dest == null) {
            return escalate(txn, entityId, "no entity store in this process for "
                                           + (source == null ? "source bubble " + state.sourceBubble() : "")
                                           + (source == null && dest == null ? " and " : "")
                                           + (dest == null ? "destination bubble " + state.destBubble() : ""), null);
        }

        boolean sourceHolds;
        boolean destHolds;
        try {
            sourceHolds = source.getEntitySnapshot(entityId) != null;
            destHolds = dest.getEntitySnapshot(entityId) != null;
        } catch (RuntimeException e) {
            return escalate(txn, entityId, "a store could not say whether it holds the entity: " + e, e);
        }

        if (destHolds && sourceHolds) {
            return orphan(txn, entityId, "TWO_COPIES: both bubbles hold the entity", recordOrphanOnFailure);
        }
        if (destHolds) {
            wal.recordCommit(txn);
            log.info("Recovery: transaction {} entity {} is at the destination; COMMIT recorded", txn, entityId);
            return new Resolution(txn, entityId, Outcome.COMMITTED_AT_DESTINATION, "");
        }
        if (sourceHolds) {
            wal.recordAbort(txn);
            log.info("Recovery: transaction {} entity {} is at the source; ABORT recorded", txn, entityId);
            return new Resolution(txn, entityId, Outcome.ALREADY_AT_SOURCE, "");
        }

        // Neither bubble holds it: the re-rollback, from the snapshot the PREPARE record kept
        var snapshot = state.snapshot() == null ? null : state.snapshot().toEntitySnapshot();
        if (snapshot == null) {
            return orphan(txn, entityId, "SNAPSHOT_INCOMPLETE: the PREPARE record cannot rebuild the entity",
                          recordOrphanOnFailure);
        }
        boolean restored;
        try {
            restored = source.addEntity(snapshot);
        } catch (RuntimeException e) {
            return orphan(txn, entityId, "RESTORE_THREW: " + e, recordOrphanOnFailure);
        }
        if (!restored) {
            return orphan(txn, entityId, "RESTORE_REFUSED: the source did not take the entity back",
                          recordOrphanOnFailure);
        }
        wal.recordAbort(txn);
        log.info("Recovery: transaction {} entity {} rebuilt from the WAL and restored to the source; ABORT recorded",
                 txn, entityId);
        return new Resolution(txn, entityId, Outcome.RESTORED_TO_SOURCE, "");
    }

    private Resolution orphan(UUID txn, String entityId, String reason, boolean record) throws IOException {
        log.error("Recovery: transaction {} entity {} needs an operator: {}", txn, entityId, reason);
        if (record) {
            wal.recordOrphaned(txn, reason);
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
