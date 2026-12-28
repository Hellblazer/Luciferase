/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.distributed.integration;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for EntityMigrationLoadGenerator - migration load generation.
 *
 * @author hal.hildebrand
 */
class EntityMigrationLoadGeneratorTest {

    private EntityMigrationLoadGenerator generator;
    private AtomicInteger requestCount;
    private Set<UUID> requestedEntities;

    @BeforeEach
    void setUp() {
        requestCount = new AtomicInteger(0);
        requestedEntities = ConcurrentHashMap.newKeySet();
    }

    @AfterEach
    void tearDown() {
        if (generator != null) {
            generator.stop();
        }
    }

    @Test
    void testLoadGenerationAtTargetTPS() throws InterruptedException {
        generator = new EntityMigrationLoadGenerator(10, 100, entity -> requestCount.incrementAndGet());

        generator.start();
        awaitRequests(5);
        generator.stop(); // waits for the request under way

        var metrics = generator.getMetrics();
        assertEquals(10, metrics.targetTPS());
        assertEquals(requestCount.get(), metrics.totalGenerated(), "every request is counted");
        assertEquals(0, metrics.totalFailures());
    }

    @Test
    @Tag("performance")
    void testLoadGenerationAtTargetTPSWithinBound() throws InterruptedException {
        generator = new EntityMigrationLoadGenerator(10, 100, entity -> requestCount.incrementAndGet());

        generator.start();
        Thread.sleep(1100);

        var actualTPS = generator.getMetrics().actualTPS();
        assertTrue(actualTPS >= 8 && actualTPS <= 12,
                   "Actual TPS should be within 20% of target; got " + actualTPS);
    }

    @Test
    void testStartStop() {
        generator = new EntityMigrationLoadGenerator(10, 100, entity -> {});

        generator.start();
        assertTrue(generator.isRunning(), "Generator should be running after start");

        generator.stop();
        assertFalse(generator.isRunning(), "Generator should not be running after stop");
    }

    @Test
    void testTPSAdjustment() throws InterruptedException {
        var clock = new TestClock(1_000L);
        generator = new EntityMigrationLoadGenerator(5, 100, entity -> requestCount.incrementAndGet());
        generator.setClock(clock);

        generator.start();
        awaitRequests(3);
        var before = requestCount.get();

        generator.setTargetTPS(20); // restarts at the new rate
        assertTrue(generator.isRunning());
        // Read after the restart: a tick at the old rate can come between reading "before" and the restart
        awaitRequests(requestCount.get() + 3);
        generator.stop();
        clock.advance(1_000L);

        var metrics = generator.getMetrics();
        assertEquals(20, metrics.targetTPS(), "Target TPS should be updated");
        assertEquals(requestCount.get(), metrics.totalGenerated());
        // the rate is over the time since the restart, so it counts only the requests made since then
        assertTrue(metrics.actualTPS() >= 3 && metrics.actualTPS() <= metrics.totalGenerated() - before,
                   "rate since the restart: " + metrics);
    }

    @Test
    void testMetricsCollection() throws InterruptedException {
        var targetTPS = 10;
        generator = new EntityMigrationLoadGenerator(targetTPS, 100, entity -> requestCount.incrementAndGet());
        var clock = new TestClock(1_000L);
        generator.setClock(clock);

        generator.start();
        awaitRequests(1);
        generator.stop();
        clock.advance(1_000L);

        var metrics = generator.getMetrics();
        assertEquals(targetTPS, metrics.targetTPS(), "Target TPS should match");
        assertEquals(requestCount.get(), metrics.totalGenerated());
        assertEquals((double) requestCount.get(), metrics.actualTPS(), 1e-9, "requests in the one second");
        assertEquals(0, metrics.pendingRequests());
    }

    @Test
    void testUniformDistribution() throws InterruptedException {
        var entityCount = 50;
        generator = new EntityMigrationLoadGenerator(1000, entityCount, entity -> {
            requestCount.incrementAndGet();
            requestedEntities.add(entity);
        });

        generator.start();
        awaitRequests(entityCount);
        generator.stop();

        assertEquals(entityCount, requestedEntities.size(), "one round selects each entity once");
    }

