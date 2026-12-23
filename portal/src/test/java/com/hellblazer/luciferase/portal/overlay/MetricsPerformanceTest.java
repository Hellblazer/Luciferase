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
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.DefaultMetricsCollector;
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.DispatchMetrics;
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.MetricsCollector;
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.MetricsSnapshot;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Time bounds on the two ends of the metrics path: collecting them per frame, and showing them in the overlay.
 * The collector timed is {@link DefaultMetricsCollector}, the {@code render} module's implementation of
 * {@link MetricsCollector}; no main code constructs one, so its bounds guard the class, not a path the viewer runs.
 * <p>
 * Neither needs a started JavaFX toolkit (the overlay here is attached to no scene), so the class has no CI gate
 * and runs wherever {@code -Pperformance} does, the weekly performance run included. Medians of several batches
 * resist scheduling and GC noise on a shared host without hiding a slower typical case.
 */
@Tag("performance")
class MetricsPerformanceTest {

    private static final int FRAMES_PER_BATCH     = 10_000;
    private static final int SNAPSHOTS_PER_SAMPLE = 100;

    /*
     * Both bounds come from three runs on hellmini (2026-12-23), which measured 0.00013 to 0.00014 ms per frame
     * and 0.0020 to 0.0021 ms per snapshot.
     */
    /** Bound on recording one frame's metrics. */
    private static final double MAX_MS_PER_FRAME    = 0.005;
    /** Bound on one snapshot of the default 60-frame window, however many frames were recorded. */
    private static final double MAX_MS_PER_SNAPSHOT = 0.02;

    private static final DispatchMetrics   DISPATCH  = DispatchMetrics.from(10, 8, 2);
    private static final CoherenceSnapshot COHERENCE = new CoherenceSnapshot(0.8, 0.6, 0.95, 100, 5);

    /**
     * T36: testNoPerformanceRegression - what collecting metrics would cost a renderer that used a
     * {@link DefaultMetricsCollector}: recording each frame in it, and taking a snapshot of it.
     */
    @Test
    void testNoPerformanceRegression() {
        // Given: a collector, warmed up
        var collector = new DefaultMetricsCollector();
        recordFrames(collector, FRAMES_PER_BATCH);

        // When: recording frames
        var perFrame = new double[5];
        for (int rep = 0; rep < perFrame.length; rep++) {
            var start = System.nanoTime();
            recordFrames(collector, FRAMES_PER_BATCH);
            perFrame[rep] = (System.nanoTime() - start) / 1_000_000.0 / FRAMES_PER_BATCH;
        }

        // And: taking snapshots, after 60,000 frames, so that a window that grows would show
        MetricsSnapshot snapshot = null;
        for (int i = 0; i < 10 * SNAPSHOTS_PER_SAMPLE; i++) {
            snapshot = collector.getSnapshot();  // warmup
        }
        var perSnapshot = new double[11];
        for (int rep = 0; rep < perSnapshot.length; rep++) {
            var start = System.nanoTime();
            for (int i = 0; i < SNAPSHOTS_PER_SAMPLE; i++) {
                snapshot = collector.getSnapshot();
            }
            perSnapshot[rep] = (System.nanoTime() - start) / 1_000_000.0 / SNAPSHOTS_PER_SAMPLE;
        }

        // Then
        var frameMs = median(perFrame);
        var snapshotMs = median(perSnapshot);
        System.out.printf("metrics collection: %.6f ms per frame, %.6f ms per snapshot%n", frameMs, snapshotMs);
        assertTrue(frameMs < MAX_MS_PER_FRAME,
                   String.format("Median %.6f ms per frame should be < %.3f ms", frameMs, MAX_MS_PER_FRAME));
        assertTrue(snapshotMs < MAX_MS_PER_SNAPSHOT,
                   String.format("Median %.6f ms per snapshot should be < %.3f ms", snapshotMs, MAX_MS_PER_SNAPSHOT));
        assertEquals(600, snapshot.dispatch().totalDispatches(), "The timed snapshots cover a full window");
    }

    /**
     * T36b: testOverlayUpdatePerformance - Overlay updates are efficient.
     */
    @Test
    void testOverlayUpdatePerformance() {
        // Given: an overlay and a snapshot with every figure set
        var overlay = new BeamMetricsOverlay();
        var snapshot = new MetricsSnapshot(60.0, 1000.0 / 60, 15.0, 18.0, COHERENCE, DISPATCH,
                                           512L * 1024 * 1024, 1024L * 1024 * 1024, 0L);
        var iterations = 100;
        for (int i = 0; i < iterations; i++) {
            overlay.updateMetrics(snapshot);  // warmup
        }

        // When: measuring updates
        var perUpdate = new double[5];
        for (int rep = 0; rep < perUpdate.length; rep++) {
            var start = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                overlay.updateMetrics(snapshot);
            }
            perUpdate[rep] = (System.nanoTime() - start) / 1_000_000.0 / iterations;
        }

        // Then: under 1 ms per update, median batch
        var updateMs = median(perUpdate);
        System.out.printf("overlay update: %.6f ms%n", updateMs);
        assertTrue(updateMs < 1.0, String.format("Median update overhead %.3fms should be < 1ms", updateMs));
        assertEquals(DISPATCH, overlay.getStats().getCurrentMetrics(), "The updates reached the overlay");
    }

    private static void recordFrames(MetricsCollector collector, int frames) {
        for (int i = 0; i < frames; i++) {
            collector.startFrame();
            collector.recordDispatchMetrics(DISPATCH);
            collector.recordBeamTreeStats(COHERENCE);
            collector.recordGPUTiming(1_000_000L);
            collector.endFrame();
        }
    }

    /** Median of the samples (sorts a copy; for odd length returns the middle element). */
    private static double median(double[] samples) {
        var sorted = samples.clone();
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2.0;
    }
}
