/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal.overlay;

import com.hellblazer.luciferase.esvo.gpu.beam.metrics.CoherenceSnapshot;
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.DispatchMetrics;
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.MetricsSnapshot;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.stage.Stage;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testfx.framework.junit5.ApplicationExtension;
import org.testfx.framework.junit5.Start;
import org.testfx.util.WaitForAsyncUtils;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for metrics collection and overlay display.
 * Validates end-to-end metrics flow from metrics source through overlay.
 *
 * Note: These are lightweight integration tests that don't require GPU/OpenCL.
 * Full GPU integration testing is done separately with actual renderers.
 *
 * @author hal.hildebrand
 */
@Tag("javafx")
@ExtendWith(ApplicationExtension.class)
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
        disabledReason = "Requires JavaFX display not available in CI")
class MetricsIntegrationTest {

    private TestMetricsSource metricsSource;
    private ViewportController controller;
    private Scene scene;

    /** Hang guard for the FX thread and for the overlay's 500 ms update; not a performance bound. */
    private static final long HANG_GUARD_SECONDS = 60;

    /** Runs on the FX thread and returns the result; what it throws there is thrown here. */
    private static <T> T onFx(Callable<T> call) throws Exception {
        return WaitForAsyncUtils.asyncFx(call).get(HANG_GUARD_SECONDS, TimeUnit.SECONDS);
    }

    /** Waits until the condition, evaluated on the FX thread, holds. */
    private static void awaitOnFx(String what, Callable<Boolean> condition) {
        assertDoesNotThrow(() -> WaitForAsyncUtils.waitFor(HANG_GUARD_SECONDS, TimeUnit.SECONDS,
                                                           () -> onFx(condition)), what);
    }

    /**
     * Test metrics source that simulates a renderer collecting metrics.
     */
    static class TestMetricsSource implements Supplier<MetricsSnapshot> {
        private final AtomicInteger frameCount = new AtomicInteger(0);
        private volatile double currentFps = 60.0;
        private volatile long currentDispatches = 0;

        public void recordFrame(long dispatchCount) {
            frameCount.incrementAndGet();
            currentDispatches += dispatchCount;
        }

        public void setFps(double fps) {
            this.currentFps = fps;
        }

        @Override
        public MetricsSnapshot get() {
            var avgFrameTime = currentFps > 0 ? 1000.0 / currentFps : 0.0;
            return new MetricsSnapshot(
                currentFps,
                avgFrameTime,
                avgFrameTime * 0.9,
                avgFrameTime * 1.1,
                new CoherenceSnapshot(0.8, 0.6, 0.95, 100, 5),
                DispatchMetrics.from((int)currentDispatches, (int)(currentDispatches * 0.8), (int)(currentDispatches * 0.2)),
                1024 * 1024 * 512,  // 512MB used
                1024 * 1024 * 1024, // 1GB total
                System.nanoTime()
            );
        }
    }

    @Start
    void start(Stage stage) {
        // Create test metrics source
        metricsSource = new TestMetricsSource();

        // Create controller with metrics source
        controller = new ViewportController(metricsSource);

        // Create scene
        scene = new Scene(controller.getRoot(), 800, 600);
        stage.setScene(scene);
        stage.show();
    }

    /**
     * T34: testMetricsCollectionDuringRender - Metrics collected and flow to overlay.
     * Simulates render loop recording metrics and verifies they reach the overlay.
     */
    @Test
    void testMetricsCollectionDuringRender() throws Exception {
        // Given: Controller is started
        WaitForAsyncUtils.asyncFx(controller::start).get(HANG_GUARD_SECONDS, TimeUnit.SECONDS);

        // When: Simulating render loop recording metrics
        for (int i = 0; i < 5; i++) {
            metricsSource.recordFrame(10);  // 10 dispatches per frame
        }

        // Then: The overlay comes to show all five frames' dispatches
        var stats = controller.getOverlay().getStats();
        awaitOnFx("The overlay never showed 5 frames * 10 dispatches",
                  () -> stats.getCurrentMetrics() != null && stats.getCurrentMetrics().totalDispatches() == 50);
        assertTrue(controller.isRunning(), "Controller should be running");
    }

    /**
     * T35: testOverlayDisplaysMetrics - Overlay shows correct metrics.
     * Verifies that overlay components are updated with metrics data.
     */
    @Test
    void testOverlayDisplaysMetrics() throws Exception {
        // Given: Metrics are recorded and the controller is started
        metricsSource.recordFrame(10);
        WaitForAsyncUtils.asyncFx(controller::start).get(HANG_GUARD_SECONDS, TimeUnit.SECONDS);

        // When: The overlay has had an update
        var overlay = controller.getOverlay();
        awaitOnFx("The overlay never showed any metrics", () -> overlay.getStats().getCurrentMetrics() != null);

        // Then: Each component shows the source's figures
        var expected = metricsSource.get();
        assertEquals(expected.dispatch(), onFx(() -> overlay.getStats().getCurrentMetrics()), "Dispatch figures");
        assertEquals(expected.coherence(), onFx(() -> overlay.getHeatmap().getCurrentSnapshot()), "Coherence");
        assertEquals(50.0, onFx(() -> overlay.getMemory().getCurrentUsagePercent()), 0.01, "512 MB of 1 GB used");
        assertEquals(60.0, onFx(() -> overlay.getFrameTime().getCurrentFPS()), 0.5, "Frame rate");
        assertTrue(overlay.isVisible(), "Overlay should be visible");
    }