    @Test
    void testConcurrentRequests() throws InterruptedException {
        var inCallback = new AtomicInteger(0);
        var maxConcurrent = new AtomicInteger(0);

        generator = new EntityMigrationLoadGenerator(100, 100, entity -> {
            maxConcurrent.accumulateAndGet(inCallback.incrementAndGet(), Math::max);
            try {
                Thread.sleep(30); // longer than the 10 ms period, so the next request is due while this one runs
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inCallback.decrementAndGet();
            requestCount.incrementAndGet();
        });

        generator.start();
        awaitRequests(5);
        generator.stop();

        assertEquals(1, maxConcurrent.get(), "a slow consumer is never entered twice at once");
    }

    @Test
    void testQueueDepth() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        generator = new EntityMigrationLoadGenerator(100, 100, entity -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        generator.start();
        assertTrue(entered.await(60, TimeUnit.SECONDS), "a request reached the consumer");

        // The one request is held in the consumer: it is pending and not yet generated
        var metrics = generator.getMetrics();
        assertEquals(1, metrics.pendingRequests());
        assertEquals(0, metrics.totalGenerated());

        release.countDown();
        generator.stop();
        assertEquals(0, generator.getMetrics().pendingRequests());
    }

    @Test
    void testLowTPSTarget() throws InterruptedException {
        generator = new EntityMigrationLoadGenerator(1, 100, entity -> requestCount.incrementAndGet());

        generator.start();
        awaitRequests(1);
        generator.stop(); // waits for the request under way

        var metrics = generator.getMetrics();
        assertEquals(1, metrics.targetTPS());
        assertEquals(requestCount.get(), metrics.totalGenerated(), "every request is counted");
        assertEquals(0, metrics.totalFailures());
    }

    @Test
    @Tag("performance")
    void testLowTPSTargetWithinBound() throws InterruptedException {
        generator = new EntityMigrationLoadGenerator(1, 100, entity -> requestCount.incrementAndGet());

        generator.start();
        Thread.sleep(2100);

        var actualTPS = generator.getMetrics().actualTPS();
        assertTrue(actualTPS >= 0.8 && actualTPS <= 1.2,
                   "Low TPS should be achievable; got " + actualTPS);
    }

    @Test
    void testHighTPSTarget() throws InterruptedException {
        generator = new EntityMigrationLoadGenerator(100, 100, entity -> requestCount.incrementAndGet());

        generator.start();
        awaitRequests(50);
        generator.stop(); // waits for the request under way

        var metrics = generator.getMetrics();
        assertEquals(100, metrics.targetTPS());
        assertEquals(requestCount.get(), metrics.totalGenerated(), "every request is counted");
        assertEquals(0, metrics.totalFailures());
    }

    @Test
    @Tag("performance")
    void testHighTPSTargetWithinBound() throws InterruptedException {
        generator = new EntityMigrationLoadGenerator(100, 100, entity -> requestCount.incrementAndGet());

        generator.start();
        Thread.sleep(1100);

        var actualTPS = generator.getMetrics().actualTPS();
        assertTrue(actualTPS >= 70,
                   "High TPS should be approximately achievable; got " + actualTPS);
    }

    @Test
    void testEntitySelection() throws InterruptedException {
        var selected = new java.util.concurrent.CopyOnWriteArrayList<UUID>();
        var entityCount = 10;
        generator = new EntityMigrationLoadGenerator(1000, entityCount, selected::add);

        generator.start();
        awaitUntil(() -> selected.size() >= 2 * entityCount);
        generator.stop();

        // round robin: the second round repeats the first
        assertEquals(entityCount, new HashSet<>(selected.subList(0, entityCount)).size());
        assertEquals(selected.subList(0, entityCount), selected.subList(entityCount, 2 * entityCount));
    }

    @Test
    void testMigrationCallbacks() throws InterruptedException {
        var entities = new java.util.concurrent.CopyOnWriteArrayList<UUID>();
        generator = new EntityMigrationLoadGenerator(100, 100, entities::add);

        generator.start();
        awaitUntil(() -> entities.size() >= 8);
        generator.stop();

        assertFalse(entities.contains(null), "Entity should not be null");
    }

    @Test
    void testMetricsAccuracy() throws InterruptedException {
        var targetTPS = 20;
        generator = new EntityMigrationLoadGenerator(targetTPS, 100, entity -> requestCount.incrementAndGet());
        var clock = new TestClock(1_000L);
        generator.setClock(clock);

        generator.start();
        awaitRequests(5);
        generator.stop();
        clock.advance(2_000L);

        assertEquals(requestCount.get() / 2.0, generator.getMetrics().actualTPS(), 1e-9);
    }

    private void awaitRequests(int count) throws InterruptedException {
        awaitUntil(() -> requestCount.get() >= count);
    }

    private static void awaitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "requests stopped arriving");
            Thread.sleep(5);
        }
    }
}
