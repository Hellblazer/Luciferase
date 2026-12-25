/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.ExternalBubbleTracker;
import com.hellblazer.luciferase.simulation.ghost.GhostLayerHealth;
import com.hellblazer.luciferase.simulation.ghost.SimulationGhostEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for BubbleGhostManager - orchestrates ghost sync components.
 * <p>
 * BubbleGhostManager is the central orchestrator for Phase 3 ghost synchronization. It coordinates:
 * - ServerRegistry: Which bubbles are on which servers
 * - GhostChannel: Batched ghost transmission
 * - SameServerOptimizer: Direct memory access bypass for same-server bubbles
 * - GhostBoundarySync: TTL and memory limit management
 * - GhostLayerHealth: NC metric monitoring
 * - ExternalBubbleTracker: Bubble discovery via ghost interactions
 * <p>
 * The manager provides a unified API for:
 * - Creating ghosts when entities near boundaries
 * - Processing incoming ghost batches from other bubbles
 * - Flushing batches at bucket boundaries (100ms intervals)
 * - Managing neighbor lifecycle (VON add/remove hooks)
 * - Exposing metrics (active ghost count, NC metric)
 *
 * @author hal.hildebrand
 */
class BubbleGhostManagerTest {

    // Simple EntityID implementation for testing
    static class TestEntityID implements EntityID {
        private final String id;

        TestEntityID(String id) {
            this.id = id;
        }

        @Override
        public String toDebugString() {
            return id;
        }

