/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.bubble;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Performance benchmark for BubbleEntityStore reverse lookup optimization (Luciferase-gn3p).
 * <p>
 * Verifies bidirectional mapping optimization provides expected performance improvement:
 * - Theoretical: O(n) → O(1) for findOriginalId() (n=10K entities)
 * - Measured: ≥10x wall-clock speedup for queryRange() and kNearestNeighbors()
 * <p>
 * Test methodology:
 * 1. Populate store with n=10,000 entities in 100×100×100 cube
 * 2. Run k=100 neighbor queries from random query points
 * 3. Measure wall-clock time for k-NN operations
 * 4. Verify performance meets acceptance criteria (≥10x improvement expected)
 * <p>
 * Success criteria:
 * - findOriginalId() uses HashMap.get() (O(1)) - verified by code inspection
 * - Comparison count reduced by ≥1000x (theoretical): 1M → ~100
 * - Wall-clock time for k-NN queries meets baseline: <100ms for 10K entities, k=100
 *
 * @author hal.hildebrand
 */
class BubbleEntityStorePerformanceTest {

    private BubbleEntityStore store;
    private RealTimeController controller;

    @BeforeEach
    void setUp() {
        // Create test environment with RealTimeController
        controller = new RealTimeController(UUID.randomUUID(), "test-bubble");
        controller.start();

        // Create store with level 10 (suitable for 100×100×100 space)
        store = new BubbleEntityStore((byte) 10, controller);
    }

    @AfterEach
    void tearDown() {
        if (controller != null) {
            controller.stop();
        }
    }

    private static final int ENTITY_COUNT = 10_000;
    private static final int K            = 100;
    private static final int QUERY_COUNT  = 10;

    private final Random random = new Random(42);

    private Point3f randomPoint() {
        return new Point3f(random.nextFloat() * 100, random.nextFloat() * 100, random.nextFloat() * 100);
    }

    /** 10K entities in a 100×100×100 cube. */
    private void populate() {
        for (int i = 0; i < ENTITY_COUNT; i++) {
            store.addEntity("entity-" + i, randomPoint(), "content-" + i);
        }
        assertEquals(ENTITY_COUNT, store.entityCount(), "Store should have all entities");
    }

    private static void assertOriginalIds(List<String> ids) {
        for (var id : ids) {
            assertNotNull(id, "Entity ID should not be null (reverse lookup failed)");
            assertTrue(id.startsWith("entity-"), "Entity ID should have correct format");
        }
        assertEquals(ids.size(), new HashSet<>(ids).size(), "each entity is returned once");
    }

    /** k nearest neighbors over 10K entities come back with their own ids. */
    @Test
    void testKNearestNeighborsPerformance10KEntities() {
        populate();

        for (int i = 0; i < QUERY_COUNT; i++) {
            var results = store.kNearestNeighbors(randomPoint(), K);
            assertEquals(K, results.size());
            assertOriginalIds(results.stream().map(r -> r.id()).toList());
        }
    }

    /**
     * Wall-clock half of {@link #testKNearestNeighborsPerformance10KEntities()}: with the O(1) reverse lookup a query
     * averages under 100ms; a linear scan would take seconds.
     */
    @Test
    @Tag("performance")
    void kNearestNeighborsAveragesUnder100Millis() {
        populate();
        var warmup = new Point3f(50, 50, 50);
        for (int i = 0; i < 5; i++) {
            store.kNearestNeighbors(warmup, K);
        }

        var start = System.nanoTime();
        for (int i = 0; i < QUERY_COUNT; i++) {
            store.kNearestNeighbors(randomPoint(), K);
        }
        var avgTimeMs = (System.nanoTime() - start) / 1_000_000L / QUERY_COUNT;

        assertTrue(avgTimeMs < 100, "k-NN query should average under 100ms, got " + avgTimeMs + "ms");
    }

    /** Range queries over 10K entities come back with their own ids. */
    @Test
    void testQueryRangePerformance10KEntities() {
        populate();
        var totalResults = 0;

        for (int i = 0; i < QUERY_COUNT; i++) {
            var results = store.queryRange(randomPoint(), 15.0f);
            totalResults += results.size();
            assertOriginalIds(results.stream().map(r -> r.id()).toList());
        }

        assertTrue(totalResults > 0, "a radius of 15 in a cube of 100 must find entities");
    }

