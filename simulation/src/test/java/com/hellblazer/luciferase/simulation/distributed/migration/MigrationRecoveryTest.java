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
import java.util.List;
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
    private final StubCoordinator           coordinator = new StubCoordinator();

    /** A coordinator whose in-flight answer and calls the test controls. */
    private static final class StubCoordinator implements MigrationRecovery.Coordinator {
        volatile boolean inFlight;
        final java.util.concurrent.atomic.AtomicInteger retries = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.List<UUID> resolved = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public AutoCloseable tryHold(String entityId) {
            return inFlight ? null : () -> { };
        }

        @Override
        public boolean retryUnresolvedWal() {
            retries.incrementAndGet();
            return true;
        }

        @Override
        public void markWalResolved(UUID transactionId) {
            resolved.add(transactionId);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        clock = new TestClock(1_000L);
        wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        source = new ClockedBubble(clock);
        dest = new ClockedBubble(clock);
        stores.put(source.id, source);
        stores.put(dest.id, dest);
        recovery = new MigrationRecovery(wal, () -> new HashMap<>(stores), coordinator);
    }

    private EntitySnapshot fullSnapshot(Object content) {
        return new EntitySnapshot(ENTITY, new Point3d(1, 2, 3), content, source.id, 5L, 2L, 1_000L,
                                  new Vector3f(0.25f, -0.5f, 4f), EntityType.PREDATOR, 6f, 77L);
    }

    private UUID prepare(EntitySnapshot snapshot) throws Exception {
        var txn = UUID.randomUUID();
        wal.recordPrepare(new TransactionState(txn, snapshot.entityId(), source.id, dest.id, source.id, dest.id,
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
        assertEquals(TransactionState.MigrationPhase.COMMIT, onlyResolution(), "the entity is at the destination: COMMIT");
        assertEquals(List.of(resolutions.getFirst().transactionId()), coordinator.resolved);
        assertEquals(0, source.addCalls.get(), "the entity is where it should be: nothing is added");
    }

    @Test
    void sourceHoldsTheEntityResolvesAsAbort() throws Exception {
        prepare(fullSnapshot("payload"));
        source.entities.put(ENTITY, fullSnapshot("payload"));

        var resolutions = recovery.recover();

        assertEquals(Outcome.ALREADY_AT_SOURCE, resolutions.getFirst().outcome());
        assertTrue(wal.loadIncomplete().isEmpty());
        assertEquals(TransactionState.MigrationPhase.ABORT, onlyResolution(), "the entity is at the source: ABORT");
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
        assertEquals(TransactionState.MigrationPhase.ABORT, onlyResolution(), "rebuilt at the source: ABORT");
    }

    private TransactionState.MigrationPhase onlyResolution() throws Exception {
        var all = wal.loadResolutions();
        assertEquals(1, all.size(), "one resolution record: " + all);
        return all.values().iterator().next();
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

    /** The entity's content is its own type; the record's type field differs. Both come back as they were. */
    @Test
    void entityTypeContentSurvivesWhenTheRecordTypeDiffers() throws Exception {
        var snap = new EntitySnapshot(ENTITY, new Point3d(1, 2, 3), EntityType.PREDATOR, source.id, 5L, 2L, 1_000L,
                                      new Vector3f(1, 0, 0), EntityType.PREY, 3f, 9L);
        prepare(snap);

        assertEquals(Outcome.RESTORED_TO_SOURCE, recovery.recover().getFirst().outcome());
        var restored = source.entities.get(ENTITY);
        assertEquals(EntityType.PREDATOR, restored.content());
        assertEquals(EntityType.PREY, restored.type());
    }

    /** One WAL record that cannot be rebuilt does not stop recovery of the others (a bad type name here). */
    @Test
    void aBadRecordDoesNotStopRecoveryOfTheOthers() throws Exception {
        var badSnapshot = new EntitySnapshot("bad-entity", new Point3d(1, 2, 3), "payload", source.id, 5L, 2L, 1_000L,
                                             new Vector3f(1, 0, 0), EntityType.PREY, 3f, 9L);
        prepare(badSnapshot);
        prepare(fullSnapshot("payload"));
        // damage the first record: a type name the enum does not have
        try (var files = java.nio.file.Files.walk(tempDir)) {
            for (var f : files.filter(java.nio.file.Files::isRegularFile).toList()) {
                var text = java.nio.file.Files.readString(f);
                java.nio.file.Files.writeString(f, text.replace("\"PREY\"", "\"NOPE\""));
            }
        }

        var resolutions = recovery.recover();

        assertEquals(2, resolutions.size(), "both transactions were looked at: " + resolutions);
        var byEntity = new HashMap<String, Outcome>();
        resolutions.forEach(r -> byEntity.put(r.entityId(), r.outcome()));
        assertEquals(Outcome.RESTORED_TO_SOURCE, byEntity.get(ENTITY), "the good record was recovered");
        assertTrue(source.entities.containsKey(ENTITY));
        assertEquals(Outcome.ESCALATED, byEntity.get("bad-entity"));
        assertFalse(source.entities.containsKey("bad-entity"), "nothing is built from a record that cannot be read");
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

    /** The entity moved on, A to B to C: the transaction is SUPERSEDED and nothing is rebuilt at A. */
    @Test
    void entityThatMovedOnToAThirdBubbleIsSupersededNotRebuilt() throws Exception {
        var third = new ClockedBubble(clock);
        stores.put(third.id, third);
        var txn = prepare(fullSnapshot("payload"));
        third.entities.put(ENTITY, fullSnapshot("payload"));

        var resolutions = recovery.recover();

        assertEquals(Outcome.SUPERSEDED_BY_LATER_MOVE, resolutions.getFirst().outcome());
        assertEquals(0, source.addCalls.get(), "a second copy at the source would duplicate the entity");
        assertFalse(source.entities.containsKey(ENTITY));
        assertEquals(TransactionState.MigrationPhase.SUPERSEDED, wal.loadResolutions().get(txn));
        assertTrue(wal.loadIncomplete().isEmpty());
        assertTrue(wal.loadOrphaned().isEmpty());
    }

    /** A store that cannot say whether it holds the entity leaves the transaction open, nothing written. */
    @Test
    void aStoreThatCannotSayLeavesTheTransactionOpen() throws Exception {
        dest.untracked = true;
        prepare(fullSnapshot("payload"));

        var resolutions = recovery.recover();

        assertEquals(Outcome.ESCALATED, resolutions.getFirst().outcome());
        assertEquals(1, wal.loadIncomplete().size());
        assertTrue(wal.loadResolutions().isEmpty(), "nothing written");
        assertEquals(0, source.addCalls.get(), "an entity must not be rebuilt from a guess");
    }

    /** A third bubble that cannot be asked also blocks the rebuild: the entity may be there. */
    @Test
    void anUnaskableThirdBubbleBlocksTheRebuild() throws Exception {
        var third = new ClockedBubble(clock);
        third.untracked = true;
        stores.put(third.id, third);
        prepare(fullSnapshot("payload"));

        assertEquals(Outcome.ESCALATED, recovery.recover().getFirst().outcome());
        assertEquals(0, source.addCalls.get());
        assertEquals(1, wal.loadIncomplete().size());
    }

    /** A migration of the entity is running: recovery writes nothing and rebuilds nothing. */
    @Test
    void inFlightMigrationIsLeftAlone() throws Exception {
        prepare(fullSnapshot("payload"));
        coordinator.inFlight = true;

        var resolutions = recovery.recover();

        assertEquals(Outcome.ESCALATED, resolutions.getFirst().outcome());
        assertTrue(resolutions.getFirst().detail().startsWith("IN_FLIGHT"), resolutions.getFirst().detail());
        assertTrue(wal.loadResolutions().isEmpty());
        assertEquals(1, wal.loadIncomplete().size());
        assertEquals(0, source.addCalls.get());
        assertTrue(coordinator.resolved.isEmpty());

        coordinator.inFlight = false;
        assertEquals(Outcome.RESTORED_TO_SOURCE, recovery.recover().getFirst().outcome());
    }

    /** The coordinator is asked to retry its refused WAL records before recovery reads the WAL. */
    @Test
    void coordinatorRetriesItsRefusedRecordsFirst() throws Exception {
        recovery.recover();
        recovery.retryOrphaned();

        assertEquals(2, coordinator.retries.get());
    }

    /** A store lookup that throws leaves the transaction open instead of failing recovery. */
    @Test
    void aFailingStoreLookupLeavesTheTransactionOpen() throws Exception {
        prepare(fullSnapshot("payload"));
        var failing = new MigrationRecovery(wal, () -> {
            throw new IllegalStateException("no stores yet");
        }, coordinator);

        var resolutions = failing.recover();

        assertEquals(Outcome.ESCALATED, resolutions.getFirst().outcome());
        assertEquals(1, wal.loadIncomplete().size());
    }
}
