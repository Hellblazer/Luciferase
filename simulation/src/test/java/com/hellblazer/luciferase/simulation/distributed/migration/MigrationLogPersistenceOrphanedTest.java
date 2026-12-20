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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The ORPHANED tombstone and the snapshot the WAL keeps for it (Luciferase-jv5rh).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class MigrationLogPersistenceOrphanedTest {

    @TempDir
    Path tempDir;

    private TransactionState prepareRecord(UUID txn, EntitySnapshot snapshot) {
        return new TransactionState(txn, snapshot.entityId(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                                    UUID.randomUUID(), TransactionState.SerializedSnapshot.from(snapshot),
                                    UUID.randomUUID(), TransactionState.MigrationPhase.PREPARE, 1L);
    }

    @Test
    void orphanedTransactionLeavesIncompleteAndAppearsInLoadOrphaned() throws Exception {
        var wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        var txn = UUID.randomUUID();
        wal.recordPrepare(prepareRecord(txn, new EntitySnapshot("e", new Point3d(1, 2, 3), "c", UUID.randomUUID(), 1L,
                                                                1L, 1L)));
        assertEquals(1, wal.loadIncomplete().size());

        wal.recordOrphaned(txn, "ROLLBACK_REFUSED: a \"quoted\"\nreason");

        assertTrue(wal.loadIncomplete().isEmpty());
        var orphaned = wal.loadOrphaned();
        assertEquals(1, orphaned.size());
        assertEquals(txn, orphaned.getFirst().state().transactionId());
        assertEquals("ROLLBACK_REFUSED: a \"quoted\"\nreason", orphaned.getFirst().reason());
        wal.close();
    }

    @Test
    void orphanSurvivesReopeningTheWalAndALaterAbortResolvesIt() throws Exception {
        var processId = UUID.randomUUID();
        var wal = new MigrationLogPersistence(processId, tempDir);
        var txn = UUID.randomUUID();
        wal.recordPrepare(prepareRecord(txn, new EntitySnapshot("e", new Point3d(1, 2, 3), "c", UUID.randomUUID(), 1L,
                                                                1L, 1L)));
        wal.recordOrphaned(txn, "why");
        wal.close();

        var reopened = new MigrationLogPersistence(processId, tempDir);
        assertEquals(1, reopened.loadOrphaned().size());
        reopened.recordAbort(txn);
        assertTrue(reopened.loadOrphaned().isEmpty(), "ABORT resolves an orphan");
        assertTrue(reopened.loadIncomplete().isEmpty());
        reopened.close();
    }

    /** loadResolutions tells COMMIT from ABORT from SUPERSEDED from ORPHANED, the last record per transaction. */
    @Test
    void loadResolutionsNamesTheLastResolutionOfEachTransaction() throws Exception {
        var wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        var commit = UUID.randomUUID();
        var abort = UUID.randomUUID();
        var superseded = UUID.randomUUID();
        var orphaned = UUID.randomUUID();
        var orphanedThenAborted = UUID.randomUUID();
        var open = UUID.randomUUID();
        for (var txn : new UUID[] { commit, abort, superseded, orphaned, orphanedThenAborted, open }) {
            wal.recordPrepare(prepareRecord(txn, new EntitySnapshot("e-" + txn, new Point3d(1, 2, 3), "c",
                                                                    UUID.randomUUID(), 1L, 1L, 1L)));
        }
        wal.recordCommit(commit);
        wal.recordAbort(abort);
        wal.recordSuperseded(superseded, "moved on to another bubble");
        wal.recordOrphaned(orphaned, "why");
        wal.recordOrphaned(orphanedThenAborted, "why");
        wal.recordAbort(orphanedThenAborted);

        var resolutions = wal.loadResolutions();

        assertEquals(TransactionState.MigrationPhase.COMMIT, resolutions.get(commit));
        assertEquals(TransactionState.MigrationPhase.ABORT, resolutions.get(abort));
        assertEquals(TransactionState.MigrationPhase.SUPERSEDED, resolutions.get(superseded));
        assertEquals(TransactionState.MigrationPhase.ORPHANED, resolutions.get(orphaned));
        assertEquals(TransactionState.MigrationPhase.ABORT, resolutions.get(orphanedThenAborted));
        assertFalse(resolutions.containsKey(open), "an open PREPARE has no resolution");
        assertEquals(1, wal.loadIncomplete().size(), "only the open one is incomplete: SUPERSEDED resolves too");
        assertEquals(open, wal.loadIncomplete().getFirst().transactionId());
        assertEquals(1, wal.loadOrphaned().size());
        assertEquals(orphaned, wal.loadOrphaned().getFirst().state().transactionId());
        wal.close();
    }

    @Test
    void snapshotRoundTripsThroughTheWalWithMotionState() throws Exception {
        var wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        var txn = UUID.randomUUID();
        var snapshot = new EntitySnapshot("e", new Point3d(1.5, 2.5, 3.5), "c", UUID.randomUUID(), 4L, 5L, 6L,
                                          new Vector3f(1f, 2f, 3f), EntityType.PREY, 9f, 123L);
        wal.recordPrepare(prepareRecord(txn, snapshot));

        var loaded = wal.loadIncomplete().getFirst().snapshot().toEntitySnapshot();

        assertEquals(snapshot, loaded);
        wal.close();
    }

    @Test
    void recordWrittenBeforeMotionStateWasKeptReadsAsZeroMotion() throws Exception {
        var mapper = new ObjectMapper();
        var bare = "{\"entityId\":\"old\",\"authorityBubbleId\":null,\"epoch\":1,\"version\":2,\"timestamp\":3}";
        assertNull(mapper.readValue(bare, TransactionState.SerializedSnapshot.class).toEntitySnapshot(),
                   "no position: the record cannot place an entity");

        var withPosition = "{\"entityId\":\"old\",\"epoch\":1,\"version\":2,\"timestamp\":3,"
                           + "\"posX\":1.0,\"posY\":2.0,\"posZ\":3.0}";
        var rebuilt = mapper.readValue(withPosition, TransactionState.SerializedSnapshot.class).toEntitySnapshot();
        assertNotNull(rebuilt);
        assertEquals(new Vector3f(), rebuilt.velocity());
        assertNull(rebuilt.type());
        assertEquals(0f, rebuilt.sensingRadius());
    }

    @Test
    void unsupportedContentIsNamedNotStringified() {
        var snapshot = new EntitySnapshot("e", new Point3d(0, 0, 0), new StringBuilder("x"), UUID.randomUUID(), 0L, 0L,
                                          0L);

        var serialized = TransactionState.SerializedSnapshot.from(snapshot);

        assertEquals("UNSUPPORTED:java.lang.StringBuilder", serialized.contentKind());
        assertNull(serialized.content());
        assertNull(serialized.toEntitySnapshot());
    }

    @Test
    void identityOnlySnapshotCannotBeRebuilt() {
        var serialized = new TransactionState.SerializedSnapshot("e", UUID.randomUUID(), 1L, 1L, 1L);

        assertNull(serialized.toEntitySnapshot());
    }

    /** resolutionOf reads the WAL once, then follows the instance's own records without reading it again. */
    @Test
    void resolutionOfFollowsTheRecordsWrittenAfterItsFirstRead() throws Exception {
        var wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        var txn = UUID.randomUUID();
        wal.recordPrepare(prepareRecord(txn, new EntitySnapshot("e", new Point3d(1, 2, 3), "c", UUID.randomUUID(), 1L,
                                                                1L, 1L)));
        assertNull(wal.resolutionOf(txn), "a PREPARE alone is no resolution");  // builds the index

        wal.recordOrphaned(txn, "why");
        assertEquals(TransactionState.MigrationPhase.ORPHANED, wal.resolutionOf(txn));
        wal.recordAbort(txn);
        assertEquals(TransactionState.MigrationPhase.ABORT, wal.resolutionOf(txn), "the last record wins");
        var other = UUID.randomUUID();
        wal.recordPrepare(prepareRecord(other, new EntitySnapshot("f", new Point3d(1, 2, 3), "c", UUID.randomUUID(),
                                                                  1L, 1L, 1L)));
        wal.recordCommit(other);
        assertEquals(TransactionState.MigrationPhase.COMMIT, wal.resolutionOf(other));
        wal.recordSuperseded(other, "moved on");
        assertEquals(TransactionState.MigrationPhase.SUPERSEDED, wal.resolutionOf(other));
        wal.close();
    }

    /** A reopened WAL answers resolutionOf from the file. */
    @Test
    void resolutionOfReadsRecordsWrittenBeforeTheInstanceExisted() throws Exception {
        var processId = UUID.randomUUID();
        var wal = new MigrationLogPersistence(processId, tempDir);
        var txn = UUID.randomUUID();
        wal.recordPrepare(prepareRecord(txn, new EntitySnapshot("e", new Point3d(1, 2, 3), "c", UUID.randomUUID(), 1L,
                                                                1L, 1L)));
        wal.recordCommit(txn);
        wal.close();

        var reopened = new MigrationLogPersistence(processId, tempDir);

        assertEquals(TransactionState.MigrationPhase.COMMIT, reopened.resolutionOf(txn));
        assertNull(reopened.resolutionOf(UUID.randomUUID()));
        reopened.close();
    }

    /** loadRecoveryView gives the open and the orphaned transactions that loadIncomplete and loadOrphaned give. */
    @Test
    void recoveryViewHoldsTheOpenAndTheOrphanedTransactions() throws Exception {
        var wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        var open = UUID.randomUUID();
        var orphan = UUID.randomUUID();
        var done = UUID.randomUUID();
        for (var txn : new UUID[] { open, orphan, done }) {
            wal.recordPrepare(prepareRecord(txn, new EntitySnapshot("e-" + txn, new Point3d(1, 2, 3), "c",
                                                                    UUID.randomUUID(), 1L, 1L, 1L)));
        }
        wal.recordOrphaned(orphan, "why");
        wal.recordCommit(done);

        var view = wal.loadRecoveryView();

        assertEquals(java.util.List.of(open), view.incomplete().stream().map(TransactionState::transactionId).toList());
        assertEquals(java.util.List.of(orphan),
                     view.orphaned().stream().map(o -> o.state().transactionId()).toList());
        assertEquals(wal.loadIncomplete().size(), view.incomplete().size());
        assertEquals(wal.loadOrphaned().size(), view.orphaned().size());
        wal.close();
    }
}
