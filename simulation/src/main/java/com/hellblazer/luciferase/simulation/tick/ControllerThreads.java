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
 * A thread is known once an event has started on it. An event that was running or blocked when the listener was added
 * started unseen: its thread is taken for the controller's while it has the controller bound and is one of Prime-Mover's
 * event loop, which is asked at each call. Two cases get the wrong answer. Such an event that has bound another
 * controller is not known. An event of another controller, on a thread no event of this one has started on, is taken
 * for this one's while it has this one bound. Prime-Mover answers the question itself only to a subclass of the
 * controller ({@code isCalledFromEvent()}), which a controller handed in by a caller is not.
 */
public final class ControllerThreads implements EventListener {

    /** The class whose frames are under every event. Internal to Prime-Mover: a test fails if it is renamed. */
    private static final String EVENT_LOOP = "com.hellblazer.primeMover.runtime.EventLoop";

    private final Controller           controller;
    private final ThreadLocal<Boolean> ranAnEvent = new ThreadLocal<>();

    private ControllerThreads(Controller controller) {
        this.controller = controller;
    }

    /** Listen to the controller from now on. */
    public static ControllerThreads of(Controller controller) {
        var threads = new ControllerThreads(controller);
        controller.addEventListener(threads);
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
        // Not remembered: an event of another controller may have this one bound for a while only
        return ranAnEvent.get() != null || Kairos.queryController() == controller && onAnEventLoop();
    }
}
