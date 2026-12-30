/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubbleMigrationIntegration;
import com.hellblazer.luciferase.simulation.causality.*;
import com.hellblazer.luciferase.simulation.distributed.migration.*;
import com.hellblazer.luciferase.simulation.events.*;
import org.junit.jupiter.api.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Performance and resilience validation for Phase 7F Day 8.
 * Tests throughput, latency percentiles, sustained load, memory profiling,
 * stress scenarios, and consistency under extreme conditions.
 * Validates that the distributed simulation framework meets performance
 * targets across all topologies and failure modes.
 * <p>
 * The untagged tests check what each workload leaves in the migrators. Throughput and latency bounds are tagged
 * {@code performance} and run under {@code -Pperformance}.
 */
@DisplayName("Performance & Resilience Validation - Phase 7F Day 8")
class PerformanceResilienceValidationTest {

    private static final Logger log = LoggerFactory.getLogger(PerformanceResilienceValidationTest.class);

    private static final int SMALL_CLUSTER = 3;
    private static final int MEDIUM_CLUSTER = 6;
    private static final int LARGE_CLUSTER = 8;

    private UUID[] nodeIds;
    private DistributedBubbleNode[] nodes;
    private OptimisticMigratorImpl[] migrators;
    private FakeNetworkChannel[] channels;
    private int clusterSize;

    @BeforeEach
    void setUp() {
        FakeNetworkChannel.clearNetwork();
    }

    @AfterEach
    void tearDown() {
        FakeNetworkChannel.clearNetwork();
    }

    private void initializeCluster(int size) {
        clusterSize = size;
        nodeIds = new UUID[clusterSize];
        nodes = new DistributedBubbleNode[clusterSize];
        migrators = new OptimisticMigratorImpl[clusterSize];

        channels = new FakeNetworkChannel[clusterSize];

        // Phase 1: Create all node IDs and initialize channels
        for (int i = 0; i < clusterSize; i++) {
            nodeIds[i] = UUID.randomUUID();
            channels[i] = new FakeNetworkChannel(nodeIds[i]);
            channels[i].initialize(nodeIds[i], "localhost:" + (12000 + i));
        }

        // Phase 2: Register all nodes with all channels
        for (int i = 0; i < clusterSize; i++) {
            for (int j = 0; j < clusterSize; j++) {
                if (i != j) {
                    channels[i].registerNode(nodeIds[j], "localhost:" + (12000 + j));
                }
            }
        }

        // Phase 3: Create bubbles, migrators, and distributed nodes
        for (int i = 0; i < clusterSize; i++) {
            var bubble = new EnhancedBubble(nodeIds[i], (byte) 10, 100L);

            var mockView = mock(com.hellblazer.luciferase.simulation.delos.MembershipView.class);
            var viewMonitor = new FirefliesViewMonitor(mockView, clusterSize);
            var fsm = new EntityMigrationStateMachine(viewMonitor);

            migrators[i] = new OptimisticMigratorImpl();
            var oracle = new MigrationOracleImpl(clusterSize, clusterSize, clusterSize);

            var integration = new EnhancedBubbleMigrationIntegration(
                bubble, fsm, oracle, migrators[i], viewMonitor, clusterSize);

            nodes[i] = new DistributedBubbleNode(nodeIds[i], bubble, channels[i], integration, fsm);
        }

        log.info("Cluster initialized: {} nodes", clusterSize);
    }

    /** One migration of {@code entityId} from a node to the next: initiate, defer one update, flush it. */
    private void migrate(int sourceIdx, UUID entityId, int i) {
        int targetIdx = (sourceIdx + 1) % clusterSize;
        assertTrue(nodes[sourceIdx].initiateRemoteMigration(entityId, nodeIds[targetIdx]),
                   "migration of " + entityId + " must start");
        migrators[sourceIdx].queueDeferredUpdate(entityId,
            new float[]{i, i+1, i+2}, new float[]{0.1f, 0.2f, 0.3f});
        migrators[sourceIdx].flushDeferredUpdates(entityId);
    }

    /** {@code count} migrations of distinct entities, spread over the source nodes. Returns each one's duration in ns. */
    private long[] migrateDistinctEntities(int count) {
        var durations = new long[count];
        for (int i = 0; i < count; i++) {
            var entityId = UUID.randomUUID();
            long start = System.nanoTime();
            migrate(i % (clusterSize - 1), entityId, i);
            durations[i] = System.nanoTime() - start;
        }
        return durations;
    }

    /** Every migration was started, had its one deferred update queued and flushed, and left nothing pending. */
    private void assertEveryMigrationCompleted(long expected) {
        var all = Arrays.asList(migrators);
        assertEquals(expected, all.stream().mapToLong(OptimisticMigratorImpl::getTotalMigrationsInitiated).sum());
        assertEquals(expected, all.stream().mapToLong(OptimisticMigratorImpl::getTotalDeferredEventsQueued).sum());
        assertEquals(expected, all.stream().mapToLong(OptimisticMigratorImpl::getTotalDeferredEventsFlushed).sum());
        assertEquals(expected, all.stream().mapToLong(OptimisticMigratorImpl::getTotalMigrationsCompleted).sum());
        assertEquals(0, all.stream().mapToInt(OptimisticMigratorImpl::getPendingDeferredCount).sum());
    }