        @Override
        public int compareTo(EntityID other) {
            return id.compareTo(other.toDebugString());
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof TestEntityID other)) return false;
            return id.equals(other.id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }
    }

    private EnhancedBubble bubble;
    private ServerRegistry serverRegistry;
    private InMemoryGhostChannel<TestEntityID, String> ghostChannel;
    private SameServerOptimizer optimizer;
    private ExternalBubbleTracker externalBubbleTracker;
    private GhostLayerHealth ghostLayerHealth;
    private BubbleGhostManager<TestEntityID, String> manager;

    private UUID serverId;
    private UUID neighborId;
    private final AtomicInteger receivedBatchCount = new AtomicInteger(0);

    @BeforeEach
    void setUp() {
        bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 5, 16);
        serverId = UUID.randomUUID();
        neighborId = UUID.randomUUID();

        serverRegistry = new ServerRegistry();
        serverRegistry.registerBubble(bubble.id(), serverId);
        serverRegistry.registerBubble(neighborId, serverId);

        ghostChannel = new InMemoryGhostChannel<>();
        // Register batch receiver to track sent batches
        ghostChannel.onReceive((from, ghosts) -> receivedBatchCount.incrementAndGet());

        optimizer = new SameServerOptimizer(serverRegistry);
        optimizer.registerLocalBubble(bubble);

        externalBubbleTracker = new ExternalBubbleTracker();
        ghostLayerHealth = new GhostLayerHealth();

        manager = new BubbleGhostManager<>(
            bubble,
            serverRegistry,
            ghostChannel,
            optimizer,
            externalBubbleTracker,
            ghostLayerHealth
        );
    }

    @Test
    void testInitialization() {
        // Verify manager initializes with all components
        assertNotNull(manager);
        assertEquals(0, manager.getActiveGhostCount());
        assertEquals(1.0f, manager.getNeighborConsistency(), 0.01f); // NC starts at 1.0 (perfect)
    }

    @Test
    void testOnBucketComplete() {
        // Register on different server to trigger ghost sync
        serverRegistry.unregisterBubble(neighborId);
        serverRegistry.registerBubble(neighborId, UUID.randomUUID());

        // Create ghost and trigger bucket completion
        var ghost = createTestGhost(neighborId, 1L);
        manager.notifyEntityNearBoundary(
            ghost.entityId(),
            ghost.position(),
            ghost.content(),
            neighborId,
            1L
        );

        // Verify ghost not sent yet
        int initialBatchCount = receivedBatchCount.get();

        // Complete bucket - should flush batch
        manager.onBucketComplete(1L);

        // Verify batch was sent
        assertTrue(receivedBatchCount.get() > initialBatchCount,
                   "Expected batch to be sent, but receivedBatchCount stayed at " + initialBatchCount);
    }

    @Test
    void testHandleGhostBatch() {
        var ghosts = List.of(createTestGhost(neighborId, 1L), createTestGhost(neighborId, 1L));

        manager.handleGhostBatch(neighborId, ghosts);

        // Verify ghosts were processed (VON discovery update)
        assertTrue(externalBubbleTracker.getDiscoveredBubbles().contains(neighborId));
    }

    @Test
    void testOnBucketCompleteExpiresOncePerBucket() {
        // Regression for Luciferase-0frcy.100: BubbleGhostManager.onBucketComplete must not
        // call ghostBoundarySync.expireStaleGhosts(bucket) explicitly, because
        // GhostBoundarySync.onBucketComplete already does so internally. Pre-fix the same
        // bucket was expired twice.
        var expireCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        var lastExpireBucket = new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
        var countingSync = new GhostBoundarySync<TestEntityID, String>(
            externalBubbleTracker, ghostLayerHealth, (to, ghosts) -> { }) {
            @Override
            public void expireStaleGhosts(long currentBucket) {
                expireCalls.incrementAndGet();
                lastExpireBucket.set(currentBucket);
                super.expireStaleGhosts(currentBucket);
            }
        };

        var instrumented = new BubbleGhostManager<>(
            bubble, serverRegistry, ghostChannel, optimizer,
            externalBubbleTracker, ghostLayerHealth, countingSync);

        instrumented.onBucketComplete(7L);

        assertEquals(1, expireCalls.get(),
                     "expireStaleGhosts must be invoked exactly once per bucket (was double-invoked pre-fix)");
        assertEquals(7L, lastExpireBucket.get(), "expireStaleGhosts must receive the completed bucket");
    }

    @Test
    void testHandleGhostBatchRegistersReceiverLifecycle() {
        // Regression for Luciferase-liimr: handleGhostBatch must onCreate() a previously
        // unseen incoming ghost before onUpdate(), otherwise onUpdate()'s computeIfPresent
        // is a guaranteed no-op and receiver-side staleness tracking never advances.
        var entityId = new TestEntityID("recv-liimr");
        var key = entityId.toDebugString();

        // Pre-fix: lifecycle state is null because onCreate is never called on the receive path.
        assertNull(manager.getLifecycleStateForTesting(key),
                   "No lifecycle state should exist before any batch");

        // Batch 1 at timestamp 1000 -> must create lifecycle state.
        manager.handleGhostBatch(neighborId, List.of(createGhostWithIdAndTimestamp(entityId, 1000L)));
        var afterFirst = manager.getLifecycleStateForTesting(key);
        assertNotNull(afterFirst, "Receiver lifecycle state must be created on first batch");
        assertEquals(1000L, afterFirst.lastUpdateAt(), "lastUpdateAt must reflect first batch timestamp");

        // Batch 2 at timestamp 2000 -> onUpdate advances the existing state.
        manager.handleGhostBatch(neighborId, List.of(createGhostWithIdAndTimestamp(entityId, 2000L)));
        var afterSecond = manager.getLifecycleStateForTesting(key);
        assertNotNull(afterSecond, "Lifecycle state must persist across batches");
        assertEquals(2000L, afterSecond.lastUpdateAt(),
                     "Receiver staleness tracking must advance on subsequent batches");
    }

    @Test
    void testGhostTTLExpiration() {
        // Create ghost at bucket 1
        var ghost = createTestGhost(neighborId, 1L);
        manager.notifyEntityNearBoundary(
            ghost.entityId(),
            ghost.position(),
            ghost.content(),
            neighborId,
            1L
        );

        // Advance to bucket 6 (TTL = 5 buckets, so ghost expires at bucket 6)
        for (long bucket = 2; bucket <= 6; bucket++) {
            manager.onBucketComplete(bucket);
        }

        // Verify ghost expired
        assertEquals(0, manager.getActiveGhostCount());
    }

    @Test
    void testMemoryLimit() {
        // Queue 1100 ghosts (limit is 1000 per neighbor)
        for (int i = 0; i < 1100; i++) {
            var ghost = createTestGhost(neighborId, 1L);
            manager.notifyEntityNearBoundary(
                ghost.entityId(),
                ghost.position(),
                ghost.content(),
                neighborId,
                1L
            );
        }

        // Verify count doesn't exceed limit
        assertTrue(manager.getActiveGhostCount() <= 1000,
                   "Expected <= 1000 ghosts, got " + manager.getActiveGhostCount());
    }

    @Test
    void testOldestFirstEviction() {
        // Create 1000 ghosts with bucket 1
        for (int i = 0; i < 1000; i++) {
            var ghost = createTestGhost(neighborId, 1L);
            manager.notifyEntityNearBoundary(
                ghost.entityId(),
                ghost.position(),
                ghost.content(),
                neighborId,
                1L
            );
        }

        // Add 1 more ghost with bucket 2 (should evict oldest bucket 1 ghost)
        var newerGhost = createTestGhost(neighborId, 2L);
        manager.notifyEntityNearBoundary(
            newerGhost.entityId(),
            newerGhost.position(),
            newerGhost.content(),
            neighborId,
            2L
        );

        // Verify limit maintained
        assertTrue(manager.getActiveGhostCount() <= 1000);
    }

    @Test
    void testSameServerBypass() {
        // Both bubbles on same server - should bypass ghost sync
        var neighbor = new EnhancedBubble(neighborId, (byte) 5, 16);
        optimizer.registerLocalBubble(neighbor);

        // Add entity to neighbor
        neighbor.addEntity("entity-1", new Point3f(1.0f, 1.0f, 1.0f), "content");

        // Notify boundary crossing
        var ghost = createTestGhost(neighborId, 1L);
        manager.notifyEntityNearBoundary(
            ghost.entityId(),
            ghost.position(),
            ghost.content(),
            neighborId,
            1L
        );

        manager.onBucketComplete(1L);

        // Verify NO ghost sync occurred (same server bypass)
        // Ghost count should be 0 because direct access was used
        assertEquals(0, manager.getActiveGhostCount());
    }

    @Test
    void testCrossServerSync() {
        // Different servers - should use ghost sync
        var otherServerId = UUID.randomUUID();
        serverRegistry.registerBubble(neighborId, otherServerId);

        var ghost = createTestGhost(neighborId, 1L);
        manager.notifyEntityNearBoundary(
            ghost.entityId(),
            ghost.position(),
            ghost.content(),
            neighborId,
            1L
        );

        // Verify ghost queued (different server requires sync)
        assertTrue(manager.getActiveGhostCount() > 0);
    }

    @Test
    void testNCMetricUpdate() {
        // Initial NC should be 1.0 (perfect)
        assertEquals(1.0f, manager.getNeighborConsistency(), 0.01f);

        // Receive ghost from new neighbor
        var ghosts = List.of(createTestGhost(neighborId, 1L));
        manager.handleGhostBatch(neighborId, ghosts);

        // NC should update (still high since we're tracking this neighbor)
        float nc = manager.getNeighborConsistency();
        assertTrue(nc >= 0.0f && nc <= 1.0f, "NC should be in [0,1], got " + nc);
    }

    @Test
    void testBubbleDiscovery() {
        // Initially neighbor not known
        assertFalse(externalBubbleTracker.getDiscoveredBubbles().contains(neighborId));

        // Receive ghost from neighbor
        var ghosts = List.of(createTestGhost(neighborId, 1L));
        manager.handleGhostBatch(neighborId, ghosts);

        // Verify neighbor discovered
        assertTrue(externalBubbleTracker.getDiscoveredBubbles().contains(neighborId));
    }

    @Test
    void testConcurrentOperations() throws Exception {
        int threadCount = 10;
        int operationsPerThread = 100;
        var executor = Executors.newFixedThreadPool(threadCount);
        var remoteNeighbor = UUID.randomUUID();
        serverRegistry.registerBubble(remoteNeighbor, UUID.randomUUID());   // another server, so it gets ghosts

        var tasks = new ArrayList<Future<?>>();
        for (int t = 0; t < threadCount; t++) {
            tasks.add(executor.submit(() -> {
                for (int i = 0; i < operationsPerThread; i++) {
                    var ghost = createTestGhost(remoteNeighbor, 1L);
                    manager.notifyEntityNearBoundary(
                        ghost.entityId(),
                        ghost.position(),
                        ghost.content(),
                        remoteNeighbor,
                        1L
                    );
                }
            }));
        }
        for (var task : tasks) {
            task.get(60, TimeUnit.SECONDS);   // rethrows what the task threw
        }
        executor.shutdown();

        // 1000 distinct entities for one neighbour, which is also its limit: none lost
        assertEquals(threadCount * operationsPerThread, manager.getActiveGhostCount());
    }

    @Test
    void testMultipleNeighbors() {
        var neighbor1 = UUID.randomUUID();
        var neighbor2 = UUID.randomUUID();
        var neighbor3 = UUID.randomUUID();

        serverRegistry.registerBubble(neighbor1, UUID.randomUUID());
        serverRegistry.registerBubble(neighbor2, UUID.randomUUID());
        serverRegistry.registerBubble(neighbor3, UUID.randomUUID());

        // Add ghosts for each neighbor
        for (var neighborId : List.of(neighbor1, neighbor2, neighbor3)) {
            for (int i = 0; i < 100; i++) {
                var ghost = createTestGhost(neighborId, 1L);
                manager.notifyEntityNearBoundary(
                    ghost.entityId(),
                    ghost.position(),
                    ghost.content(),
                    neighborId,
                    1L
                );
            }
        }

        // Verify ghosts tracked independently
        assertEquals(300, manager.getActiveGhostCount());

        manager.onBucketComplete(1L);

        // Simulate receiving ghosts from each neighbor (for discovery)
        manager.handleGhostBatch(neighbor1, List.of(createTestGhost(neighbor1, 1L)));
        manager.handleGhostBatch(neighbor2, List.of(createTestGhost(neighbor2, 1L)));
        manager.handleGhostBatch(neighbor3, List.of(createTestGhost(neighbor3, 1L)));

        // Verify all neighbors discovered
        assertTrue(externalBubbleTracker.getDiscoveredBubbles().contains(neighbor1));
        assertTrue(externalBubbleTracker.getDiscoveredBubbles().contains(neighbor2));
        assertTrue(externalBubbleTracker.getDiscoveredBubbles().contains(neighbor3));
    }

    // Helper methods

    private SimulationGhostEntity<TestEntityID, String> createGhostWithIdAndTimestamp(
        TestEntityID entityId, long timestamp) {
        var position = new Point3f(1.0f, 1.0f, 1.0f);
        var ghostEntity = new GhostEntityHalo<>(
            entityId,
            "content",
            position,
            new EntityBounds(position, 0.5f),
            "tree-1",
            timestamp
        );
        return new SimulationGhostEntity<>(ghostEntity, bubble.id(), 1L, 0L, 0L);
    }

    private SimulationGhostEntity<TestEntityID, String> createTestGhost(UUID targetBubbleId, long bucket) {
        var position = new Point3f(1.0f, 1.0f, 1.0f);
        var ghostEntity = new GhostEntityHalo<>(
            new TestEntityID("test-" + UUID.randomUUID()),
            "content",
            position,
            new EntityBounds(position, 0.5f),
            "tree-1"
        );

        return new SimulationGhostEntity<>(
            ghostEntity,
            bubble.id(),  // sourceBubbleId
            bucket,
            0L,           // epoch
            0L            // version
        );
    }

    /**
     * A received ghost that is due to expire is refreshed by the batch even when an expiry runs while the batch is
     * being applied (Luciferase-8znoq.71). Reading the state and then writing it would lose the ghost.
     */
    @Test
    void anExpiryWhileABatchIsAppliedKeepsTheRefreshedGhost() {
        var expired = new AtomicInteger();
        // An expiry runs as each write starts: before the one-step write, and between the read and the write of a
        // two-step one
        var lifecycle = new GhostLifecycleStateMachine() {
            @Override
            public void onUpdate(String entityId, long timestamp) {
                expired.addAndGet(expireStaleGhosts(timestamp));
                super.onUpdate(entityId, timestamp);
            }

            @Override
            void onCreateOrUpdate(String entityId, UUID sourceBubbleId, long timestamp) {
                expired.addAndGet(expireStaleGhosts(timestamp));
                super.onCreateOrUpdate(entityId, sourceBubbleId, timestamp);
            }
        };
        var receiver = new BubbleGhostManager<>(bubble, serverRegistry, ghostChannel, optimizer,
                                                externalBubbleTracker, ghostLayerHealth,
                                                new GhostBoundarySync<TestEntityID, String>(
                                                    externalBubbleTracker, ghostLayerHealth, (to, ghosts) -> { }),
                                                lifecycle);
        var entityId = new TestEntityID("recv-expiring");
        receiver.handleGhostBatch(neighborId, List.of(createGhostWithIdAndTimestamp(entityId, 1000L)));

        receiver.handleGhostBatch(neighborId, List.of(createGhostWithIdAndTimestamp(entityId, 2000L)));

        var refreshed = receiver.getLifecycleStateForTesting(entityId.toDebugString());
        assertNotNull(refreshed, "the refresh was lost to an expiry");
        assertEquals(2000L, refreshed.lastUpdateAt());
        assertEquals(1, expired.get(), "no expiry ran while the batch was applied");
    }
}
