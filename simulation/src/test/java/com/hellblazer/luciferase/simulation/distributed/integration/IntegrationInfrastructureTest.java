/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.simulation.distributed.integration;

import com.hellblazer.luciferase.common.time.Clock;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;

import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests that validate all Phase 6B5.1 utilities working together.
 * <p>
 * This test ensures:
 * <ul>
 *   <li>Clock - InjectableClock for deterministic time control</li>
 *   <li>EntityAccountant - Entity tracking across bubbles</li>
 *   <li>HeapMonitor - Memory usage and leak detection</li>
 *   <li>EntityMigrationLoadGenerator - Migration load generation</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
class IntegrationInfrastructureTest {

    private EntityAccountant accountant;
    private HeapMonitor heapMonitor;
    private EntityMigrationLoadGenerator loadGenerator;
    private TestClock testClock;

    @BeforeEach
    void setUp() {
        testClock = new TestClock(1_000_000L);
        accountant = new EntityAccountant();
        heapMonitor = new HeapMonitor();
    }

    @AfterEach
    void tearDown() {
        if (loadGenerator != null) {
            loadGenerator.stop();
        }
        if (heapMonitor != null) {
            heapMonitor.stop();
        }
    }

    /**
     * Test that all utilities can be instantiated and basic operations work.
     */
    @Test
    void testAllUtilitiesInstantiation() {
        assertEquals(1_000_000L, testClock.currentTimeMillis());

        var bubble = UUID.randomUUID();
        var entity = UUID.randomUUID();
        assertEquals(java.util.Map.of(), accountant.getDistribution());
        accountant.register(bubble, entity);
        assertEquals(java.util.Map.of(bubble, 1), accountant.getDistribution());

        assertFalse(heapMonitor.isRunning());
        assertTrue(heapMonitor.getSnapshots().isEmpty(), "no snapshot before start");
    }

    /**
     * Test clock with entity tracking integration.
     */
    @Test
    void testClockWithEntityTracking() {
        var bubble1 = UUID.randomUUID();
        var bubble2 = UUID.randomUUID();

        // Register entities at time 0
        var currentTime = testClock.currentTimeMillis();
        var entity1 = UUID.randomUUID();
        accountant.register(bubble1, entity1);

        // Advance time
        testClock.advance(100);
        var newTime = testClock.currentTimeMillis();
        assertTrue(newTime > currentTime, "Time should advance");

        // Move entity and validate
        var moved = accountant.moveBetweenBubbles(entity1, bubble1, bubble2);
        assertTrue(moved, "Move should succeed");
        var distribution = accountant.getDistribution();
        assertNotNull(distribution);
        assertEquals(1, distribution.get(bubble2).intValue());
        assertEquals(0, distribution.getOrDefault(bubble1, 0).intValue());
    }

    /**
     * Test heap monitor with entity tracking.
     */
    @Test
    void testHeapMonitorWithEntityTracking() {
        var bubble1 = UUID.randomUUID();

        // Start heap monitoring
        heapMonitor.start(100);

        // Create and register entities
        var entities = IntStream.range(0, 10)
                               .mapToObj(i -> UUID.randomUUID())
                               .toList();

        for (var entity : entities) {
            accountant.register(bubble1, entity);
        }

        // Let monitor collect some snapshots
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (heapMonitor.getPeakMemory() == 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }

        // Validate heap monitor collected data
        var peakMemory = heapMonitor.getPeakMemory();
        assertTrue(peakMemory > 0, "Peak memory should be tracked");

        // Validate entity tracking still works
        var entitiesInBubble = accountant.entitiesInBubble(bubble1);
        assertEquals(10, entitiesInBubble.size(), "All entities should be tracked");
    }

