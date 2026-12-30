package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.RandomWalkBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for wave-2 remediation beads on SimulationBubble:
 * Luciferase-0frcy.9 (the Kairos controller binding, now scoped to start()) and
 * .10 (physicsTick() stops rescheduling).
 */
class SimulationBubbleRemediationWave2Test {

    // ---- Luciferase-0frcy.9: constructing a bubble used to overwrite the thread's Kairos controller ----

    @Test
    void constructingASimulationBubbleLeavesTheCallersControllerAlone() {
        var before = Kairos.queryController();
        var b1 = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16L);
        var b2 = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16L);

        var sim1 = new SimulationBubble(b1, new RandomWalkBehavior(), 16L, WorldBounds.DEFAULT);
        var sim2 = new SimulationBubble(b2, new RandomWalkBehavior(), 16L, WorldBounds.DEFAULT);
        try {
            assertNotSame(sim1.getController(), sim2.getController(), "each bubble has its own controller");
            assertSame(before, Kairos.queryController(), "and neither binds it to this thread");
        } finally {
            sim1.shutdown();
            sim2.shutdown();
        }
    }

    // ---- Luciferase-0frcy.10: a stopped bubble's tick must not re-queue itself ----

    @Test
    void aTickInFlightWhenTheBubbleStopsSchedulesNoSuccessor() throws Exception {
        var parked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var behavior = new RandomWalkBehavior() {
            @Override
            public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity, EnhancedBubble bubble,
                                            float deltaTime) {
                parked.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.computeVelocity(entityId, position, velocity, bubble, deltaTime);
            }
        };
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16L);
        bubble.addEntity("one", new Point3f(100f, 100f, 100f), EntityType.PREY);
        var interval = 100_000L; // scheduling a successor moves the controller's simulated time on by this much
        var sim = new SimulationBubble(bubble, behavior, interval, WorldBounds.DEFAULT);
        try {
            sim.start();
            assertTrue(parked.await(60, TimeUnit.SECONDS));
            sim.setStopWaitForTesting(Duration.ofMillis(1));
            sim.stop(); // gives up on the held tick, so the controller runs on
            release.countDown();
            await().atMost(Duration.ofSeconds(60)).until(() -> sim.getController().getTotalEvents() == 1);

            assertTrue(sim.getController().getCurrentTime() < TimeUnit.MILLISECONDS.toNanos(interval),
                       "the tick in flight scheduled nothing after it");
        } finally {
            release.countDown();
            sim.shutdown();
        }
    }
}
