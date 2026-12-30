// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.primeMover.api.Controller;
import com.hellblazer.primeMover.runtime.Kairos;

import java.util.Objects;

/**
 * Knows the threads a controller's events run on. A controller runs one event at a time, so code running on one of those
 * threads (an event, a callback made from one, a listener) holds the controller up: no further event runs until it
 * returns, and a wait there for one never ends.
 * <p>
 * The controller answers this itself ({@link Controller#isCalledFromEvent()}), for every event of it, also one that was
 * running or blocked before this was made, and whatever controller the thread has bound. An event of another controller
 * counts only while an event of this one waits for it. A thread that an event started does not count.
 * <p>
 * Two cases are answered no although the controller is held, both on an event of another controller that runs on a
 * thread of its own: the one running while an event of this controller closes that controller, and the one running
 * while an event of this controller calls that controller's {@code eventLoop()} and waits for its turn.
 */
public final class ControllerThreads {

    private final Controller controller;

    private ControllerThreads(Controller controller) {
        this.controller = Objects.requireNonNull(controller, "controller");
    }

    public static ControllerThreads of(Controller controller) {
        return new ControllerThreads(controller);
    }

    /**
     * Bind the controller to the calling thread and leave it bound, for a user that posts through the binding of the
     * thread that built it.
     */
    public void bind() {
        Kairos.setController(controller);
    }

    /** Whether the calling thread is one the controller's events run on. */
    public boolean isCurrent() {
        return controller.isCalledFromEvent();
    }
}
