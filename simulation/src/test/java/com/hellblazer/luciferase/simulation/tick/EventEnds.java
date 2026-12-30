// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.api.Controller;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lets a test wait for the event a controller is evaluating to be over, and see what failed. Events share threads, so
 * the thread an event runs on says nothing about whether the event has ended.
 */
public final class EventEnds implements EventListener {

    private final CountDownLatch  over     = new CountDownLatch(1);
    private final List<Throwable> failures = new CopyOnWriteArrayList<>();

    /** Listen to the controller from now on: the event it is evaluating is the next to end. */
    public static EventEnds of(Controller controller) {
        var ends = new EventEnds();
        controller.addEventListener(ends);
        return ends;
    }

    @Override
    public void ended(Event event, long time) {
        over.countDown();
    }

    @Override
    public void failed(Event event, Throwable failure, long time) {
        failures.add(failure);
        over.countDown();
    }

    /** Wait until an event has ended or failed. */
    public void await() throws InterruptedException {
        assertTrue(over.await(60, TimeUnit.SECONDS), "no event ran to its end");
    }

    /** What the events that failed threw. */
    public List<Throwable> failures() {
        return failures;
    }
}
