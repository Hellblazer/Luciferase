/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.hellblazer.luciferase.simulation.ghost.GhostLifecycleStateMachine.State;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for GhostLifecycleStateMachine - Layer 1 causality component for ghost state transitions.
 * <p>
 * GhostLifecycleStateMachine manages ghost lifecycle:
 * - State transitions: CREATED → ACTIVE → STALE → EXPIRED
 * - TTL management (configurable, default 500ms)
 * - Staleness detection (configurable threshold)
 * - Thread-safe concurrent operations
 * - Clock injection for deterministic testing
 * <p>
 * Test coverage:
 * - State transitions and lifecycle
 * - TTL expiration
 * - Staleness detection
 * - Clock injection
 * - Thread safety
 * - Metrics callbacks
 *
 * @author hal.hildebrand
 */
class GhostLifecycleStateMachineTest {

    private GhostLifecycleStateMachine lifecycle;
    private TestClock testClock;

    @BeforeEach
    void setUp() {
        lifecycle = new GhostLifecycleStateMachine();
        testClock = new TestClock(0L);
        testClock.setTime(1000L);
        lifecycle.setClock(testClock);
    }

    @Test
    void testInitialization() {
        assertEquals(0, lifecycle.getActiveGhostCount());
        assertTrue(lifecycle.findExpired(Long.MAX_VALUE).isEmpty(), "nothing to expire");
        assertNull(lifecycle.getState("unknown"));
        assertEquals(500L, lifecycle.getTtlMillis());
        assertEquals(300L, lifecycle.getStalenessThresholdMillis());
    }

    @Test
    void testCreateGhost() {
        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();
        var timestamp = 1000L;

        lifecycle.onCreate(entityId, sourceBubbleId, timestamp);

        var state = lifecycle.getState(entityId);
        assertEquals(GhostLifecycleStateMachine.State.CREATED, state,
                    "New ghost should be in CREATED state");
    }

    @Test
    void testCreatedToActiveTransition() {
        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        // Create ghost
        lifecycle.onCreate(entityId, sourceBubbleId, 1000L);
        assertEquals(GhostLifecycleStateMachine.State.CREATED, lifecycle.getState(entityId));

        // First update transitions to ACTIVE
        lifecycle.onUpdate(entityId, 1100L);
        assertEquals(GhostLifecycleStateMachine.State.ACTIVE, lifecycle.getState(entityId),
                    "First update should transition ghost to ACTIVE");
    }

    @Test
    void testActiveToStaleTransition() {
        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        lifecycle.onCreate(entityId, sourceBubbleId, 1000L);
        lifecycle.onUpdate(entityId, 1000L); // CREATED → ACTIVE

        // Advance time beyond staleness threshold (300ms default)
        testClock.setTime(1501L);

        assertTrue(lifecycle.isStale(entityId, testClock.currentTimeMillis()),
                  "Ghost should be stale after 501ms (threshold 300ms)");
    }

    @Test
    void testActiveToExpiredTransition() {
        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        lifecycle.onCreate(entityId, sourceBubbleId, 1000L);
        lifecycle.onUpdate(entityId, 1000L); // CREATED → ACTIVE

        // Advance time beyond TTL (500ms default)
        testClock.setTime(1600L);

        assertTrue(lifecycle.isExpired(entityId, testClock.currentTimeMillis()),
                  "Ghost should be expired after 600ms (TTL 500ms)");
    }

    @Test
    void testFindExpiredGhosts() {
        var entityId1 = "entity1";
        var entityId2 = "entity2";
        var entityId3 = "entity3";
        var sourceBubbleId = UUID.randomUUID();

        // Create ghosts at different times
        lifecycle.onCreate(entityId1, sourceBubbleId, 1000L);
        lifecycle.onCreate(entityId2, sourceBubbleId, 1200L);
        lifecycle.onCreate(entityId3, sourceBubbleId, 1400L);

        lifecycle.onUpdate(entityId1, 1000L);
        lifecycle.onUpdate(entityId2, 1200L);
        lifecycle.onUpdate(entityId3, 1400L);

        // Advance time to expire entity1 and entity2 (TTL 500ms)
        testClock.setTime(1800L); // entity1 expired (1800 - 1000 = 800ms > 500ms)
                                    // entity2 expired (1800 - 1200 = 600ms > 500ms)
                                    // entity3 not expired (1800 - 1400 = 400ms < 500ms)

        var expired = lifecycle.findExpired(testClock.currentTimeMillis());

        assertEquals(2, expired.size(), "Should find 2 expired ghosts");
        assertTrue(expired.contains(entityId1), "Entity1 should be expired");
        assertTrue(expired.contains(entityId2), "Entity2 should be expired");
        assertFalse(expired.contains(entityId3), "Entity3 should NOT be expired");
    }

