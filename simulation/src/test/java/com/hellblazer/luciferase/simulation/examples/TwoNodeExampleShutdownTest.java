// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.examples;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.tick.ControllerThreads;
import com.hellblazer.luciferase.simulation.tick.EventChain;
import com.hellblazer.luciferase.simulation.tick.EventEnds;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The node's shutdown, run while a tick is being evaluated. */
class TwoNodeExampleShutdownTest {

    @Test
    void shutdownUnderATickThrowsNothingOnItsThread() throws Exception {
        var inTick = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var behavior = new PreyBehavior() {
            @Override
            public void swapVelocityBuffers() {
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
            var ticks = new EventChain(controller::getTotalEvents, ControllerThreads.of(controller)::isCurrent,
                                       Clock.system());
            Kairos.setController(controller);
            var ends = EventEnds.of(controller); // of the one tick posted here
            controller.start();
            entity.simulationTick(ticks);
            assertTrue(inTick.await(60, TimeUnit.SECONDS));

            AutoCloseable channel = () -> closed.set(true);
            TwoNodeExample.shutDownNode("Node1", ticks, controller, channel); // gives up waiting: the tick is held

            assertTrue(closed.get());
            release.countDown();
            ends.await();
            assertEquals(List.of(), ends.failures(), "the held tick ran to its end without throwing");
            assertEquals(List.of(), uncaught);
        } finally {
            release.countDown();
            controller.stop();
            Kairos.setController(previous);
            Thread.setDefaultUncaughtExceptionHandler(handler);
        }
    }

    @Test
    void shutdownStopsTheControllerAfterATickThatThrew() throws Exception {
        var behavior = new PreyBehavior() {
            @Override
            public void swapVelocityBuffers() {
                throw new IllegalStateException("the tick fails");
            }
        };
        var controller = new RealTimeController("TwoNodeExampleShutdownTest");
        var previous = Kairos.queryController();
        try {
            var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 50);
            var entity = new TwoNodeExample.SimulationEntity("Node1", bubble, new ConcurrentHashMap<>(), behavior,
                                                             null, UUID.randomUUID());
            var ticks = new EventChain(controller::getTotalEvents, ControllerThreads.of(controller)::isCurrent,
                                       Clock.system());
            Kairos.setController(controller);
            var ends = EventEnds.of(controller);
            controller.start();
            entity.simulationTick(ticks);
            ends.await();
            assertEquals(1, ends.failures().size());

            AutoCloseable channel = () -> {
            };
            TwoNodeExample.shutDownNode("Node1", ticks, controller, channel);

            assertFalse(controller.isRunning(), "the controller was left running: the failed tick never ended");
        } finally {
            controller.stop();
            Kairos.setController(previous);
        }
    }

}
