package com.hellblazer.luciferase.esvo.gpu.beam.metrics;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.hellblazer.luciferase.common.time.TestClock;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for GPUMetricsCollector.
 * Validates frame lifecycle, kernel timing, thread-safety, and snapshot generation.
 */
class GPUMetricsCollectorTest {

    private GPUMetricsCollector collector;

    @BeforeEach
    void setUp() {
        collector = new GPUMetricsCollector(5); // Small window for testing
    }

    @Test
    void testDefaultWindowSize() {
        var defaultCollector = new GPUMetricsCollector();
        // One frame more than the window of 60: the first falls out
        for (int i = 0; i < 61; i++) {
            defaultCollector.beginFrame();
            defaultCollector.recordKernelSelection(DispatchMetrics.from(1, 1, 0));
            defaultCollector.endFrame();
        }
        assertEquals(60, defaultCollector.getSnapshot().dispatch().batchDispatches());
    }

    @Test
    void testBeginEndFrame() {
        collector.beginFrame();

        // Simulate some delay
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        collector.endFrame();

        var snapshot = collector.getSnapshot();

        // Should have recorded one frame
        assertTrue(snapshot.currentFps() > 0);
        assertTrue(snapshot.avgFrameTimeMs() > 0);
    }

    @Test
    void testRecordKernelTiming() {
        var clock = new TestClock(1000);
        var timed = new GPUMetricsCollector(5, clock);
        timed.beginFrame();

        // Per-kernel times are accepted and not reported: the snapshot holds frame times
        timed.recordKernelTiming("batch_kernel", clock.nanoTime(), clock.nanoTime() + 1_500_000L);
        timed.recordKernelTiming("single_ray", clock.nanoTime(), clock.nanoTime() + 500_000L);
        clock.advance(3);
        timed.endFrame();

        var snapshot = timed.getSnapshot();
        assertEquals(3.0, snapshot.avgFrameTimeMs(), 1e-12);
        assertEquals(3.0, snapshot.minFrameTimeMs(), 1e-12);
        assertEquals(3.0, snapshot.maxFrameTimeMs(), 1e-12);
        assertEquals(DispatchMetrics.empty(), snapshot.dispatch());
    }

    @Test
    void testRecordBeamTreeStats() {
        // Mock BeamTree stats using CoherenceSnapshot directly
        collector.beginFrame();

        var coherence = new CoherenceSnapshot(0.65, 0.2, 0.9, 100, 5);
        collector.recordBeamTreeStats(coherence);

        collector.endFrame();

        var snapshot = collector.getSnapshot();

        // Verify coherence data was captured
        assertEquals(0.65, snapshot.coherence().averageCoherence(), 0.01);
        assertEquals(100, snapshot.coherence().totalBeams());
    }

    @Test
    void testRecordKernelSelection() {
        // Mock kernel selection stats using DispatchMetrics directly
        collector.beginFrame();

        var dispatch = DispatchMetrics.from(100, 75, 25);
        collector.recordKernelSelection(dispatch);

        collector.endFrame();

        var snapshot = collector.getSnapshot();

        // Verify dispatch data was captured
        assertEquals(100, snapshot.dispatch().totalDispatches());
        assertEquals(75, snapshot.dispatch().batchDispatches());
        assertEquals(25, snapshot.dispatch().singleRayDispatches());
    }

    @Test
    void testMultipleFrames() {
        // Record 3 frames
        for (int i = 0; i < 3; i++) {
            collector.beginFrame();

            var coherence = new CoherenceSnapshot(
                0.5 + i * 0.1,  // Increasing coherence
                0.2, 0.9,
                50 + i * 10,    // Increasing beam count
                4
            );
            collector.recordBeamTreeStats(coherence);

            var dispatch = DispatchMetrics.from(100, 70 + i * 5, 30 - i * 5);
            collector.recordKernelSelection(dispatch);

            collector.endFrame();
        }

        var snapshot = collector.getSnapshot();

        // Verify aggregated data
        assertTrue(snapshot.currentFps() > 0);
        assertTrue(snapshot.coherence().averageCoherence() > 0);
        assertTrue(snapshot.dispatch().totalDispatches() > 0);
    }

    @Test
    void testReset() {
        // Record some data
        collector.beginFrame();
        collector.recordBeamTreeStats(new CoherenceSnapshot(0.5, 0.2, 0.8, 50, 4));
        collector.recordKernelSelection(DispatchMetrics.from(100, 75, 25));
        collector.endFrame();

        var before = collector.getSnapshot();
        assertTrue(before.currentFps() > 0);

        // Reset
        collector.reset();

        var after = collector.getSnapshot();

        // Should be empty
        assertEquals(0.0, after.currentFps(), 0.001);
        assertEquals(CoherenceSnapshot.empty(), after.coherence());
        assertEquals(DispatchMetrics.empty(), after.dispatch());
    }

