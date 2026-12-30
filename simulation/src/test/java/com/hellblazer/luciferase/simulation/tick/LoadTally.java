// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What happened to the events of one controller, for the load tests. */
public final class LoadTally implements EventListener {

    /** The failure the load throws on purpose. */
    public static final class Injected extends RuntimeException {
        public Injected() {
            super("injected", null, false, false);
        }
    }

    public final AtomicLong posted    = new AtomicLong();
    public final AtomicLong started   = new AtomicLong();
    public final AtomicLong ended     = new AtomicLong();
    public final AtomicLong failed    = new AtomicLong();
    public final AtomicLong cancelled = new AtomicLong();
    public final AtomicLong running   = new AtomicLong();
    public final AtomicLong overlaps  = new AtomicLong(); // an event began while another was running
    public final Set<Event>      blocked    = ConcurrentHashMap.newKeySet();
    public final List<Throwable> unexpected = new CopyOnWriteArrayList<>();

    private void enter() {
        if (running.incrementAndGet() != 1) {
            overlaps.incrementAndGet();
        }
    }

    private void leave(Event event) {
        if (!blocked.remove(event)) {
            running.decrementAndGet();
        }
    }

    @Override
    public void posted(Event event, long time) {
        posted.incrementAndGet();
    }

    @Override
    public void started(Event event, long time) {
        started.incrementAndGet();
        enter();
    }

    @Override
    public void blocked(Event event, Event on, long time) {
        running.decrementAndGet();
        blocked.add(event);
    }

    @Override
    public void resumed(Event event, long time) {
        blocked.remove(event);
        enter();
    }

    @Override
    public void ended(Event event, long time) {
        leave(event);
        ended.incrementAndGet();
    }

    @Override
    public void failed(Event event, Throwable failure, long time) {
        leave(event);
        failed.incrementAndGet();
        if (!(failure instanceof Injected) && !failure.getClass().getSimpleName().equals("SimulationEnd")) {
            unexpected.add(failure);
        }
    }

    @Override
    public void cancelled(Event event, long time) {
        cancelled.incrementAndGet();
    }

    /**
     * After a stop: wait for the event in flight, if any, to be over, then check that no other starts and that the
     * controller's count of events agrees with what was seen to start.
     *
     * @param totalEvents the controller's {@code getTotalEvents()}
     */
    public void assertQuiet(java.util.function.LongSupplier totalEvents) {
        await(() -> running.get() == 0 && totalEvents.getAsLong() == started.get(),
              () -> "running=" + running + " started=" + started + " counted=" + totalEvents.getAsLong());
        assertEquals(0, overlaps.get(), "two events of the controller ran at once");
        assertEquals(List.of(), unexpected);
    }

    /** Wait for another thread, with a hang guard of 60 s. */
    public static void await(BooleanSupplier condition, java.util.function.Supplier<String> state) {
        var deadline = System.nanoTime() + 60_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, () -> "stuck for 60 s: " + state.get());
            Thread.onSpinWait();
        }
    }
}
