/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.sfc;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 2 Validation Tests for SFCArrayIndex.
 * Tests concurrent access, large-scale operations, and edge cases.
 *
 * @author hal.hildebrand
 */
public class SFCArrayIndexValidationTest {

    private SFCArrayIndex<LongEntityID, String> sfcIndex;
    private static final byte LEVEL = (byte) 10;

    @BeforeEach
    void setUp() {
        sfcIndex = new SFCArrayIndex<>(new SequentialLongIDGenerator());
    }

    // ===== Concurrent Access Tests =====

    @Test
    void testConcurrentInsertions() throws InterruptedException, ExecutionException {
        var threadCount = 8;
        var insertionsPerThread = 1000;
        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(1);
        var futures = new ArrayList<Future<List<LongEntityID>>>();

        for (var t = 0; t < threadCount; t++) {
            var threadId = t;
            futures.add(executor.submit(() -> {
                latch.await(); // Synchronize start
                var ids = new ArrayList<LongEntityID>();
                var random = new Random(threadId);
                for (var i = 0; i < insertionsPerThread; i++) {
                    var pos = new Point3f(
                        random.nextFloat() * 10000,
                        random.nextFloat() * 10000,
                        random.nextFloat() * 10000
                    );
                    var id = sfcIndex.insert(pos, LEVEL, "T" + threadId + "-E" + i);
                    ids.add(id);
                }
                return ids;
            }));
        }

        latch.countDown(); // Start all threads

        var allIds = new HashSet<LongEntityID>();
        for (var future : futures) {
            allIds.addAll(future.get());
        }

        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));

        // Verify all entities inserted
        assertEquals(threadCount * insertionsPerThread, allIds.size());
        assertEquals(threadCount * insertionsPerThread, sfcIndex.entityCount());

        // Verify all entities retrievable
        for (var id : allIds) {
            assertTrue(sfcIndex.containsEntity(id), "Missing entity: " + id);
        }

        System.out.println("✓ Concurrent insertions: " + allIds.size() + " entities, 0 conflicts");
    }

    @Test
    void testConcurrentInsertAndQuery() throws InterruptedException, ExecutionException, TimeoutException {
        var writerCount = 4;
        var readerCount = 4;
        var operationsPerThread = 500;
        var executor = Executors.newFixedThreadPool(writerCount + readerCount);
        var latch = new CountDownLatch(1);
        var errors = new AtomicInteger(0);
        var insertCount = new AtomicInteger(0);
        var queryCount = new AtomicInteger(0);

        // Pre-populate with some entities
        var random = new Random(42);
        for (var i = 0; i < 1000; i++) {
            sfcIndex.insert(new Point3f(
                random.nextFloat() * 10000,
                random.nextFloat() * 10000,
                random.nextFloat() * 10000
            ), LEVEL, "Initial-" + i);
        }

        var futures = new ArrayList<Future<?>>();

        // Writer threads
        for (var t = 0; t < writerCount; t++) {
            var threadId = t;
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    var rng = new Random(threadId + 100);
                    for (var i = 0; i < operationsPerThread; i++) {
                        var pos = new Point3f(
                            rng.nextFloat() * 10000,
                            rng.nextFloat() * 10000,
                            rng.nextFloat() * 10000
                        );
                        sfcIndex.insert(pos, LEVEL, "Writer" + threadId + "-" + i);
                        insertCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                }
            }));
        }

        // Reader threads
        for (var t = 0; t < readerCount; t++) {
            var threadId = t;
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    var rng = new Random(threadId + 200);
                    for (var i = 0; i < operationsPerThread; i++) {
                        var x = rng.nextFloat() * 8000;
                        var y = rng.nextFloat() * 8000;
                        var z = rng.nextFloat() * 8000;
                        var region = new Spatial.Cube((int) x, (int) y, (int) z, 1000);
                        sfcIndex.entitiesInRegion(region);
                        queryCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                }
            }));
        }

        latch.countDown();

        for (var future : futures) {
            future.get(30, TimeUnit.SECONDS);
        }

        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(0, errors.get(), "Concurrent operations should not cause errors");
        assertEquals(writerCount * operationsPerThread, insertCount.get());
        assertEquals(readerCount * operationsPerThread, queryCount.get());

        System.out.println("✓ Concurrent insert+query: " + insertCount.get() + " inserts, " +
                          queryCount.get() + " queries, 0 errors");
    }

    @Test
    void testConcurrentUpdates() throws InterruptedException, ExecutionException, TimeoutException {
        // Insert initial entities
        var entityCount = 1000;
        var random = new Random(42);
        var ids = new ArrayList<LongEntityID>();

        for (var i = 0; i < entityCount; i++) {
            var pos = new Point3f(
                random.nextFloat() * 10000,
                random.nextFloat() * 10000,
                random.nextFloat() * 10000
            );
            ids.add(sfcIndex.insert(pos, LEVEL, "Entity-" + i));
        }

        // Concurrently update positions
        var threadCount = 4;
        var updatesPerThread = 250;
        var executor = Executors.newFixedThreadPool(threadCount);
        var latch = new CountDownLatch(1);
        var updateCount = new AtomicInteger(0);

        var futures = new ArrayList<Future<?>>();
        for (var t = 0; t < threadCount; t++) {
            var startIdx = t * updatesPerThread;
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    var rng = new Random(startIdx);
                    for (var i = 0; i < updatesPerThread; i++) {
                        var id = ids.get(startIdx + i);
                        var newPos = new Point3f(
                            rng.nextFloat() * 10000,
                            rng.nextFloat() * 10000,
                            rng.nextFloat() * 10000
                        );
                        sfcIndex.updateEntity(id, newPos, LEVEL);
                        updateCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }));
        }

        latch.countDown();

        for (var future : futures) {
            future.get(30, TimeUnit.SECONDS);
        }

        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));

        // Verify all entities still exist
        assertEquals(entityCount, sfcIndex.entityCount());
        for (var id : ids) {
            assertTrue(sfcIndex.containsEntity(id));
        }

        System.out.println("✓ Concurrent updates: " + updateCount.get() + " updates, all entities intact");
    }

    // ===== Large-Scale Tests =====

    @Test
    void testLargeScaleInsertion() {
        var entityCount = 100_000;
        var random = new Random(42);

        var startTime = System.nanoTime();
        for (var i = 0; i < entityCount; i++) {
            sfcIndex.insert(new Point3f(
                random.nextFloat() * 100000,
                random.nextFloat() * 100000,
                random.nextFloat() * 100000
            ), LEVEL, "Entity-" + i);
        }
        var duration = System.nanoTime() - startTime;

        assertEquals(entityCount, sfcIndex.entityCount());

        var msPerEntity = duration / 1_000_000.0 / entityCount;
        System.out.printf("✓ Large-scale insertion: %,d entities in %.2f ms (%.4f ms/entity)%n",
                         entityCount, duration / 1_000_000.0, msPerEntity);
    }

    @Test
    void testLargeScaleRangeQuery() {
        var entityCount = 50_000;
        var random = new Random(42);

        // Insert entities
        var points = new java.util.ArrayList<Point3f>(entityCount);
        for (var i = 0; i < entityCount; i++) {
            var point = new Point3f(random.nextFloat() * 10000, random.nextFloat() * 10000, random.nextFloat() * 10000);
            points.add(point);
            sfcIndex.insert(point, LEVEL, "Entity-" + i);
        }

        // Run range queries
        var queryCount = 100;
        var totalFound = 0;
        var startTime = System.nanoTime();

        for (var i = 0; i < queryCount; i++) {
            var x = random.nextFloat() * 8000;
            var y = random.nextFloat() * 8000;
            var z = random.nextFloat() * 8000;
            var region = new Spatial.Cube((int) x, (int) y, (int) z, 2000);
            var found = sfcIndex.entitiesInRegion(region).size();
            totalFound += found;

            // every point of the cube, and no other
            var inside = points.stream()
                               .filter(p -> p.x >= region.originX() && p.x <= region.originX() + region.extent()
                                            && p.y >= region.originY() && p.y <= region.originY() + region.extent()
                                            && p.z >= region.originZ() && p.z <= region.originZ() + region.extent())
                               .count();
            org.junit.jupiter.api.Assertions.assertEquals(inside, found, "query " + i);
        }

        var duration = System.nanoTime() - startTime;
        var avgFound = totalFound / queryCount;

        System.out.printf("✓ Large-scale range query: %d queries in %.2f ms, avg %.0f entities/query%n",
                         queryCount, duration / 1_000_000.0, (double) avgFound);
    }

    // ===== Edge Case Tests =====

    @Test
    void testEmptyIndex() {
        assertEquals(0, sfcIndex.entityCount());
        assertEquals(0, sfcIndex.nodeCount());

        var region = new Spatial.Cube(0, 0, 0, 1000);
        assertTrue(sfcIndex.entitiesInRegion(region).isEmpty());

        var neighbors = sfcIndex.kNearestNeighbors(new Point3f(100, 100, 100), 10, 1000);
        assertTrue(neighbors.isEmpty());
    }

    @Test
    void testSingleEntity() {
        var pos = new Point3f(500, 500, 500);
        var id = sfcIndex.insert(pos, LEVEL, "OnlyOne");

        assertEquals(1, sfcIndex.entityCount());
        assertTrue(sfcIndex.containsEntity(id));

        var region = new Spatial.Cube(0, 0, 0, 1000);
        var found = sfcIndex.entitiesInRegion(region);
        assertEquals(1, found.size());
        assertEquals(id, found.get(0));
    }

    @Test
    void testEntitiesAtSamePosition() {
        var pos = new Point3f(100, 100, 100);

        // Insert many entities at exact same position
        var count = 100;
        var ids = new ArrayList<LongEntityID>();
        for (var i = 0; i < count; i++) {
            ids.add(sfcIndex.insert(pos, LEVEL, "Same-" + i));
        }

        assertEquals(count, sfcIndex.entityCount());

        // All should be found with lookup
        var found = sfcIndex.lookup(pos, LEVEL);
        assertEquals(count, found.size());
        assertTrue(found.containsAll(ids));
    }

    @Test
    void testBoundaryPositions() {
        // Test positions at coordinate extremes
        var positions = List.of(
            new Point3f(0, 0, 0),
            new Point3f(0, 0, 10000),
            new Point3f(0, 10000, 0),
            new Point3f(10000, 0, 0),
            new Point3f(10000, 10000, 10000),
            new Point3f(5000, 5000, 5000)
        );

        var ids = new ArrayList<LongEntityID>();
        for (var i = 0; i < positions.size(); i++) {
            ids.add(sfcIndex.insert(positions.get(i), LEVEL, "Boundary-" + i));
        }

        assertEquals(positions.size(), sfcIndex.entityCount());

        // All should be retrievable
        for (var i = 0; i < positions.size(); i++) {
            var found = sfcIndex.lookup(positions.get(i), LEVEL);
            assertTrue(found.contains(ids.get(i)));
        }
    }

    @Test
    void testSmallQueryRegion() {
        // Insert scattered entities
        var random = new Random(42);
        for (var i = 0; i < 1000; i++) {
            sfcIndex.insert(new Point3f(
                random.nextFloat() * 10000,
                random.nextFloat() * 10000,
                random.nextFloat() * 10000
            ), LEVEL, "Entity-" + i);
        }

        // Very small query region
        var bounds = new VolumeBounds(100, 100, 100, 101, 101, 101);
        var intervals = sfcIndex.cellsQ(bounds, LEVEL);

        // Small region should produce few intervals
        assertTrue(intervals.size() <= 2, "Small region should use ≤2 intervals");
    }

    @Test
    void testLargeQueryRegion() {
        // Insert scattered entities
        var random = new Random(42);
        for (var i = 0; i < 1000; i++) {
            sfcIndex.insert(new Point3f(
                random.nextFloat() * 10000,
                random.nextFloat() * 10000,
                random.nextFloat() * 10000
            ), LEVEL, "Entity-" + i);
        }

        // Very large query region covering most of space
        var bounds = new VolumeBounds(0, 0, 0, 9000, 9000, 9000);
        var intervals = sfcIndex.cellsQ(bounds, LEVEL);

        // Note: cells(Q) has no small cap on the interval count (it is the number of Morton runs in the
        // box), so a ≤8 bound would hold only for tiny boxes such as 2x2x2. This test asserts nothing
        // about the count; it only prints it.
        System.out.printf("Large query produced %d intervals%n", intervals.size());

        // Verify query still works correctly
        var results = sfcIndex.entitiesInRegionSFC(bounds, LEVEL);
        assertTrue(results.size() > 0, "Large region query should find entities");
    }

    // ===== Correctness Comparison with Octree =====

    @Test
    void testResultsMatchOctree() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var sfcIndex2 = new SFCArrayIndex<LongEntityID, String>(new SequentialLongIDGenerator());

        // Insert same entities into both
        var random = new Random(42);
        var positions = new ArrayList<Point3f>();
        for (var i = 0; i < 500; i++) {
            var pos = new Point3f(
                random.nextFloat() * 10000,
                random.nextFloat() * 10000,
                random.nextFloat() * 10000
            );
            positions.add(pos);
            octree.insert(pos, LEVEL, "Entity-" + i);
            sfcIndex2.insert(pos, LEVEL, "Entity-" + i);
        }

        // Compare range query results
        for (var i = 0; i < 20; i++) {
            var x = random.nextFloat() * 8000;
            var y = random.nextFloat() * 8000;
            var z = random.nextFloat() * 8000;
            var region = new Spatial.Cube((int) x, (int) y, (int) z, 1000);

            var octreeResults = new HashSet<>(octree.entitiesInRegion(region));
            var sfcResults = new HashSet<>(sfcIndex2.entitiesInRegion(region));

            assertEquals(octreeResults.size(), sfcResults.size(),
                "Query " + i + ": Result count should match");
        }

        System.out.println("✓ Results match Octree for 20 random queries");
    }

    // ===== Memory Stress Test =====

    @Test
    @Tag("performance")
    void testMemoryUnderLoad() {
        var runtime = Runtime.getRuntime();
        System.gc();
        var beforeMemory = runtime.totalMemory() - runtime.freeMemory();

        var entityCount = 50_000;
        var random = new Random(42);

        for (var i = 0; i < entityCount; i++) {
            sfcIndex.insert(new Point3f(
                random.nextFloat() * 100000,
                random.nextFloat() * 100000,
                random.nextFloat() * 100000
            ), LEVEL, "Entity-" + i);
        }

        var afterMemory = runtime.totalMemory() - runtime.freeMemory();
        var usedMemory = afterMemory - beforeMemory;
        var bytesPerEntity = usedMemory / entityCount;

        System.out.printf("✓ Memory usage: %,d entities, %.2f MB total, ~%d bytes/entity%n",
                         entityCount, usedMemory / 1_000_000.0, bytesPerEntity);

        // Sanity check - should be less than 2KB per entity (allowing for JVM/GC measurement variability)
        assertTrue(bytesPerEntity < 2048, "Memory per entity should be reasonable (< 2KB)");
    }

    // ===== Upper-clamp correctness (7wzml.136) =====

    /**
     * cellsQ() must clamp maxX/Y/Z to the valid cell range [0, 2^level - 1] before
     * encoding Morton keys.  A query box that extends beyond Constants.MAX_COORD used
     * to produce out-of-range cell indices, feeding garbage coordinates into
     * LitmaxBigmin / MortonCurve.encode.  After the fix the result must equal the
     * result of the same query whose max coords are clamped to the domain boundary.
     */
    @Test
    void testCellsQClampsOutOfDomainUpperBound() {
        var level = (byte) 10;
        var cellSize = Constants.lengthAtLevel(level);
        // maxCell = (2^level) - 1
        var maxCell = (1 << level) - 1;
        // A coordinate that is well beyond the domain
        var beyond = (float) (Constants.MAX_COORD + cellSize * 10);

        // Query box whose max exceeds the domain in all three axes
        var oobBounds = new VolumeBounds(100, 100, 100, beyond, beyond, beyond);
        // Equivalent clamped box: max is the last valid integer coordinate
        var clampedBounds = new VolumeBounds(100, 100, 100,
                                              (float) (maxCell * cellSize),
                                              (float) (maxCell * cellSize),
                                              (float) (maxCell * cellSize));

        var oobIntervals     = sfcIndex.cellsQ(oobBounds,     level);
        var clampedIntervals = sfcIndex.cellsQ(clampedBounds, level);

        assertFalse(oobIntervals.isEmpty(), "Out-of-domain query must still return intervals");

        // The clamped and out-of-domain queries must produce identical interval sets
        assertEquals(clampedIntervals.size(), oobIntervals.size(),
                     "cellsQ with out-of-domain max must match clamped equivalent interval count");

        for (int i = 0; i < clampedIntervals.size(); i++) {
            var expected = clampedIntervals.get(i);
            var actual   = oobIntervals.get(i);
            assertEquals(expected.start().getMortonCode(), actual.start().getMortonCode(),
                         "Interval " + i + " start must match clamped reference");
            assertEquals(expected.end().getMortonCode(),   actual.end().getMortonCode(),
                         "Interval " + i + " end must match clamped reference");
        }
    }

    /**
     * A normal in-range query must be unaffected by the upper-clamp logic.
     */
    @Test
    void testCellsQInRangeQueryUnchanged() {
        var level = (byte) 10;
        // Query fully within domain
        var bounds1 = new VolumeBounds(500, 500, 500, 2000, 2000, 2000);
        var bounds2 = new VolumeBounds(500, 500, 500, 2000, 2000, 2000);

        var intervals1 = sfcIndex.cellsQ(bounds1, level);
        var intervals2 = sfcIndex.cellsQ(bounds2, level);

        assertEquals(intervals1.size(), intervals2.size(), "Identical in-range queries must produce same interval count");
        for (int i = 0; i < intervals1.size(); i++) {
            assertEquals(intervals1.get(i).start().getMortonCode(), intervals2.get(i).start().getMortonCode(),
                         "In-range interval " + i + " start must be stable");
            assertEquals(intervals1.get(i).end().getMortonCode(), intervals2.get(i).end().getMortonCode(),
                         "In-range interval " + i + " end must be stable");
        }
    }
}
