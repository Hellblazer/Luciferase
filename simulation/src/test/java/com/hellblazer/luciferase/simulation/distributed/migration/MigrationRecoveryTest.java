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
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

        assertEquals(Outcome.IN_FLIGHT, resolutions.getFirst().outcome(), "a running migration is not 'needs attention'");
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

    // ---- overlapping passes (round 4) ----

    /** A store whose holder check can be held up, to freeze a pass in the middle of its work. */
    private static final class GatedStore implements EntityStoreOperations {
        final EntityStoreOperations inner;
        final CountDownLatch        entered = new CountDownLatch(1);
        final CountDownLatch        release = new CountDownLatch(1);

        GatedStore(EntityStoreOperations inner) {
            this.inner = inner;
        }

        @Override public boolean removeEntity(String entityId) { return inner.removeEntity(entityId); }
        @Override public boolean addEntity(EntitySnapshot snapshot) { return inner.addEntity(snapshot); }
        @Override public EntitySnapshot getEntitySnapshot(String entityId) { return inner.getEntitySnapshot(entityId); }
        @Override public boolean isReachable() { return inner.isReachable(); }

        @Override
        public Holding holding(String entityId) {
            entered.countDown();
            try {
                if (!release.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the gate was not opened");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return inner.holding(entityId);
        }
    }

    private static long resolutionLines(MigrationLogPersistence wal, UUID txn) throws Exception {
        return Files.readAllLines(wal.getWalFile()).stream()
                    .filter(l -> l.contains(txn.toString()) && !l.contains("\"phase\":\"PREPARE\"")).count();
    }

    /**
     * Two passes at once: the second must not act on the list the first already settled. The entity is at the
     * destination; pass 1 is held up while it asks, pass 2 starts, pass 1 writes COMMIT, the entity then despawns
     * from the destination, and only then may pass 2 look. Pass 2 finds nothing open. Without the pass lock, and
     * without the recheck of the WAL resolution under the entity hold, it holds the stale list, finds no holder, and
     * rebuilds the despawned entity into the source with a second resolution. Either one prevents it.
     */
    @Test
    void overlappingPassesDoNotRebuildAnEntityThatDespawnedAfterTheFirstSettledIt() throws Exception {
        var txn = prepare(fullSnapshot("payload"));
        dest.entities.put(ENTITY, fullSnapshot("payload"));
        var gated = new GatedStore(dest);
        stores.put(dest.id, gated);
        var secondInTryHold = new CountDownLatch(1);
        var secondMayHold   = new CountDownLatch(1);
        var holds           = new AtomicInteger();
        var holding = new MigrationRecovery.Coordinator() {
            @Override
            public AutoCloseable tryHold(String entityId) {
                if (holds.incrementAndGet() > 1) {
                    // a pass that reaches this with a list read before the first pass settled: wait until it has
                    secondInTryHold.countDown();
                    try {
                        assertTrue(secondMayHold.await(60, TimeUnit.SECONDS), "timed out");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return () -> { };
            }

            @Override public boolean retryUnresolvedWal() { return true; }
            @Override public void markWalResolved(UUID transactionId) { }
        };
        var overlapping = new MigrationRecovery(wal, () -> new HashMap<>(stores), holding);

        var first  = new Thread(() -> {
            try {
                overlapping.recover();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "pass-1");
        var second = new Thread(() -> {
            try {
                overlapping.recover();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "pass-2");
        first.start();
        assertTrue(gated.entered.await(60, TimeUnit.SECONDS), "pass 1 is asking the destination");
        second.start();
        // pass 2 is either parked on the pass lock (fixed) or has read the WAL and is at the hold (not fixed)
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (secondInTryHold.getCount() > 0 && second.getState() != Thread.State.WAITING
               && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }

        gated.release.countDown();
        first.join(60_000);
        dest.entities.remove(ENTITY);  // the entity despawns after pass 1 settled it
        secondMayHold.countDown();
        second.join(60_000);

        assertFalse(first.isAlive() || second.isAlive(), "both passes finished");
        assertFalse(source.entities.containsKey(ENTITY), "the despawned entity was not rebuilt");
        assertEquals(0, source.addCalls.get());
        assertEquals(1, resolutionLines(wal, txn), "one resolution record, not two");
        assertEquals(TransactionState.MigrationPhase.COMMIT, wal.loadResolutions().get(txn));
    }

    /**
     * A migration that finished between the pass's read of the WAL and its hold wrote the resolution already: the
     * pass does nothing, whatever the stores say (here no store holds the entity, which would trigger a rebuild).
     */
    @Test
    void aTransactionResolvedBetweenTheReadAndTheHoldIsLeftAlone() throws Exception {
        var txn = prepare(fullSnapshot("payload"));
        var resolvedByTheMigration = new MigrationRecovery.Coordinator() {
            @Override
            public AutoCloseable tryHold(String entityId) {
                try {
                    wal.recordCommit(txn);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return () -> { };
            }

            @Override public boolean retryUnresolvedWal() { return true; }
            @Override public void markWalResolved(UUID transactionId) { }
        };
        var racing = new MigrationRecovery(wal, () -> new HashMap<>(stores), resolvedByTheMigration);

        var resolutions = racing.recover();

        assertEquals(Outcome.ALREADY_RESOLVED, resolutions.getFirst().outcome());
        assertEquals(0, source.addCalls.get(), "nothing is rebuilt from a resolved transaction");
        assertEquals(1, resolutionLines(wal, txn));
    }

    /** An orphaned transaction that an operator resolved since the pass read the WAL is left alone too. */
    @Test
    void anOrphanResolvedSinceTheReadIsLeftAlone() throws Exception {
        var txn = prepare(fullSnapshot("payload"));
        wal.recordOrphaned(txn, "test");
        var operator = new MigrationRecovery.Coordinator() {
            @Override
            public AutoCloseable tryHold(String entityId) {
                try {
                    wal.recordAbort(txn);  // written after the pass read the orphan list
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                return () -> { };
            }

            @Override public boolean retryUnresolvedWal() { return true; }
            @Override public void markWalResolved(UUID transactionId) { }
        };
        var racing = new MigrationRecovery(wal, () -> new HashMap<>(stores), operator);

        var resolutions = racing.retryOrphaned();

        assertEquals(Outcome.ALREADY_RESOLVED, resolutions.getFirst().outcome());
        assertEquals(0, source.addCalls.get(), "nothing is rebuilt from a resolved transaction");
        assertEquals(TransactionState.MigrationPhase.ABORT, wal.loadResolutions().get(txn));
    }

    /** A transaction the open half orphans is reported once by a pass, not again by its orphaned half. */
    @Test
    void aPassReportsANewlyOrphanedTransactionOnce() throws Exception {
        prepare(fullSnapshot("payload"));
        source.entities.put(ENTITY, fullSnapshot("payload"));
        dest.entities.put(ENTITY, fullSnapshot("payload"));  // two copies: ORPHANED

        var first = recovery.pass(10);

        assertEquals(1, first.size(), "one transaction, one resolution: " + first);
        assertEquals(Outcome.ESCALATED, first.getFirst().outcome());
        var again = recovery.pass(10);
        assertEquals(1, again.size(), "the next pass looks at the orphan once");
        assertEquals(Outcome.ESCALATED, again.getFirst().outcome());
    }

    /**
     * Recovery holds the mutation lock of the stores' bubbles while it asks and acts: a grid move that has taken the
     * entity out of one bubble and not yet put it in the next is not mistaken for a lost entity.
     */
    @Test
    void recoveryWaitsForABubbleMutationLock() throws Exception {
        var bubbleA = new com.hellblazer.luciferase.simulation.von.Bubble(UUID.randomUUID(), (byte) 12, 10L,
                                                                         org.mockito.Mockito.mock(
                                                                         com.hellblazer.luciferase.simulation.von.Transport.class));
        var bubbleB = new com.hellblazer.luciferase.simulation.von.Bubble(UUID.randomUUID(), (byte) 12, 10L,
                                                                         org.mockito.Mockito.mock(
                                                                         com.hellblazer.luciferase.simulation.von.Transport.class));
        var a = new LocalBubbleReference(bubbleA, clock);
        var b = new LocalBubbleReference(bubbleB, clock);
        bubbleA.addEntity(ENTITY, new Point3f(1, 2, 3), "payload");
        var txn = UUID.randomUUID();
        wal.recordPrepare(new TransactionState(txn, ENTITY, a.getBubbleId(), b.getBubbleId(), a.getBubbleId(),
                                               b.getBubbleId(),
                                               TransactionState.SerializedSnapshot.from(fullSnapshot("payload")),
                                               UUID.randomUUID(), TransactionState.MigrationPhase.PREPARE, 1_000L));
        var local = new MigrationRecovery(wal, () -> Map.of(a.getBubbleId(), a, b.getBubbleId(), b), coordinator);
        var lock = bubbleA.getMutationLock();
        var done = new java.util.concurrent.atomic.AtomicReference<List<MigrationRecovery.Resolution>>();
        var worker = new Thread(() -> {
            try {
                done.set(local.recover());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "recovery");

        lock.lock();  // a grid move of the entity is in progress
        try {
            worker.start();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!lock.hasQueuedThreads() && worker.isAlive() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(worker.isAlive() && lock.hasQueuedThreads(), "recovery waits for the bubble's mutation lock");
            assertEquals(1, wal.loadIncomplete().size(), "nothing was decided while the lock was held");
        } finally {
            lock.unlock();
        }
        worker.join(60_000);
        assertFalse(worker.isAlive(), "thread did not finish");

        assertNotNull(done.get());
        assertEquals(Outcome.ALREADY_AT_SOURCE, done.get().getFirst().outcome());
        assertTrue(wal.loadIncomplete().isEmpty());
    }
}