    private double throughputOf(int migrations) {
        long start = System.nanoTime();
        migrateDistinctEntities(migrations);
        return migrations / ((System.nanoTime() - start) / 1_000_000_000.0);
    }

    @Test
    @DisplayName("Throughput benchmark workload completes (3-node cluster)")
    void testThroughputBenchmark() {
        initializeCluster(SMALL_CLUSTER);
        migrateDistinctEntities(200);
        assertEveryMigrationCompleted(200);
    }

    @Test
    @Tag("performance")
    @DisplayName("Throughput above 100 migrations/second (3-node cluster)")
    void throughputIsAboveOneHundredPerSecond() {
        initializeCluster(SMALL_CLUSTER);
        var throughput = throughputOf(200);
        assertTrue(throughput > 100, "Throughput too low: " + throughput);
    }

    @Test
    @DisplayName("Latency percentile workload completes (6-node cluster)")
    void testLatencyPercentiles() {
        initializeCluster(MEDIUM_CLUSTER);
        migrateDistinctEntities(500);
        assertEveryMigrationCompleted(500);
    }

    @Test
    @Tag("performance")
    @DisplayName("Latency percentiles: p50, p95, p99 (6-node cluster)")
    void latencyPercentilesAreWithinTargets() {
        initializeCluster(MEDIUM_CLUSTER);
        var durations = migrateDistinctEntities(500);
        Arrays.sort(durations);
        long p50 = durations[durations.length / 2] / 1_000_000;
        long p95 = durations[(int) (durations.length * 0.95)] / 1_000_000;
        long p99 = durations[(int) (durations.length * 0.99)] / 1_000_000;

        log.info("Latency percentiles (ms): p50={}, p95={}, p99={}", p50, p95, p99);

        assertTrue(p50 < 50, "p50 latency too high: " + p50);
        assertTrue(p95 < 200, "p95 latency too high: " + p95);
        assertTrue(p99 < 500, "p99 latency too high: " + p99);
    }

    @Test
    @DisplayName("Sustained load: repeated migrations of 200 entities")
    void testSustainedLoad() {
        initializeCluster(MEDIUM_CLUSTER);

        var entities = new ArrayList<UUID>();
        for (int i = 0; i < 200; i++) {
            entities.add(UUID.randomUUID());
        }
        for (int migration = 0; migration < 5; migration++) {
            for (int entityIdx = 0; entityIdx < entities.size(); entityIdx++) {
                migrate(entityIdx % (clusterSize - 1), entities.get(entityIdx), migration);
            }
        }

        assertEveryMigrationCompleted(1000);
    }

    @Test
    @Tag("performance")
    @DisplayName("Memory efficiency: heap usage under sustained load")
    void testMemoryEfficiency() {
        initializeCluster(MEDIUM_CLUSTER);

        var runtime = Runtime.getRuntime();
        long initialMemory = runtime.totalMemory() - runtime.freeMemory();

        int totalMigrations = 1000;
        for (int i = 0; i < totalMigrations; i++) {
            var entityId = UUID.randomUUID();
            int sourceIdx = i % (clusterSize - 1);
            int targetIdx = (sourceIdx + 1) % clusterSize;

            nodes[sourceIdx].initiateRemoteMigration(entityId, nodeIds[targetIdx]);
            migrators[sourceIdx].queueDeferredUpdate(entityId,
                new float[]{i, i+1, i+2}, new float[]{0.1f, 0.2f, 0.3f});
            migrators[sourceIdx].flushDeferredUpdates(entityId);
        }

        // Force garbage collection
        System.gc();

        long finalMemory = runtime.totalMemory() - runtime.freeMemory();
        long memoryUsedMB = (finalMemory - initialMemory) / (1024 * 1024);
        double memoryPerMigrationKB = (finalMemory - initialMemory) / (1024.0 * totalMigrations);

        log.info("Memory efficiency: {} MB used for {} migrations ({:.2f} KB/migration)",
                 memoryUsedMB, totalMigrations, memoryPerMigrationKB);

        // Target: <10 KB per migration for memory efficiency
        assertTrue(memoryPerMigrationKB < 10,
                  "Memory usage too high: " + memoryPerMigrationKB + " KB/migration");
    }

