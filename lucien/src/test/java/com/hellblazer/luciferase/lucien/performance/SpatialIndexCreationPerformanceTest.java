/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.performance;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Tag;

/**
 * Performance tests for spatial index creation operations. Tests bulk loading, incremental insertion, and construction
 * performance with various data distributions and sizes.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
public abstract class SpatialIndexCreationPerformanceTest<Key extends com.hellblazer.luciferase.lucien.SpatialKey<Key>, ID extends com.hellblazer.luciferase.lucien.entity.EntityID, Content>
extends AbstractSpatialIndexPerformanceTest<Key, ID, Content> {

    /**
     * Insertion level. DEFAULT_BOUNDS is 1000 wide, and a level-10 cell is 2048 wide, so at level 10 every entity
     * lands in one node: the index degenerates to a single copy-on-write list and an insert costs O(n). Measured on a
     * loaded laptop on 2026-12-20, before the overfull-node fix of this PR (which stops an over-full node from
     * rebuilding its redistribution map on every insert), an Octree took 217 us per insert at n=16000 at level 10, against 0.7 to 1.3 us at
     * level 14, where a cell is 128 wide (the same 16000 entities made 4518 nodes, after the default node capacity
     * split the cells further). The scalability bound below is for a tree, not for that list (Luciferase-uudjf).
     */
    private static final byte DEFAULT_LEVEL = 14;

    /**
     * The bulk comparisons warm each path by WARMUP_INSERTS entities, then take SAMPLES timings of each, every one over
     * enough passes to insert SAMPLE_INSERTS entities.
     */
    private static final int WARMUP_INSERTS = 200_000;
    private static final int SAMPLE_INSERTS = 50_000;
    private static final int SAMPLES        = 31;

    // createTestContent is now abstract in parent class

    static Stream<Arguments> spatialDistributions() {
        return Stream.of(SpatialDistribution.UNIFORM_RANDOM, SpatialDistribution.CLUSTERED,
                         SpatialDistribution.DIAGONAL, SpatialDistribution.SURFACE_ALIGNED).flatMap(
        dist -> java.util.Arrays.stream(SMOKE_TEST_SIZES).mapToObj(size -> Arguments.of(dist, size)));
    }

    static Stream<Arguments> testSizesProvider() {
        return java.util.Arrays.stream(TEST_SIZES).mapToObj(Arguments::of);
    }

    @Test
    @DisplayName("Test memory usage during creation")
    void testCreationMemoryUsage() {
        int[] memorySizes = { 1000, 10000 };

        for (int size : memorySizes) {
            List<TestEntity> entities = generateTestEntities(size, SpatialDistribution.UNIFORM_RANDOM);

            // Keep the index reachable and collect before reading the heap on both sides. The earlier version
            // read the heap with the index already out of scope, so it counted uncollected garbage, not the index.
            collectGarbage();
            long before = usedHeap();
            SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
            for (TestEntity entity : entities) {
                index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
            }
            collectGarbage();
            long after = usedHeap();
            java.lang.ref.Reference.reachabilityFence(index);

            // A negative delta means the heap was read while garbage from before was still being collected
            assertTrue(after > before, "heap after building the index must exceed the heap before: " + before
            + " -> " + after);
            long memoryUsed = after - before;
            var metrics = new PerformanceMetrics("memory_usage", size, 0, memoryUsed, null);
            performanceResults.add(metrics);

            double memoryPerEntity = metrics.getMemoryPerEntity();
            System.out.printf("Memory usage for %d entities: %.2f MB total, %.2f bytes/entity%n", size,
                              metrics.getMemoryUsedMB(), memoryPerEntity);

            // Sanity check - each entity shouldn't use excessive memory
            assertTrue(memoryPerEntity < 10000, "Memory per entity should be reasonable (< 10KB)");
        }
    }

    private static void collectGarbage() {
        System.gc();
        System.gc();
    }

    private static long usedHeap() {
        var runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    @ParameterizedTest(name = "Distribution={0}, Size={1}")
    @MethodSource("spatialDistributions")
    @DisplayName("Test creation performance with different distributions")
    void testCreationPerformance(SpatialDistribution distribution, int size) {
        // Generate test data
        List<TestEntity> entities = generateTestEntities(size, distribution);

        // Measure creation time
        PerformanceMetrics metrics = measureAverage(String.format("create_%s", distribution.name().toLowerCase()), size,
                                                    () -> {
                                                    }, // No setup needed
                                                    () -> {
                                                        SpatialIndex<Key, ID, Content> index = createSpatialIndex(
                                                        DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
                                                        for (TestEntity entity : entities) {
                                                            index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL,
                                                                         (Content) entity.content);
                                                        }
                                                    });

        performanceResults.add(metrics);

        // Basic assertions
        assertTrue(metrics.getElapsedMillis() > 0, "Creation should take measurable time");
        assertTrue(metrics.getOperationsPerSecond() > 0, "Should have positive operations per second");

        System.out.printf("%s creation with %s distribution: %d entities in %.2fms (%.0f ops/sec)%n",
                          getImplementationName(), distribution, size, metrics.getElapsedMillis(),
                          metrics.getOperationsPerSecond());
    }

    @ParameterizedTest(name = "Size={0}")
    @MethodSource("testSizesProvider")
    @DisplayName("Test creation scalability")
    void testCreationScalability(int size) {
        List<TestEntity> entities = generateTestEntities(size, SpatialDistribution.UNIFORM_RANDOM);

        PerformanceMetrics metrics = measure("creation_scalability", size, () -> {
            SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
            for (TestEntity entity : entities) {
                index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
            }
        });

        performanceResults.add(metrics);

        // Check that performance scales reasonably (not worse than O(n log n))
        if (size >= 1000) {
            double expectedMaxTime = size * Math.log(size) / 1000.0; // Rough O(n log n) expectation
            assertTrue(metrics.getElapsedMillis() < expectedMaxTime * 10,
                       String.format("Creation time should scale reasonably. Size: %d, Time: %.2fms", size,
                                     metrics.getElapsedMillis()));
        }
    }

    @Test
    @DisplayName("Test optimization effectiveness: bulk vs incremental insertion")
    void testOptimizationEffectiveness() {
        int[] testSizes = { 1000, 10000, 50000 };

        for (int size : testSizes) {
            List<TestEntity> entities = generateTestEntities(size, SpatialDistribution.UNIFORM_RANDOM);

            // Prepare data for bulk operations
            List<Point3f> positions = new ArrayList<>();
            List<Content> contents = new ArrayList<>();
            for (TestEntity entity : entities) {
                positions.add(entity.position);
                contents.add((Content) entity.content);
            }

            // Path 1: Incremental insertion (baseline)
            Runnable incremental = () -> {
                SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
                for (TestEntity entity : entities) {
                    index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
                }
            };

            // Path 2: Basic bulk insertion
            Runnable bulk = () -> createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH).insertBatch(positions, contents,
                                                                                                   DEFAULT_LEVEL);

            // Path 3: Optimized bulk insertion with pre-allocation
            Runnable optimized = () -> {
                SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
                // Enable optimizations if supported by AbstractSpatialIndex
                if (index instanceof final AbstractSpatialIndex<Key, ID, Content> abstractIndex) {
                    // Pre-allocate nodes for better performance
                    abstractIndex.preAllocateAdaptive(positions.subList(0, Math.min(1000, size)), size, DEFAULT_LEVEL);
                }
                index.insertBatch(positions, contents, DEFAULT_LEVEL);
            };

            // Path 4: Parallel bulk insertion for large datasets
            Runnable parallel = () -> {
                SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
                try {
                    if (index instanceof final AbstractSpatialIndex<Key, ID, Content> abstractIndex) {
                        abstractIndex.insertBatchParallel(positions, contents, DEFAULT_LEVEL);
                    } else {
                        // Fallback to regular bulk insertion
                        index.insertBatch(positions, contents, DEFAULT_LEVEL);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Parallel insertion interrupted", e);
                }
            };

            var medians = size >= 10000
                          ? alternatedMedians(size, new String[] { "incremental_insertion_baseline",
                                                                   "bulk_insertion_basic", "bulk_insertion_optimized",
                                                                   "bulk_insertion_parallel" },
                                              incremental, bulk, optimized, parallel)
                          : alternatedMedians(size, new String[] { "incremental_insertion_baseline",
                                                                   "bulk_insertion_basic", "bulk_insertion_optimized" },
                                              incremental, bulk, optimized);
            var incrementalMetrics = medians[0];
            var bulkMetrics = medians[1];
            var optimizedBulkMetrics = medians[2];
            var parallelMetrics = medians.length > 3 ? medians[3] : null;

            // Store all metrics
            performanceResults.add(incrementalMetrics);
            performanceResults.add(bulkMetrics);
            performanceResults.add(optimizedBulkMetrics);
            if (parallelMetrics != null) {
                performanceResults.add(parallelMetrics);
            }

            // Calculate and display optimization effectiveness
            double bulkSpeedup = bulkMetrics.getOperationsPerSecond() / incrementalMetrics.getOperationsPerSecond();
            double optimizedSpeedup = optimizedBulkMetrics.getOperationsPerSecond()
            / incrementalMetrics.getOperationsPerSecond();

            System.out.printf("%s Performance Results (%d entities):%n", getImplementationName(), size);
            System.out.printf("  Incremental: %.2f ops/sec (baseline)%n", incrementalMetrics.getOperationsPerSecond());
            System.out.printf("  Bulk:        %.2f ops/sec (%.2fx improvement)%n", bulkMetrics.getOperationsPerSecond(),
                              bulkSpeedup);
            System.out.printf("  Optimized:   %.2f ops/sec (%.2fx improvement)%n",
                              optimizedBulkMetrics.getOperationsPerSecond(), optimizedSpeedup);

            if (parallelMetrics != null) {
                double parallelSpeedup = parallelMetrics.getOperationsPerSecond()
                / incrementalMetrics.getOperationsPerSecond();
                System.out.printf("  Parallel:    %.2f ops/sec (%.2fx improvement)%n",
                                  parallelMetrics.getOperationsPerSecond(), parallelSpeedup);

                // Assert parallel provides best performance for large datasets
                assertTrue(parallelSpeedup > 2.0,
                           String.format("Parallel insertion should provide 2x+ speedup. Actual: %.2fx",
                                         parallelSpeedup));
            }

            // Assert optimizations provide meaningful improvements. Bulk against incremental is bounded by
            // testBulkKeepsUpWithIncremental. The optimized (2.0x) and parallel (2.0x) bounds have nothing behind them:
            // until 2026-12-20 the ratios here were inverted, so they asked for these paths to be the slower ones.
            // Pre-allocation creates the nodes an insert creates anyway and computes the sample's keys a second time,
            // and both paths then do the work of a single insert for each entity. On hellmini (2026-12-23) the
            // optimized path ran at 0.75x to 1.01x the incremental rate, and the parallel path at 0.61x to 1.08x.
            assertTrue(optimizedSpeedup > 2.0,
                       String.format("Optimized bulk insertion should provide 2x+ speedup. Actual: %.2fx",
                                     optimizedSpeedup));
        }
    }

    /**
     * Bulk insertion must not be much slower than a loop of single inserts. Both paths build the same index
     * (BulkIncrementalEquivalenceTest). A single timing after three warm-up passes does not compare them: at 1,000
     * entities a pass takes under a millisecond and the code is still being compiled, which read 0.35x to 0.41x on
     * hellmini where warmed medians read 0.76x (Tetree) and 1.24x (Octree) on the same code (2026-12-23).
     */
    @Test
    @DisplayName("Test bulk insertion keeps up with incremental insertion")
    void testBulkKeepsUpWithIncremental() {
        for (int size : new int[] { 1000, 10000, 50000 }) {
            List<TestEntity> entities = generateTestEntities(size, SpatialDistribution.UNIFORM_RANDOM);
            List<Point3f> positions = new ArrayList<>();
            List<Content> contents = new ArrayList<>();
            for (TestEntity entity : entities) {
                positions.add(entity.position);
                contents.add((Content) entity.content);
            }

            Runnable incremental = () -> {
                SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
                for (TestEntity entity : entities) {
                    index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
                }
            };
            Runnable bulk = () -> createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH).insertBatch(positions, contents,
                                                                                                   DEFAULT_LEVEL);

            var medians = alternatedMedians(size, new String[] { "incremental_insertion", "bulk_insertion" },
                                            incremental, bulk);
            var ratio = medians[0].getElapsedNanos() / (double) medians[1].getElapsedNanos();
            System.out.printf("%s bulk against incremental, %d entities: incremental %.3fms, bulk %.3fms, %.2fx%n",
                              getImplementationName(), size, medians[0].getElapsedMillis(),
                              medians[1].getElapsedMillis(), ratio);
            assertTrue(ratio >= 0.8,
                       String.format("Bulk insertion should be at least 0.8x the incremental rate at %d. Actual: %.2fx",
                                     size, ratio));
        }
    }

    /**
     * The median time of one pass of each path. Each path is first warmed by the number of entities it has inserted.
     * Then the paths are sampled in turn, the first one changing from sample to sample, so that what drifts during the
     * run falls on all of them. A sample times several passes of a small size: one pass over 1,000 entities takes under
     * a millisecond, too little to time straight after the collection and pause that precede a sample.
     */
    private PerformanceMetrics[] alternatedMedians(int size, String[] names, Runnable... paths) {
        for (int i = 0; i < Math.max(WARMUP_ITERATIONS, WARMUP_INSERTS / size); i++) {
            for (var path : paths) {
                path.run();
            }
        }

        int passes = Math.max(1, SAMPLE_INSERTS / size);
        var nanos = new long[paths.length][SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            for (int j = 0; j < paths.length; j++) {
                int next = (i + j) % paths.length;
                nanos[next][i] = measure(names[next], size, () -> {
                    for (int pass = 0; pass < passes; pass++) {
                        paths[next].run();
                    }
                }).getElapsedNanos() / passes;
            }
        }

        var medians = new PerformanceMetrics[paths.length];
        for (int i = 0; i < paths.length; i++) {
            medians[i] = new PerformanceMetrics(names[i], size, median(nanos[i]), 0,
                                                java.util.Map.of("implementation", getImplementationName()));
        }
        return medians;
    }

    private static long median(long[] samples) {
        var sorted = samples.clone();
        java.util.Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    @Test
    @DisplayName("Test creation with pre-sorted vs random order")
    void testSortedVsRandomInsertion() {
        int size = 10000;
        List<TestEntity> entities = generateTestEntities(size, SpatialDistribution.UNIFORM_RANDOM);

        // Create spatially sorted version (by Morton code or similar)
        List<TestEntity> sortedEntities = new ArrayList<>(entities);
        sortedEntities.sort((a, b) -> {
            // Simple spatial sorting by diagonal distance
            float distA = a.position.x + a.position.y + a.position.z;
            float distB = b.position.x + b.position.y + b.position.z;
            return Float.compare(distA, distB);
        });

        // Random order
        List<TestEntity> randomEntities = new ArrayList<>(entities);
        Collections.shuffle(randomEntities, random);

        // Test sorted insertion
        PerformanceMetrics sortedMetrics = measure("sorted_insertion", size, () -> {
            SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
            for (TestEntity entity : sortedEntities) {
                index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
            }
        });

        // Test random insertion
        PerformanceMetrics randomMetrics = measure("random_insertion", size, () -> {
            SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
            for (TestEntity entity : randomEntities) {
                index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
            }
        });

        performanceResults.add(sortedMetrics);
        performanceResults.add(randomMetrics);

        double speedup = sortedMetrics.getSpeedup(randomMetrics);
        System.out.printf("Sorted vs Random insertion: %.2fx speedup%n", speedup);
    }

    @Test
    @DisplayName("Test worst-case creation performance")
    void testWorstCaseCreation() {
        int size = 1000;
        List<TestEntity> entities = generateTestEntities(size, SpatialDistribution.WORST_CASE);

        PerformanceMetrics worstCaseMetrics = measure("worst_case_creation", size, () -> {
            SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
            for (TestEntity entity : entities) {
                index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
            }
        });

        // Compare with uniform distribution
        List<TestEntity> uniformEntities = generateTestEntities(size, SpatialDistribution.UNIFORM_RANDOM);
        PerformanceMetrics uniformMetrics = measure("uniform_creation", size, () -> {
            SpatialIndex<Key, ID, Content> index = createSpatialIndex(DEFAULT_BOUNDS, DEFAULT_MAX_DEPTH);
            for (TestEntity entity : uniformEntities) {
                index.insert((ID) entity.id, entity.position, DEFAULT_LEVEL, (Content) entity.content);
            }
        });

        performanceResults.add(worstCaseMetrics);
        performanceResults.add(uniformMetrics);

        double slowdown = worstCaseMetrics.getElapsedNanos() / (double) uniformMetrics.getElapsedNanos();
        System.out.printf("Worst-case vs Uniform: %.2fx slower%n", slowdown);

        // Even in worst case, shouldn't be more than 10x slower
        assertTrue(slowdown < 10.0, "Worst case shouldn't be more than 10x slower than uniform");
    }

    /**
     * Marker interface for spatial indices that support bulk insertion
     */
    interface BulkInsertable<ID, Content> {
        void insertBatch(List<ID> ids, List<Point3f> positions, List<Content> contents);
    }
}
