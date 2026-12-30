// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.api.Controller;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;

/**
 * Knows the threads a controller's events run on. A controller runs one event at a time, so code running on one of those
 * threads (an event, a callback made from one, a listener) holds the controller up: no further event runs until it
 * returns, and a wait there for one never ends.
 * <p>
 * A thread is known once an event has started on it, so the listener is added before the controller is started.
 */
public final class ControllerThreads implements EventListener {

    private final ThreadLocal<Boolean> ranAnEvent = new ThreadLocal<>();

    private ControllerThreads() {
    }

    /** Listen to the controller from now on. */
    public static ControllerThreads of(Controller controller) {
        var threads = new ControllerThreads();
        controller.addEventListener(threads);
        return threads;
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
