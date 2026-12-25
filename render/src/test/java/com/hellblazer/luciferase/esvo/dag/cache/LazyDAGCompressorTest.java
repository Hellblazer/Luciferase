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
package com.hellblazer.luciferase.esvo.dag.cache;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.dag.*;
import com.hellblazer.luciferase.esvo.dag.pipeline.CompressibleOctreeData;
import com.hellblazer.luciferase.esvo.dag.pipeline.DAGPipelineAdapter;
import com.hellblazer.luciferase.sparse.core.CoordinateSpace;
import com.hellblazer.luciferase.sparse.core.PointerAddressingMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for LazyDAGCompressor.
 *
 * @author hal.hildebrand
 */
class LazyDAGCompressorTest {

    private ScheduledExecutorService executor;
    private DAGPipelineAdapter adapter;
    private LazyDAGCompressor compressor;

    @BeforeEach
    void setUp() {
        executor = Executors.newScheduledThreadPool(2);
        adapter = new StubAdapter();
        compressor = new LazyDAGCompressor(executor, adapter);
    }

    @AfterEach
    void tearDown() {
        compressor.shutdown();
        executor.shutdown();
    }

    @Test
    void testCompressAsync() throws ExecutionException, InterruptedException, TimeoutException {
        var source = createESVOData();

        var future = compressor.compressAsync(source);

        assertNotNull(future);
        var result = future.get(60, TimeUnit.SECONDS);
        assertNotNull(result);
        assertTrue(result instanceof DAGOctreeData);
    }

    @Test
    void testCompressAsync_NullSource() {
        assertThrows(NullPointerException.class, () -> compressor.compressAsync(null));
    }

    @Test
    void testScheduleCompression() throws InterruptedException {
        var source = createESVOData();

        var latch = new CountDownLatch(1);
        compressor.scheduleCompression(source, 100, result -> {
            assertNotNull(result);
            latch.countDown();
        });

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Compression should complete within timeout");
    }

    @Test
    void testScheduleCompression_NullSource() {
        assertThrows(NullPointerException.class, () -> compressor.scheduleCompression(null, 100, result -> {}));
    }

    @Test
    void testScheduleCompression_NegativeDelay() {
        var source = createESVOData();
        assertThrows(IllegalArgumentException.class, () -> compressor.scheduleCompression(source, -1, result -> {}));
    }

    @Test
    void testScheduleCompression_NullCallback() {
        var source = createESVOData();
        assertThrows(NullPointerException.class, () -> compressor.scheduleCompression(source, 100, null));
    }

    @Test
    void testMultipleAsyncCompressions() throws ExecutionException, InterruptedException, TimeoutException {
        var source1 = createESVOData();
        var source2 = createESVOData();

        var future1 = compressor.compressAsync(source1);
        var future2 = compressor.compressAsync(source2);

        var result1 = assertInstanceOf(DAGOctreeData.class, future1.get(60, TimeUnit.SECONDS));
        var result2 = assertInstanceOf(DAGOctreeData.class, future2.get(60, TimeUnit.SECONDS));
        assertNotSame(result1, result2, "each source gets its own DAG");
        assertEquals(1, result1.nodeCount());
        assertEquals(1, result2.nodeCount());
    }

    @Test
    void testExceptionHandling() {
        var failingAdapter = new StubAdapter(true);
        var failingCompressor = new LazyDAGCompressor(executor, failingAdapter);
        var source = createESVOData();

        var future = failingCompressor.compressAsync(source);

        assertThrows(ExecutionException.class, () -> future.get(60, TimeUnit.SECONDS));
    }

    @Test
    void testGracefulShutdown() throws InterruptedException {
        var source = createESVOData();

        compressor.compressAsync(source);
        compressor.shutdown();

        assertTrue(compressor.awaitCompletion(5000), "Should complete within timeout");
    }

    @Test
    void testShutdown_CancelsScheduledTasks() {
        var recording = new RecordingExecutor();
        var scheduling = new LazyDAGCompressor(recording, adapter);
        try {
            scheduling.scheduleCompression(createESVOData(), 600_000, result -> fail("must not run"));

            scheduling.shutdown();

            assertEquals(1, recording.scheduled.size());
            assertTrue(recording.scheduled.get(0).isCancelled(), "Scheduled task should be cancelled");
        } finally {
            recording.shutdownNow();
        }
    }