    @Test
    void testGetSnapshotThreadSafe() throws InterruptedException {
        // Multiple threads reading snapshot while one writes
        var threads = new Thread[4];

        var failures = new CopyOnWriteArrayList<Throwable>();

        // Writer thread
        threads[0] = new Thread(() -> {
            for (int i = 0; i < 100; i++) {
                collector.beginFrame();
                collector.recordBeamTreeStats(new CoherenceSnapshot(0.5, 0.2, 0.8, 10, 3));
                collector.recordKernelSelection(DispatchMetrics.from(10, 5, 5));
                collector.endFrame();

                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        // Reader threads
        for (int t = 1; t < threads.length; t++) {
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 200; i++) {
                    // Every frame is half batch, so any window of whole frames is too
                    var dispatch = collector.getSnapshot().dispatch();
                    assertEquals(dispatch.batchDispatches(), dispatch.singleRayDispatches());
                }
            });
            threads[t].setUncaughtExceptionHandler((thread, e) -> failures.add(e));
        }

        threads[0].setUncaughtExceptionHandler((thread, e) -> failures.add(e));

        // Start all threads
        for (var thread : threads) {
            thread.start();
        }

        for (var thread : threads) {
            thread.join(60_000);
            assertFalse(thread.isAlive(), "thread did not finish");
        }

        assertEquals(List.of(), failures);
        // The window of 5 holds the writer's last 5 frames
        var snapshot = collector.getSnapshot();
        assertEquals(50, snapshot.dispatch().totalDispatches());
        assertEquals(10, snapshot.coherence().totalBeams());
    }

    @Test
    void testBeginFrameWithoutEnd() {
        collector.beginFrame();

        // A frame that has not ended is not in the snapshot
        assertNoFrame(collector.getSnapshot());
    }

    @Test
    void testEndFrameWithoutBegin() {
        // End frame without begin should be handled gracefully
        assertDoesNotThrow(() -> collector.endFrame());

        assertNoFrame(collector.getSnapshot());
    }

    @Test
    void testMultipleBeginWithoutEnd() {
        var clock = new TestClock(1000);
        var timed = new GPUMetricsCollector(5, clock);
        timed.beginFrame();
        clock.advance(10);
        timed.beginFrame(); // Second begin should replace first
        clock.advance(3);
        timed.endFrame();

        var snapshot = timed.getSnapshot();
        assertEquals(3.0, snapshot.avgFrameTimeMs(), 1e-12);
        assertEquals(3.0, snapshot.maxFrameTimeMs(), 1e-12);
    }

    @Test
    void testEmptyFrameRecorded() {
        // Frame with no kernel or beam data
        var clock = new TestClock(1000);
        var timed = new GPUMetricsCollector(5, clock);
        timed.beginFrame();
        clock.advance(4);
        timed.endFrame();

        var snapshot = timed.getSnapshot();

        // Should have frame timing but empty metrics
        assertEquals(4.0, snapshot.avgFrameTimeMs(), 1e-12);
        assertEquals(CoherenceSnapshot.empty(), snapshot.coherence());
        assertEquals(DispatchMetrics.empty(), snapshot.dispatch());
    }

    @Test
    void testRecordDataWithoutFrame() {
        // Record data outside of frame lifecycle
        collector.recordBeamTreeStats(new CoherenceSnapshot(0.5, 0.2, 0.8, 50, 4));
        collector.recordKernelSelection(DispatchMetrics.from(100, 75, 25));

        // Data recorded outside a frame is in no frame
        assertNoFrame(collector.getSnapshot());
    }

    private static void assertNoFrame(MetricsSnapshot snapshot) {
        assertEquals(0.0, snapshot.avgFrameTimeMs());
        assertEquals(0.0, snapshot.currentFps());
        assertEquals(CoherenceSnapshot.empty(), snapshot.coherence());
        assertEquals(DispatchMetrics.empty(), snapshot.dispatch());
    }

    @Test
    void testAccumulatesDispatchesAcrossKernels() {
        collector.beginFrame();

        // Record multiple kernel selections in same frame
        collector.recordKernelSelection(DispatchMetrics.from(50, 40, 10));
        collector.recordKernelSelection(DispatchMetrics.from(30, 20, 10));

        collector.endFrame();

        var snapshot = collector.getSnapshot();

        // Should accumulate: 50+30=80 total, 40+20=60 batch, 10+10=20 single
        assertEquals(80, snapshot.dispatch().totalDispatches());
        assertEquals(60, snapshot.dispatch().batchDispatches());
        assertEquals(20, snapshot.dispatch().singleRayDispatches());
    }
}
