/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.distributed.integration;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for GCPauseMeasurement pause detection and statistics.
 * <p>
 * Phase 6B6: 8-Process Scaling & GC Benchmarking
 * <p>
 * The pause statistics are driven by a {@link TestClock}: the poller records one pause, of the clock time since
 * its last poll, each time a collection count changes, so a test that collects and then advances the clock by a
 * known step gets recorded durations that are multiples of that step. Real sleeps remain only in the tests of
 * the wall-clock duration, which assert lower bounds.
 *
 * @author hal.hildebrand
 */
class GCPauseMeasurementTest {

    @Test
    void testGCPauseMeasurement_StartStop() {
        // Given: Fresh GC pause measurement
        var measurement = new GCPauseMeasurement();

        // When: Start measurement
        measurement.start();


        // When: Wait a bit
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Then: Duration should increase
        var durationBeforeStop = measurement.getDurationMs();
        assertTrue(durationBeforeStop >= 90, "Duration should be at least ~100ms, got: " + durationBeforeStop);

        // When: Stop measurement
        measurement.stop();

        // Then: Final duration should be recorded
        var finalDuration = measurement.getDurationMs();
        assertTrue(finalDuration >= durationBeforeStop, "Duration should not decrease");
    }

    @Test
    void testGCPauseMeasurement_DoubleStart() {
        // Given: Fresh measurement
        var measurement = new GCPauseMeasurement();

        // When: Start measurement
        measurement.start();

        // Then: Starting again should throw
        assertThrows(IllegalStateException.class, measurement::start,
            "Should not allow double start");

        // Cleanup
        measurement.stop();
    }

    @Test
    void testGCPauseMeasurement_StopWithoutStart() {
        // Given: Fresh measurement
        var measurement = new GCPauseMeasurement();

        // When: Stop without starting
        // Then: Should not throw, and nothing was measured
        assertDoesNotThrow(measurement::stop, "Stop without start should not throw");
        assertEquals(0, measurement.getPauseCount());
        assertEquals(0, measurement.getDurationMs());
    }

    /**
     * Exactly zero pauses in the window holds only while the JVM runs no collection in it: it depends on the
     * collector and the host, so it carries the performance tag (default build and CI exclude it).
     */
    @Test
    @Tag("performance")
    void testGCPauseMeasurement_EmptyStats() {
        // Given: Fresh measurement without triggering GC
        var measurement = new GCPauseMeasurement();
        measurement.start();

        // Wait briefly
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        measurement.stop();

        // Then: Stats should reflect no pauses detected (this is expected - GC may not run)
        var stats = measurement.getStats();
        assertEquals(0, stats.pauseCount(), "Pause count should be 0 initially");
        assertEquals(0, stats.p50Ms(), "p50 should be 0 with no pauses");
        assertEquals(0, stats.p95Ms(), "p95 should be 0 with no pauses");
        assertEquals(0, stats.p99Ms(), "p99 should be 0 with no pauses");
        assertEquals(0, stats.maxMs(), "max should be 0 with no pauses");
    }

    @Test
    void testGCPauseMeasurement_DurationTracking() {
        // Given: Fresh measurement
        var measurement = new GCPauseMeasurement();

        // When: Start and wait
        measurement.start();
        var durationAfterStart = measurement.getDurationMs();

        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        var durationAfterWait = measurement.getDurationMs();
        measurement.stop();
        var finalDuration = measurement.getDurationMs();

        // Then: Durations should be monotonically increasing
        assertTrue(durationAfterStart <= durationAfterWait,
            "Duration should increase during measurement");
        assertTrue(durationAfterWait <= finalDuration,
            "Final duration should be at least wait duration");
        assertTrue(finalDuration >= 190, "Final duration should be ~200ms, got: " + finalDuration);
    }

    private static final long STEP_MS = 25;

