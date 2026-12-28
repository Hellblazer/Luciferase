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
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorClient;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorServer;
import com.hellblazer.luciferase.lucien.balancing.grpc.GrpcBalanceExchange;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceViolation;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SpatialKey;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests for Phase 4 Distributed Scaling.
 * Tests the complete pipeline: ParallelViolationDetector → ButterflyViolationAggregator → DistributedViolationAggregator → gRPC.
 *
 * <p>Uses in-memory gRPC (InProcessServer/Channel) for testing the complete distributed workflow
 * without requiring actual network sockets.
 *
 * <p>What each pipeline gathers is asserted by untagged tests. The wall-clock bounds are separate tests tagged
 * {@code performance}.
 *
 * @author hal.hildebrand
 */
class Phase4E2ETest {

    private final List<Partition> partitions = new ArrayList<>();
    private final Map<Integer, Server> servers = new ConcurrentHashMap<>();

    /**
     * Unique prefix for this test instance to ensure in-process server names
     * don't collide between tests (gRPC's InProcessServer registry is global).
     */
    private String serverPrefix;

    @BeforeEach
    void setUp() {
        // Generate unique server name prefix for this test to avoid gRPC registry conflicts
        serverPrefix = UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void tearDown() throws Exception {
        // Shutdown all partitions
        for (var partition : partitions) {
            partition.shutdown();
        }
        partitions.clear();

        // Shutdown all servers
        for (var server : servers.values()) {
            server.shutdown();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
        servers.clear();
    }

    /**
     * Test 1: Single partition baseline (no network exchange needed).
     * Verifies that local detection works without distribution.
     */
    @Test
    void testSinglePartitionBaseline() {
        var partition = createPartition(0, 1);
        var expected = domain(partition.createLocalViolations(5));

        var result = partition.detectAndAggregate();

        assertEquals(5, expected.size());
        assertEquals(expected, result);
        assertFalse(result.partial(), "a single partition has no partner to miss");
    }

    @Test
    @Tag("performance")
    void testSinglePartitionBaselineWithinBound() {
        var partition = createPartition(0, 1);
        partition.createLocalViolations(5);

        var startTime = System.currentTimeMillis();
        partition.detectAndAggregate();
        var duration = System.currentTimeMillis() - startTime;

        assertTrue(duration < 50, "Single partition should complete in < 50ms, was: " + duration + "ms");
    }

    /**
     * Test 2: Two partitions with violations (1 butterfly round).
     * Tests the simplest distributed case.
     */
    @Test
    void testTwoPartitionExchange() throws Exception {
        var both = startPartitions(2);
        var expected = domain(both.get(0).createLocalViolations(3));
        expected.addAll(domain(both.get(1).createLocalViolations(2)));

        var result0 = both.get(0).detectAndAggregate();
        var result1 = both.get(1).detectAndAggregate();

        assertEquals(5, expected.size());
        assertEquals(expected, result0, "Partition 0 should see all violations");
        assertEquals(expected, result1, "Partition 1 should see all violations");
        assertFalse(result0.partial());
        assertFalse(result1.partial());
    }

    @Test
    @Tag("performance")
    void testTwoPartitionExchangeWithinBound() throws Exception {
        var both = startPartitions(2);
        both.get(0).createLocalViolations(3);
        both.get(1).createLocalViolations(2);

        var startTime = System.currentTimeMillis();
        both.get(0).detectAndAggregate();
        both.get(1).detectAndAggregate();
        var duration = System.currentTimeMillis() - startTime;

        assertTrue(duration < 200, "Two partitions should complete in < 200ms, was: " + duration + "ms");
    }

    /**
     * Test 3: Four partitions with mixed violations (2 butterfly rounds).
     * Tests full butterfly pattern with power-of-2 partitions.
     *
     * <p>Uses synchronized rounds with barriers to ensure correct butterfly aggregation.
     * The butterfly pattern requires all partitions to complete round N before any
     * starts round N+1. Without synchronization, faster partitions may exchange with
     * partners who haven't completed previous rounds, causing incomplete data propagation.
     */
    @Test
    void testFourPartitionExchange() throws Exception {
        var four = startPartitions(4);
        var expected = createViolations(four, 2, 3, 1, 4);

        var results = executeSynchronizedAggregation(four);

        assertEquals(10, expected.size());
        for (int i = 0; i < 4; i++) {
            assertEquals(expected, domain(results.get(i)), "Partition " + i + " should see all 10 violations");
        }
    }

    @Test
    @Tag("performance")
    void testFourPartitionExchangeWithinBound() throws Exception {
        var four = startPartitions(4);
        createViolations(four, 2, 3, 1, 4);

        var startTime = System.currentTimeMillis();
        executeSynchronizedAggregation(four);
        var duration = System.currentTimeMillis() - startTime;

        assertTrue(duration < 500, "Four partitions should complete in < 500ms, was: " + duration + "ms");
    }

    /**
     * Executes butterfly aggregation with synchronized rounds using barriers.
     * All partitions complete round N before any starts round N+1.
     *
     * <p>Uses a dedicated fixed thread pool (not ForkJoinPool.commonPool) to ensure
     * enough threads are available for all partitions. This is critical for CI
     * environments where the common pool may be undersized and blocking gRPC calls
     * can exhaust the pool.
     */
    private List<Set<BalanceViolation>> executeSynchronizedAggregation(List<Partition> testPartitions) throws Exception {
        int numPartitions = testPartitions.size();
        int numRounds = ButterflyPattern.requiredRounds(numPartitions);

        // Each partition maintains its own aggregated violations
        var aggregatedResults = new ConcurrentHashMap<Integer, Set<BalanceViolation>>();

        // Initialize with local violations
        for (var partition : testPartitions) {
            aggregatedResults.put(partition.rank, new LinkedHashSet<>(partition.localViolations));
        }

        // Use dedicated executor with exactly numPartitions threads to avoid ForkJoinPool issues
        // This ensures all partitions can run concurrently without thread starvation
        var executor = java.util.concurrent.Executors.newFixedThreadPool(numPartitions);
        try {
            // Execute rounds with barriers
            // Note: CI runners may be slow, especially with high violation counts.
            // Use 60-second timeout to accommodate serialization overhead.
            for (int round = 0; round < numRounds; round++) {
                final int currentRound = round;
                var barrier = new CyclicBarrier(numPartitions);
                var latch = new java.util.concurrent.CountDownLatch(numPartitions);
                var errors = new CopyOnWriteArrayList<Exception>();

                for (var partition : testPartitions) {
                    final int partitionRank = partition.rank;
                    executor.submit(() -> {
                        try {
                            executeRound(partition, currentRound, aggregatedResults);
                            barrier.await(60, TimeUnit.SECONDS); // Wait for all to complete this round
                        } catch (Exception e) {
                            errors.add(new RuntimeException("Round " + currentRound + " failed for partition " + partitionRank, e));
                        } finally {
                            latch.countDown();
                        }
                    });
                }

                // Wait for all partitions to complete this round
                if (!latch.await(120, TimeUnit.SECONDS)) {
                    throw new RuntimeException("Round " + currentRound + " timed out after 120 seconds");
                }

                // Check for errors
                if (!errors.isEmpty()) {
                    throw errors.get(0);
                }
            }
        } finally {
            executor.shutdown();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }

        // Collect results
        var results = new ArrayList<Set<BalanceViolation>>();
        for (int i = 0; i < numPartitions; i++) {
            results.add(aggregatedResults.get(i));
        }
        return results;
    }

    /**
     * Executes a single round of butterfly exchange for one partition.
     */
    private void executeRound(Partition partition, int round,
                              ConcurrentHashMap<Integer, Set<BalanceViolation>> aggregatedResults) {
        int partner = ButterflyPattern.getPartner(partition.rank, round, partition.totalPartitions);
        if (partner < 0) {
            return; // No valid partner in this round (non-power-of-2 edge case)
        }

        // Build batch to send (current aggregated violations)
        var myViolations = aggregatedResults.get(partition.rank);
        var batch = ViolationBatch.newBuilder()
            .setRequesterRank(partition.rank)
            .setResponderRank(partner)
            .setRoundNumber(round)
            .setTimestamp(System.currentTimeMillis())
            .addAllViolations(myViolations)
            .build();

        // Exchange with partner via gRPC
        var response = partition.client.exchangeViolations(batch);

        // Merge received violations into our set
        var merged = new LinkedHashSet<>(myViolations);
        merged.addAll(response.getViolationsList());
        aggregatedResults.put(partition.rank, merged);
    }

    /**
     * Test 4: Non-power-of-2 partitions (5 partitions).
     * Tests butterfly pattern with non-power-of-2, verifying skip behavior.
     */
    @Test
    void testNonPowerOfTwoPartitions() throws Exception {
        assertConcurrentAggregationHearsEveryPartner(1, 2, 3, 4, 5);
    }

    /**
     * Test 5: Partition failure during aggregation (graceful degradation).
     * Tests that the butterfly aggregation handles unreachable partitions gracefully
     * by continuing with available partners and returning partial results.
     *
     * <p>With 4 partitions (P0, P1, P2, P3) and P2 down, aggregating one after another:
     * <ul>
     *   <li>P3 gets nothing from P2 and then P1's violations.</li>
     *   <li>P0 gets from P1 what P1 holds by then (its own and P3's), and nothing from P2.</li>
     *   <li>P1, whose partners are P0 and P3, ends with everything reachable.</li>
     * </ul>
     */
    @Test
    void testPartitionFailureDuringAggregation() throws Exception {
        var four = new ArrayList<Partition>();
        for (int i = 0; i < 4; i++) {
            var partition = createPartition(i, 4);
            four.add(partition);
            if (i != 2) { // Don't start server for partition 2 (simulate failure)
                startServer(partition);
            }
        }
        var own0 = domain(four.get(0).createLocalViolations(2));
        var own1 = domain(four.get(1).createLocalViolations(3));
        var own2 = domain(four.get(2).createLocalViolations(5)); // This partition will be unreachable
        var own3 = domain(four.get(3).createLocalViolations(1));
        var fromP1AndP3 = union(own1, own3);
        var reachable = union(own0, fromP1AndP3);

        var result3 = four.get(3).detectAndAggregate();
        var result0 = four.get(0).detectAndAggregate();
        var result1 = four.get(1).detectAndAggregate();

        assertEquals(6, reachable.size());
        assertEquals(5, own2.size());
        assertEquals(fromP1AndP3, result3);
        assertEquals(List.of(2), result3.missingPartners());
        assertEquals(reachable, result0);
        assertEquals(List.of(2), result0.missingPartners());
        assertEquals(reachable, result1);
    }

    /**
     * Test 6: High violation count test.
     * Tests system behavior with large number of violations.
     * Uses synchronized butterfly aggregation to ensure deterministic results.
     */
    @Test
    void testHighViolationCount() throws Exception {
        var four = startPartitions(4);
        var expected = createViolations(four, 2500, 2500, 2500, 2500);

        var results = executeSynchronizedAggregation(four);

        assertEquals(10_000, expected.size());
        for (int i = 0; i < 4; i++) {
            assertEquals(expected, domain(results.get(i)), "Partition " + i + " should see all violations");
        }
    }

    @Test
    @Tag("performance")
    void testHighViolationCountPerformance() throws Exception {
        var four = startPartitions(4);
        createViolations(four, 2500, 2500, 2500, 2500);

        var startTime = System.currentTimeMillis();
        executeSynchronizedAggregation(four);
        var duration = System.currentTimeMillis() - startTime;

        assertTrue(duration < 5000, "High violation count should complete in < 5s, was: " + duration + "ms");
    }

    /**
     * Test 7: Seven partitions (non-power-of-2) stress test.
     * Tests larger non-power-of-2 configuration.
     */
    @Test
    void testSevenPartitionsStressTest() throws Exception {
        assertConcurrentAggregationHearsEveryPartner(10, 20, 30, 40, 50, 60, 70);
    }

    /**
     * Aggregates on all partitions at once. With a number of partitions that is no power of two, and no barrier between
     * rounds, what reaches a partition through a third one depends on who ran first. What does not: it holds its own
     * violations and those of every partner it exchanged with, and nothing that no partition made.
     */
    private void assertConcurrentAggregationHearsEveryPartner(int... counts) throws Exception {
        int total = counts.length;
        var all = startPartitions(total);
        var own = new ArrayList<Set<TwoOneBalanceChecker.BalanceViolation<MortonKey>>>();
        var everything = new HashSet<TwoOneBalanceChecker.BalanceViolation<MortonKey>>();
        for (int i = 0; i < total; i++) {
            own.add(domain(all.get(i).createLocalViolations(counts[i])));
            everything.addAll(own.get(i));
        }

        var futures = all.stream()
                         .map(p -> java.util.concurrent.CompletableFuture.supplyAsync(p::detectAndAggregate))
                         .toList();

        for (int i = 0; i < total; i++) {
            var result = futures.get(i).get(60, TimeUnit.SECONDS);
            for (int round = 0; round < ButterflyPattern.requiredRounds(total); round++) {
                var partner = ButterflyPattern.getPartner(i, round, total);
                if (partner >= 0) {
                    assertTrue(result.containsAll(own.get(partner)),
                               "partition " + i + " should hold what partner " + partner + " made");
                }
            }
            assertTrue(result.containsAll(own.get(i)), "partition " + i + " should hold its own violations");
            assertTrue(everything.containsAll(result), "partition " + i + " holds a violation nobody made");
            assertEquals(List.of(), result.missingPartners(), "every partner of partition " + i + " is up");
        }
    }

    // ========================================================================================
    // Helper Methods and Classes
    // ========================================================================================

    private List<Partition> startPartitions(int total) throws Exception {
        var started = new ArrayList<Partition>();
        for (int i = 0; i < total; i++) {
            var partition = createPartition(i, total);
            started.add(partition);
            startServer(partition);
        }
        return started;
    }

    /** Creates {@code counts[i]} violations on partition i and returns them all. */
    private static Set<TwoOneBalanceChecker.BalanceViolation<MortonKey>> createViolations(List<Partition> on,
                                                                                        int... counts) {
        var all = new HashSet<TwoOneBalanceChecker.BalanceViolation<MortonKey>>();
        for (int i = 0; i < counts.length; i++) {
            all.addAll(domain(on.get(i).createLocalViolations(counts[i])));
        }
        return all;
    }

    private static Set<TwoOneBalanceChecker.BalanceViolation<MortonKey>> domain(
    Collection<BalanceViolation> protos) {
        var violations = new HashSet<TwoOneBalanceChecker.BalanceViolation<MortonKey>>();
        for (var proto : protos) {
            violations.add(toDomainViolation(proto));
        }
        return violations;
    }

    private static <T> Set<T> union(Set<T> a, Set<T> b) {
        var both = new HashSet<>(a);
        both.addAll(b);
        return both;
    }

    /**
     * Creates a partition with the complete pipeline.
     */
    private Partition createPartition(int rank, int totalPartitions) {
        var partition = new Partition(rank, totalPartitions);
        partitions.add(partition);
        return partition;
    }

    /**
     * Starts an in-process gRPC server for a partition.
     */
    private void startServer(Partition partition) throws Exception {
        var serverName = serverPrefix + "-server-" + partition.rank;

        var balanceProvider = partition.createBalanceProvider();
        var serverImpl = new BalanceCoordinatorServer(balanceProvider);

        // Use newCachedThreadPool instead of directExecutor to avoid blocking issues
        // when partitions exchange with each other (potential for deadlock with directExecutor)
        var server = InProcessServerBuilder.forName(serverName)
            .addService(serverImpl)
            .executor(java.util.concurrent.Executors.newCachedThreadPool())
            .build()
            .start();

        servers.put(partition.rank, server);

        System.out.printf("Started server for partition %d at %s%n", partition.rank, serverName);
    }

    /**
     * Creates a BalanceViolation proto for testing.
     */
    private static BalanceViolation createViolation(long localKeyId, long ghostKeyId,
                                                    int localLevel, int ghostLevel,
                                                    int levelDiff, int sourceRank) {
        return BalanceViolation.newBuilder()
            .setLocalKey(mortonKey(localKeyId))
            .setGhostKey(mortonKey(ghostKeyId))
            .setLocalLevel(localLevel)
            .setGhostLevel(ghostLevel)
            .setLevelDifference(levelDiff)
            .setSourceRank(sourceRank)
            .build();
    }

    /** Build a proto SpatialKey envelope from a long Morton code (Luciferase-546 serde dispatch). */
    private static SpatialKey mortonKey(long mortonCode) {
        return com.hellblazer.luciferase.lucien.forest.ghost.grpc.ProtobufConverters.spatialKeyToProtobuf(
            new com.hellblazer.luciferase.lucien.octree.MortonKey(mortonCode, (byte) 0));
    }

    /** Shared String content serializer for the GrpcBalanceExchange adapter (unused on the violation path). */
    private static final ContentSerializer<String> STRING_SERIALIZER = new ContentSerializer<>() {
        @Override
        public byte[] serialize(String content) {
            return content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public String deserialize(byte[] bytes) {
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public String getContentType() {
            return "string";
        }
    };

    /** Converts a proto violation (wire form) to the domain violation the aggregator consumes. */
    private static TwoOneBalanceChecker.BalanceViolation<MortonKey> toDomainViolation(BalanceViolation proto) {
        return new TwoOneBalanceChecker.BalanceViolation<>(
            (MortonKey) com.hellblazer.luciferase.lucien.forest.ghost.grpc.ProtobufConverters.spatialKeyFromProtobuf(proto.getLocalKey()),
            (MortonKey) com.hellblazer.luciferase.lucien.forest.ghost.grpc.ProtobufConverters.spatialKeyFromProtobuf(proto.getGhostKey()),
            proto.getLocalLevel(), proto.getGhostLevel(), proto.getLevelDifference(), proto.getSourceRank());
    }

    /**
     * Represents a single partition in the distributed system with the complete Phase 4 pipeline.
     */
    private class Partition {
        final int rank;
        final int totalPartitions;
        final Forest<MortonKey, LongEntityID, String> forest;
        final GhostLayer<MortonKey, LongEntityID, String> ghostLayer;
        final TwoOneBalanceChecker<MortonKey, LongEntityID, String> checker;
        final ParallelViolationDetector<MortonKey, LongEntityID, String> detector;
        final List<BalanceViolation> localViolations;
        final AtomicInteger violationIdCounter;
        BalanceCoordinatorClient client;
        DistributedViolationAggregator<MortonKey> aggregator;

        Partition(int rank, int totalPartitions) {
            this.rank = rank;
            this.totalPartitions = totalPartitions;
            this.forest = new Forest<>(ForestConfig.defaultConfig());
            this.ghostLayer = new GhostLayer<>(GhostType.FACES);
            this.checker = new TwoOneBalanceChecker<>();
            this.detector = new ParallelViolationDetector<>(checker, 4);
            this.localViolations = new CopyOnWriteArrayList<>();
            this.violationIdCounter = new AtomicInteger(rank * 10000);

            // Create forest with one tree
            var idGen = new SequentialLongIDGenerator();
            var octree = new Octree<LongEntityID, String>(idGen);
            forest.addTree(octree);

            // Setup client and aggregator
            initializeNetworking();
        }

        private void initializeNetworking() {
            // Create service discovery for in-process channels
            // Uses serverPrefix to ensure unique names per test run
            var serviceDiscovery = new BalanceCoordinatorClient.ServiceDiscovery() {
                @Override
                public String getEndpoint(int rank) {
                    return serverPrefix + "-server-" + rank;
                }

                @Override
                public void registerEndpoint(int rank, String endpoint) {
                    // Not needed for in-process testing
                }

                @Override
                public Map<Integer, String> getAllEndpoints() {
                    var endpoints = new HashMap<Integer, String>();
                    for (int i = 0; i < totalPartitions; i++) {
                        endpoints.put(i, serverPrefix + "-server-" + i);
                    }
                    return endpoints;
                }
            };

            // Create client with in-process channels. The aggregator works in domain types; the
            // GrpcBalanceExchange adapter bridges to the proto gRPC wire (its serializer is unused on
            // the violation-exchange path but required by the adapter contract).
            this.client = new InProcessBalanceCoordinatorClient(rank, serviceDiscovery);
            var exchange = new GrpcBalanceExchange<MortonKey, LongEntityID, String>(client, STRING_SERIALIZER, LongEntityID.class, MortonKey.class);
            // a hang guard, not a bound: a stalled runner must not turn a partner into a missing one
            this.aggregator = new DistributedViolationAggregator<>(rank, totalPartitions, exchange, 60_000);
        }

        /**
         * Creates local violations for this partition.
         */
        List<BalanceViolation> createLocalViolations(int count) {
            var violations = new ArrayList<BalanceViolation>();
            for (int i = 0; i < count; i++) {
                var id = violationIdCounter.getAndIncrement();
                var violation = createViolation(
                    id, id + 1,
                    5, 7, 2,
                    rank
                );
                violations.add(violation);
                localViolations.add(violation);
            }
            return violations;
        }

        /**
         * Executes the complete pipeline: detection → aggregation → distribution.
         */
        DistributedViolationAggregator.AggregatedViolations<MortonKey> detectAndAggregate() {
            // In a real system, ParallelViolationDetector would detect violations from the ghost layer.
            // For E2E testing we use pre-created violations. The wire-side proto violations are converted
            // to domain for the aggregator; the gRPC server/client wire (Path B and processViolations)
            // stays proto.
            var domainLocal = new ArrayList<TwoOneBalanceChecker.BalanceViolation<MortonKey>>();
            for (var proto : localViolations) {
                domainLocal.add(toDomainViolation(proto));
            }
            return aggregator.aggregateDistributed(domainLocal);
        }

        /**
         * Creates a BalanceProvider for this partition's server.
         */
        BalanceCoordinatorServer.BalanceProvider createBalanceProvider() {
            return new BalanceCoordinatorServer.BalanceProvider() {
                @Override
                public int getCurrentRank() {
                    return rank;
                }

                @Override
                public List<com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement> getGhostElementsForRefinement(RefinementRequest request) {
                    return List.of();
                }

                @Override
                public boolean acceptCoordination(com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest request) {
                    return true;
                }

                @Override
                public int assignRound(com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest request) {
                    return 0;
                }

                @Override
                public BalanceStatistics getStatistics() {
                    return BalanceStatistics.newBuilder()
                        .setTotalRoundsCompleted(0)
                        .setTotalRefinementsRequested(0)
                        .setTotalRefinementsApplied(0)
                        .setTotalTimeMicros(0L)
                        .build();
                }

                @Override
                public void recordRefinementRequest(RefinementRequest request) {
                    // No-op for testing
                }

                @Override
                public void recordRefinementApplied(int rank, int count) {
                    // No-op for testing
                }

                @Override
                public ViolationBatch processViolations(ViolationBatch batch) {
                    // CRITICAL: Accumulate received violations into our local set
                    // This is required for the butterfly pattern to work correctly
                    for (var violation : batch.getViolationsList()) {
                        // Add if not already present (deduplicate by violation identity)
                        boolean found = false;
                        for (var existing : localViolations) {
                            if (violationsEqual(existing, violation)) {
                                found = true;
                                break;
                            }
                        }
                        if (!found) {
                            localViolations.add(violation);
                        }
                    }

                    // Return this partition's current accumulated violations
                    // (includes both local and all received violations from previous rounds)
                    return ViolationBatch.newBuilder()
                        .setRequesterRank(rank)
                        .setResponderRank(batch.getRequesterRank())
                        .setRoundNumber(batch.getRoundNumber())
                        .addAllViolations(localViolations)
                        .setTimestamp(System.currentTimeMillis())
                        .build();
                }

                private boolean violationsEqual(BalanceViolation v1, BalanceViolation v2) {
                    return v1.getLocalKey().equals(v2.getLocalKey()) &&
                           v1.getGhostKey().equals(v2.getGhostKey()) &&
                           v1.getLocalLevel() == v2.getLocalLevel() &&
                           v1.getGhostLevel() == v2.getGhostLevel();
                }
            };
        }

        void shutdown() throws Exception {
            if (aggregator != null) {
                aggregator.shutdown();
            }
            if (client != null) {
                client.shutdown();
            }
            if (detector != null) {
                detector.close();
            }
        }
    }

    /**
     * In-process gRPC client for testing (uses InProcessChannelBuilder).
     * Non-static to access outer class's serverPrefix field.
     */
    private class InProcessBalanceCoordinatorClient extends BalanceCoordinatorClient {
        private final Map<Integer, io.grpc.ManagedChannel> testChannels = new ConcurrentHashMap<>();
        private final Map<Integer, com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub> testStubs = new ConcurrentHashMap<>();

        InProcessBalanceCoordinatorClient(int currentRank, ServiceDiscovery serviceDiscovery) {
            super(currentRank, serviceDiscovery, 10, 100L, GrpcCredentialFactory.insecureChannel());
        }

        @Override
        public ViolationBatch exchangeViolations(ViolationBatch batch) {
            try {
                var targetRank = batch.getResponderRank();

                // Get or create channel and stub (reuse across exchanges)
                // Uses serverPrefix for unique server names per test run
                var stub = testStubs.computeIfAbsent(targetRank, rank -> {
                    var channelName = serverPrefix + "-server-" + rank;
                    var channel = InProcessChannelBuilder.forName(channelName)
                        .directExecutor()
                        .build();
                    testChannels.put(rank, channel);
                    return com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc.newBlockingStub(channel);
                });

                // Add deadline to prevent hanging indefinitely in CI
                // 30 seconds should be plenty for even large violation sets
                return stub.withDeadlineAfter(30, TimeUnit.SECONDS).exchangeViolations(batch);

            } catch (Exception e) {
                throw new RuntimeException("Failed to exchange violations with rank " + batch.getResponderRank(), e);
            }
        }

        @Override
        public void shutdown() {
            // Shutdown all test channels
            for (var channel : testChannels.values()) {
                try {
                    channel.shutdown();
                    channel.awaitTermination(1, TimeUnit.SECONDS);
                } catch (Exception e) {
                    // Ignore shutdown errors in tests
                }
            }
            testChannels.clear();
            testStubs.clear();
            super.shutdown();
        }
    }
}