    @Test
    void testAwaitCompletion_Timeout() throws InterruptedException {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var slowExecutor = Executors.newScheduledThreadPool(2);
        var slowCompressor = new LazyDAGCompressor(slowExecutor, new StubAdapter(started, release));
        try {
            // A compression that is running and will not finish until released
            slowCompressor.compressAsync(createESVOData());
            assertTrue(started.await(60, TimeUnit.SECONDS), "compression starts");

            slowCompressor.shutdown();

            assertFalse(slowCompressor.awaitCompletion(100), "Should timeout");
            release.countDown();
            assertTrue(slowCompressor.awaitCompletion(60_000), "completes once released");
        } finally {
            release.countDown();
            slowExecutor.shutdownNow();
        }
    }

    /**
     * Wall-clock half of {@link #testAwaitCompletion_Timeout()}: a 100ms wait lasts about that long.
     */
    @Test
    @Tag("performance")
    void testAwaitCompletion_TimeoutLastsAboutAsLongAsAsked() throws InterruptedException {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var slowExecutor = Executors.newScheduledThreadPool(2);
        var slowCompressor = new LazyDAGCompressor(slowExecutor, new StubAdapter(started, release));
        try {
            slowCompressor.compressAsync(createESVOData());
            assertTrue(started.await(60, TimeUnit.SECONDS));
            slowCompressor.shutdown();

            var startTime = System.nanoTime();
            assertFalse(slowCompressor.awaitCompletion(100));
            var elapsedTime = (System.nanoTime() - startTime) / 1_000_000;

            // awaitCompletion() computes its deadline in whole milliseconds, so it may wake a millisecond short
            assertTrue(elapsedTime >= 99 && elapsedTime < 1000, "Should wait approximately 100ms: " + elapsedTime);
        } finally {
            release.countDown();
            slowExecutor.shutdownNow();
        }
    }

    @Test
    void testAwaitCompletion_TimeoutFires_Deterministically() {
        // Inject a TestClock so we can control deadline arithmetic deterministically.
        // timeoutMs = 0 → deadline = clock + 0 = clock.currentTimeMillis()
        //              → remaining = deadline - clock.currentTimeMillis() = 0 ≤ 0
        //              → awaitCompletion returns false immediately without any real sleep.
        var testClock = new TestClock(1000L);
        compressor.setClock(testClock);

        compressor.shutdown(); // required before awaitCompletion

        var result = compressor.awaitCompletion(0);

        assertFalse(result, "awaitCompletion must return false when timeout is zero (deadline already elapsed)");
    }

    @Test
    void testAwaitCompletion_TimeoutNotYetElapsed_DelegatesToExecutor() throws InterruptedException {
        // Clock starts at 1000; timeoutMs = 10_000 → deadline = 11_000.
        // Clock stays at 1000 → remaining = 10_000 ms, positive.
        // No tasks are running; executor.shutdown() + awaitTermination(10s) should return true quickly.
        var testClock = new TestClock(1000L);
        compressor.setClock(testClock);

        compressor.shutdown();
        var result = compressor.awaitCompletion(10_000);

        assertTrue(result, "awaitCompletion should return true when deadline is not yet reached and executor has no pending tasks");
    }

    @Test
    void testScheduleCompression_DelayTiming() throws InterruptedException {
        var recording = new RecordingExecutor();
        var scheduling = new LazyDAGCompressor(recording, adapter);
        try {
            var latch = new CountDownLatch(1);

            scheduling.scheduleCompression(createESVOData(), 500, result -> latch.countDown());

            assertEquals(List.of(500L), recording.delaysMs, "the compression is scheduled after the delay asked for");
            assertTrue(latch.await(60, TimeUnit.SECONDS));
        } finally {
            recording.shutdownNow();
        }
    }

    /**
     * Wall-clock half of {@link #testScheduleCompression_DelayTiming()}.
     */
    @Test
    @Tag("performance")
    void testScheduledCompressionWaitsOutItsDelay() throws InterruptedException {
        var latch = new CountDownLatch(1);
        var startTime = System.nanoTime();

        compressor.scheduleCompression(createESVOData(), 500, result -> latch.countDown());

        assertTrue(latch.await(60, TimeUnit.SECONDS));
        var elapsedTime = (System.nanoTime() - startTime) / 1_000_000;
        assertTrue(elapsedTime >= 500, "Compression should wait at least 500ms: " + elapsedTime);
    }

    @Test
    void testMultipleScheduledCompressions() throws InterruptedException {
        var source1 = createESVOData();
        var source2 = createESVOData();
        var source3 = createESVOData();

        var latch = new CountDownLatch(3);

        compressor.scheduleCompression(source1, 100, result -> latch.countDown());
        compressor.scheduleCompression(source2, 200, result -> latch.countDown());
        compressor.scheduleCompression(source3, 300, result -> latch.countDown());

        assertTrue(latch.await(60, TimeUnit.SECONDS), "All compressions should complete");
    }

