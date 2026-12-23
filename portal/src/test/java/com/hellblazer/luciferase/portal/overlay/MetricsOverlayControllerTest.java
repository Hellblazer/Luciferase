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

import com.hellblazer.luciferase.esvo.gpu.beam.metrics.MetricsSnapshot;
import com.hellblazer.luciferase.portal.JavaFXTestBase;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for MetricsOverlayController (T18-T19).
 * Validates animation timer lifecycle and metrics flow.
 * <p>
 * The timer's pulses run on the FX thread, so a test waits for them on its own thread: a wait
 * on the FX thread would stop the pulses it is waiting for.
 *
 * @author hal.hildebrand
 */
class MetricsOverlayControllerTest extends JavaFXTestBase {

    /** Hang guard for a latch the animation timer counts down; an update is due every 500 ms. */
    private static final long HANG_GUARD_SECONDS = 60;

    /**
     * T18: Test animation timer start - Updates on schedule.
     */
    @Test
    void testAnimationTimerStart() throws Exception {
        var updates = new CountDownLatch(3);
        var controller = new MetricsOverlayController(MetricsSnapshot::empty);
        controller.setUpdateCallback(snapshot -> updates.countDown());

        runOnFxThreadAndWait(controller::start);
        try {
            assertTrue(controller.isRunning(), "Controller should be running");
            assertTrue(updates.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Should receive 3 updates");
        } finally {
            runOnFxThreadAndWait(controller::stop);
        }
        assertFalse(controller.isRunning(), "Controller should be stopped");
    }

    /**
     * T19: Test metrics flow - Metrics flow from source to callback.
     */
    @Test
    void testMetricsFlow() throws Exception {
        var customSnapshot = MetricsSnapshot.empty();
        var received = new AtomicReference<MetricsSnapshot>();
        var update = new CountDownLatch(1);
        var controller = new MetricsOverlayController(() -> customSnapshot);
        controller.setUpdateCallback(snapshot -> {
            received.set(snapshot);
            update.countDown();
        });

        runOnFxThreadAndWait(controller::start);
        try {
            assertTrue(update.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Should receive metrics update");
        } finally {
            runOnFxThreadAndWait(controller::stop);
        }
        assertSame(customSnapshot, received.get(), "Should receive the source's snapshot");
    }

    /**
     * Test controller lifecycle - Start/stop should be idempotent.
     */
    @Test
    void testControllerLifecycle() throws Exception {
        runOnFxThreadAndWait(() -> {
            var controller = new MetricsOverlayController(MetricsSnapshot::empty);

            // Initial state - not running
            assertFalse(controller.isRunning(), "Should not be running initially");

            // Start
            controller.start();
            assertTrue(controller.isRunning(), "Should be running after start");

            // Double start should be safe
            assertDoesNotThrow(() -> controller.start());

            // Stop
            controller.stop();
            assertFalse(controller.isRunning(), "Should not be running after stop");

            // Double stop should be safe
            assertDoesNotThrow(() -> controller.stop());
        });
    }

    /**
     * Test stop - No update is delivered after it. A second controller on the same pulses measures the time: once it
     * has delivered three more updates, more than two update periods have passed.
     */
    @Test
    void testStopEndsTheUpdates() throws Exception {
        var updates = new AtomicInteger();
        var updated = new CountDownLatch(1);
        var stopped = new MetricsOverlayController(MetricsSnapshot::empty);
        stopped.setUpdateCallback(snapshot -> {
            updates.incrementAndGet();
            updated.countDown();
        });
        var witnessUpdates = new Semaphore(0);
        var witness = new MetricsOverlayController(MetricsSnapshot::empty);
        witness.setUpdateCallback(snapshot -> witnessUpdates.release());

        runOnFxThreadAndWait(() -> {
            stopped.start();
            witness.start();
        });
        try {
            assertTrue(updated.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Should update before the stop");
            var atStop = new AtomicInteger();
            runOnFxThreadAndWait(() -> {
                stopped.stop();
                atStop.set(updates.get());
                witnessUpdates.drainPermits();
            });

            assertTrue(witnessUpdates.tryAcquire(3, HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Pulses should go on");
            assertEquals(atStop.get(), updates.get(), "No update is delivered after stop");
        } finally {
            runOnFxThreadAndWait(() -> {
                stopped.stop();
                witness.stop();
            });
        }
    }

    /**
     * Test a source that returns null - The callback is not called and the timer keeps polling.
     */
    @Test
    void testNullMetricsSource() throws Exception {
        var polls = new CountDownLatch(2);
        var callbacks = new AtomicInteger();
        var controller = new MetricsOverlayController(() -> {
            polls.countDown();
            return null;
        });
        controller.setUpdateCallback(snapshot -> callbacks.incrementAndGet());

        runOnFxThreadAndWait(controller::start);
        try {
            assertTrue(polls.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "Should poll the source again");
        } finally {
            runOnFxThreadAndWait(controller::stop);
        }
        assertEquals(0, callbacks.get(), "A null snapshot is not passed to the callback");
    }
}
