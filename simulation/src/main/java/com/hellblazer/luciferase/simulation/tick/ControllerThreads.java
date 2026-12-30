// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.api.Controller;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.runtime.Kairos;

/**
 * Knows the threads a controller's events run on. A controller runs one event at a time, so code running on one of those
 * threads (an event, a callback made from one, a listener) holds the controller up: no further event runs until it
 * returns, and a wait there for one never ends.
 * <p>
 * A thread is known once an event has started on it. An event already running when the listener is added started
 * unseen, which happens when an event of a running controller builds its user: {@link #of} knows that one by its thread
 * having the controller bound and being one of Prime-Mover's event loop. Prime-Mover answers the question itself only to
 * a subclass of the controller ({@code isCalledFromEvent()}), which a controller handed in by a caller is not.
 */
public final class ControllerThreads implements EventListener {

    /** The class whose frames are under every event. Internal to Prime-Mover: a test fails if it is renamed. */
    private static final String EVENT_LOOP = "com.hellblazer.primeMover.runtime.EventLoop";

    private final ThreadLocal<Boolean> ranAnEvent = new ThreadLocal<>();

    private ControllerThreads() {
    }

    /** Listen to the controller from now on, knowing the calling thread if an event of the controller is calling. */
    public static ControllerThreads of(Controller controller) {
        var threads = new ControllerThreads();
        controller.addEventListener(threads);
        // Every event loop thread has its own controller bound; another controller's event would have to bind this one
        if (Kairos.queryController() == controller && onAnEventLoop()) {
            threads.ranAnEvent.set(Boolean.TRUE);
        }
        return threads;
    }

    private static boolean onAnEventLoop() {
        return StackWalker.getInstance()
                          .walk(frames -> frames.anyMatch(frame -> EVENT_LOOP.equals(frame.getClassName())));
    }

    @Override
    public void started(Event event, long time) {
        ranAnEvent.set(Boolean.TRUE);
    }

    /** Whether the calling thread is one the controller's events run on. */
    public boolean isCurrent() {
        return ranAnEvent.get() != null;
    }
}
