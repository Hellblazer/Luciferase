// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.examples;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.tick.EventChain;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The node's shutdown, run while a tick is being evaluated. */
class TwoNodeExampleShutdownTest {

    @Test
    void shutdownUnderATickThrowsNothingOnItsThread() throws Exception {
        var inTick = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var tickThread = new AtomicReference<Thread>();
        var behavior = new PreyBehavior() {
            @Override
            public void swapVelocityBuffers() {
                tickThread.set(Thread.currentThread());
                inTick.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.swapVelocityBuffers();
            }
        };
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        var handler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> uncaught.add(thrown));
        var controller = new RealTimeController("TwoNodeExampleShutdownTest");
        var closed = new AtomicBoolean();
        var previous = Kairos.queryController();
        try {
            var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 50);
            var entity = new TwoNodeExample.SimulationEntity("Node1", bubble, new ConcurrentHashMap<>(), behavior,
                                                             null, UUID.randomUUID());
            var ticks = new EventChain(controller::getTotalEvents, Clock.system());
            Kairos.setController(controller);
            controller.start();
            entity.simulationTick(ticks);
            assertTrue(inTick.await(60, TimeUnit.SECONDS));

            AutoCloseable channel = () -> closed.set(true);
            TwoNodeExample.shutDownNode("Node1", ticks, controller, channel); // gives up waiting: the tick is held

            assertTrue(closed.get());
            release.countDown();
            assertTrue(tickThread.get().join(Duration.ofSeconds(60)));
            assertEquals(List.of(), uncaught);
        } finally {
            release.countDown();
            controller.stop();
            Kairos.setController(previous);
            Thread.setDefaultUncaughtExceptionHandler(handler);
        }
    }
}