    /**
     * T36: testNoPerformanceRegression - Overlay overhead is minimal.
     * Measures overhead of metrics source updates and snapshot retrieval.
     *
     * <p>{@code @Tag("performance")} (Luciferase-r389w): the sub-millisecond absolute-timing
     * assertions below are inherently noise-sensitive (GC, scheduling, JIT) and flaked under
     * full-suite CPU contention while passing in isolation. Tagging routes it out of the default
     * run (excluded via {@code test.excluded.groups=performance}); the measurements also take the
     * MEDIAN of several samples to resist scheduling noise without hiding a real regression (min
     * would pass on one lucky fast batch).
     *
     * <p><b>Execution path (accepted trade-off):</b> the class is already
     * {@code @DisabledIfEnvironmentVariable(CI)}, so combined with this tag the test runs ONLY
     * on-demand under {@code mvn -pl portal test -Pperformance} on a developer machine — a deliberate
     * run-when-checking benchmark, not a per-commit gate. That is the correct home for a
     * contention-sensitive micro-benchmark; gating it on every run is what caused the flake.
     */
    @Tag("performance")
    @Test
    void testNoPerformanceRegression() throws InterruptedException {
        // Given: Controller is started
        var startLatch = new CountDownLatch(1);
        Platform.runLater(() -> {
            controller.start();
            startLatch.countDown();
        });
        assertTrue(startLatch.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Controller should start");

        // When: Measuring metrics updates overhead. Warm up first (JIT + first-touch), then take the
        // MEDIAN of several timed batches. Median (not min) is the honest deflaker for a regression
        // test: it rejects single scheduling/GC outliers (what flaked the old single-shot under load,
        // Luciferase-r389w) while still rising if the TYPICAL case slows down — min would pass on one
        // lucky fast batch and hide a real regression.
        var iterations = 1000;
        for (int i = 0; i < iterations; i++) {
            metricsSource.recordFrame(2);  // warmup
        }
        var avgPerFrameSamples = new double[5];
        for (int rep = 0; rep < avgPerFrameSamples.length; rep++) {
            var startNs = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                metricsSource.recordFrame(2);
            }
            avgPerFrameSamples[rep] = (System.nanoTime() - startNs) / 1_000_000.0 / iterations;
        }
        var medianAvgPerFrameMs = median(avgPerFrameSamples);

        // Then: Overhead should be minimal (< 0.1ms per frame on average, median batch)
        assertTrue(medianAvgPerFrameMs < 0.1,
                  String.format("Median average overhead %.3fms should be < 0.1ms", medianAvgPerFrameMs));

        // Verify snapshot retrieval is fast (< 1ms) — warm up, then take the median of several samples.
        for (int i = 0; i < 100; i++) {
            metricsSource.get();  // warmup
        }
        var snapshotSamples = new double[11];
        MetricsSnapshot snapshot = null;
        for (int rep = 0; rep < snapshotSamples.length; rep++) {
            var snapshotStartNs = System.nanoTime();
            snapshot = metricsSource.get();
            snapshotSamples[rep] = (System.nanoTime() - snapshotStartNs) / 1_000_000.0;
        }
        var medianSnapshotMs = median(snapshotSamples);

        assertTrue(medianSnapshotMs < 1.0,
                  String.format("Median snapshot retrieval %.3fms should be < 1ms", medianSnapshotMs));
        assertNotNull(snapshot, "Snapshot should not be null");
    }

    /** Median of the samples (sorts a copy; for odd length returns the middle element). */
    private static double median(double[] samples) {
        var sorted = samples.clone();
        java.util.Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2.0;
    }

    /**
     * T36b: testOverlayUpdatePerformance - Overlay updates are efficient.
     *
     * <p>{@code @Tag("performance")} (Luciferase-8znoq.56): the 1 ms per-update bound is an absolute wall-clock
     * bound (1.137 ms observed on a loaded host, 4 of 4 passes alone), the same kind as
     * {@link #testNoPerformanceRegression()}. It runs under {@code -Pperformance}, and takes the median of
     * several warmed-up batches for the same reason (Luciferase-r389w). The class is already CI-gated, so this
     * moves no test out of CI. {@code testOverlayDisplaysMetrics} covers {@code updateMetrics} for correctness.
     */
    @Tag("performance")
    @Test
    void testOverlayUpdatePerformance() throws InterruptedException {
        // Given: Controller is started
        var startLatch = new CountDownLatch(1);
        Platform.runLater(() -> {
            controller.start();
            startLatch.countDown();
        });
        assertTrue(startLatch.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Controller should start");

        // When: Measuring overlay update performance (warm up, then several timed batches on the FX thread)
        var snapshot = metricsSource.get();
        var overlay = controller.getOverlay();

        var iterations = 100;
        var updateLatch = new CountDownLatch(1);
        var avgPerUpdateSamples = new double[5];

        Platform.runLater(() -> {
            for (int i = 0; i < iterations; i++) {
                overlay.updateMetrics(snapshot);  // warmup
            }
            for (int rep = 0; rep < avgPerUpdateSamples.length; rep++) {
                var startNs = System.nanoTime();
                for (int i = 0; i < iterations; i++) {
                    overlay.updateMetrics(snapshot);
                }
                avgPerUpdateSamples[rep] = (System.nanoTime() - startNs) / 1_000_000.0 / iterations;
            }
            updateLatch.countDown();
        });

        assertTrue(updateLatch.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Updates should complete");

        var medianPerUpdateMs = median(avgPerUpdateSamples);

        // Then: Update overhead should be minimal (< 1ms per update, median batch)
        assertTrue(medianPerUpdateMs < 1.0,
                  String.format("Median update overhead %.3fms should be < 1ms", medianPerUpdateMs));
    }
}
