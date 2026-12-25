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
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.controllerOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DSOC under entity churn, many frames, many entities, configuration changes and concurrent use.
 * <p>
 * The tests without a tag are correctness checks: counts, the index's own bookkeeping, the sizes of the Z-buffers and
 * no exception from any thread, with no figure that depends on the host's heap or speed, so they run in the default
 * build and in CI. The {@code performance} tests are the heap bounds (growth after a garbage collection, running to the
 * heap limit), which depend on the machine and the collector.
 * <p>
 * History (Luciferase-8znoq.71): the class was tagged {@code performance} as a whole, and on the tree it ran with five
 * failures and one timeout. One failure was a real leak: DSOC kept a visibility record for every entity id it had
 * seen updated and dropped it only for a hidden entity with a TBV, so a removed entity left its record behind (see
 * {@code DsocEntityStateLifecycleTest}). Two were an in-flight heap check in the concurrent test, which compared the
 * heap in use, garbage included, with a baseline taken after a collection. One was a run to 90% of the heap that took
 * longer than its 120 second guard.
 *
 * @author hal.hildebrand
 */
public class DSOCMemoryStressTest {

    private DSOCConfiguration config;
    private MemoryMXBean      memoryBean;

    @BeforeEach
    void setUp() {
        config = DSOCConfiguration.defaultConfig().withEnabled(true).withAutoDynamicsEnabled(true)
                                  .withEnableHierarchicalOcclusion(true);
        memoryBean = ManagementFactory.getMemoryMXBean();
    }

