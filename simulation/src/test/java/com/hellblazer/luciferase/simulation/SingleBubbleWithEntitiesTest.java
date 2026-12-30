/**
 * Copyright (C) 2024 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.animation.VolumeAnimator;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 7A.3 Test: Single Bubble Animation with Determinism
 *
 * Validates that a single bubble can run autonomous animation on simulation time
 * with full determinism. Tests that VolumeAnimator integrates correctly with
 * RealTimeController to produce reproducible results.
 *
 * SUCCESS CRITERIA:
 * - Single bubble animates without BucketScheduler coordination
 * - 100 entities track correctly in spatial index
 * - Animation runs for 1000 simulation ticks
 * - A fresh controller numbers its first 100 ticks 1 to 100, in three runs. Same-seed determinism of
 *   entity positions is tested by SimulationBubbleTest.testDeterminismWithSameSeed, not here.
 * - Entity retention: 100% (no entities lost)
 *
 * @author hal.hildebrand
 */
class SingleBubbleWithEntitiesTest {

    private static final String BUBBLE_NAME = "animation-bubble";
    private static final int ENTITY_COUNT = 100;
    private static final int SIMULATION_TICKS = 1000;
    private static final int TICKS_PER_RUN = 100;
    private static final float WORLD_SCALE = 32200f;

    /**
     * Test: Single bubble initializes with empty spatial index.
     */
    @Test
    void testBubbleInitialization() {
        var bubbleId = UUID.randomUUID();
        var controller = new RealTimeController(bubbleId, "test-bubble");
        var bubble = new EnhancedBubble(bubbleId, (byte) 12, 10, controller);

        assertEquals(bubbleId, bubble.id(), "Bubble ID mismatch");
        assertEquals(0, bubble.entityCount(), "Initial entity count should be 0");
    }

    /**
     * Test: RealTimeController drives entity animation autonomously.
     */
    @Test
    void testAutonomousEntityAnimation() throws InterruptedException {
        var bubbleId = UUID.randomUUID();
        var bubble = new EnhancedBubble(bubbleId, (byte) 12, 10);
        var animator = new VolumeAnimator(BUBBLE_NAME);
        var controller = new RealTimeController(bubbleId, BUBBLE_NAME, 1000); // 1000 Hz

        controller.start();
        animator.start();

        // Track entities
        var cursors = new ArrayList<Object>();
        for (int i = 0; i < ENTITY_COUNT; i++) {
            float x = 5000f + i * 100f;
            float y = 5000f + i * 50f;
            float z = 5000f + i * 25f;
            var cursor = animator.track(new Point3f(x, y, z));
            if (cursor != null) {
                cursors.add(cursor);
            }
        }

        // Let animation run
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (controller.getSimulationTime() < 100 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }

        // Stop first, then read. While the tick thread runs, a tick increments the simulation time and
        // then ticks the Lamport clock, so two separate reads can straddle a tick and differ by one
        // (CI saw 583 vs 584). stop() interrupts and joins the tick thread, so after it returns the
        // pair is at rest and must be equal. The equality is not loosened.
        controller.stop();
        var simulationTime = controller.getSimulationTime();
        var lamportClock = controller.getLamportClock();

        // Verify
        assertTrue(simulationTime > 0, "Simulation time should advance: " + simulationTime);
        assertTrue(lamportClock > 0, "Lamport clock should advance: " + lamportClock);
        assertEquals(simulationTime, lamportClock, "Sim time and Lamport clock should be equal");
        assertTrue(cursors.size() > 0, "Should have tracked entities");
    }

    /**
     * Test: a fresh controller delivers its first {@value #TICKS_PER_RUN} ticks to a listener numbered
     * 1 to {@value #TICKS_PER_RUN}, with none skipped, repeated or misnumbered, in each of three runs.
     * <p>
     * This test was named testDeterminismWithSameSeed and compared "positions" computed as seed plus the
     * tick number: it involved no entity, and the comparison could only fail when the tick numbers did.
     * Same-seed determinism of entity positions is tested by
     * {@code SimulationBubbleTest.testDeterminismWithSameSeed}.
     */
    @Test
    void testFirstTicksAreNumberedOneToNInEveryRun() {
        for (int run = 1; run <= 3; run++) {
            var ticks = firstTicksOfAFreshController();
            assertEquals(TICKS_PER_RUN, ticks.size(), "run " + run + ": one entry per tick");
            for (int i = 0; i < TICKS_PER_RUN; i++) {
                assertEquals(i + 1L, ticks.get(i),
                             "run " + run + ": ticks are numbered from 1 with none skipped or repeated");
            }
        }
    }