    @Test
    @DisplayName("Stress test: combined latency and packet loss (8-node cluster)")
    void testStressWithCombinedConditions() throws InterruptedException {
        initializeCluster(LARGE_CLUSTER);

        var delivered = ConcurrentHashMap.<UUID>newKeySet();
        var arrivals = new Semaphore(0);
        for (int i = 0; i < clusterSize; i++) {
            nodes[i].setNetworkLatency(50 + (i * 10)); // 50-120ms varied latency
            channels[i].setSeed(1000 + i);
            nodes[i].setPacketLoss(0.20); // 20% packet loss
            var node = nodes[i];
            channels[i].setEntityDepartureListener((source, event) -> {
                // Recorded first: what is checked is what the network delivers, and the node then refuses an entity it
                // has never tracked by throwing
                delivered.add(event.getEntityId());
                arrivals.release();
                node.onEntityDeparture(source, event);
            });
        }

        int totalMigrations = 300;
        var sent = new HashSet<UUID>();
        for (int i = 0; i < totalMigrations; i++) {
            int sourceIdx = i % (clusterSize - 1);
            int targetIdx = (sourceIdx + 1) % clusterSize;
            var entityId = UUID.randomUUID();
            // Loss and latency are the network's: starting and flushing a migration must not depend on them
            migrate(sourceIdx, entityId, i);
            var event = new EntityDepartureEvent(entityId, nodeIds[sourceIdx], nodeIds[targetIdx],
                                                 EntityMigrationState.MIGRATING_OUT, i);
            if (nodes[sourceIdx].sendEntityDeparture(nodeIds[targetIdx], event)) {
                sent.add(entityId);
            }
        }

        assertEveryMigrationCompleted(totalMigrations);
        assertTrue(sent.size() < totalMigrations, "20% loss must drop some departures");
        assertTrue(sent.size() >= totalMigrations * 7 / 10, "too many dropped: sent " + sent.size());
        assertTrue(arrivals.tryAcquire(sent.size(), 60, TimeUnit.SECONDS),
                   "every departure that was not dropped arrives, got " + delivered.size() + " of " + sent.size());
        assertEquals(sent, delivered, "exactly the departures sent arrive");
    }

    @Test
    @DisplayName("Consistency validation: all entities remain consistent under extreme load")
    void testConsistencyUnderExtremeLoad() {
        initializeCluster(LARGE_CLUSTER);

        var entities = new ArrayList<UUID>();
        for (int i = 0; i < 500; i++) {
            entities.add(UUID.randomUUID());
        }
        for (int migration = 0; migration < 3; migration++) {
            for (var entityId : entities) {
                migrate(Math.floorMod(entityId.hashCode(), clusterSize - 1), entityId, migration);
            }
        }

        assertEveryMigrationCompleted(1500);
    }

    /**
     * A thousand migrations on the small cluster all complete. No baseline is stored and no rate is measured, so this
     * detects no performance regression.
     */
    @Test
    @DisplayName("A thousand migrations on the small cluster all complete")
    void thousandMigrationsOnTheSmallClusterComplete() {
        initializeCluster(SMALL_CLUSTER);
        migrateDistinctEntities(1000);
        assertEveryMigrationCompleted(1000);
    }

    @Test
    @DisplayName("Network scalability: the workload completes on 3, 4, 6 and 8 nodes")
    void testNetworkScalability() {
        for (int size : new int[]{3, 4, 6, 8}) {
            FakeNetworkChannel.clearNetwork();
            initializeCluster(size);
            migrateDistinctEntities(100);
            assertEveryMigrationCompleted(100);
        }
    }

    @Test
    @Tag("performance")
    @DisplayName("Network scalability: over 50 migrations/second on 3, 4, 6 and 8 nodes")
    void everyClusterSizeSustainsFiftyMigrationsPerSecond() {
        for (int size : new int[]{3, 4, 6, 8}) {
            FakeNetworkChannel.clearNetwork();
            initializeCluster(size);
            var throughput = throughputOf(100);
            assertTrue(throughput > 50, "cluster size " + size + " throughput too low: " + throughput);
        }
    }

    @Test
    @DisplayName("Final validation: a mixed workload over every pair of 8 nodes completes")
    void testFinalPhase7FValidation() {
        initializeCluster(LARGE_CLUSTER);
        runMixedWorkload(400);
        assertEveryMigrationCompleted(400);
    }

    @Test
    @Tag("performance")
    @DisplayName("Final validation: the mixed workload exceeds 50 migrations/second")
    void mixedWorkloadExceedsFiftyMigrationsPerSecond() {
        initializeCluster(LARGE_CLUSTER);
        long start = System.nanoTime();
        runMixedWorkload(400);
        var throughput = 400 / ((System.nanoTime() - start) / 1_000_000_000.0);
        assertTrue(throughput > 50, "Final throughput below acceptable threshold: " + throughput);
    }

    /** Migrations over every ordered pair of distinct nodes in turn. */
    private void runMixedWorkload(int size) {
        var pairs = new ArrayList<int[]>();
        for (int i = 0; i < clusterSize; i++) {
            for (int j = 0; j < clusterSize; j++) {
                if (i != j) {
                    pairs.add(new int[]{i, j});
                }
            }
        }
        for (int i = 0; i < size; i++) {
            var entityId = UUID.randomUUID();
            var pair = pairs.get(i % pairs.size());
            assertTrue(nodes[pair[0]].initiateRemoteMigration(entityId, nodeIds[pair[1]]));
            migrators[pair[0]].queueDeferredUpdate(entityId,
                new float[]{i, i+1, i+2}, new float[]{0.1f, 0.2f, 0.3f});
            migrators[pair[0]].flushDeferredUpdates(entityId);
        }
    }
}
