/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

/**
 * Paces the predator/prey demo's ticks at a playback speed and says what speed was reached (Luciferase-rfxk9).
 * <p>
 * A tick is due every {@code periodNanos}. A tick that runs late is followed at once by the next, so a short stall is made
 * up. When the ticks are more than {@link #MAX_BEHIND_PERIODS} periods late, the whole periods of lateness are given up and
 * counted: the simulation skips no tick, the playback falls behind the wall clock by that much and stays at the pace the
 * machine can hold. The reached speed is measured over windows of {@link #WINDOW_NANOS}.
 * <p>
 * The times are passed in, so the class reads no clock. One thread calls it.
 */
final class TickPacer {

    /** Lateness, in periods, beyond which it is given up and not made up. */
    static final int MAX_BEHIND_PERIODS = 5;

    /** The reached speed is the simulated time of the ticks of a window this long, over the window's wall-clock time. */
    static final long WINDOW_NANOS = 2_000_000_000L;

    /** Below this fraction of the requested speed, the playback is behind. */
    static final double BEHIND_FRACTION = 0.9;

    private final long periodNanos;
    private final long stepNanos;
    private final double speed;

    private boolean started;
    private long due;
    private long periodsGivenUp;
    private long windowStart;
    private long windowTicks;
    private double reachedSpeed = Double.NaN;

    /**
     * @param periodNanos wall-clock time between ticks, above 0
     * @param stepNanos   simulated time of one tick, above 0
     */
    TickPacer(long periodNanos, long stepNanos) {
        if (periodNanos <= 0 || stepNanos <= 0) {
            throw new IllegalArgumentException("period " + periodNanos + " and step " + stepNanos + " must be above 0");
        }
        this.periodNanos = periodNanos;
        this.stepNanos = stepNanos;
        this.speed = (double) stepNanos / periodNanos;
    }

    /**
     * How long to wait at {@code now} before the next tick; 0 when it is due or late. The first call makes the first tick
     * due one period later. Calling it again before the tick has run changes nothing more.
     */
    long waitNanos(long now) {
        if (!started) {
            started = true;
            due = now + periodNanos;
            windowStart = now;
        }
        long late = now - due;
        if (late > MAX_BEHIND_PERIODS * periodNanos) {
            long periods = late / periodNanos;
            periodsGivenUp += periods;
            due += periods * periodNanos;
        }
        return Math.max(0L, due - now);
    }

    /**
     * Records that a tick finished at {@code now}. Returns true when that closed a measurement window, so
     * {@link #reachedSpeed()} has a new value.
     */
    boolean ticked(long now) {
        due += periodNanos;
        windowTicks++;
        long elapsed = now - windowStart;
        if (elapsed < WINDOW_NANOS) {
            return false;
        }
        reachedSpeed = (double) (windowTicks * stepNanos) / elapsed;
        windowStart = now;
        windowTicks = 0;
        return true;
    }

    /** The speed asked for: simulated time per wall-clock time. */
    double speed() { return speed; }

    /** The speed of the last whole window; NaN until one has closed. */
    double reachedSpeed() { return reachedSpeed; }

    /** True when the last window's speed was below {@link #BEHIND_FRACTION} of the speed asked for. */
    boolean behind() { return reachedSpeed < BEHIND_FRACTION * speed; }

    /** Periods of lateness given up so far. Each is one period of wall-clock time the playback fell behind. */
    long periodsGivenUp() { return periodsGivenUp; }
}