    @Test
    void testScheduleCompression_ExceptionInCallback() throws InterruptedException {
        var source = createESVOData();

        var latch = new CountDownLatch(1);

        compressor.scheduleCompression(source, 100, result -> {
            latch.countDown();
            throw new RuntimeException("Callback exception");
        });

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Compression should complete despite callback exception");
    }

    @Test
    void anErrorInAScheduledCompressionIsLogged() {
        var scheduling = new RecordingExecutor();
        var logger = (Logger) LoggerFactory.getLogger(LazyDAGCompressor.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            new LazyDAGCompressor(scheduling, adapter).scheduleCompression(createESVOData(), 0, result -> {
                throw new InternalError("injected");
            });

            var failure = assertThrows(ExecutionException.class,
                                       () -> scheduling.scheduled.get(0).get(60, TimeUnit.SECONDS));
            assertEquals(InternalError.class, failure.getCause().getClass());
            var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), appender.list.toString());
            assertEquals("Scheduled compression failed", errors.get(0).getFormattedMessage());
        } finally {
            logger.detachAppender(appender);
            scheduling.shutdownNow();
        }
    }

    /**
     * Create simple ESVO data for testing.
     */
    private ESVOOctreeData createESVOData() {
        var octree = new ESVOOctreeData(1024);
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0);
        octree.setNode(0, root);
        return octree;
    }

    /** An executor that keeps what it was asked to schedule. */
    private static final class RecordingExecutor extends ScheduledThreadPoolExecutor {
        final List<Long>               delaysMs  = new CopyOnWriteArrayList<>();
        final List<ScheduledFuture<?>> scheduled = new CopyOnWriteArrayList<>();

        RecordingExecutor() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            delaysMs.add(unit.toMillis(delay));
            var future = super.schedule(command, delay, unit);
            scheduled.add(future);
            return future;
        }
    }

    /**
     * Stub adapter for testing.
     */
    private static class StubAdapter extends DAGPipelineAdapter {
        private final boolean        shouldFail;
        private final CountDownLatch started;
        private final CountDownLatch release;

        StubAdapter() {
            this(false, null, null);
        }

        StubAdapter(boolean shouldFail) {
            this(shouldFail, null, null);
        }

        /** Each compression counts {@code started} down and then holds until {@code release} opens. */
        StubAdapter(CountDownLatch started, CountDownLatch release) {
            this(false, started, release);
        }

        private StubAdapter(boolean shouldFail, CountDownLatch started, CountDownLatch release) {
            super(com.hellblazer.luciferase.esvo.dag.config.CompressionConfiguration.defaultConfig());
            this.shouldFail = shouldFail;
            this.started = started;
            this.release = release;
        }

        @Override
        public CompressibleOctreeData compress(ESVOOctreeData source) {
            if (release != null) {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }

            if (shouldFail) {
                throw new RuntimeException("Compression failed");
            }

            // Return simple stub DAG data
            return new StubDAGData(source.getNodeCount());
        }
    }

    /**
     * Minimal stub DAG data for testing.
     */
    private static class StubDAGData implements DAGOctreeData {
        private final int nodeCount;

        StubDAGData(int nodeCount) {
            this.nodeCount = nodeCount;
        }

        @Override
        public int nodeCount() {
            return nodeCount;
        }

        @Override
        public ESVONodeUnified[] nodes() {
            return new ESVONodeUnified[nodeCount];
        }

        @Override
        public PointerAddressingMode getAddressingMode() {
            return PointerAddressingMode.ABSOLUTE;
        }

        @Override
        public DAGMetadata getMetadata() {
            return new DAGMetadata(nodeCount, nodeCount, 8, 0,
                                   Map.of(), Duration.ZERO,
                                   HashAlgorithm.SHA256, CompressionStrategy.BALANCED, 0L);
        }

        @Override
        public float getCompressionRatio() {
            return 1.0f;
        }

        @Override
        public ByteBuffer nodesToByteBuffer() {
            return ByteBuffer.allocate(nodeCount * 8);
        }

        @Override
        public int[] getChildPointers() {
            return new int[0];
        }

        @Override
        public int[] getPageBases() {
            return new int[1];
        }

        @Override
        public int[] getFarPointers() {
            return new int[0];
        }

        @Override
        public CoordinateSpace getCoordinateSpace() {
            return CoordinateSpace.UNIT_CUBE;
        }

        @Override
        public int sizeInBytes() {
            return nodeCount * 8;
        }

        @Override
        public int maxDepth() {
            return 1;
        }

        @Override
        public int leafCount() {
            return 0;
        }

        @Override
        public int internalCount() {
            return nodeCount;
        }
    }
}
