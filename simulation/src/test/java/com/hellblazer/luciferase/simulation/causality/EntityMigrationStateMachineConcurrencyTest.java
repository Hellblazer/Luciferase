/**
 * Copyright (C) 2024 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.causality;

import com.hellblazer.luciferase.simulation.delos.mock.MockFirefliesView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Concurrency tests for EntityMigrationStateMachine
 *
 * Validates thread-safety under concurrent access patterns:
 * - Multiple threads transitioning same entity
 * - Concurrent view changes during migrations
 * - Concurrent entity initialization
 * - Metrics consistency under concurrency
 *
 * @author hal.hildebrand
 */
class EntityMigrationStateMachineConcurrencyTest {

    private MockFirefliesView<UUID> view;
    private EntityMigrationStateMachine fsm;
    private UUID entityId;

    @BeforeEach
    void setup() {
        view = new MockFirefliesView<>();
        fsm = new EntityMigrationStateMachine(new FirefliesViewMonitor(view, 3));
        entityId = UUID.randomUUID();
        fsm.initializeOwned(entityId);
        view.addMember(UUID.randomUUID());
    }

    @Test
    void testConcurrentTransitionsSameEntity() throws InterruptedException {
        // Multiple threads attempt transitions on same entity
        int threadCount = 10;
        var latch = new CountDownLatch(threadCount);
        var executor = Executors.newFixedThreadPool(threadCount);
        var successCount = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    // All threads try same transition
                    var result = fsm.transition(entityId, EntityMigrationState.MIGRATING_OUT);
                    if (result.success) {
                        successCount.incrementAndGet();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Should complete within timeout");
        executor.shutdown();

        // EXACTLY one thread must succeed (the single-owner invariant). assertTrue(>0) was vacuous: it passed
        // for 1..N successes, so a regression letting multiple concurrent OWNED->MIGRATING_OUT transitions
        // commit would go undetected (Luciferase-pja48).
        assertEquals(1, successCount.get(),
                     "Exactly one concurrent OWNED->MIGRATING_OUT transition must succeed (single-owner invariant)");

        // Final state should be consistent
        var finalState = fsm.getState(entityId);
        assertNotNull(finalState, "Entity should have a state");
    }

    /**
     * Transition to MIGRATING_OUT, retrying while the entity is not yet tracked: the initializing thread runs
     * concurrently, so a transition that arrives first finds nothing (fromState is null for "not found"). The
     * 10 s limit is a hang guard.
     */
    private void transitionOnceInitialized(UUID id) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (System.nanoTime() < deadline) {
                if (fsm.transition(id, EntityMigrationState.MIGRATING_OUT).fromState != null) {
                    return;
                }
                Thread.sleep(1);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void testConcurrentInitializeAndTransition() throws InterruptedException {
        // One thread initializing, others transitioning
        var entity2 = UUID.randomUUID();
        var entity3 = UUID.randomUUID();

        int threads = 6;
        var latch = new CountDownLatch(threads);
        var executor = Executors.newFixedThreadPool(threads);

        // Thread 1: Initialize entities
        executor.submit(() -> {
            try {
                fsm.initializeOwned(entity2);
                fsm.initializeOwned(entity3);
            } finally {
                latch.countDown();
            }
        });

        // Threads 2-4: Transition entity2
        for (int i = 0; i < 3; i++) {
            executor.submit(() -> {
                try {
                    transitionOnceInitialized(entity2);
                } finally {
                    latch.countDown();
                }
            });
        }

        // Threads 5-6: Transition entity3
        for (int i = 0; i < 2; i++) {
            executor.submit(() -> {
                try {
                    transitionOnceInitialized(entity3);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Should complete within timeout");
        executor.shutdown();

        // No stabilization delay: every task counts the latch down after its last FSM call, so the FSM state is
        // complete and visible here (CountDownLatch gives the happens-before edge).

        // Verify state consistency
        assertEquals(3, fsm.getEntityCount(), "Should have 3 entities");
        assertEquals(2, fsm.getEntitiesInMigration(), "Should have 2 in migration");
    }

    @Test
    void testConcurrentViewChangesDuringMigration() throws InterruptedException {
        // Initialize 20 entities in different states
        List<UUID> entities = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            var id = UUID.randomUUID();
            fsm.initializeOwned(id);
            entities.add(id);
        }

        // Start migrations on 10 entities
        for (int i = 0; i < 10; i++) {
            fsm.transition(entities.get(i), EntityMigrationState.MIGRATING_OUT);
        }

        var executor = Executors.newFixedThreadPool(5);
        var latch = new CountDownLatch(5);
        var viewChangeCount = new AtomicInteger(0);
        var transitionCount = new AtomicInteger(0);

        // Thread 1: Trigger view changes
        executor.submit(() -> {
            try {
                for (int i = 0; i < 10; i++) {
                    fsm.onViewChange();
                    viewChangeCount.incrementAndGet();
                    Thread.sleep(1);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                latch.countDown();
            }
        });

        // Threads 2-5: Attempt transitions during view changes
        for (int t = 0; t < 4; t++) {
            executor.submit(() -> {
                try {
                    for (int i = 10; i < 20; i++) {
                        var result = fsm.transition(entities.get(i), EntityMigrationState.MIGRATING_OUT);
                        if (result.success) {
                            transitionCount.incrementAndGet();
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Should complete within timeout");
        executor.shutdown();

        // Verify state consistency despite concurrent modifications
        // Setup initializes 1 entity, test initializes 20 more
        assertEquals(21, fsm.getEntityCount(), "All entities should be tracked");
        assertTrue(viewChangeCount.get() > 0, "View changes should occur");
        // Transitions may succeed or fail depending on timing, but shouldn't corrupt state
    }

    @Test
    void testMetricsConsistencyUnderConcurrency() throws InterruptedException {
        // Concurrent transitions should consistently update metrics
        int threads = 10;
        int transitionsPerThread = 5;
        var executor = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(threads);
        var entities = new ConcurrentHashMap<Integer, UUID>();

        // Initialize entities for each thread
        for (int i = 0; i < threads; i++) {
            var id = UUID.randomUUID();
            fsm.initializeOwned(id);
            entities.put(i, id);
        }

        long initialTransitions = fsm.getTotalTransitions();
        var refusedReturns = new AtomicInteger();

        // Each thread does transitions
        for (int t = 0; t < threads; t++) {
            final int threadId = t;
            executor.submit(() -> {
                try {
                    var id = entities.get(threadId);
                    // Transition chain: OWNED -> MIGRATING_OUT -> ROLLBACK_OWNED, which goes on to OWNED by itself
                    for (int i = 0; i < transitionsPerThread; i++) {
                        fsm.transition(id, EntityMigrationState.MIGRATING_OUT);
                        fsm.transition(id, EntityMigrationState.ROLLBACK_OWNED);
                        if (!fsm.transition(id, EntityMigrationState.OWNED).success) {
                            refusedReturns.incrementAndGet();
                        }
                        fsm.resetRetries(id);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Should complete within timeout");
        executor.shutdown();

        // Verify metrics
        long finalTransitions = fsm.getTotalTransitions();
        long expectedTransitions = initialTransitions + (threads * transitionsPerThread * 3);

        assertEquals(expectedTransitions, finalTransitions, "Each thread has its own entity, so none is lost");
        assertEquals(threads * transitionsPerThread, refusedReturns.get(), "Already OWNED by the time it is asked");
    }

    @Test
    void testConcurrentGetEntitiesInState() throws InterruptedException {
        // Initialize many entities
        int entityCount = 100;
        List<UUID> entities = new ArrayList<>();
        for (int i = 0; i < entityCount; i++) {
            var id = UUID.randomUUID();
            fsm.initializeOwned(id);
            entities.add(id);
        }

        // Concurrently query and transition
        var executor = Executors.newFixedThreadPool(5);
        var latch = new CountDownLatch(5);
        var queryResults = Collections.synchronizedList(new ArrayList<Integer>());

        // Threads 1-3: Transition half the entities
        for (int t = 0; t < 3; t++) {
            final int offset = t;
            executor.submit(() -> {
                try {
                    for (int i = offset * 20; i < (offset + 1) * 20; i++) {
                        if (i < entities.size()) {
                            fsm.transition(entities.get(i), EntityMigrationState.MIGRATING_OUT);
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        // Threads 4-5: Query while transitions occur (using atomic snapshot)
        for (int t = 0; t < 2; t++) {
            executor.submit(() -> {
                try {
                    for (int i = 0; i < 10; i++) {
                        // Use atomic snapshot to avoid race condition between two getEntitiesInState() calls
                        var counts = fsm.getStateCounts();
                        queryResults.add(counts.owned() + counts.migratingOut());
                        Thread.sleep(1);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Should complete within timeout");
        executor.shutdown();

        // No stabilization delay: every task counts the latch down after its last FSM call, so the FSM state is
        // complete and visible here (CountDownLatch gives the happens-before edge).

        // Verify queries completed without errors
        assertTrue(queryResults.size() > 0, "Should have query results");
        // Total entities (OWNED + MIGRATING_OUT) should equal totalCount at each point
        // Setup initializes 1 entity, test initializes 100 more = 101 total
        int totalCount = 1 + entityCount;
        for (var count : queryResults) {
            assertTrue(count <= totalCount, "Total should not exceed " + totalCount);
        }
    }

    @Test
    void testNoDeadlocksUnderConcurrentAccess() throws InterruptedException {
        // This test just verifies no deadlocks occur
        int threads = 20;
        var executor = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(threads);
        var entities = new ConcurrentHashMap<Integer, UUID>();

        for (int i = 0; i < threads; i++) {
            var id = UUID.randomUUID();
            fsm.initializeOwned(id);
            entities.put(i, id);
        }

        for (int t = 0; t < threads; t++) {
            final int threadId = t;
            executor.submit(() -> {
                try {
                    var id = entities.get(threadId);
                    // Random operations: transition, query, view change
                    var random = new Random(threadId);
                    for (int i = 0; i < 50; i++) {
                        int op = random.nextInt(4);
                        switch (op) {
                            case 0 -> fsm.transition(id, EntityMigrationState.MIGRATING_OUT);
                            case 1 -> fsm.getState(id);
                            case 2 -> fsm.getEntityCount();
                            case 3 -> fsm.onViewChange();
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        // With a 60 second hang guard - if no deadlock, this passes
        boolean completed = latch.await(60, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertTrue(completed, "Should complete without deadlock within 60 seconds");
    }
}
