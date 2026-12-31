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
 * counts while an event of this one waits for it: while that event runs the other controller, and, for a blocked event
 * of the other, while it closes it. A thread that an event started does not count. A blocked event that ends because its
 * controller was closed, or that was interrupted while it was blocked, counts, although other events can run beside it.
 * <p>
 * No does not promise that no event of the controller is waiting for the caller. There are two exceptions, both the
 * running event of a controller that something else started: while an event of this controller closes that controller,
 * and while an event of this controller waits to run it again, in its {@code eventLoop()}. A wait for this controller
 * made there is not refused. Every wait in this module that asks has a bound ({@link EventChain#awaitEnd}), so it gives
 * up at its bound, and both controllers are held until then. Prime-Mover's own waits differ: {@code close()} waits at
 * most five seconds for the running event, and {@code eventLoop()} waits for its turn without a bound.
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