    @Test
    void testExpireStaleGhosts() {
        var entityId1 = "entity1";
        var entityId2 = "entity2";
        var sourceBubbleId = UUID.randomUUID();

        lifecycle.onCreate(entityId1, sourceBubbleId, 1000L);
        lifecycle.onCreate(entityId2, sourceBubbleId, 1200L);

        lifecycle.onUpdate(entityId1, 1000L);
        lifecycle.onUpdate(entityId2, 1200L);

        // Advance time to expire entity1 only
        testClock.setTime(1600L);

        var expiredCount = lifecycle.expireStaleGhosts(testClock.currentTimeMillis());

        assertEquals(1, expiredCount, "Should expire 1 ghost");
        assertNull(lifecycle.getState(entityId1), "Entity1 should be removed");
        assertNotNull(lifecycle.getState(entityId2), "Entity2 should still exist");
    }

    @Test
    void testRemoveGhost() {
        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        lifecycle.onCreate(entityId, sourceBubbleId, 1000L);
        assertNotNull(lifecycle.getState(entityId), "Ghost should exist");

        lifecycle.remove(entityId);
        assertNull(lifecycle.getState(entityId), "Ghost should be removed");
    }

    @Test
    void testCustomTTL() {
        var customLifecycle = new GhostLifecycleStateMachine(1000L, 600L); // TTL=1000ms, staleness=600ms
        customLifecycle.setClock(testClock);

        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        customLifecycle.onCreate(entityId, sourceBubbleId, 1000L);
        customLifecycle.onUpdate(entityId, 1000L);

        // After 700ms: stale but not expired
        testClock.setTime(1700L);
        assertTrue(customLifecycle.isStale(entityId, testClock.currentTimeMillis()),
                  "Ghost should be stale after 700ms (threshold 600ms)");
        assertFalse(customLifecycle.isExpired(entityId, testClock.currentTimeMillis()),
                   "Ghost should NOT be expired after 700ms (TTL 1000ms)");

        // After 1100ms: expired
        testClock.setTime(2100L);
        assertTrue(customLifecycle.isExpired(entityId, testClock.currentTimeMillis()),
                  "Ghost should be expired after 1100ms (TTL 1000ms)");
    }

