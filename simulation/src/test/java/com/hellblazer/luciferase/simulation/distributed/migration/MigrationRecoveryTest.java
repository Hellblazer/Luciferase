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

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.distributed.migration.MigrationRecovery.Outcome;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MigrationRecovery} settles the transactions the WAL left open by asking the two bubbles' stores where
 * the entity is (Luciferase-jv5rh).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class MigrationRecoveryTest {

    private static final String ENTITY = "recover-entity";

    @TempDir
    Path tempDir;

    private TestClock                       clock;
    private MigrationLogPersistence         wal;
    private ClockedBubble                   source;
    private ClockedBubble                   dest;
    private final Map<UUID, EntityStoreOperations> stores = new HashMap<>();
    private MigrationRecovery               recovery;

    @BeforeEach
    void setUp() throws Exception {
        clock = new TestClock(1_000L);
        wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        source = new ClockedBubble(clock);
        dest = new ClockedBubble(clock);
        stores.put(source.id, source);
        stores.put(dest.id, dest);
        recovery = new MigrationRecovery(wal, stores::get);
    }

    private EntitySnapshot fullSnapshot(Object content) {
        return new EntitySnapshot(ENTITY, new Point3d(1, 2, 3), content, source.id, 5L, 2L, 1_000L,
                                  new Vector3f(0.25f, -0.5f, 4f), EntityType.PREDATOR, 6f, 77L);
    }

    private UUID prepare(EntitySnapshot snapshot) throws Exception {
        var txn = UUID.randomUUID();
        wal.recordPrepare(new TransactionState(txn, ENTITY, source.id, dest.id, source.id, dest.id,
                                               TransactionState.SerializedSnapshot.from(snapshot), UUID.randomUUID(),
                                               TransactionState.MigrationPhase.PREPARE, 1_000L));
        return txn;
    }

    @Test
    void destinationHoldsTheEntityResolvesAsCommit() throws Exception {
        prepare(fullSnapshot("payload"));
        dest.entities.put(ENTITY, fullSnapshot("payload"));

        var resolutions = recovery.recover();

        assertEquals(1, resolutions.size());
        assertEquals(Outcome.COMMITTED_AT_DESTINATION, resolutions.getFirst().outcome());
        assertTrue(wal.loadIncomplete().isEmpty());
        assertEquals(0, source.addCalls.get(), "the entity is where it should be: nothing is added");
    }

    @Test
    void sourceHoldsTheEntityResolvesAsAbort() throws Exception {
        prepare(fullSnapshot("payload"));
        source.entities.put(ENTITY, fullSnapshot("payload"));

        var resolutions = recovery.recover();

        assertEquals(Outcome.ALREADY_AT_SOURCE, resolutions.getFirst().outcome());
        assertTrue(wal.loadIncomplete().isEmpty());
        assertEquals(0, source.addCalls.get(), "re-adding would put a second copy in the source");
    }

    @Test
    void neitherHoldsTheEntityRebuildsItFromTheWalSnapshot() throws Exception {
        prepare(fullSnapshot("payload"));

        var resolutions = recovery.recover();

        assertEquals(Outcome.RESTORED_TO_SOURCE, resolutions.getFirst().outcome());
        var restored = source.entities.get(ENTITY);
        assertNotNull(restored, "the entity is back in the source");
        assertEquals(new Point3d(1, 2, 3), restored.position());
        assertEquals("payload", restored.content());
        assertEquals(new Vector3f(0.25f, -0.5f, 4f), restored.velocity());
        assertEquals(EntityType.PREDATOR, restored.type());
        assertEquals(6f, restored.sensingRadius());
        assertEquals(77L, restored.addedBucket());
        assertTrue(wal.loadIncomplete().isEmpty());
        assertTrue(wal.loadOrphaned().isEmpty());
    }

    @Test
    void recoveryIsIdempotent() throws Exception {
        prepare(fullSnapshot("payload"));

        recovery.recover();
        var second = recovery.recover();

        assertTrue(second.isEmpty(), "the transaction is resolved; nothing is left to do");
        assertEquals(1, source.addCalls.get());
    }

    @Test
    void entityContentThatTheWalCannotWriteIsEscalatedNotInvented() throws Exception {
        prepare(fullSnapshot(new Object()));

        var resolutions = recovery.recover();

        assertEquals(Outcome.ESCALATED, resolutions.getFirst().outcome());
        assertEquals(0, source.addCalls.get(), "no stand-in entity may be built");
        var orphaned = wal.loadOrphaned();
        assertEquals(1, orphaned.size());
        assertTrue(orphaned.getFirst().reason().startsWith("SNAPSHOT_INCOMPLETE"), orphaned.getFirst().reason());
        assertTrue(wal.loadIncomplete().isEmpty());
    }

    @Test
    void entityTypeContentIsRebuiltAsTheType() throws Exception {
        prepare(fullSnapshot(EntityType.PREDATOR));

        assertEquals(Outcome.RESTORED_TO_SOURCE, recovery.recover().getFirst().outcome());
        assertEquals(EntityType.PREDATOR, source.entities.get(ENTITY).content());
    }

    @Test
    void bothHoldingTheEntityIsEscalated() throws Exception {
        prepare(fullSnapshot("payload"));
        source.entities.put(ENTITY, fullSnapshot("payload"));
        dest.entities.put(ENTITY, fullSnapshot("payload"));

        var resolutions = recovery.recover();

        assertEquals(Outcome.ESCALATED, resolutions.getFirst().outcome());
        assertTrue(resolutions.getFirst().detail().startsWith("TWO_COPIES"));
        assertEquals(1, wal.loadOrphaned().size());
    }

    @Test
    void aBubbleWithNoStoreLeavesTheTransactionOpen() throws Exception {
        prepare(fullSnapshot("payload"));
        stores.remove(dest.id);

        var resolutions = recovery.recover();

        assertEquals(Outcome.ESCALATED, resolutions.getFirst().outcome());
        assertEquals(1, wal.loadIncomplete().size(), "nothing was written: run recovery again when the store is there");
        assertEquals(0, source.addCalls.get());

        stores.put(dest.id, dest);
        assertEquals(Outcome.RESTORED_TO_SOURCE, recovery.recover().getFirst().outcome());
    }

    @Test
    void aRefusedRestoreIsRecordedOrphanedAndRetriedLater() throws Exception {
        prepare(fullSnapshot("payload"));
        source.rejectAdds = true;

        var first = recovery.recover();
        assertEquals(Outcome.ESCALATED, first.getFirst().outcome());
        assertEquals(1, wal.loadOrphaned().size());
        assertTrue(wal.loadIncomplete().isEmpty());

        source.rejectAdds = false;
        var retry = recovery.retryOrphaned();

        assertEquals(Outcome.RESTORED_TO_SOURCE, retry.getFirst().outcome());
        assertTrue(source.holds(ENTITY));
        assertTrue(wal.loadOrphaned().isEmpty(), "an ABORT record resolves the orphan");
    }

    @Test
    void aStoreThatThrowsLeavesTheTransactionOpen() throws Exception {
        prepare(fullSnapshot("payload"));
        source.snapshotThrowsAfterRemoveAttempt = true;
        source.removeEntity("something");  // arms the throw

        var resolutions = recovery.recover();

        assertEquals(Outcome.ESCALATED, resolutions.getFirst().outcome());
        assertEquals(1, wal.loadIncomplete().size());
    }
}