    /** Waits until the poller thread is in its sleep, so it has read the collection counts it compares with. */
    private static void awaitPollerReady() {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (var t : Thread.getAllStackTraces().keySet()) {
                if ("gc-pause-measurer".equals(t.getName()) && t.getState() == Thread.State.TIMED_WAITING) {
                    return;
                }
            }
            Thread.onSpinWait();
        }
        fail("the poller thread did not reach its first sleep within 10 s");
    }

    /**
     * Collects and advances the clock by {@code STEP_MS} until the poller has recorded {@code count} pauses
     * (10 s deadline). The clock stands still between steps, so the poller records one pause of the time since
     * its last poll at each step it sees a changed collection count.
     */
    private static void recordPauses(GCPauseMeasurement measurement, TestClock clock, int count) {
        recordPauses(measurement, clock, count, STEP_MS);
    }

    private static void recordPauses(GCPauseMeasurement measurement, TestClock clock, int count, long stepMs) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (measurement.getPauseCount() < count) {
            assertTrue(System.nanoTime() < deadline,
                       "only " + measurement.getPauseCount() + " of " + count + " pauses recorded within 10 s");
            System.gc();
            clock.advance(stepMs);
            var settle = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            var before = measurement.getPauseCount();
            while (measurement.getPauseCount() == before && System.nanoTime() < settle) {
                Thread.onSpinWait();
            }
        }
    }

    private static GCPauseMeasurement started(TestClock clock) {
        var measurement = new GCPauseMeasurement(1);
        measurement.setClock(clock);
        measurement.start();
        awaitPollerReady();
        return measurement;
    }

    @Test
    void testGCPauseMeasurement_PauseFrequency() {
        var clock = new TestClock(0);
        var measurement = started(clock);
        assertEquals(0, measurement.getPauseCount(), "no pause is recorded while the clock stands still");
        assertEquals(0.0, measurement.getPauseFrequency(), 0.0, "no pauses give a frequency of 0");

        recordPauses(measurement, clock, 2);
        measurement.stop();

        // frequency is pauses per second of measured clock time
        var seconds = measurement.getDurationMs() / 1000.0;
        assertTrue(measurement.getDurationMs() >= 2 * STEP_MS, "the clock advanced at least two steps");
        assertEquals(measurement.getPauseCount() / seconds, measurement.getPauseFrequency(), 1e-9,
                     "frequency is the pause count over the measured seconds");
        assertTrue(measurement.getPauseFrequency() > 0, "two pauses give a positive frequency");
    }

    @Test
    void testGCPauseMeasurement_PercentileConsistency() {
        var clock = new TestClock(0);
        var measurement = started(clock);
        recordPauses(measurement, clock, 5);
        measurement.stop();

        var p50 = measurement.p50Ms();
        var p95 = measurement.p95Ms();
        var p99 = measurement.p99Ms();
        var max = measurement.maxMs();
        assertTrue(p50 >= STEP_MS, "every recorded pause is at least one clock step, got p50 " + p50);
        assertTrue(p50 <= p95, "p50 should be <= p95");
        assertTrue(p95 <= p99, "p95 should be <= p99");
        assertTrue(p99 <= max, "p99 should be <= max");
        for (var value : new long[] {p50, p95, p99, max}) {
            assertEquals(0, value % STEP_MS, "a recorded pause is a whole number of clock steps, got " + value);
        }
    }

    @Test
    void testGCPauseMeasurement_AverageCalculation() {
        var clock = new TestClock(0);
        var measurement = started(clock);
        recordPauses(measurement, clock, 3);
        measurement.stop();

        var average = measurement.averageMs();
        var max = measurement.maxMs();
        assertTrue(average >= STEP_MS, "every recorded pause is at least one clock step, got average " + average);
        assertTrue(average <= max, "average " + average + " should be <= max " + max);
        // the median of the recorded pauses cannot be above the maximum, and the average of whole-step pauses
        // is a multiple of a step over the count
        assertEquals(0, Math.round(average * measurement.getPauseCount()) % STEP_MS,
                     "the sum of the pauses is a whole number of clock steps");
    }

    @Test
    void testGCPauseMeasurement_GetStats() {
        var clock = new TestClock(0);
        var measurement = started(clock);
        recordPauses(measurement, clock, 2);
        measurement.stop();

        var stats = measurement.getStats();
        assertNotNull(stats, "Stats should not be null");
        assertEquals(measurement.getPauseCount(), stats.pauseCount(), "pause count");
        assertTrue(stats.pauseCount() >= 2, "two pauses were recorded");
        assertEquals(measurement.getDurationMs(), stats.durationMs(), "duration is the measured clock time");
        assertEquals(measurement.p50Ms(), stats.p50Ms(), "p50");
        assertEquals(measurement.p95Ms(), stats.p95Ms(), "p95");
        assertEquals(measurement.p99Ms(), stats.p99Ms(), "p99");
        assertEquals(measurement.maxMs(), stats.maxMs(), "max");
        assertEquals(measurement.averageMs(), stats.averageMs(), 1e-9, "average");
        assertEquals(measurement.getPauseFrequency(), stats.pauseFrequency(), 1e-9, "frequency");
        assertTrue(stats.p50Ms() <= stats.p95Ms() && stats.p95Ms() <= stats.p99Ms() && stats.p99Ms() <= stats.maxMs(),
                   "percentiles are ordered");
    }

    @Test
    void testGCPauseMeasurement_PauseCount() {
        var clock = new TestClock(0);
        var measurement = started(clock);
        assertEquals(0, measurement.getPauseCount(), "a fresh measurement has no pauses");

        recordPauses(measurement, clock, 1);
        var afterOne = measurement.getPauseCount();
        assertTrue(afterOne >= 1, "a collection followed by a clock step is recorded");

        recordPauses(measurement, clock, afterOne + 1);
        measurement.stop();
        assertTrue(measurement.getPauseCount() > afterOne, "a second collection adds a pause");
    }

    @Test
    void testGCPauseMeasurement_ThreadSafety() {
        // Given: Fresh measurement
        var measurement = new GCPauseMeasurement();
        measurement.start();

        // When: Concurrent access from multiple threads
        var failures = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        var threads = new Thread[5];
        for (int i = 0; i < 5; i++) {
            threads[i] = new Thread(() -> {
                for (int j = 0; j < 100; j++) {
                    var pauseCount = measurement.getPauseCount();
                    var stats = measurement.getStats();
                    var p99 = measurement.p99Ms();
                }
            });
            threads[i].setUncaughtExceptionHandler((t, e) -> failures.add(e));
            threads[i].start();
        }

        // Wait for all threads
        for (var thread : threads) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        measurement.stop();

        // Then: Should not throw or corrupt state
        var finalStats = measurement.getStats();
        assertEquals(measurement.getPauseCount(), finalStats.pauseCount());
        assertEquals(java.util.List.of(), failures, "no reader may fail");
    }

    @Test
    void testGCPauseMeasurement_CustomPollInterval() {
        // Given: Measurement with 5ms poll interval
        var measurement = new GCPauseMeasurement(5);
        measurement.start();

        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        measurement.stop();

        // Then: Should complete without error
        assertTrue(measurement.getDurationMs() >= 95, "Duration should reflect polling interval");
    }

    @Test
    void testGCPauseMeasurement_MaxTracking() {
        var clock = new TestClock(0);
        var measurement = started(clock);
        recordPauses(measurement, clock, 1);
        var firstMax = measurement.maxMs();
        assertTrue(firstMax >= STEP_MS, "the first pause is at least one clock step, got " + firstMax);

        // a longer stall: the same collection, then the clock moves by four steps before the poller looks
        var count = measurement.getPauseCount();
        recordPauses(measurement, clock, count + 1, 4 * STEP_MS);
        measurement.stop();

        assertTrue(measurement.maxMs() >= 4 * STEP_MS, "max is the longest recorded pause, got " + measurement.maxMs());
        assertTrue(measurement.maxMs() >= firstMax, "the maximum never decreases when a pause is added");
        assertTrue(measurement.maxMs() >= measurement.p99Ms(), "max is at least p99");
    }
}
