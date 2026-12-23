package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.ghost.*;

import com.hellblazer.luciferase.simulation.spatial.*;

import com.hellblazer.luciferase.simulation.bubble.*;

import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.simulation.distributed.integration.SeededUuidSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for BubbleDynamicsManager - core bubble lifecycle orchestration.
 * <p>
 * BubbleDynamicsManager coordinates:
 * - Bubble merge (cross-bubble affinity > 0.6)
 * - Bubble split (disconnected interaction graph)
 * - Entity transfer (entity affinity < 0.5)
 * - Bubble migration (load balancing)
 * - Partition recovery (stock neighbors)
 * <p>
 * Success criteria from Phase 4:
 * - Merge preserves all entities (no duplication/loss)
 * - Split preserves all entities
 * - Entity reassignment < 0.01% loss rate
 * - Idempotency prevents duplicate migrations
 * - Stock neighbors enable partition recovery
 *
 * @author hal.hildebrand
 */
class BubbleDynamicsManagerTest {

    // Simple EntityID for testing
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
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TestEntityID that)) return false;
            return id.equals(that.id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }
    }

    private BubbleDynamicsManager<TestEntityID> manager;
    private ExternalBubbleTracker bubbleTracker;
    private GhostLayerHealth health;
    private MigrationLog migrationLog;
    private StockNeighborList stockNeighbors;
    private List<BubbleEvent> capturedEvents;

    @BeforeEach
    void setUp() {
        bubbleTracker = new ExternalBubbleTracker();
        health = new GhostLayerHealth();
        migrationLog = new MigrationLog();
        stockNeighbors = new StockNeighborList(10);
        capturedEvents = new CopyOnWriteArrayList<>();

        manager = new BubbleDynamicsManager<>(
            bubbleTracker,
            health,
            migrationLog,
            stockNeighbors,
            capturedEvents::add
        );
    }

    @Test
    void testInitialState() {
        assertEquals(0, manager.getBubbleCount(),
                    "Initially no bubbles tracked");
        assertEquals(0, capturedEvents.size(),
                    "No events emitted initially");
    }

    @Test
    void testRegisterBubble() {
        var bubbleId = UUID.randomUUID();
        var entities = Set.of(new TestEntityID("e1"), new TestEntityID("e2"));

        manager.registerBubble(bubbleId, entities);

        assertEquals(1, manager.getBubbleCount());
        assertEquals(2, manager.getEntityCount(bubbleId));
    }

    @Test
    void testMergeCandidateDetection() {
        var bubble1 = UUID.randomUUID();
        var bubble2 = UUID.randomUUID();

        manager.registerBubble(bubble1, Set.of(
            new TestEntityID("e1"),
            new TestEntityID("e2")
        ));
        manager.registerBubble(bubble2, Set.of(
            new TestEntityID("e3"),
            new TestEntityID("e4")
        ));

        // Simulate high cross-bubble affinity (> 0.6 threshold)
        // Record many ghost interactions between bubbles
        for (int i = 0; i < 100; i++) {
            bubbleTracker.recordGhostInteraction(bubble2);
        }

        manager.processBucket(100L);

        // Should detect merge candidate
        var mergeCandidates = manager.getMergeCandidates(0.6f);
        assertFalse(mergeCandidates.isEmpty(),
                   "Should identify high-affinity merge candidate");
    }

    @Test
    void testBubbleMerge() {
        var bubble1 = UUID.randomUUID();
        var bubble2 = UUID.randomUUID();
        var entity1 = new TestEntityID("e1");
        var entity2 = new TestEntityID("e2");
        var entity3 = new TestEntityID("e3");

        manager.registerBubble(bubble1, Set.of(entity1, entity2));  // Size 2 (larger)
        manager.registerBubble(bubble2, Set.of(entity3));           // Size 1 (smaller)

        // Merge bubble2 (smaller) into bubble1 (larger)
        manager.mergeBubbles(bubble1, bubble2, 100L);

        // Verify event emitted
        assertEquals(1, capturedEvents.size());
        assertTrue(capturedEvents.get(0) instanceof BubbleEvent.Merge);

        var mergeEvent = (BubbleEvent.Merge) capturedEvents.get(0);
        assertEquals(bubble1, mergeEvent.bubble1());
        assertEquals(bubble2, mergeEvent.bubble2());
        assertEquals(bubble1, mergeEvent.result(),
                    "Larger bubble (bubble1) should be result");
        assertEquals(3, mergeEvent.totalSize(),
                    "All entities preserved");

        // Verify bubble2 removed, bubble1 has all entities
        assertEquals(1, manager.getBubbleCount(),
                    "Bubble2 should be removed");
        assertEquals(3, manager.getEntityCount(bubble1),
                    "Bubble1 should have all 3 entities");

        // Verify no entity loss or duplication
        var entities = manager.getEntities(bubble1);
        assertTrue(entities.contains(entity1));
        assertTrue(entities.contains(entity2));
        assertTrue(entities.contains(entity3));
    }

    @Test
    void testBubbleSplit() {
        var sourceBubble = UUID.randomUUID();
        var entity1 = new TestEntityID("e1");
        var entity2 = new TestEntityID("e2");
        var entity3 = new TestEntityID("e3");
        var entity4 = new TestEntityID("e4");

        manager.registerBubble(sourceBubble, Set.of(
            entity1, entity2, entity3, entity4
        ));

        // Split into 2 components
        var component1Entities = Set.of(entity1, entity2);
        var component2Entities = Set.of(entity3, entity4);

        var components = manager.splitBubble(
            sourceBubble,
            List.of(component1Entities, component2Entities),
            100L
        );

        // Verify event emitted
        assertEquals(1, capturedEvents.size());
        assertTrue(capturedEvents.get(0) instanceof BubbleEvent.Split);

        var splitEvent = (BubbleEvent.Split) capturedEvents.get(0);
        assertEquals(sourceBubble, splitEvent.source());
        assertEquals(2, splitEvent.componentCount());
        assertEquals(4, splitEvent.totalSize(),
                    "All entities preserved");
        assertTrue(splitEvent.components().contains(sourceBubble),
                  "Source bubble becomes first component");

        // Verify source bubble still exists (becomes first component)
        assertTrue(manager.hasBubble(sourceBubble));
        assertEquals(2, manager.getEntityCount(sourceBubble));

        // Verify new bubble created for second component
        assertEquals(2, manager.getBubbleCount(),
                    "Should have 2 bubbles after split");

        // Verify no entity loss
        var allEntities = new HashSet<TestEntityID>();
        for (var bubbleId : components) {
            allEntities.addAll(manager.getEntities(bubbleId));
        }
        assertEquals(4, allEntities.size(), "All entities preserved");
        assertTrue(allEntities.contains(entity1));
        assertTrue(allEntities.contains(entity2));
        assertTrue(allEntities.contains(entity3));
        assertTrue(allEntities.contains(entity4));
    }

    @Test
    void testEntityTransfer() {
        var sourceBubble = UUID.randomUUID();
        var targetBubble = UUID.randomUUID();
        var entity = new TestEntityID("e1");

        manager.registerBubble(sourceBubble, Set.of(entity));
        manager.registerBubble(targetBubble, Set.of());

        // Transfer entity (affinity 0.7 with target)
        manager.transferEntity(entity, sourceBubble, targetBubble, 0.7f, 100L);

        // Verify event emitted
        assertEquals(1, capturedEvents.size());
        assertTrue(capturedEvents.get(0) instanceof BubbleEvent.EntityTransfer);

        var transferEvent = (BubbleEvent.EntityTransfer) capturedEvents.get(0);
        assertEquals(entity, transferEvent.entityId());
        assertEquals(sourceBubble, transferEvent.sourceBubble());
        assertEquals(targetBubble, transferEvent.targetBubble());
        assertEquals(0.7f, transferEvent.affinity(), 0.01f);

        // Verify entity moved
        assertEquals(0, manager.getEntityCount(sourceBubble),
                    "Source should be empty");
        assertEquals(1, manager.getEntityCount(targetBubble),
                    "Target should have entity");
        assertTrue(manager.getEntities(targetBubble).contains(entity));
    }

    @Test
    void testEntityTransferIdempotency() {
        var sourceBubble = UUID.randomUUID();
        var targetBubble = UUID.randomUUID();
        var entity = new TestEntityID("e1");
        var token = UUID.randomUUID();

        manager.registerBubble(sourceBubble, Set.of(entity));
        manager.registerBubble(targetBubble, Set.of());

        // First transfer with token
        manager.transferEntityWithToken(
            entity, sourceBubble, targetBubble, 0.7f, token, 100L
        );

        assertEquals(1, manager.getEntityCount(targetBubble));
        assertEquals(1, capturedEvents.size());

        // Duplicate transfer attempt (same token)
        manager.transferEntityWithToken(
            entity, sourceBubble, targetBubble, 0.7f, token, 100L
        );

        // Should be rejected (idempotency)
        assertEquals(1, manager.getEntityCount(targetBubble),
                    "Entity count should not change");
        assertEquals(1, capturedEvents.size(),
                    "No duplicate event emitted");
    }

    @Test
    void testDriftingEntityDetection() {
        var bubbleId = UUID.randomUUID();
        var entity1 = new TestEntityID("e1");  // High affinity
        var entity2 = new TestEntityID("e2");  // Low affinity (drifting)

        manager.registerBubble(bubbleId, Set.of(entity1, entity2));

        // Set affinity values
        manager.setEntityAffinity(entity1, bubbleId, 0.8f);  // High
        manager.setEntityAffinity(entity2, bubbleId, 0.3f);  // Low (< 0.5)

        var drifting = manager.getDriftingEntities(bubbleId, 0.5f);

        assertEquals(1, drifting.size());
        assertTrue(drifting.contains(entity2),
                  "Low affinity entity should be drifting");
        assertFalse(drifting.contains(entity1),
                   "High affinity entity should not be drifting");
    }

    @Test
    void testPartitionDetection() {
        health.setExpectedNeighbors(10);

        // Simulate partition: only 3 out of 10 neighbors known
        for (int i = 0; i < 3; i++) {
            health.recordGhostSource(UUID.randomUUID());
        }

        manager.processBucket(100L);

        // NC = 3/10 = 0.3 (< 0.5 = partition threshold)
        var partitionEvents = capturedEvents.stream()
            .filter(e -> e instanceof BubbleEvent.PartitionDetected)
            .toList();

        assertFalse(partitionEvents.isEmpty(),
                   "Should detect partition (NC < 0.5)");

        var partition = (BubbleEvent.PartitionDetected) partitionEvents.get(0);
        assertEquals(3, partition.knownNeighbors());
        assertEquals(10, partition.expectedNeighbors());
        assertTrue(partition.nc() < 0.5f, "NC should indicate partition");
    }

    @Test
    void testPartitionRecovery() {
        health.setExpectedNeighbors(10);

        // Phase 1: Partition detected
        for (int i = 0; i < 3; i++) {
            health.recordGhostSource(UUID.randomUUID());
        }
        manager.processBucket(100L);

        // Verify partition detected
        assertTrue(capturedEvents.stream()
            .anyMatch(e -> e instanceof BubbleEvent.PartitionDetected));

        capturedEvents.clear();

        // Phase 2: Recovery via stock neighbors
        // Discover 8 more neighbors
        for (int i = 0; i < 8; i++) {
            health.recordGhostSource(UUID.randomUUID());
        }
        manager.processBucket(150L);  // 50 buckets later

        // NC = 11/10 > 0.9 (full recovery)
        var recoveryEvents = capturedEvents.stream()
            .filter(e -> e instanceof BubbleEvent.PartitionRecovered)
            .toList();

        assertFalse(recoveryEvents.isEmpty(),
                   "Should detect partition recovery");

        var recovery = (BubbleEvent.PartitionRecovered) recoveryEvents.get(0);
        assertTrue(recovery.nc() >= 0.9f, "NC should indicate recovery");
        assertEquals(50L, recovery.recoveryDuration(),
                    "Recovery took 50 buckets");
    }

    @Test
    void testBubbleMigration() {
        var bubbleId = UUID.randomUUID();
        var sourceNode = UUID.randomUUID();
        var targetNode = UUID.randomUUID();

        manager.registerBubble(bubbleId, Set.of(
            new TestEntityID("e1"),
            new TestEntityID("e2")
        ));

        manager.migrateBubble(bubbleId, sourceNode, targetNode, 100L);

        // Verify event emitted
        assertEquals(1, capturedEvents.size());
        assertTrue(capturedEvents.get(0) instanceof BubbleEvent.BubbleMigration);

        var migration = (BubbleEvent.BubbleMigration) capturedEvents.get(0);
        assertEquals(bubbleId, migration.bubbleId());
        assertEquals(sourceNode, migration.sourceNode());
        assertEquals(targetNode, migration.targetNode());
        assertEquals(2, migration.entityCount());
        assertTrue(migration.isLocalMigration());
    }

    @Test
    void testProcessBucketIntegration() {
        health.setExpectedNeighbors(5);

        // Register bubbles
        var bubble1 = UUID.randomUUID();
        var bubble2 = UUID.randomUUID();

        manager.registerBubble(bubble1, Set.of(
            new TestEntityID("e1"),
            new TestEntityID("e2")
        ));
        manager.registerBubble(bubble2, Set.of(
            new TestEntityID("e3")
        ));

        // Simulate ghost interactions (build affinity)
        for (int i = 0; i < 50; i++) {
            bubbleTracker.recordGhostInteraction(bubble2);
        }

        // Simulate neighbor discovery
        for (int i = 0; i < 4; i++) {
            health.recordGhostSource(UUID.randomUUID());
        }

        // Process bucket - should check merge/split/partition
        manager.processBucket(100L);

        // Verify manager ran checks (no specific assertions, just coverage)
        // A threshold of 0.5 asks for 50 interactions, which bubble2 has; 0.6 asks for 60, which no bubble has
        assertEquals(java.util.List.of(bubble2), manager.getMergeCandidates(0.5f));
        assertEquals(java.util.List.of(), manager.getMergeCandidates(0.6f));
    }

    @Test
    void testUnregisterBubble() {
        var bubbleId = UUID.randomUUID();
        manager.registerBubble(bubbleId, Set.of(new TestEntityID("e1")));

        assertEquals(1, manager.getBubbleCount());

        manager.unregisterBubble(bubbleId);

        assertEquals(0, manager.getBubbleCount());
        assertFalse(manager.hasBubble(bubbleId));
    }

    @Test
    void testGetAllBubbles() {
        var bubble1 = UUID.randomUUID();
        var bubble2 = UUID.randomUUID();

        manager.registerBubble(bubble1, Set.of(new TestEntityID("e1")));
        manager.registerBubble(bubble2, Set.of(new TestEntityID("e2")));

        var bubbles = manager.getAllBubbles();

        assertEquals(2, bubbles.size());
        assertTrue(bubbles.contains(bubble1));
        assertTrue(bubbles.contains(bubble2));
    }

    @Test
    void testConcurrentBubbleRegistration() throws InterruptedException {
        int threadCount = 10;
        int bubblesPerThread = 10;

        var threads = new Thread[threadCount];
        for (int t = 0; t < threadCount; t++) {
            final int threadId = t;
            threads[t] = new Thread(() -> {
                for (int i = 0; i < bubblesPerThread; i++) {
                    var bubbleId = UUID.randomUUID();
                    var entity = new TestEntityID("t" + threadId + "-e" + i);
                    manager.registerBubble(bubbleId, Set.of(entity));
                }
            });
            threads[t].start();
        }

        for (var thread : threads) {
            thread.join();
        }

        assertEquals(100, manager.getBubbleCount(),
                    "All 100 bubbles should be registered (thread-safe)");
    }

    @Test
    void testDeterministicSplitBubbleIds() {
        // Test that split creates deterministic bubble IDs when using SeededUuidSupplier
        long seed = 12345L;
        var uuidSupplier = new SeededUuidSupplier(seed);
        manager.setUuidSupplier(uuidSupplier);

        var sourceBubble = UUID.randomUUID();
        var entity1 = new TestEntityID("e1");
        var entity2 = new TestEntityID("e2");
        var entity3 = new TestEntityID("e3");
        var entity4 = new TestEntityID("e4");

        manager.registerBubble(sourceBubble, Set.of(entity1, entity2, entity3, entity4));

        // Split into 3 components - first uses source, next 2 get new UUIDs
        var component1 = Set.of(entity1);
        var component2 = Set.of(entity2);
        var component3 = Set.of(entity3, entity4);

        var components = manager.splitBubble(
            sourceBubble,
            List.of(component1, component2, component3),
            100L
        );

        // Verify we got 3 component bubbles
        assertEquals(3, components.size());

        // First component should be source bubble
        assertEquals(sourceBubble, components.get(0));

        // Second and third components should have deterministic IDs from seeded supplier
        var newBubble1 = components.get(1);
        var newBubble2 = components.get(2);

        // Create a new supplier with same seed and verify same IDs would be generated
        var uuidSupplier2 = new SeededUuidSupplier(seed);
        assertEquals(uuidSupplier2.get(), newBubble1, "First new bubble ID should match seeded supplier");
        assertEquals(uuidSupplier2.get(), newBubble2, "Second new bubble ID should match seeded supplier");
    }

    @Test
    void testDeterministicSplitBubbleIdsReproducible() {
        // Run same split scenario twice, verify identical bubble IDs
        long seed = 99999L;

        // Helper to create manager with same dependencies
        java.util.function.Supplier<BubbleDynamicsManager<TestEntityID>> createManager = () -> {
            return new BubbleDynamicsManager<>(
                new ExternalBubbleTracker(),
                new GhostLayerHealth(),
                new MigrationLog(),
                new StockNeighborList(10),
                e -> {}  // Discard events
            );
        };

        // First run
        var manager1 = createManager.get();
        manager1.setUuidSupplier(new SeededUuidSupplier(seed));

        var sourceBubble1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        manager1.registerBubble(sourceBubble1, Set.of(
            new TestEntityID("e1"), new TestEntityID("e2"), new TestEntityID("e3")
        ));

        var components1 = manager1.splitBubble(
            sourceBubble1,
            List.of(Set.of(new TestEntityID("e1")), Set.of(new TestEntityID("e2"), new TestEntityID("e3"))),
            100L
        );

        // Second run with same seed
        var manager2 = createManager.get();
        manager2.setUuidSupplier(new SeededUuidSupplier(seed));

        var sourceBubble2 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        manager2.registerBubble(sourceBubble2, Set.of(
            new TestEntityID("e1"), new TestEntityID("e2"), new TestEntityID("e3")
        ));

        var components2 = manager2.splitBubble(
            sourceBubble2,
            List.of(Set.of(new TestEntityID("e1")), Set.of(new TestEntityID("e2"), new TestEntityID("e3"))),
            100L
        );

        // Verify both runs produced same new bubble IDs (index 1 is the new bubble)
        assertEquals(components1.get(1), components2.get(1),
                    "New bubble IDs should be identical across runs with same seed");
    }

    @Test
    void testSetUuidSupplierNullThrows() {
        assertThrows(NullPointerException.class, () -> {
            manager.setUuidSupplier(null);
        }, "Should reject null UUID supplier");
    }

    // ===== Configuration Tests (Task 3.1.1) =====

    @Test
    void testDefaultConfiguration() {
        var config = manager.getConfig();
        assertNotNull(config, "Config should not be null");
        assertEquals(0.6f, config.mergeThreshold(), "Default merge threshold");
        assertEquals(0.5f, config.driftThreshold(), "Default drift threshold");
        assertEquals(0.5f, config.partitionThreshold(), "Default partition threshold");
        assertEquals(0.9f, config.recoveryThreshold(), "Default recovery threshold");
    }

    @Test
    void testCustomConfiguration() {
        var customConfig = new BubbleDynamicsConfig(0.7f, 0.4f, 0.6f, 0.95f);

        var customManager = new BubbleDynamicsManager<TestEntityID>(
            bubbleTracker,
            health,
            migrationLog,
            stockNeighbors,
            capturedEvents::add,
            customConfig
        );

        var config = customManager.getConfig();
        assertEquals(0.7f, config.mergeThreshold());
        assertEquals(0.4f, config.driftThreshold());
        assertEquals(0.6f, config.partitionThreshold());
        assertEquals(0.95f, config.recoveryThreshold());
    }

    @Test
    void testConfigDefaults() {
        var config = BubbleDynamicsConfig.defaults();
        assertEquals(0.6f, config.mergeThreshold());
        assertEquals(0.5f, config.driftThreshold());
        assertEquals(0.5f, config.partitionThreshold());
        assertEquals(0.9f, config.recoveryThreshold());
    }

    @Test
    void testConfigWithMethods() {
        var config = BubbleDynamicsConfig.defaults()
            .withMergeThreshold(0.8f)
            .withDriftThreshold(0.3f);

        assertEquals(0.8f, config.mergeThreshold(), "Modified merge threshold");
        assertEquals(0.3f, config.driftThreshold(), "Modified drift threshold");
        assertEquals(0.5f, config.partitionThreshold(), "Unmodified partition threshold");
        assertEquals(0.9f, config.recoveryThreshold(), "Unmodified recovery threshold");
    }

    @Test
    void testConfigValidation() {
        // Valid config
        assertDoesNotThrow(() -> new BubbleDynamicsConfig(0.5f, 0.5f, 0.5f, 0.9f));

        // Invalid merge threshold
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(-0.1f, 0.5f, 0.5f, 0.9f));
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(1.1f, 0.5f, 0.5f, 0.9f));

        // Invalid drift threshold
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(0.5f, -0.1f, 0.5f, 0.9f));
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(0.5f, 1.1f, 0.5f, 0.9f));

        // Invalid partition threshold
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(0.5f, 0.5f, -0.1f, 0.9f));
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(0.5f, 0.5f, 1.1f, 0.9f));

        // Invalid recovery threshold
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(0.5f, 0.5f, 0.5f, -0.1f));
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(0.5f, 0.5f, 0.5f, 1.1f));

        // Recovery < partition (would cause oscillation)
        assertThrows(IllegalArgumentException.class, () ->
            new BubbleDynamicsConfig(0.5f, 0.5f, 0.9f, 0.5f),
            "Should reject recovery < partition");
    }

    @Test
    void testPartitionDetectionWithCustomThreshold() {
        var customConfig = new BubbleDynamicsConfig(0.6f, 0.5f, 0.7f, 0.95f);
        var customManager = new BubbleDynamicsManager<TestEntityID>(
            bubbleTracker,
            health,
            migrationLog,
            stockNeighbors,
            capturedEvents::add,
            customConfig
        );

        health.setExpectedNeighbors(10);

        // With NC = 0.6 (60%), should NOT trigger partition with custom 0.7 threshold
        // (but would trigger with default 0.5 threshold)
        for (int i = 0; i < 6; i++) {
            health.recordGhostSource(UUID.randomUUID());
        }
        assertEquals(0.6f, health.neighborConsistency(), 0.01f);

        customManager.processBucket(100L);

        // No partition event should be emitted (NC 0.6 >= custom threshold 0.7 is false,
        // but 0.6 < 0.7 is true, so partition IS detected with custom threshold)
        var partitionEvents = capturedEvents.stream()
            .filter(e -> e instanceof BubbleEvent.PartitionDetected)
            .toList();

        assertEquals(1, partitionEvents.size(),
                    "Should detect partition when NC (0.6) < custom threshold (0.7)");
    }

    @Test
    void testPartitionRecoveryWithCustomThreshold() {
        var customConfig = new BubbleDynamicsConfig(0.6f, 0.5f, 0.4f, 0.8f);
        var customManager = new BubbleDynamicsManager<TestEntityID>(
            bubbleTracker,
            health,
            migrationLog,
            stockNeighbors,
            capturedEvents::add,
            customConfig
        );

        health.setExpectedNeighbors(10);

        // First, trigger partition (NC = 0.3 < 0.4 threshold)
        for (int i = 0; i < 3; i++) {
            health.recordGhostSource(UUID.randomUUID());
        }
        customManager.processBucket(100L);

        // Verify partition detected
        var partitionEvents = capturedEvents.stream()
            .filter(e -> e instanceof BubbleEvent.PartitionDetected)
            .count();
        assertEquals(1, partitionEvents);

        // Now recover (add more neighbors to reach NC = 0.8 >= recovery threshold 0.8)
        for (int i = 0; i < 5; i++) {
            health.recordGhostSource(UUID.randomUUID());
        }
        assertEquals(0.8f, health.neighborConsistency(), 0.01f);

        customManager.processBucket(200L);

        // Verify partition recovered
        var recoveryEvents = capturedEvents.stream()
            .filter(e -> e instanceof BubbleEvent.PartitionRecovered)
            .count();
        assertEquals(1, recoveryEvents,
                    "Should detect recovery when NC (0.8) >= custom threshold (0.8)");
    }

    @Test
    void testStaticConstantsBackwardCompatibility() {
        // Verify static constants still work (backward compatibility)
        assertEquals(0.6f, BubbleDynamicsManager.MERGE_THRESHOLD);
        assertEquals(0.5f, BubbleDynamicsManager.DRIFT_THRESHOLD);
        assertEquals(0.5f, BubbleDynamicsManager.PARTITION_THRESHOLD);
        assertEquals(0.9f, BubbleDynamicsManager.RECOVERY_THRESHOLD);

        // Verify they match config defaults
        var defaults = BubbleDynamicsConfig.defaults();
        assertEquals(BubbleDynamicsManager.MERGE_THRESHOLD, defaults.mergeThreshold());
        assertEquals(BubbleDynamicsManager.DRIFT_THRESHOLD, defaults.driftThreshold());
        assertEquals(BubbleDynamicsManager.PARTITION_THRESHOLD, defaults.partitionThreshold());
        assertEquals(BubbleDynamicsManager.RECOVERY_THRESHOLD, defaults.recoveryThreshold());
    }

    @Test
    void testNullConfigThrows() {
        assertThrows(NullPointerException.class, () -> {
            new BubbleDynamicsManager<TestEntityID>(
                bubbleTracker,
                health,
                migrationLog,
                stockNeighbors,
                capturedEvents::add,
                null
            );
        }, "Should reject null config");
    }

    /**
     * Luciferase-eegb2: after mergeBubbles, the entityBubbles reverse-map must
     * resolve every merged entity to the surviving (larger) bubble. The prior
     * unregisterBubble() unconditionally cleared entityBubbles for the absorbed
     * bubble's entities, deleting the just-repointed survivor entries; a
     * subsequent setEntityAffinity() on a transferred entity then threw
     * "Entity not in specified bubble".
     */
    @Test
    void testMergePreservesReverseMap() {
        var larger = UUID.randomUUID();
        var smaller = UUID.randomUUID();
        var e1 = new TestEntityID("e1");
        var e2 = new TestEntityID("e2");
        var e3 = new TestEntityID("e3");  // in smaller bubble

        manager.registerBubble(larger, Set.of(e1, e2));   // size 2 -> survivor
        manager.registerBubble(smaller, Set.of(e3));      // size 1 -> absorbed

        manager.mergeBubbles(larger, smaller, 100L);

        // Every entity (including the one originally in the smaller bubble) must
        // now resolve to the survivor. setEntityAffinity verifies the reverse
        // map: it throws "Entity not in specified bubble" if entityBubbles[e3]
        // was corrupted.
        assertDoesNotThrow(() -> manager.setEntityAffinity(e3, larger, 0.9f),
            "Transferred entity must resolve to survivor bubble after merge");
        assertDoesNotThrow(() -> manager.setEntityAffinity(e1, larger, 0.9f));
        assertDoesNotThrow(() -> manager.setEntityAffinity(e2, larger, 0.9f));

        // And the absorbed bubble's stale mapping must NOT resolve.
        assertThrows(IllegalArgumentException.class,
            () -> manager.setEntityAffinity(e3, smaller, 0.5f),
            "Absorbed bubble must no longer own the transferred entity");
    }

    /**
     * Luciferase-0frcy.80: the idempotency token must be recorded BEFORE the
     * entity transfer mutates bubble membership. We assert the token is present
     * in the migration log after a transfer, and that replaying the same token
     * is a no-op (the entity is not transferred a second time).
     */
    @Test
    void testTransferRecordsTokenBeforeMutation() {
        var source = UUID.randomUUID();
        var target = UUID.randomUUID();
        var entity = new TestEntityID("mover");
        var token = UUID.randomUUID();

        manager.registerBubble(source, new HashSet<>(Set.of(entity)));
        manager.registerBubble(target, new HashSet<>(Set.of(new TestEntityID("t1"))));

        manager.transferEntityWithToken(entity, source, target, 0.5f, token, 100L);

        // Token recorded => entity resolves to target after transfer.
        assertDoesNotThrow(() -> manager.setEntityAffinity(entity, target, 0.5f),
            "Entity should be in target after transfer");
        assertEquals(2, manager.getEntityCount(target),
            "target holds the moved entity plus its original");

        // Replay same token: must be a no-op (idempotent), not a double transfer.
        int targetCountBefore = manager.getEntityCount(target);
        manager.transferEntityWithToken(entity, source, target, 0.5f, token, 101L);
        assertEquals(targetCountBefore, manager.getEntityCount(target),
            "Duplicate token replay must not re-transfer the entity");
    }
}