    /**
     * Test: Entity retention is 100%.
     */
    @Test
    void testEntityRetention() {
        var bubbleId = UUID.randomUUID();
        var controller = new RealTimeController(bubbleId, BUBBLE_NAME);
        var bubble = new EnhancedBubble(bubbleId, (byte) 12, 10, controller);
        var animator = new VolumeAnimator(BUBBLE_NAME);

        // Track entities
        int successCount = 0;
        for (int i = 0; i < ENTITY_COUNT; i++) {
            float x = 5000f + i * 100f;
            float y = 5000f + i * 50f;
            float z = 5000f + i * 25f;
            var cursor = animator.track(new Point3f(x, y, z));
            if (cursor != null) {
                successCount++;
            }
        }

        // Verify 100% retention
        assertEquals(ENTITY_COUNT, successCount,
                   String.format("Expected %d entities tracked, got %d (retention: %.1f%%)",
                                ENTITY_COUNT, successCount, 100.0 * successCount / ENTITY_COUNT));
    }

    /**
     * Test: Controller independence (multiple bubbles).
     *
     * Two controllers run side by side; each keeps its own clocks, and stopping one leaves the other running.
     * Each also honours its own tick rate, checked on the configured period and on the ticks it delivers for one
     * simulated second, neither of which depends on the host's scheduler.
     */
    @Test
    @Timeout(60)
    void testMultipleBubbleIndependence() throws InterruptedException {
        var controller1 = new SteppedController("bubble-1", 1000);
        var controller2 = new SteppedController("bubble-2", 500);
        assertEquals(1_000_000L, controller1.periodNs(), "1000 Hz");
        assertEquals(2_000_000L, controller2.periodNs(), "500 Hz");
        // the ticks due within the second, then the one after which the loop first waits
        assertEquals(1001, new SteppedController("fast", 1000).ticksInOneSimulatedSecond(), "1000 Hz");
        assertEquals(501, new SteppedController("slow", 500).ticksInOneSimulatedSecond(), "500 Hz");

        try {
            controller1.start();
            controller2.start();
            awaitTicks(controller1, 20);
            awaitTicks(controller2, 20);

            controller1.stop();
            var stoppedAt = controller1.getSimulationTime();
            awaitTicks(controller2, 20);

            assertFalse(controller1.isRunning(), "Bubble 1 was stopped");
            assertTrue(controller2.isRunning(), "Bubble 2 must not stop with bubble 1");
            assertEquals(stoppedAt, controller1.getSimulationTime(), "a stopped bubble does not advance");
        } finally {
            controller1.stop();
            controller2.stop();
        }

        // Neither saw a remote event, so each Lamport clock counts its own ticks only
        assertEquals(controller1.getSimulationTime(), controller1.getLamportClock(), "Bubble 1 clocks");
        assertEquals(controller2.getSimulationTime(), controller2.getLamportClock(), "Bubble 2 clocks");
    }

    /**
     * Test: controllers at 1000 and 500 Hz advance at about 2:1. A figure of the host's scheduler as much as of the
     * controller (1.44 was measured with 15 surefire forks running), so it runs under -Pperformance.
     */
    @Test
    @Tag("performance")
    void testTickRatesKeepTheirRatio() throws InterruptedException {
        var controller1 = new RealTimeController(UUID.randomUUID(), "bubble-1", 1000);
        var controller2 = new RealTimeController(UUID.randomUUID(), "bubble-2", 500); // Half speed

        controller1.start();
        controller2.start();

        Thread.sleep(200); // Wait 200ms

        var time1 = controller1.getSimulationTime();
        var time2 = controller2.getSimulationTime();

        controller1.stop();
        controller2.stop();

        var ratio = (double) time1 / time2;
        assertTrue(ratio >= 1.5 && ratio <= 2.5,
                 String.format("Expected ~2x ratio for tick rates 1000:500, got %.2f", ratio));
    }

