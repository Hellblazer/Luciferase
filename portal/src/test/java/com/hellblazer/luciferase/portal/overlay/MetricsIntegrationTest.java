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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for metrics collection and overlay display.
 * Validates end-to-end metrics flow from metrics source through overlay.
 *
 * Note: These are lightweight integration tests that don't require GPU/OpenCL.
 * Full GPU integration testing is done separately with actual renderers. The time bounds are in
 * {@link MetricsPerformanceTest}, which needs no toolkit.
 *
 * @author hal.hildebrand
 */
@Tag("javafx")
@ExtendWith(ApplicationExtension.class)
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
        disabledReason = "maven.yml excludes the javafx tag from portal; weekly-javafx.yml runs it")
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
        // Given: Controller is started, and the overlay has had an update with nothing recorded yet
        WaitForAsyncUtils.asyncFx(controller::start).get(HANG_GUARD_SECONDS, TimeUnit.SECONDS);
        var stats = controller.getOverlay().getStats();
        awaitOnFx("The overlay never showed the first update",
                  () -> stats.getCurrentMetrics() != null && stats.getCurrentMetrics().totalDispatches() == 0);

        // When: Simulating render loop recording metrics
        for (int i = 0; i < 5; i++) {
            metricsSource.recordFrame(10);  // 10 dispatches per frame
        }

        // Then: A later update shows all five frames' dispatches
        awaitOnFx("The overlay never showed 5 frames * 10 dispatches",
                  () -> stats.getCurrentMetrics().totalDispatches() == 50);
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
}