    @Test
    void testConcurrentOperations() throws Exception {
        int threadCount = 10;
        int operationsPerThread = 100;
        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(threadCount);
        var sourceBubbleId = UUID.randomUUID();

        for (int t = 0; t < threadCount; t++) {
            final int threadId = t;
            executor.submit(() -> {
                try {
                    for (int i = 0; i < operationsPerThread; i++) {
                        var entityId = "entity-" + threadId + "-" + i;
                        lifecycle.onCreate(entityId, sourceBubbleId, 1000L);
                        lifecycle.onUpdate(entityId, 1100L);
                        lifecycle.getState(entityId);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS), "All threads should complete");
        executor.shutdown();

        // Verify all operations completed without exceptions
        // Total expected: threadCount * operationsPerThread
        var expired = lifecycle.findExpired(Long.MAX_VALUE);
        assertEquals(threadCount * operationsPerThread, expired.size(),
                    "All entities should be tracked");
    }

    @Test
    void testMetricsCallback() {
        var metricsCallback = new TestMetricsCallback();
        lifecycle.setMetrics(metricsCallback);

        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        lifecycle.onCreate(entityId, sourceBubbleId, 1000L);
        assertEquals(1, metricsCallback.createCount.get(), "onCreate should trigger metrics");

        lifecycle.onUpdate(entityId, 1100L);
        assertEquals(1, metricsCallback.updateCount.get(), "onUpdate should trigger metrics");

        testClock.setTime(1601L); // 1601 - 1100 = 501ms > 500ms TTL
        lifecycle.expireStaleGhosts(testClock.currentTimeMillis());
        assertEquals(1, metricsCallback.expireCount.get(), "expireStaleGhosts should trigger metrics");
    }

    @Test
    void testGetLifecycleState() {
        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        lifecycle.onCreate(entityId, sourceBubbleId, 1000L);

        var lifecycleState = lifecycle.getLifecycleState(entityId);
        assertNotNull(lifecycleState, "Lifecycle state should exist");
        assertEquals(entityId, lifecycleState.entityId());
        assertEquals(GhostLifecycleStateMachine.State.CREATED, lifecycleState.state());
        assertEquals(1000L, lifecycleState.createdAt());
        assertEquals(1000L, lifecycleState.lastUpdateAt());
        assertEquals(sourceBubbleId, lifecycleState.sourceBubbleId());
    }

    @Test
    void testIsStaleReturnsFalseForNonExistentGhost() {
        assertFalse(lifecycle.isStale("nonexistent", 1000L),
                   "isStale should return false for nonexistent ghost");
    }

    @Test
    void testIsExpiredReturnsFalseForNonExistentGhost() {
        assertFalse(lifecycle.isExpired("nonexistent", 1000L),
                   "isExpired should return false for nonexistent ghost");
    }

    @Test
    void testClockSkewHandling() {
        var entityId = "entity1";
        var sourceBubbleId = UUID.randomUUID();

        lifecycle.onCreate(entityId, sourceBubbleId, 2000L);
        lifecycle.onUpdate(entityId, 2000L);

        // Simulate clock going backward
        testClock.setTime(1500L);

        assertFalse(lifecycle.isStale(entityId, testClock.currentTimeMillis()),
                   "Should handle negative time delta gracefully (not stale)");
        assertFalse(lifecycle.isExpired(entityId, testClock.currentTimeMillis()),
                   "Should handle negative time delta gracefully (not expired)");
    }

    /**
     * Verify that no-arg overloads (isStale/isExpired/expireStaleGhosts/expireStaleGhostsReturningIds)
     * read the injected clock rather than being dead code.  Advancing testClock across each
     * boundary must flip the result without passing a time argument.
     */
    @Test
    void testNoArgOverloadsReadInjectedClock() {
        var entityId = "entity-noarg";
        var sourceBubbleId = UUID.randomUUID();

        // Create at t=1000, update (CREATED → ACTIVE) at t=1000.
        // Default staleness threshold = 300ms, TTL = 500ms.
        lifecycle.onCreate(entityId, sourceBubbleId, testClock.currentTimeMillis());
        lifecycle.onUpdate(entityId, testClock.currentTimeMillis());

        // Clock still at 1000 — not yet stale or expired.
        assertFalse(lifecycle.isStale(entityId),
                    "isStale() no-arg: should be false before threshold");
        assertFalse(lifecycle.isExpired(entityId),
                    "isExpired() no-arg: should be false before TTL");

        // Advance clock past staleness threshold (500ms) and TTL (500ms).
        testClock.setTime(1501L);

        assertTrue(lifecycle.isStale(entityId),
                   "isStale() no-arg: clock advance must flip to true (clock is live)");
        assertTrue(lifecycle.isExpired(entityId),
                   "isExpired() no-arg: clock advance must flip to true (clock is live)");

        // expireStaleGhosts() no-arg should remove the expired ghost.
        var removedIds = lifecycle.expireStaleGhostsReturningIds();
        assertFalse(removedIds.isEmpty(),
                    "expireStaleGhostsReturningIds() no-arg: must remove the expired ghost");
        assertTrue(removedIds.contains(entityId),
                   "expireStaleGhostsReturningIds() no-arg: returned list must contain entityId");

        // Ghost is gone — isStale/isExpired must now return false.
        assertFalse(lifecycle.isStale(entityId),
                    "isStale() no-arg: false after removal");
        assertFalse(lifecycle.isExpired(entityId),
                    "isExpired() no-arg: false after removal");

        // Verify expireStaleGhosts() (count-returning overload) via a fresh ghost.
        var entityId2 = "entity-noarg-2";
        testClock.setTime(2000L);
        lifecycle.onCreate(entityId2, sourceBubbleId, testClock.currentTimeMillis());
        lifecycle.onUpdate(entityId2, testClock.currentTimeMillis());
        testClock.setTime(2501L);
        int count = lifecycle.expireStaleGhosts();
        assertEquals(1, count, "expireStaleGhosts() no-arg: must expire exactly 1 ghost");
    }

    // ===== Luciferase-7wzml.202: STALE warning window — getState() is authoritative =====

    /**
     * Verifies that the default configuration gives STALE a real non-zero warning window
     * (DEFAULT_STALENESS_THRESHOLD_MS 300ms < DEFAULT_TTL_MS 500ms), and that
     * {@code getState()} returns STALE during the window and EXPIRED after TTL.
     * <p>
     * Before the fix STALE and EXPIRED fired at the same instant (both thresholds were 500ms);
     * getState() also never returned STALE or EXPIRED regardless of time.
     */
    @Test
    void testDefaultStalenessWindowIsNonZero() {
        // Verify the constants themselves encode a meaningful warning gap
        assertTrue(GhostLifecycleStateMachine.DEFAULT_STALENESS_THRESHOLD_MS
                       < GhostLifecycleStateMachine.DEFAULT_TTL_MS,
                   "DEFAULT_STALENESS_THRESHOLD_MS must be < DEFAULT_TTL_MS (non-zero warning window)");
    }

    @Test
    void testGetStateReturnsStaleDuringWarningWindow() {
        // Custom lifecycle with explicit 300ms stale / 500ms TTL
        var lc = new GhostLifecycleStateMachine(500L, 300L);
        lc.setClock(testClock);

        var id = "stale-window";
        var bubble = UUID.randomUUID();

        testClock.setTime(1000L);
        lc.onCreate(id, bubble, 1000L);
        lc.onUpdate(id, 1000L);   // → ACTIVE, lastUpdate = 1000

        // t=1350: 350ms > 300ms threshold, < 500ms TTL → STALE
        testClock.setTime(1350L);
        assertEquals(State.STALE, lc.getState(id),
                     "getState() must return STALE during the 300–500ms warning window");
        assertTrue(lc.isStale(id), "isStale() must agree with getState()=STALE");
        assertFalse(lc.isExpired(id), "isExpired() must be false before TTL");

        // t=1501: 501ms > 500ms TTL → EXPIRED
        testClock.setTime(1501L);
        assertEquals(State.EXPIRED, lc.getState(id),
                     "getState() must return EXPIRED past TTL");
        assertTrue(lc.isExpired(id), "isExpired() must agree with getState()=EXPIRED");
    }

    @Test
    void testGetStateReturnsFreshStateBeforeThreshold() {
        var id = "fresh-entity";
        var bubble = UUID.randomUUID();

        testClock.setTime(1000L);
        lifecycle.onCreate(id, bubble, 1000L);

        // CREATED state before first update
        assertEquals(State.CREATED, lifecycle.getState(id),
                     "getState() must return CREATED before first update");

        // First update → ACTIVE
        lifecycle.onUpdate(id, 1000L);
        assertEquals(State.ACTIVE, lifecycle.getState(id),
                     "getState() must return ACTIVE after first update (time still at threshold)");
    }

    // Helper class for metrics testing
    private static class TestMetricsCallback implements GhostLifecycleStateMachine.GhostLifecycleMetrics {
        final AtomicInteger createCount = new AtomicInteger(0);
        final AtomicInteger updateCount = new AtomicInteger(0);
        final AtomicInteger expireCount = new AtomicInteger(0);

        @Override
        public void onGhostCreated(String entityId) {
            createCount.incrementAndGet();
        }

        @Override
        public void onGhostUpdated(String entityId) {
            updateCount.incrementAndGet();
        }

        @Override
        public void onGhostExpired(String entityId) {
            expireCount.incrementAndGet();
        }
    }

    /**
     * The expiry scan judges each ghost from the state it is holding and does not look it up again by id
     * (Luciferase-8znoq.71): it runs on every tick, over every ghost.
     */
    @Test
    void findExpiredJudgesEachGhostWithoutASecondLookup() {
        var lookups = new AtomicInteger();
        var machine = new GhostLifecycleStateMachine() {
            @Override
            public boolean isExpired(String entityId, long currentTime) {
                lookups.incrementAndGet();
                return super.isExpired(entityId, currentTime);
            }
        };
        var bubble = UUID.randomUUID();
        machine.onCreate("older-than-ttl", bubble, 1000L);
        machine.onCreate("at-ttl", bubble, 1001L);
        machine.onCreate("ahead-of-the-clock", bubble, 5000L);

        assertEquals(List.of("older-than-ttl"), machine.findExpired(1501L));
        assertEquals(0, lookups.get(), "the scan looked ghosts up again");
    }

    /**
     * The scan and the removal are two steps, and an update can land between them (Luciferase-8znoq.71): the ghost is
     * removed only if it is still expired when it is removed.
     */
    @Test
    @Timeout(60)
    void aGhostUpdatedBetweenTheExpiryScanAndTheRemovalIsKept() throws InterruptedException {
        var scanned = new CountDownLatch(1);
        var updated = new CountDownLatch(1);
        var machine = new GhostLifecycleStateMachine() {
            @Override
            public List<String> findExpired(long currentTime) {
                var expired = super.findExpired(currentTime);
                scanned.countDown();
                try {
                    assertTrue(updated.await(10, TimeUnit.SECONDS), "the update never ran");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return expired;
            }
        };
        var bubble = UUID.randomUUID();
        machine.onCreate("updated", bubble, 1000L);
        machine.onCreate("silent", bubble, 1000L);
        var removed = new AtomicReference<List<String>>();
        var expiry = Thread.ofPlatform().daemon().start(() -> removed.set(machine.expireStaleGhostsReturningIds(2000L)));

        assertTrue(scanned.await(10, TimeUnit.SECONDS), "the scan never ran");
        machine.onUpdate("updated", 2000L);
        updated.countDown();
        assertTrue(expiry.join(Duration.ofSeconds(10)), "the expiry did not finish");

        assertEquals(List.of("silent"), removed.get());
        assertNotNull(machine.getLifecycleState("updated"), "an updated ghost was removed");
        assertNull(machine.getLifecycleState("silent"));
    }

    /** The expiry check and the removal are one step: an update cannot land between them (Luciferase-8znoq.71). */
    @Test
    @Timeout(60)
    void anUpdateThatReturnsBeforeTheRemovalIsDecidedKeepsTheGhost() throws InterruptedException {
        var deciding = new Gate();
        var scanned = new AtomicBoolean();
        var machine = new GhostLifecycleStateMachine() {
            @Override
            public List<String> findExpired(long currentTime) {
                var expired = super.findExpired(currentTime);
                scanned.set(true);
                return expired;
            }

            @Override
            boolean isExpired(GhostLifecycleState state, long currentTime) {
                var expired = super.isExpired(state, currentTime);
                if (scanned.compareAndSet(true, false)) {   // the check made to remove, not the scan's
                    deciding.pass();
                }
                return expired;
            }
        };
        machine.onCreate("ghost", UUID.randomUUID(), 1000L);
        var expiry = Thread.ofPlatform().daemon().start(() -> machine.expireStaleGhostsReturningIds(2000L));
        deciding.awaitArrival();
        var updater = Thread.ofPlatform().daemon().start(() -> machine.onUpdate("ghost", 2000L));
        var held = GhostStateManagerExpiryRaceTest.awaitDoneOrBlockedBy(updater, expiry);
        deciding.open();
        assertTrue(expiry.join(Duration.ofSeconds(10)), "the expiry did not finish");
        assertTrue(updater.join(Duration.ofSeconds(10)), "the update did not finish");

        assertTrue(held || machine.getLifecycleState("ghost") != null,
                   "an update that returned before the removal was lost");
    }

    /** An expiry cannot take a ghost between the read and the write of a create-or-update (Luciferase-8znoq.71). */
    @Test
    @Timeout(60)
    void anExpiryDuringACreateOrUpdateDoesNotReportTheGhostItKeeps() throws InterruptedException {
        var merging = new Gate();
        var armed = new AtomicBoolean();
        var machine = new GhostLifecycleStateMachine() {
            @Override
            GhostLifecycleState refreshed(GhostLifecycleState existing, String entityId, UUID sourceBubbleId,
                                          long timestamp) {
                var next = super.refreshed(existing, entityId, sourceBubbleId, timestamp);
                if (armed.compareAndSet(true, false)) {
                    merging.pass();
                }
                return next;
            }
        };
        var bubble = UUID.randomUUID();
        machine.onCreate("ghost", bubble, 1000L);
        armed.set(true);
        var updater = Thread.ofPlatform().daemon().start(() -> machine.onCreateOrUpdate("ghost", bubble, 2000L));
        merging.awaitArrival();
        var removed = new AtomicReference<List<String>>();
        var expiry = Thread.ofPlatform().daemon().start(() -> removed.set(machine.expireStaleGhostsReturningIds(2000L)));
        GhostStateManagerExpiryRaceTest.awaitDoneOrBlockedBy(expiry, updater);
        merging.open();
        assertTrue(updater.join(Duration.ofSeconds(10)), "the update did not finish");
        assertTrue(expiry.join(Duration.ofSeconds(10)), "the expiry did not finish");

        assertEquals(List.of(), removed.get(), "the expiry reported a ghost that was being refreshed");
        assertEquals(2000L, machine.getLifecycleState("ghost").lastUpdateAt());
    }

    /** Holds the thread that passes through it until the test opens it. */
    private static final class Gate {
        private final CountDownLatch arrived = new CountDownLatch(1);
        private final CountDownLatch opened  = new CountDownLatch(1);

        void pass() {
            arrived.countDown();
            try {
                assertTrue(opened.await(30, TimeUnit.SECONDS), "never opened");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }

        void awaitArrival() throws InterruptedException {
            assertTrue(arrived.await(10, TimeUnit.SECONDS), "no thread reached the gate");
        }

        void open() {
            opened.countDown();
        }
    }
}
