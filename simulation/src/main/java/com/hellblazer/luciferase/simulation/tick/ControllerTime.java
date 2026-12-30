// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.primeMover.controllers.RealTimeController;

import java.util.Objects;

/**
 * Keeps a controller's simulated time up with a wall clock across the stops of a tick that reschedules itself on it.
 * <p>
 * A controller left running stands still in simulated time while it has nothing to do. An event posted then is due at
 * once, and so is each successor until simulated time has caught up: a stop of an hour would be an hour of ticks run
 * back to back. So the first event of a run calls {@link #resume}, which moves the controller's time forward, never
 * back, to where it would stand had the ticks not stopped, and every other event calls {@link #observe}, which learns
 * how far the controller's time is behind the wall clock. The least lag seen is the controller's own, whoever started
 * it, so two owners of one controller can each use one of these.
 * <p>
 * {@link #resume} and {@link #observe} are for the controller's events only.
 */
public final class ControllerTime {

    private final Clock   clock;
    private volatile long behind;   // the least wall nanoTime less simulated time seen
    private volatile boolean seen;

    /**
     * @param clock the wall time the simulated time is held against: its {@code nanoTime()} must advance with real time
     */
    public ControllerTime(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Note where the controller's time stands against the wall clock. */
    public void observe(RealTimeController controller) {
        var lag = clock.nanoTime() - controller.getCurrentTime();
        if (!seen || lag - behind < 0) {
            behind = lag;
            seen = true;
        }
    }

    /** Move the controller's time up over the time it stood still; it is never moved back. */
    public void resume(RealTimeController controller) {
        if (seen) {
            var now = clock.nanoTime() - behind;
            if (now > controller.getCurrentTime()) {
                controller.setCurrentTime(now);
            }
        }
        observe(controller);
    }

    /**
     * How far the controller's simulated time is past the wall clock, in nanoseconds: how long until what was posted at
     * that time falls due. Zero before the first observation.
     */
    public long ahead(RealTimeController controller) {
        return seen ? controller.getCurrentTime() - (clock.nanoTime() - behind) : 0;
    }
}