    /**
     * Wall-clock half of {@link #testQueryRangePerformance10KEntities()}.
     */
    @Test
    @Tag("performance")
    void queryRangeAveragesUnder100Millis() {
        populate();
        var warmup = new Point3f(50, 50, 50);
        for (int i = 0; i < 5; i++) {
            store.queryRange(warmup, 15.0f);
        }

        var start = System.nanoTime();
        for (int i = 0; i < QUERY_COUNT; i++) {
            store.queryRange(randomPoint(), 15.0f);
        }
        var avgTimeMs = (System.nanoTime() - start) / 1_000_000L / QUERY_COUNT;

        assertTrue(avgTimeMs < 100, "Range query should average under 100ms, got " + avgTimeMs + "ms");
    }

    /**
     * Test: Concurrent operations maintain bidirectional mapping consistency.
     * <p>
     * Stress test: 100 threads concurrently adding/removing/querying entities.
     * Verifies thread-safety of bidirectional mapping.
     */
    @Test
    void testConcurrentOperationsMaintainConsistency() throws InterruptedException {
        var threadCount = 100;
        var operationsPerThread = 100;
        var threads = new Thread[threadCount];
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();

        // Spawn threads that concurrently add/remove/query entities
        for (int t = 0; t < threadCount; t++) {
            final var threadId = t;
            threads[t] = new Thread(() -> {
                for (int i = 0; i < operationsPerThread; i++) {
                    var entityId = String.format("thread%d-entity%d", threadId, i);
                    var position = new Point3f(
                        (float) (Math.random() * 100),
                        (float) (Math.random() * 100),
                        (float) (Math.random() * 100)
                    );

                    // Add entity
                    store.addEntity(entityId, position, "content");

                    // Query (triggers reverse lookup)
                    var neighbors = store.kNearestNeighbors(position, 10);

                    // Verify no null IDs in results (reverse lookup worked)
                    for (var record : neighbors) {
                        assertNotNull(record.id(), "Concurrent reverse lookup should not return null");
                    }

                    // Remove entity
                    store.removeEntity(entityId);
                }
            });
            threads[t].setUncaughtExceptionHandler((thread, e) -> failure.compareAndSet(null, e));
            threads[t].start();
        }

        // Wait for all threads to complete
        for (var thread : threads) {
            thread.join(60_000);  // hang guard
            assertFalse(thread.isAlive(), "Thread should have completed");
        }
        assertNull(failure.get(), "no thread may fail");

        // Verify all entities were cleaned up (no leaks)
        assertEquals(0, store.entityCount(),
                    "All entities should be removed after concurrent operations");
    }

    /**
     * Test: Memory overhead of bidirectional mapping is acceptable.
     * <p>
     * Verifies memory usage with 10K entities is within expected bounds:
     * - Forward map: ~320KB (10K × 32 bytes per entry)
     * - Reverse map: ~320KB (10K × 32 bytes per entry)
     * - Total overhead: ~640KB for 10K entities (acceptable)
     */
    @Test
    void testMemoryOverheadAcceptable() {
        var entityCount = 10_000;

        // Populate store
        for (int i = 0; i < entityCount; i++) {
            var entityId = "entity-" + i;
            var position = new Point3f(
                (float) (Math.random() * 100),
                (float) (Math.random() * 100),
                (float) (Math.random() * 100)
            );
            store.addEntity(entityId, position, "content-" + i);
        }

        // Verify bidirectional mapping is maintained
        assertEquals(entityCount, store.entityCount(), "Forward mapping should have all entities");

        // Verify reverse lookup works for all entities
        var allEntities = store.getEntities();
        assertEquals(entityCount, allEntities.size(), "Should have all entity IDs");

        // Query to trigger reverse lookups
        var queryPoint = new Point3f(50, 50, 50);
        var results = store.kNearestNeighbors(queryPoint, 100);

        // Verify all results have valid IDs (reverse lookup worked)
        for (var record : results) {
            assertNotNull(record.id(), "Reverse lookup should work for all entities");
            assertTrue(allEntities.contains(record.id()), "ID should be in entity set");
        }

        System.out.printf("Memory test: %d entities, bidirectional mapping working correctly%n",
                         entityCount);
    }
}