    /**
     * Test load generator with entity tracking.
     */
    @Test
    void testLoadGeneratorWithEntityTracking() throws InterruptedException {
        var bubble1 = UUID.randomUUID();
        var bubble2 = UUID.randomUUID();

        // Create entities
        var entities = IntStream.range(0, 5)
                               .mapToObj(i -> {
                                   var entity = UUID.randomUUID();
                                   accountant.register(bubble1, entity);
                                   return entity;
                               })
                               .toList();

        // Create load generator
        var requestCount = new java.util.concurrent.atomic.AtomicInteger(0);
        var moved = new java.util.concurrent.atomic.AtomicInteger(0);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        loadGenerator = new EntityMigrationLoadGenerator(
            10, // 10 TPS target
            entities.size(),
            entityId -> {
                try {
                    // Move from bubble1 to bubble2 (atomic check inside moveBetweenBubbles)
                    // the generator has ids of its own: each request moves the next registered entity
                    var entity = entities.get(requestCount.get() % entities.size());
                    if (accountant.moveBetweenBubbles(entity, bubble1, bubble2)) {
                        moved.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failure.set(t);
                }
                requestCount.incrementAndGet();
            }
        );

        // Start and let it generate some load
        loadGenerator.start();
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (requestCount.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        loadGenerator.stop(); // waits for the requests under way

        // Should have generated some requests
        assertTrue(requestCount.get() > 0, "Load generator should have made requests");

        // Validate entities are properly tracked
        assertNull(failure.get(), () -> "a move threw: " + failure.get());
        assertTrue(moved.get() > 0, "a request moved an entity");
        assertEquals(moved.get(), accountant.entitiesInBubble(bubble2).size());
        assertEquals(entities.size() - moved.get(), accountant.entitiesInBubble(bubble1).size());
        var result = accountant.validate();
        assertTrue(result.success(), "Entity tracking should be valid: " + result.details());
    }

    /**
     * Test all utilities together in realistic scenario.
     */
    @Test
    void testIntegratedScenario() throws InterruptedException {
        var bubble1 = UUID.randomUUID();
        var bubble2 = UUID.randomUUID();

        // Start monitoring
        heapMonitor.start(50);

        // Register initial entities
        var entities = IntStream.range(0, 10)
                               .mapToObj(i -> {
                                   var entity = UUID.randomUUID();
                                   accountant.register(bubble1, entity);
                                   return entity;
                               })
                               .toList();

        // Create load generator
        var migrationCount = new java.util.concurrent.atomic.AtomicInteger(0);
        var moved = new java.util.concurrent.atomic.AtomicInteger(0);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        loadGenerator = new EntityMigrationLoadGenerator(
            5, // 5 TPS
            10, // 10 entities
            entityId -> {
                try {
                    // Move from bubble1 to bubble2 (atomic check inside moveBetweenBubbles)
                    // the generator has ids of its own: each request moves the next registered entity
                    var entity = entities.get(migrationCount.get() % entities.size());
                    if (accountant.moveBetweenBubbles(entity, bubble1, bubble2)) {
                        moved.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failure.set(t);
                }
                migrationCount.incrementAndGet();
            }
        );

        // Run load generator
        loadGenerator.start();
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (migrationCount.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        loadGenerator.stop(); // waits for the requests under way
        heapMonitor.stop();

        // Validate results
        assertTrue(migrationCount.get() > 0, "Migrations should have occurred");

        // Validate entity accounting is still valid
        var validation = accountant.validate();
        assertTrue(validation.success(), "Entity accounting should be valid: " + validation.details());

        assertNull(failure.get(), () -> "a move threw: " + failure.get());
        assertTrue(moved.get() > 0, "a request moved an entity");
        assertEquals(moved.get(), accountant.entitiesInBubble(bubble2).size());
        var distribution = accountant.getDistribution();

        // Verify all entities are still tracked
        var totalEntities = distribution.values().stream()
                                       .mapToInt(Integer::intValue)
                                       .sum();
        assertEquals(10, totalEntities, "All 10 entities should still be tracked");
    }
}