    /** A controller whose tick period can be read and whose loop can be run over simulated time. */
    private static final class SteppedController extends RealTimeController {
        SteppedController(String name, int tickRate) {
            super(UUID.randomUUID(), name, tickRate);
        }

        long periodNs() {
            return tickPeriodNs;
        }

        /**
         * Run the tick loop against a clock that reads one second past the start. The loop ticks without waiting
         * while its deadline is behind the clock; the clock leaves the tick thread interrupted, so the first wait
         * ends the loop. No real time passes.
         */
        long ticksInOneSimulatedSecond() throws InterruptedException {
            var reads = new AtomicInteger();
            setClock(new Clock() {
                @Override
                public long currentTimeMillis() {
                    return 0;
                }

                @Override
                public long nanoTime() {
                    if (reads.getAndIncrement() == 0) {
                        return 0;
                    }
                    Thread.currentThread().interrupt();
                    return TimeUnit.SECONDS.toNanos(1);
                }
            });
            start();
            try {
                tickThread.join(10_000);
                assertFalse(tickThread.isAlive(), getName() + " did not reach a wait");
                return getSimulationTime();
            } finally {
                stop();
            }
        }
    }

    /** Wait until the running controller has delivered {@code ticks} more ticks. */
    private static void awaitTicks(RealTimeController controller, int ticks) throws InterruptedException {
        var latch = new CountDownLatch(ticks);
        RealTimeController.TickListener listener = (simTime, lamport) -> latch.countDown();
        controller.addTickListener(listener);
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "controller " + controller.getName() + " stopped ticking");
        } finally {
            controller.removeTickListener(listener);
        }
    }

    /**
     * Test: Lamport clock updates correctly on simulated remote events.
     */
    @Test
    void testLamportClockIntegration() {
        var bubbleId = UUID.randomUUID();
        var controller = new RealTimeController(bubbleId, BUBBLE_NAME);

        controller.start();

        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (controller.getLamportClock() == 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }

        var localClock = controller.getLamportClock();
        assertTrue(localClock > 0, "the controller ticks");

        // Simulate receiving remote event with higher clock
        var remoteClock = localClock + 100;
        var remoteBubbleId = UUID.randomUUID();
        controller.updateLamportClock(remoteClock, remoteBubbleId);

        var updatedClock = controller.getLamportClock();
        controller.stop();

        // Verify clock jumped to max(local, remote) + 1
        assertTrue(updatedClock > remoteClock,
                 String.format("Expected clock > %d, got %d", remoteClock, updatedClock));
    }

    /**
     * Helper: starts a fresh controller and returns the simulation time of each of its first
     * {@link #TICKS_PER_RUN} ticks, as a tick listener received them.
     * <p>
     * The ticks are recorded on the tick thread, so the sequence does not depend on the test thread's
     * timing. The earlier version read the simulation time from the test thread after {@code start()} and
     * polled it, so a tick that fired before the first read shifted the whole sequence by one
     * (Luciferase-fczya; CI saw 5044 against 5043 twice). The latch is a hang guard, not a bound.
     */
    private List<Long> firstTicksOfAFreshController() {
        var bubbleId = UUID.randomUUID();
        var controller = new RealTimeController(bubbleId, BUBBLE_NAME, 100);
        new EnhancedBubble(bubbleId, (byte) 12, 10, controller);

        var ticks = new ArrayList<Long>(TICKS_PER_RUN);
        var done = new CountDownLatch(1);
        controller.addTickListener((simulationTime, lamportClock) -> {
            // Written on the tick thread only, and never after the hundredth entry. The test thread reads
            // after the latch opens, which is what makes the entries visible to it; stop() below is a
            // timed join and is not relied on for that.
            if (ticks.size() < TICKS_PER_RUN) {
                ticks.add(simulationTime);
                if (ticks.size() == TICKS_PER_RUN) {
                    done.countDown();
                }
            }
        });

        controller.start();
        try {
            assertTrue(done.await(60, TimeUnit.SECONDS), "the controller did not fire " + TICKS_PER_RUN + " ticks");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while waiting for ticks");
        } finally {
            controller.stop();
        }
        return ticks;
    }
}
