package com.hellblazer.luciferase.simulation.bubble;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for RealTimeController tick listener mechanism (Phase 7B.3).
 * <p>
 * Validates that:
 * - Tick listeners receive notifications on each tick
 * - Multiple listeners can be registered
 * - Listeners receive correct simulation time and Lamport clock
 * - Listeners are called in registration order
 * <p>
 * This is the integration point for EnhancedBubble's ghost state updates.
 *
 * @author hal.hildebrand
 */
class RealTimeControllerTickListenerTest {

    private RealTimeController controller;
    private UUID bubbleId;

    @BeforeEach
    void setUp() {
        bubbleId = UUID.randomUUID();
        controller = new RealTimeController(bubbleId, "test-controller", 100); // 100 Hz
    }

    @AfterEach
    void tearDown() {
        if (controller.isRunning()) {
            controller.stop();
        }
    }

    @Test
    void testTickListenerReceivesNotifications() throws InterruptedException {
        var tickCount = new AtomicLong(0);
        var latch = new CountDownLatch(5); // Wait for 5 ticks

        // Register tick listener
        controller.addTickListener((simTime, lamportClock) -> {
            tickCount.incrementAndGet();
            latch.countDown();
        });

        // Start controller
        controller.start();

        // Wait for 5 ticks (should happen in < 100ms at 100 Hz)
        assertTrue(latch.await(60, TimeUnit.SECONDS),
                  "Should receive 5 tick notifications within 500ms");

        controller.stop();

        assertTrue(tickCount.get() >= 5,
                  "Should have received at least 5 ticks");
    }

    @Test
    void testTickListenerReceivesCorrectSimulationTime() throws InterruptedException {
        var lastSimTime = new AtomicLong(-1);
        var latch = new CountDownLatch(3);
        var violations = new AtomicLong();

        controller.addTickListener((simTime, lamportClock) -> {
            // an assertion here would be caught by the tick loop, so record the violation
            if (simTime <= lastSimTime.get()) {
                violations.incrementAndGet();
            }
            lastSimTime.set(simTime);
            latch.countDown();
        });

        controller.start();
        assertTrue(latch.await(60, TimeUnit.SECONDS),
                  "Should receive tick notifications");
        controller.stop();

        assertTrue(lastSimTime.get() > 0,
                  "Should have received ticks with positive simulation time");
        assertEquals(0, violations.get(), "monotonically increasing");
    }

    @Test
    void testMultipleTickListeners() throws InterruptedException {
        var listener1Count = new AtomicLong(0);
        var listener2Count = new AtomicLong(0);
        var latch = new CountDownLatch(10); // 5 ticks × 2 listeners

        // Register two listeners
        controller.addTickListener((simTime, lamportClock) -> {
            listener1Count.incrementAndGet();
            latch.countDown();
        });

        controller.addTickListener((simTime, lamportClock) -> {
            listener2Count.incrementAndGet();
            latch.countDown();
        });

        controller.start();
        assertTrue(latch.await(60, TimeUnit.SECONDS),
                  "Should receive notifications for both listeners");
        controller.stop();

        assertTrue(listener1Count.get() >= 5,
                  "First listener should receive at least 5 ticks");
        assertTrue(listener2Count.get() >= 5,
                  "Second listener should receive at least 5 ticks");
        assertEquals(listener1Count.get(), listener2Count.get(),
                    "Both listeners should receive same number of ticks");
    }

    @Test
    void testListenerRemoval() throws InterruptedException {
        var tickCount = new AtomicLong(0);
        var latch = new CountDownLatch(3);
        var witnessed = new AtomicLong(0);

        RealTimeController.TickListener listener = (simTime, lamportClock) -> {
            tickCount.incrementAndGet();
            latch.countDown();
        };

        controller.addTickListener(listener);
        controller.addTickListener((simTime, lamportClock) -> witnessed.incrementAndGet());
        controller.start();

        // Wait for 3 ticks
        assertTrue(latch.await(60, TimeUnit.SECONDS),
                  "Should receive initial ticks");

        // Remove listener
        controller.removeTickListener(listener);

        // a tick under way may still call it: let that one end, then no later tick does
        awaitAtLeast(witnessed, witnessed.get() + 2);
        var afterRemoval = tickCount.get();
        awaitAtLeast(witnessed, witnessed.get() + 5);
        controller.stop();

        assertEquals(afterRemoval, tickCount.get(), "a removed listener is not called again");
    }