    static Stream<Arguments> spatialIndexProvider() {
        return Stream.of(Arguments.of("Octree", new Octree<LongEntityID, String>(new SequentialLongIDGenerator())),
                         Arguments.of("Tetree", new Tetree<LongEntityID, String>(new SequentialLongIDGenerator())),
                         Arguments.of("Prism", new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1.0f, 21)));
    }

    // ---- correctness ---------------------------------------------------------------------------------------------

    /** Entities that come and go leave nothing in the index or in DSOC: no entity, no node, no visibility state. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC entity lifecycle leaves the index empty")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void entityLifecycleLeavesTheIndexEmpty(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index)
    throws Exception {
        index.enableDSOC(config, 512, 512);
        for (int cycle = 0; cycle < 12; cycle++) {
            List<LongEntityID> ids = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                var id = new LongEntityID(cycle * 1000L + i);
                ids.add(id);
                index.insert(id, getValidPosition(i, indexType), (byte) 10, "Entity" + i);
            }
            for (int i = 0; i < ids.size(); i++) {
                index.updateEntity(ids.get(i), getValidPosition(i + 1000, indexType), (byte) 10);
            }
            index.frustumCullVisible(createTestFrustum(), new Point3f(0.5f, 0.5f, -1));
            assertEquals(500, index.entityCount(), indexType + ": cycle " + cycle + ": the entities are there");
            for (var id : ids) {
                index.removeEntity(id);
            }
            index.nextFrame();
            assertEquals(0, index.entityCount(), indexType + ": cycle " + cycle + ": all removed");
            assertEquals(0, DsocEntityStateLifecycleTest.stateCount(controllerOf(index)),
                         indexType + ": cycle " + cycle + ": DSOC holds no state for them");
            assertEquals(0, index.nodeStream().count(), indexType + ": cycle " + cycle + ": no node is left");
        }
        assertEquals(0L, ((Number) index.getDSOCStatistics().get("totalEntities")).longValue());
    }

    /** Many frames with a cull now and then: the frame count is exact and the entities are as they were. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC frame advancement keeps the entities")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void frameAdvancementKeepsTheEntities(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index) {
        index.enableDSOC(config, 256, 256);
        for (int i = 0; i < 500; i++) {
            index.insert(new LongEntityID(i), getValidPosition(i, indexType), (byte) 10, "Entity" + i);
        }
        int frames = 3000;
        for (int frame = 0; frame < frames; frame++) {
            index.nextFrame();
            if (frame % 100 == 0) {
                index.frustumCullVisible(createRandomFrustum(frame), new Point3f(0.5f, 0.5f, -1));
            }
        }
        assertEquals(500, index.entityCount());
        assertEquals(frames, ((Number) index.getDSOCStatistics().get("currentFrame")).longValue(),
                     indexType + ": every frame was counted");
    }

    /** A bounded number of entities, so the count and the bookkeeping are checked without a run to the heap limit. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC with many entities counts them all")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void manyEntitiesAreAllCounted(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index) {
        index.enableDSOC(config, 128, 128);
        int total = 20_000;
        for (int i = 0; i < total; i++) {
            index.insert(new LongEntityID(i), getValidPosition(i, indexType), (byte) 15, "E" + i);
            if (i % 5_000 == 4_999) {
                index.nextFrame();
                index.frustumCullVisible(createTestFrustum(), new Point3f(0.5f, 0.5f, -1));
            }
        }
        var stats = index.getDSOCStatistics();
        assertNotNull(stats);
        assertEquals((long) total, stats.get("totalEntities"));
        assertEquals(total, index.entityCount());
    }

    /** Rapid configuration changes: every enableDSOC replaces the controller, and the entities stay as they were. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC rapid configuration changes keep the entities")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void configurationChangesKeepTheEntities(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index) {
        for (int i = 0; i < 1000; i++) {
            index.insert(new LongEntityID(i), getValidPosition(i, indexType), (byte) 10, "Entity" + i);
        }
        for (int i = 0; i < 100; i++) {
            int zBufferSize = 64 + (i % 10) * 64; // 64 to 640
            index.enableDSOC(config, zBufferSize, zBufferSize);
            index.nextFrame();
            index.frustumCullVisible(createRandomFrustum(i), new Point3f(0.5f, 0.5f, -1));
        }
        assertEquals(1000, index.entityCount());
        assertEquals(1000L, ((Number) index.getDSOCStatistics().get("totalEntities")).longValue());
    }

    /**
     * Insert, remove, update, cull, advance and read statistics from eight threads at once. No thread throws, and the
     * entity count at the end is the one the inserts and removes add up to.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC concurrent use stays consistent")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void concurrentUseStaysConsistent(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index)
    throws Exception {
        index.enableDSOC(config, 256, 256);
        int entityCount = 2000;
        for (int i = 0; i < entityCount; i++) {
            index.insert(new LongEntityID(i), getValidPosition(i, indexType), (byte) 10, "Entity" + i);
        }
        var errors = new ConcurrentLinkedQueue<Throwable>();
        runEightThreads(index, indexType, entityCount, errors);
        assertTrue(errors.isEmpty(), indexType + ": a thread threw: " + errors.peek());
        // Two inserting threads: ids 0 and 900..999 of each stay (the loop removes the id 100 behind from i = 101).
        assertEquals(entityCount + 2 * 101, index.entityCount(), indexType + ": inserts and removes add up");
    }

    /**
     * The Z-buffer's own accounting of its size, for buffers of 128 to 2048 on a side: it never shrinks as the side
     * grows and grows by no more than twice the area ratio. (The buffer is allocated when the scene has occluders; the
     * test forces it, because a scene of points never allocates one and measures nothing.)
     */
    @Test
    @DisplayName("DSOC Z-buffer size accounting scales with the buffer")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void zBufferSizeScalesWithTheBuffer() throws Exception {
        int[] sizes = { 128, 256, 512, 1024, 2048 };
        long previous = 0;
        for (int i = 0; i < sizes.length; i++) {
            var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            octree.enableDSOC(config, sizes[i], sizes[i]);
            assertEquals(0L, zBufferBytes(octree), sizes[i] + ": no buffer before the scene has occluders");
            octree.forceZBufferActivation();
            long bytes = zBufferBytes(octree);
            assertTrue(bytes >= (long) sizes[i] * sizes[i] * 4, sizes[i] + ": at least one float per pixel: " + bytes);
            if (i > 0) {
                double area = Math.pow((double) sizes[i] / sizes[i - 1], 2);
                assertTrue(bytes > previous, sizes[i] + ": larger than the buffer before it");
                assertTrue(bytes < previous * area * 2.0, sizes[i] + ": grows by no more than twice the area ratio");
            }
            previous = bytes;
        }
    }

    /** The culler's memory: its own buffer and those of its frames. No cull runs here, so it is the one buffer. */
    @SuppressWarnings("rawtypes")
    private static long zBufferBytes(AbstractSpatialIndex<?, LongEntityID, String> index) throws Exception {
        var controller = DsocOcclusionCorrectnessTest.controllerOf(index);
        var f = DsocController.class.getDeclaredField("occlusionCuller");
        f.setAccessible(true);
        return ((HierarchicalOcclusionCuller) f.get(controller)).getMemoryUsage();
    }

    /**
     * What a cull at each size has allocated: the float arrays of the culler's Z-buffer and of the frame buffer the cull
     * took, read from the buffers. The bytes never shrink as the side grows and grow by no more than twice the area
     * ratio.
     * <p>
     * The arrays are read, not the heap: the growth of the used heap across {@code enableDSOC} is the new buffers less
     * the previous ones, with large arrays counted in whole collector regions, and from 1024 to 2048 on a side that
     * figure came within a kilobyte of the bound.
     */
    @Test
    @DisplayName("DSOC Z-buffer memory scaling")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void testZBufferMemoryScaling() throws Exception {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        for (int i = 0; i < 1000; i++) {
            octree.insert(new LongEntityID(i), new Point3f(i * 0.001f, i * 0.001f, i * 0.001f), (byte) 10, "Entity" + i);
        }
        int[] sizes = { 128, 256, 512, 1024, 2048 };
        long previous = 0;
        for (int i = 0; i < sizes.length; i++) {
            octree.enableDSOC(config, sizes[i], sizes[i]);
            octree.forceZBufferActivation(); // a scene of points never allocates the buffer
            octree.updateCamera(createIdentityMatrix(), createIdentityMatrix(), new Point3f(0, 0, -1));
            octree.frustumCullVisible(createTestFrustum(), new Point3f(0, 0, -1));
            var buffers = zBuffers(octree);
            assertEquals(2, buffers.size(), sizes[i] + ": the culler's buffer and the one frame the cull took");
            long bytes = 0;
            for (var buffer : buffers) {
                bytes += allocatedBytes(buffer);
            }
            assertEquals(zBufferBytes(octree), bytes, sizes[i] + ": the culler accounts for what it allocated");
            System.out.printf("Z-buffer %dx%d memory: %d KB%n", sizes[i], sizes[i], bytes / 1024);
            assertTrue(bytes >= 2L * sizes[i] * sizes[i] * Float.BYTES,
                       sizes[i] + ": at least one float per pixel in each buffer: " + bytes);
            if (i > 0) {
                double area = Math.pow((double) sizes[i] / sizes[i - 1], 2);
                assertTrue(bytes > previous, sizes[i] + ": larger than the buffers before them");
                assertTrue(bytes < previous * area * 2.0, "Z-buffer memory scaling is excessive");
            }
            previous = bytes;
        }
    }

    /** The culler's Z-buffer and every buffer its frames have made. */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static List<HierarchicalZBuffer> zBuffers(AbstractSpatialIndex<?, LongEntityID, String> index)
    throws Exception {
        var controller = DsocOcclusionCorrectnessTest.controllerOf(index);
        var culler = privateField(DsocController.class, "occlusionCuller", controller);
        var buffers = new ArrayList<HierarchicalZBuffer>();
        buffers.add((HierarchicalZBuffer) privateField(HierarchicalOcclusionCuller.class, "zBuffer", culler));
        buffers.addAll((Set<HierarchicalZBuffer>) privateField(HierarchicalOcclusionCuller.class, "frameBuffers",
                                                               culler));
        return buffers;
    }

    /** The bytes of the depth arrays of every level of one Z-buffer. */
    private static long allocatedBytes(HierarchicalZBuffer buffer) throws Exception {
        long bytes = 0;
        for (var level : (float[][]) privateField(HierarchicalZBuffer.class, "zBuffers", buffer)) {
            bytes += (long) level.length * Float.BYTES;
        }
        return bytes;
    }

    private static Object privateField(Class<?> owner, String name, Object instance) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    // ---- resource bounds -----------------------------------------------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC memory leak detection - entity lifecycle")
    @Tag("performance")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void testMemoryLeakEntityLifecycle(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index) {
        index.enableDSOC(config, 512, 512);
        forceGC();
        long baselineMemory = getUsedMemory();

        for (int cycle = 0; cycle < 100; cycle++) {
            List<LongEntityID> ids = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                var id = new LongEntityID(cycle * 1000L + i);
                ids.add(id);
                index.insert(id, getValidPosition(i, indexType), (byte) 10, "Entity" + i);
            }
            for (int i = 0; i < ids.size(); i++) {
                index.updateEntity(ids.get(i), getValidPosition(i + 1000, indexType), (byte) 10);
            }
            index.frustumCullVisible(createTestFrustum(), new Point3f(0.5f, 0.5f, -1));
            for (var id : ids) {
                index.removeEntity(id);
            }
            index.nextFrame();

            if (cycle % 10 == 0) {
                forceGC();
                long memoryGrowth = getUsedMemory() - baselineMemory;
                assertTrue(memoryGrowth < 50 * 1024 * 1024, String.format(
                "Potential memory leak detected: %d MB growth after %d cycles", memoryGrowth / (1024 * 1024), cycle));
            }
        }

        forceGC();
        long totalGrowth = getUsedMemory() - baselineMemory;
        System.out.printf("%s memory growth: %d KB%n", indexType, totalGrowth / 1024);
        assertTrue(totalGrowth < 10 * 1024 * 1024, "Excessive memory growth indicates potential leak");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC memory leak detection - frame advancement")
    @Tag("performance")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void testMemoryLeakFrameAdvancement(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index) {
        index.enableDSOC(config, 256, 256);
        for (int i = 0; i < 500; i++) {
            index.insert(new LongEntityID(i), getValidPosition(i, indexType), (byte) 10, "Entity" + i);
        }
        forceGC();
        long baselineMemory = getUsedMemory();

        for (int frame = 0; frame < 10000; frame++) {
            index.nextFrame();
            if (frame % 100 == 0) {
                index.frustumCullVisible(createRandomFrustum(frame), new Point3f(0.5f, 0.5f, -1));
            }
            if (frame % 1000 == 0 && frame > 0) {
                forceGC();
                long memoryGrowth = getUsedMemory() - baselineMemory;
                assertTrue(memoryGrowth < 20 * 1024 * 1024, String.format(
                "Memory leak in frame advancement: %d MB after %d frames", memoryGrowth / (1024 * 1024), frame));
            }
        }
    }

    /** A run to 90% of the heap: the count must still be exact at the limit. Long: tagged for the long profile too. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC memory stress - maximum entities")
    @Tag("performance")
    @Tag("performance-long")
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void testMemoryStressMaximumEntities(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index) {
        index.enableDSOC(config, 128, 128);
        int batchSize = 10000;
        int totalInserted = 0;
        try {
            for (int batch = 0; batch < 100; batch++) {
                for (int i = 0; i < batchSize; i++) {
                    index.insert(new LongEntityID(batch * (long) batchSize + i), getValidPosition(i, indexType),
                                 (byte) 15, "E" + i);
                    totalInserted++;
                }
                if (batch % 5 == 0) {
                    index.nextFrame();
                    index.frustumCullVisible(createTestFrustum(), new Point3f(0.5f, 0.5f, -1));
                }
                MemoryUsage heapUsage = memoryBean.getHeapMemoryUsage();
                if ((double) heapUsage.getUsed() / heapUsage.getMax() > 0.9) {
                    System.out.printf("%s reached memory limit at %d entities%n", indexType, totalInserted);
                    break;
                }
            }
        } catch (OutOfMemoryError e) {
            System.out.printf("%s OOM at %d entities%n", indexType, totalInserted);
        }
        var stats = index.getDSOCStatistics();
        assertNotNull(stats);
        assertEquals((long) totalInserted, stats.get("totalEntities"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC memory stress - rapid configuration changes")
    @Tag("performance")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void testMemoryStressConfigurationChanges(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index) {
        for (int i = 0; i < 1000; i++) {
            index.insert(new LongEntityID(i), getValidPosition(i, indexType), (byte) 10, "Entity" + i);
        }
        forceGC();
        long baselineMemory = getUsedMemory();
        for (int i = 0; i < 100; i++) {
            int zBufferSize = 64 + (i % 10) * 64;
            index.enableDSOC(config, zBufferSize, zBufferSize);
            index.nextFrame();
            index.frustumCullVisible(createRandomFrustum(i), new Point3f(0.5f, 0.5f, -1));
        }
        forceGC();
        long memoryGrowth = getUsedMemory() - baselineMemory;
        assertTrue(memoryGrowth < 50 * 1024 * 1024, "Excessive memory growth from configuration changes");
    }

    /**
     * Heap in use after the concurrent run and a collection. (The version that checked the heap in use while the
     * threads ran compared garbage with a baseline taken after a collection and failed on a healthy index.)
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("spatialIndexProvider")
    @DisplayName("DSOC concurrent memory stress")
    @Tag("performance")
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void testConcurrentMemoryStress(String indexType, AbstractSpatialIndex<?, LongEntityID, String> index)
    throws Exception {
        index.enableDSOC(config, 256, 256);
        int entityCount = 5000;
        for (int i = 0; i < entityCount; i++) {
            index.insert(new LongEntityID(i), getValidPosition(i, indexType), (byte) 10, "Entity" + i);
        }
        forceGC();
        long baselineMemory = getUsedMemory();
        var errors = new ConcurrentLinkedQueue<Throwable>();
        runEightThreads(index, indexType, entityCount, errors);
        assertTrue(errors.isEmpty(), indexType + ": a thread threw: " + errors.peek());
        forceGC();
        long totalGrowth = getUsedMemory() - baselineMemory;
        System.out.printf("%s concurrent stress memory growth: %d MB%n", indexType, totalGrowth / (1024 * 1024));
        assertTrue(totalGrowth < 200 * 1024 * 1024, "Excessive memory growth in concurrent stress test");
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    /**
     * Eight threads: two insert and remove, two update, two cull, one advances frames, one reads and resets
     * statistics. Starts together; each failure goes to {@code errors}. Waits for a latch with a deadline, no sleeps.
     */
    private void runEightThreads(AbstractSpatialIndex<?, LongEntityID, String> index, String indexType, int entityCount,
                                 ConcurrentLinkedQueue<Throwable> errors) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(8);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(8);
        try {
            for (int t = 0; t < 2; t++) {
                final int threadId = t;
                executor.submit(() -> run(startLatch, doneLatch, errors, () -> {
                    for (int i = 0; i < 1000; i++) {
                        var id = new LongEntityID(100_000L + threadId * 1000L + i);
                        index.insert(id, getValidPosition(i, indexType), (byte) 10, "Thread" + threadId + "_" + i);
                        if (i > 100) {
                            index.removeEntity(new LongEntityID(100_000L + threadId * 1000L + i - 100));
                        }
                    }
                }));
            }
            for (int t = 0; t < 2; t++) {
                final int threadId = t;
                executor.submit(() -> run(startLatch, doneLatch, errors, () -> {
                    Random rand = new Random(threadId);
                    for (int i = 0; i < 2000; i++) {
                        index.updateEntity(new LongEntityID(rand.nextInt(entityCount)),
                                           getValidPosition(rand.nextInt(10000), indexType), (byte) 10);
                    }
                }));
            }
            for (int t = 0; t < 2; t++) {
                final int threadId = t;
                executor.submit(() -> run(startLatch, doneLatch, errors, () -> {
                    for (int i = 0; i < 150; i++) {
                        index.frustumCullVisible(createRandomFrustum(threadId * 1000 + i), new Point3f(0.5f, 0.5f, -1));
                    }
                }));
            }
            executor.submit(() -> run(startLatch, doneLatch, errors, () -> {
                for (int i = 0; i < 1000; i++) {
                    index.nextFrame();
                }
            }));
            executor.submit(() -> run(startLatch, doneLatch, errors, () -> {
                for (int i = 0; i < 2000; i++) {
                    assertNotNull(index.getDSOCStatistics());
                    index.resetDSOCStatistics();
                }
            }));
            startLatch.countDown();
            assertTrue(doneLatch.await(50, TimeUnit.SECONDS), "the threads finished");
        } finally {
            executor.shutdownNow();
        }
    }

    private static void run(CountDownLatch start, CountDownLatch done, ConcurrentLinkedQueue<Throwable> errors,
                            Runnable body) {
        try {
            if (!start.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("not started");
            }
            body.run();
        } catch (Throwable t) {
            errors.add(t);
        } finally {
            done.countDown();
        }
    }

    private void forceGC() {
        System.gc();
        System.runFinalization();
        System.gc();
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long getUsedMemory() {
        return memoryBean.getHeapMemoryUsage().getUsed();
    }

    private Point3f getValidPosition(int seed, String indexType) {
        Random rand = new Random(seed);
        if (indexType.equals("Prism")) {
            return new Point3f(rand.nextFloat() * 0.4f, rand.nextFloat() * 0.4f, rand.nextFloat() * 0.9f);
        }
        return new Point3f(rand.nextFloat() * 0.9f, rand.nextFloat() * 0.9f, rand.nextFloat() * 0.9f);
    }

    private Frustum3D createTestFrustum() {
        return Frustum3D.createPerspective(new Point3f(0.5f, 0.5f, -1), new Point3f(0.5f, 0.5f, 0.5f),
                                           new Vector3f(0, 1, 0), (float) Math.toRadians(60.0f), 1.0f, 0.1f, 10.0f);
    }

    private Frustum3D createRandomFrustum(int seed) {
        Random rand = new Random(seed);
        return Frustum3D.createPerspective(new Point3f(rand.nextFloat(), rand.nextFloat(), -1 - rand.nextFloat()),
                                           new Point3f(0.5f, 0.5f, 0.5f), new Vector3f(0, 1, 0),
                                           (float) Math.toRadians(30.0f + rand.nextFloat() * 60.0f), 1.0f, 0.1f, 10.0f);
    }

    private float[] createIdentityMatrix() {
        float[] matrix = new float[16];
        for (int i = 0; i < 16; i++) {
            matrix[i] = (i % 5 == 0) ? 1.0f : 0.0f;
        }
        return matrix;
    }
}
