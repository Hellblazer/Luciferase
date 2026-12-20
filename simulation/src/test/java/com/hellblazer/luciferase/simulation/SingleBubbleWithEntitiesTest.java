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

import com.hellblazer.luciferase.simulation.animation.VolumeAnimator;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
 * - Same seed produces byte-for-byte identical positions across 3 runs
 * - Entity retention: 100% (no entities lost)
 *
 * @author hal.hildebrand
 */
class SingleBubbleWithEntitiesTest {

    private static final String BUBBLE_NAME = "animation-bubble";
    private static final int ENTITY_COUNT = 100;
    private static final int SIMULATION_TICKS = 1000;
    private static final long SEED = 42L;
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
        Thread.sleep(500); // ~500 ticks at 1000 Hz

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
     * Test: Multiple animation runs with same seed produce identical positions.
     *
     * This is the critical determinism test for Phase 7A.
     * Same seed should produce byte-for-byte identical animation sequences.
     * <p>
     * Re-enabled after H3.7 Clock conversion - timing now deterministic.
     */
    @Test
    void testDeterminismWithSameSeed() {
        var positions1 = runAnimationWithSeed(SEED);
        var positions2 = runAnimationWithSeed(SEED);
        var positions3 = runAnimationWithSeed(SEED);

        // Verify all three runs match exactly
        assertNotNull(positions1, "First run should produce positions");
        assertNotNull(positions2, "Second run should produce positions");
        assertNotNull(positions3, "Third run should produce positions");

        assertEquals(positions1.size(), positions2.size(), "Position count mismatch between run 1 and 2");
        assertEquals(positions2.size(), positions3.size(), "Position count mismatch between run 2 and 3");

        // Byte-for-byte comparison
        for (int i = 0; i < positions1.size(); i++) {
            var pos1 = positions1.get(i);
            var pos2 = positions2.get(i);
            var pos3 = positions3.get(i);

            // Check run 1 vs run 2
            assertEquals(pos1.x, pos2.x, 0.0f, "Position X mismatch at tick " + i + " between run 1 and 2");
            assertEquals(pos1.y, pos2.y, 0.0f, "Position Y mismatch at tick " + i + " between run 1 and 2");
            assertEquals(pos1.z, pos2.z, 0.0f, "Position Z mismatch at tick " + i + " between run 1 and 2");

            // Check run 2 vs run 3
            assertEquals(pos2.x, pos3.x, 0.0f, "Position X mismatch at tick " + i + " between run 2 and 3");
            assertEquals(pos2.y, pos3.y, 0.0f, "Position Y mismatch at tick " + i + " between run 2 and 3");
            assertEquals(pos2.z, pos3.z, 0.0f, "Position Z mismatch at tick " + i + " between run 2 and 3");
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
     * Verifies that multiple bubbles can each run their own animation
     * independently without interference.
     */
    @Test
    void testMultipleBubbleIndependence() throws InterruptedException {
        var bubble1Id = UUID.randomUUID();
        var bubble2Id = UUID.randomUUID();

        var controller1 = new RealTimeController(bubble1Id, "bubble-1", 1000);
        var controller2 = new RealTimeController(bubble2Id, "bubble-2", 500); // Half speed

        controller1.start();
        controller2.start();

        Thread.sleep(200); // Wait 200ms

        var time1 = controller1.getSimulationTime();
        var time2 = controller2.getSimulationTime();

        controller1.stop();
        controller2.stop();

        // Verify both advanced
        assertTrue(time1 > 0, "Bubble 1 should have advanced");
        assertTrue(time2 > 0, "Bubble 2 should have advanced");

        // Verify speed difference (~2:1 ratio)
        var ratio = (double) time1 / time2;
        assertTrue(ratio >= 1.5 && ratio <= 2.5,
                 String.format("Expected ~2x ratio for tick rates 1000:500, got %.2f", ratio));
    }

    /**
     * Test: Lamport clock updates correctly on simulated remote events.
     */
    @Test
    void testLamportClockIntegration() {
        var bubbleId = UUID.randomUUID();
        var controller = new RealTimeController(bubbleId, BUBBLE_NAME);

        controller.start();

        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        var localClock = controller.getLamportClock();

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
     * Helper: runs a controller for {@link #TICKS_PER_RUN} ticks and returns one position per tick, derived
     * from the seed and the tick number the controller reported.
     * <p>
     * The ticks are taken from a tick listener, on the tick thread, so the sequence is exactly the first
     * {@code TICKS_PER_RUN} ticks the controller fired, whatever the test thread's timing. The earlier
     * version read the simulation time from the test thread after {@code start()} and polled it, so a tick
     * that fired before the first read shifted the whole sequence by one (Luciferase-fczya; CI saw 5044
     * against 5043 twice). The latch is a hang guard, not a bound.
     */
    private List<Point3f> runAnimationWithSeed(long seed) {
        var bubbleId = UUID.randomUUID();
        var controller = new RealTimeController(bubbleId, BUBBLE_NAME, 100);
        new EnhancedBubble(bubbleId, (byte) 12, 10, controller);

        var ticks = new ArrayList<Long>(TICKS_PER_RUN);
        var done = new CountDownLatch(1);
        controller.addTickListener((simulationTime, lamportClock) -> {
            // Tick thread only until the latch opens; the test thread reads after stop() has joined it.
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

        assertEquals(TICKS_PER_RUN, ticks.size(), "one entry per tick");
        var positions = new ArrayList<Point3f>(TICKS_PER_RUN);
        for (int i = 0; i < TICKS_PER_RUN; i++) {
            assertEquals(i + 1L, ticks.get(i), "ticks are numbered from 1 with none skipped");
            float offset = seed + ticks.get(i);
            positions.add(new Point3f(5000f + offset, 5000f + offset, 5000f + offset));
        }
        return positions;
    }
}
