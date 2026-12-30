// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.api.Controller;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.runtime.Kairos;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Knows the threads a controller's events run on. A controller runs one event at a time, so code running on one of those
 * threads (an event, a callback made from one, a listener) holds the controller up: no further event runs until it
 * returns, and a wait there for one never ends.
 * <p>
 * A thread is known once an event has started on it. An event that was running or blocked when the listener was added
 * started unseen: its thread is taken for the controller's while it has the controller bound and is one of Prime-Mover's
 * event loop, which is asked at each call. A user that leaves the controller bound to the thread that builds it binds
 * it with {@link #bind()}, so that an event of another controller is not thereby taken for one of this one's.
 * <p>
 * Some events that no start was heard for get the wrong answer. An event of this controller is not known if it does
 * not have this controller bound at the call, or did not when it called {@code bind()}: what it waits for from the
 * controller cannot come, and it holds the controller until the wait gives up. What {@code bind()} noted then stays on
 * the thread until a listening instance hears an event of this controller start there; if none was listening when the
 * next one started, a later event on that thread whose start no instance heard is not known either. An event of
 * another controller that has bound this one itself is taken for one of this one's while it has it bound, unless
 * {@code bind()} has noted this one on its thread. Prime-Mover answers the question itself only to a subclass of the
 * controller ({@code isCalledFromEvent()}), which a controller handed in by a caller is not.
 */
public final class ControllerThreads implements EventListener {

    /** The class whose frames are under every event. Internal to Prime-Mover: a test fails if it is renamed. */
    private static final String EVENT_LOOP = "com.hellblazer.primeMover.runtime.EventLoop";

    /**
     * The controllers {@link #bind()} has bound to this thread from an event of another controller, each until a
     * listening instance hears one of its own events start here. Shared by all instances: a second user of a
     * controller, built by that same event, finds the controller bound already.
     */
    private static final ThreadLocal<Set<Controller>> BOUND_IN_OTHERS_EVENTS = new ThreadLocal<>();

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

    /**
     * Bind the controller to the calling thread and leave it bound, for a user that posts through the binding of the
     * thread that built it. An event of another controller that does this is not taken for one of this one's.
     */
    public void bind() {
        if (Kairos.queryController() != controller && onAnEventLoop()) {
            var others = BOUND_IN_OTHERS_EVENTS.get();
            if (others == null) {
                others = Collections.newSetFromMap(new WeakHashMap<>());
                BOUND_IN_OTHERS_EVENTS.set(others);
            }
            others.add(controller);
        }
        Kairos.setController(controller);
    }

    private static boolean onAnEventLoop() {
        return StackWalker.getInstance()
                          .walk(frames -> frames.anyMatch(frame -> EVENT_LOOP.equals(frame.getClassName())));
    }

    @Override
    public void started(Event event, long time) {
        ranAnEvent.set(Boolean.TRUE);
        var others = BOUND_IN_OTHERS_EVENTS.get();
        if (others != null) {
            others.remove(controller); // this thread is the controller's: what bind() noted here no longer holds
        }
    }

    /** Whether the calling thread is one the controller's events run on. */
    public boolean isCurrent() {
        if (ranAnEvent.get() != null) {
            return true;
        }
        // Not remembered: an event of another controller may have this one bound for a while only
        if (Kairos.queryController() != controller) {
            return false;
        }
        var others = BOUND_IN_OTHERS_EVENTS.get();
        return (others == null || !others.contains(controller)) && onAnEventLoop();
    }
}