    @Test
    void testListenerExceptionDoesNotStopTicking() throws InterruptedException {
        var goodListenerCount = new AtomicLong(0);
        var latch = new CountDownLatch(5);

        // Add listener that throws exception
        controller.addTickListener((simTime, lamportClock) -> {
            throw new RuntimeException("Test exception");
        });

        // Add listener that should still work
        controller.addTickListener((simTime, lamportClock) -> {
            goodListenerCount.incrementAndGet();
            latch.countDown();
        });

        controller.start();

        // Good listener should still receive ticks despite exception in first listener
        assertTrue(latch.await(60, TimeUnit.SECONDS),
                  "Good listener should receive ticks despite exception in other listener");

        controller.stop();

        assertTrue(goodListenerCount.get() >= 5,
                  "Good listener should have received at least 5 ticks");
    }

    @Test
    void testLamportClockIncrementsOnTick() throws InterruptedException {
        var lastLamportClock = new AtomicLong(-1);
        var latch = new CountDownLatch(3);
        var violations = new AtomicLong();

        controller.addTickListener((simTime, lamportClock) -> {
            // an assertion here would be caught by the tick loop, so record the violation
            if (lamportClock <= lastLamportClock.get()) {
                violations.incrementAndGet();
            }
            lastLamportClock.set(lamportClock);
            latch.countDown();
        });

        controller.start();
        assertTrue(latch.await(60, TimeUnit.SECONDS),
                  "Should receive tick notifications");
        controller.stop();

        assertTrue(lastLamportClock.get() > 0,
                  "Should have received ticks with positive Lamport clock");
        assertEquals(0, violations.get(), "monotonically increasing");
    }

    @Test
    void testNoListenersRegistered() throws InterruptedException {
        // Start controller without any listeners (should not crash)
        controller.start();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (controller.getSimulationTime() < 3 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        controller.stop();

        assertTrue(controller.getSimulationTime() >= 3,
                  "Controller should still tick without listeners");
    }

    /**
     * stop() waits a second for the tick thread. A thread that outlives that wait, held in a listener, must not go on
     * ticking beside the thread of the next start().
     */
    @Test
    void aTickThreadThatOutlivesStopDoesNotTickBesideARestart() throws Exception {
        assertAStaleThreadEnds(controller);
    }

    /** The bucket-synchronized controller has a tick loop of its own. */
    @Test
    void aStaleBucketSynchronizedThreadDoesNotTickBesideARestart() throws Exception {
        controller = new BucketSynchronizedController(bubbleId, "test-bucket-controller", 100);
        assertAStaleThreadEnds(controller);
    }

    private static void assertAStaleThreadEnds(RealTimeController controller) throws Exception {
        var parked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new AtomicReference<Thread>();
        controller.addTickListener((simTime, lamportClock) -> {
            if (first.compareAndSet(null, Thread.currentThread())) {
                parked.countDown();
                while (release.getCount() > 0) {
                    try {
                        release.await(); // through stop()'s interrupt, as a listener that swallows it would be
                    } catch (InterruptedException ignored) {
                        // not restored: the sleep after the listener would end the loop for another reason
                    }
                }
            }
        });
        try {
            controller.start();
            assertTrue(parked.await(60, TimeUnit.SECONDS));
            controller.stop(); // gives up on the held thread
            controller.start();

            release.countDown();

            assertTrue(first.get().join(Duration.ofSeconds(60)), "the first run's thread is still ticking");
            assertTrue(controller.isRunning());
        } finally {
            release.countDown();
        }
    }

    private static void awaitAtLeast(AtomicLong counter, long value) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (counter.get() < value) {
            assertTrue(System.nanoTime() < deadline, "the ticks stopped");
            Thread.sleep(5);
        }
    }
}
