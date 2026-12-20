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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.hellblazer.luciferase.simulation.distributed.migration.MigrationAwait.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Idempotency-key lifetime (Luciferase-2yer2): the (entity, source, dest) key must block a duplicate of an
 * in-flight migration but must not outlive a successful one, or a legitimate later migration between the
 * same pair is rejected until the token expires.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class CrossProcessMigrationIdempotencyTest {

    private static final String ENTITY = "idem-entity";

    private TestClock             clock;
    private MigrationMetrics      metrics;
    private CrossProcessMigration migration;
    private ClockedBubble         a;
    private ClockedBubble         b;
    private IdempotencyStore      dedup;
    private CrossProcessMigration peer;

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000L);
        metrics = new MigrationMetrics();
        dedup = new IdempotencyStore();
        migration = new CrossProcessMigration(dedup, metrics, MigrationConfig.defaults());
        migration.setClock(clock);
        a = new ClockedBubble(clock);
        b = new ClockedBubble(clock);
        a.put(ENTITY);
    }

    @AfterEach
    void tearDown() {
        migration.stop();
        if (peer != null) {
            peer.stop();
        }
    }

    /** A->B, B->A, A->B: the third hop repeats the first hop's key and must not be rejected. */
    @Test
    void sequentialMigrationsBetweenTheSamePairSucceed() throws Exception {
        var first = await(migration.migrate(ENTITY, a, b));
        assertTrue(first.success(), "A->B: " + first.reason());
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));

        var back = await(migration.migrate(ENTITY, b, a));
        assertTrue(back.success(), "B->A: " + back.reason());
        assertTrue(a.holds(ENTITY) && !b.holds(ENTITY));

        var again = await(migration.migrate(ENTITY, a, b));
        assertTrue(again.success(), "second A->B must not be rejected by the first A->B's key: " + again.reason());
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY), "entity must end at B only");
        assertEquals(3, metrics.getSuccessfulMigrations());
    }

    /**
     * Duplicates submitted while the first migration is in flight are rejected, every one of them. The
     * first migration is held in flight by issuing the duplicates from inside the destination's add.
     * The duplicates go through a second coordinator that shares the idempotency store: it has its own
     * controller thread (so the blocking get cannot deadlock the first one's) and its own lock map, so
     * only the idempotency key stands in the way. Within one coordinator a duplicate cannot interleave
     * with the migration at all, because PREPARE and COMMIT run inside a single controller event.
     */
    @Test
    void duplicatesOfAnInFlightMigrationAreAllRejected() throws Exception {
        peer = new CrossProcessMigration(dedup, new MigrationMetrics(), MigrationConfig.defaults());
        peer.setClock(clock);
        var duplicateReasons = new ArrayList<String>();
        b.onAdd = () -> {
            for (int i = 0; i < 2; i++) {
                try {
                    var dup = await(peer.migrate(ENTITY, a, b));
                    duplicateReasons.add(dup.success() ? "SUCCESS" : dup.reason());
                } catch (Exception e) {
                    duplicateReasons.add(e.toString());
                }
            }
        };

        var result = await(migration.migrate(ENTITY, a, b));

        assertTrue(result.success(), "the original migration must still succeed: " + result.reason());
        assertEquals(List.of("ALREADY_APPLIED", "ALREADY_APPLIED"), duplicateReasons,
                     "each duplicate of the in-flight migration must be rejected, "
                     + "and rejecting one must not release the original's key");
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));
    }

    // ---- Luciferase-x42ck: the caller's request id ----

    /** A retry with the same id, after the first migration succeeded, returns that success and moves nothing. */
    @Test
    void retryWithTheSameRequestIdReturnsTheStoredSuccessWithoutReExecuting() throws Exception {
        var id = UUID.randomUUID();

        var first = await(migration.migrate(id, ENTITY, a, b));
        var retry = await(migration.migrate(id, ENTITY, a, b));

        assertTrue(first.success(), first.reason());
        assertSame(first, retry, "a retry gets the first request's own result");
        assertEquals(1, metrics.getSuccessfulMigrations(), "the retry must not run a second migration");
        assertEquals(1, b.addCalls.get());
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));
    }

    /**
     * A delayed duplicate of A to B that arrives after B to A has brought the entity back is a no-op: the
     * entity stays at A. Without the request id the duplicate is a new migration and moves it to B again.
     */
    @Test
    void delayedDuplicateAfterRoundTripLeavesTheEntityWhereItIs() throws Exception {
        var forward = UUID.randomUUID();
        var backward = UUID.randomUUID();

        assertTrue(await(migration.migrate(forward, ENTITY, a, b)).success());
        assertTrue(await(migration.migrate(backward, ENTITY, b, a)).success());
        var delayed = await(migration.migrate(forward, ENTITY, a, b));

        assertTrue(delayed.success(), "the duplicate gets the stored answer");
        assertTrue(a.holds(ENTITY) && !b.holds(ENTITY), "the entity must stay at A");
        assertEquals(2, metrics.getSuccessfulMigrations());
    }

    /** A to B, B to A, A to B with three distinct ids are three migrations. */
    @Test
    void threeHopsWithDistinctIdsAllRun() throws Exception {
        assertTrue(await(migration.migrate(UUID.randomUUID(), ENTITY, a, b)).success());
        assertTrue(await(migration.migrate(UUID.randomUUID(), ENTITY, b, a)).success());
        assertTrue(await(migration.migrate(UUID.randomUUID(), ENTITY, a, b)).success());

        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));
        assertEquals(3, metrics.getSuccessfulMigrations());
    }

    /** A request that failed is forgotten: the same id may be used again and runs. */
    @Test
    void failedRequestIsForgottenAndTheIdRunsAgain() throws Exception {
        var id = UUID.randomUUID();
        b.rejectAdds = true;

        var failed = await(migration.migrate(id, ENTITY, a, b));
        assertFalse(failed.success());
        assertTrue(a.holds(ENTITY), "the failed migration was rolled back");

        b.rejectAdds = false;
        var retried = await(migration.migrate(id, ENTITY, a, b));

        assertTrue(retried.success(), "the failure must not be stored under the id: " + retried.reason());
        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));
    }

    /** A stored success lasts the store's time to live; after it the id is a new request. */
    @Test
    void storedSuccessExpiresAfterTheTimeToLive() throws Exception {
        var store = new IdempotencyStore(60_000L);
        store.setClock(clock);
        var id = UUID.randomUUID();
        var m = new CrossProcessMigration(store, new MigrationMetrics(), MigrationConfig.defaults());
        m.setClock(clock);
        try {
            assertTrue(await(m.migrate(id, ENTITY, a, b)).success());
            clock.advance(59_000L);
            assertSame(await(m.migrate(id, ENTITY, a, b)),
                       await(m.migrate(id, ENTITY, a, b)), "within the TTL it is stored");
            assertEquals(1, b.addCalls.get());

            clock.advance(2_000L);
            var again = await(m.migrate(id, ENTITY, b, a));

            assertTrue(again.success(), "past the TTL the id is a new request: " + again.reason());
            assertTrue(a.holds(ENTITY) && !b.holds(ENTITY), "and it ran");
        } finally {
            m.stop();
        }
    }

    /** The TTL boundary: a stored success is still returned at exactly the TTL, and gone one millisecond later. */
    @Test
    void storedSuccessLastsExactlyTheTimeToLive() throws Exception {
        var store = new IdempotencyStore(60_000L);
        store.setClock(clock);
        var id = UUID.randomUUID();
        var m = new CrossProcessMigration(store, new MigrationMetrics(), MigrationConfig.defaults());
        m.setClock(clock);
        try {
            var first = await(m.migrate(id, ENTITY, a, b));
            assertTrue(first.success());

            clock.advance(60_000L);
            assertSame(first, await(m.migrate(id, ENTITY, a, b)), "at exactly the TTL it is stored");
            assertEquals(1, b.addCalls.get());

            clock.advance(1L);
            var again = await(m.migrate(id, ENTITY, b, a));
            assertNotSame(first, again, "one millisecond past the TTL the id is a new request");
            assertTrue(a.holds(ENTITY) && !b.holds(ENTITY), "and it ran");
        } finally {
            m.stop();
        }
    }

    /** An id belongs to one migration: reusing it for another entity fails, and the first one's result is kept. */
    @Test
    void requestIdReusedForAnotherMigrationIsRefused() throws Exception {
        var id = UUID.randomUUID();
        a.put("other-entity");
        var first = await(migration.migrate(id, ENTITY, a, b));
        assertTrue(first.success());

        var reuse = await(migration.migrate(id, "other-entity", a, b));

        assertFalse(reuse.success());
        assertEquals("REQUEST_ID_REUSED", reuse.reason());
        assertEquals("other-entity", reuse.entityId());
        assertTrue(a.holds("other-entity"), "the other entity did not move");
        assertSame(first, await(migration.migrate(id, ENTITY, a, b)),
                   "the first migration's stored result is unchanged");
        assertEquals(1, metrics.getSuccessfulMigrations());
    }

    /** The store refuses an id reused with a different source or destination, and treats it as the same id only once. */
    @Test
    void claimOfALiveIdWithDifferentParametersIsNotTheOwner() {
        var id = UUID.randomUUID();
        var src = UUID.randomUUID();
        var dst = UUID.randomUUID();
        var first = dedup.claimRequest(id, ENTITY, src, dst);

        var otherDest = dedup.claimRequest(id, ENTITY, src, UUID.randomUUID());
        var otherEntity = dedup.claimRequest(id, "x", src, dst);

        assertTrue(first.owner());
        assertFalse(otherDest.owner());
        assertFalse(otherEntity.owner());
        assertEquals("REQUEST_ID_REUSED", otherDest.future().join().reason());
        assertEquals("REQUEST_ID_REUSED", otherEntity.future().join().reason());
        assertNotSame(first.future(), otherDest.future());
        assertFalse(first.future().isDone(), "the original request is untouched");
    }

    /** A late completion of an old claim does not drop the entry a newer claim stored under the same id. */
    @Test
    void lateCompletionOfAnOldClaimDoesNotDropANewerClaim() {
        var id = UUID.randomUUID();
        var src = UUID.randomUUID();
        var dst = UUID.randomUUID();
        var old = dedup.claimRequest(id, ENTITY, src, dst);
        var failure = MigrationResult.failure(ENTITY, "X");
        old.future().complete(failure);
        dedup.completeRequest(id, old.future(), failure);
        var fresh = dedup.claimRequest(id, ENTITY, src, dst);
        assertTrue(fresh.owner());

        dedup.completeRequest(id, old.future(), failure);  // the old claim reports again, late

        var joined = dedup.claimRequest(id, ENTITY, src, dst);
        assertFalse(joined.owner(), "the newer claim is still in flight");
        assertSame(fresh.future(), joined.future());
    }

    /** The coordinator's 60 second pass forgets finished requests: the table does not grow without bound. */
    @Test
    void maintenancePassForgetsExpiredRequests() throws Exception {
        var store = new IdempotencyStore(60_000L);
        var m = new CrossProcessMigration(store, new MigrationMetrics(), MigrationConfig.defaults());
        m.setClock(clock);  // also the store's clock
        try {
            assertTrue(await(m.migrate(UUID.randomUUID(), ENTITY, a, b)).success());
            assertEquals(1, store.requestCount());

            m.triggerMaintenanceForTesting();
            assertEquals(1, store.requestCount(), "within the TTL the request is kept");

            clock.advance(61_000L);
            m.triggerMaintenanceForTesting();
            assertEquals(0, store.requestCount(), "past the TTL the pass forgets it");
        } finally {
            m.stop();
        }
    }

    /** An in-flight request: a repeat of its id joins the same future instead of starting another. */
    @Test
    void repeatOfAnInFlightRequestJoinsTheSameFuture() {
        var id = UUID.randomUUID();
        var src = UUID.randomUUID();
        var dst = UUID.randomUUID();
        var first = dedup.claimRequest(id, ENTITY, src, dst);
        var second = dedup.claimRequest(id, ENTITY, src, dst);

        assertTrue(first.owner());
        assertFalse(second.owner());
        assertSame(first.future(), second.future());

        var failure = MigrationResult.failure(ENTITY, "X");
        first.future().complete(failure);
        dedup.completeRequest(id, first.future(), failure);
        var afterFailure = dedup.claimRequest(id, ENTITY, src, dst);
        assertTrue(afterFailure.owner(), "a failed request is forgotten");
    }

    /** A bubble with no entity store in this process: the migration fails loudly and the request is forgotten. */
    @Test
    void sourceThatIsNotAnEntityStoreFailsAndTheRequestCanBeRetried() throws Exception {
        var plain = new PlainBubble();
        var id = UUID.randomUUID();

        var result = await(migration.migrate(id, ENTITY, plain, b));
        assertFalse(result.success());
        assertEquals("NO_ENTITY_STORE", result.reason());

        var retry = await(migration.migrate(id, ENTITY, a, b));
        assertTrue(retry.success(), "the failed request left nothing under its id: " + retry.reason());
    }

    /** A bubble that is not an EntityStoreOperations. */
    private static final class PlainBubble implements BubbleReference {
        private final UUID id = UUID.randomUUID();

        @Override public boolean isLocal() { return false; }
        @Override public LocalBubbleReference asLocal() { return null; }
        @Override public RemoteBubbleProxy asRemote() { throw new IllegalStateException("Not remote"); }
        @Override public UUID getBubbleId() { return id; }
        @Override public Point3d getPosition() { return new Point3d(); }
        @Override public Set<UUID> getNeighbors() { return new HashSet<>(); }
    }

    /**
     * Cleanup forgets finished requests and keeps one that is still running, however old: forgetting it would let
     * a retry of the same id start a second migration of the entity beside the first.
     */
    @Test
    void cleanupKeepsAnInFlightRequest() {
        var store = new IdempotencyStore(60_000L);
        store.setClock(clock);
        var id = UUID.randomUUID();
        var first = store.claimRequest(id, ENTITY, a.id, b.id);
        assertTrue(first.owner(), "the first claim owns the request");

        store.cleanup();
        var second = store.claimRequest(id, ENTITY, a.id, b.id);
        assertFalse(second.owner(), "the request is still running: a repeat gets its future");
        assertSame(first.future(), second.future());

        clock.advance(10 * 60_000L);  // far past the time to live
        store.cleanup();
        var third = store.claimRequest(id, ENTITY, a.id, b.id);
        assertFalse(third.owner(), "age does not matter to a request that has not finished");
        assertSame(first.future(), third.future());
        assertEquals(1, store.requestCount());

        // finished with a failure: cleanup forgets it (a failure is not stored at all)
        first.future().complete(MigrationResult.failure(ENTITY, "FAILED"));
        store.cleanup();
        assertEquals(0, store.requestCount());
        assertTrue(store.claimRequest(id, ENTITY, a.id, b.id).owner(), "after it finished the id is free again");
    }
}
