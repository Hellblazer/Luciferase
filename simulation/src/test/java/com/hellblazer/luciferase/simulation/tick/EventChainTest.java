// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A chain of events on a real controller, whose events share threads. */
@Timeout(60)
class EventChainTest {

    private RealTimeController controller;
    private EventChain         chain;

    @BeforeEach
    void setUp() {
        controller = new RealTimeController("EventChainTest");
        chain = new EventChain(controller::getTotalEvents, ControllerThreads.of(controller)::isCurrent,
                               Clock.system());
    }

    @AfterEach
    void tearDown() {
        chain.stop();
        controller.stop();
        Kairos.setController(null);
    }

    /** The thread an event failed on goes on to run others: the chain must not wait for it. */
    @Test
    void aChainWhoseEventThrewHasEnded() {
        Kairos.setController(controller);
        new Ticker().failingTick(chain);
        controller.start();

        assertTrue(chain.awaitEnd(Duration.ofSeconds(30)));
        assertTrue(chain.hasEnded());
    }

    /** An event of the controller cannot wait for the chain: the chain's next event runs only once it has returned. */
    @Test
    void anotherEventOfTheControllerDoesNotWaitForTheChain() throws Exception {
        Kairos.setController(controller);
        var ticked = new CountDownLatch(1);
        new Ticker().tickHourly(chain, ticked);
        controller.start();
        assertTrue(ticked.await(60, TimeUnit.SECONDS));

        var ended = new AtomicBoolean(true);
        var answered = new CountDownLatch(1);
        controller.submit(() -> {
            ended.set(chain.awaitEnd(Duration.ofSeconds(60)));
            answered.countDown();
        });

        assertTrue(answered.await(30, TimeUnit.SECONDS), "it did not wait out its bound");
        assertFalse(ended.get());
    }

    /** Whose thread it is does not change while it waits, and finding out may walk its stack: a wait asks once. */
    @Test
    void aWaitAsksOnceWhetherItsThreadIsTheControllers() {
        var counts = new AtomicInteger(); // the event is counted by the fifth time the count is read
        var asked = new AtomicInteger();
        var waiting = new EventChain(() -> counts.incrementAndGet() < 5 ? 0 : 1, () -> {
            asked.incrementAndGet();
            return false;
        }, Clock.system());
        waiting.end();

        assertTrue(waiting.awaitEnd(Duration.ofSeconds(60)));
        assertEquals(1, asked.get());
    }

    @Entity
    public static class Ticker {
        public void failingTick(EventChain run) {
            if (!run.enter()) {
                return;
            }
            try {
                throw new IllegalStateException("the tick fails");
            } catch (IllegalStateException e) {
                run.end();
                throw e;
            }
        }

        public void tickHourly(EventChain run, CountDownLatch ticked) {
            if (!run.enter()) {
                return;
            }
            ticked.countDown();
            Kronos.sleep(TimeUnit.HOURS.toNanos(1));
            this.tickHourly(run, ticked);
        }
    }
}
