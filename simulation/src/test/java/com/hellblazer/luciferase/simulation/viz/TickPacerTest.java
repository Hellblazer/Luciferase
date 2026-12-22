/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The demo's tick pacing (Luciferase-rfxk9). Times are passed in; nothing here reads a clock. */
class TickPacerTest {

    private static final long MS = 1_000_000L;

    /** Period 10 ms, step 50 ms: speed 5. */
    private static TickPacer pacer() {
        return new TickPacer(10 * MS, 50 * MS);
    }

    @Test
    void theFirstTickIsDueOnePeriodAfterTheFirstCall() {
        var p = pacer();
        assertEquals(5.0, p.speed());
        assertEquals(10 * MS, p.waitNanos(1000 * MS));
        assertEquals(4 * MS, p.waitNanos(1006 * MS), "asking again does not move the due time");
        assertEquals(0, p.waitNanos(1010 * MS));
        assertTrue(Double.isNaN(p.reachedSpeed()));
        assertFalse(p.behind(), "not behind before a window has closed");
    }

    @Test
    void ticksThatKeepUpAreOnePeriodApart() {
        var p = pacer();
        p.waitNanos(0);
        long now = 10 * MS;
        for (int i = 0; i < 50; i++) {
            assertEquals(0, p.waitNanos(now));
            p.ticked(now + 3 * MS);                          // the tick took 3 ms
            assertEquals(7 * MS, p.waitNanos(now + 3 * MS));
            now += 10 * MS;
        }
        assertEquals(0, p.periodsGivenUp());
    }

    @Test
    void aShortStallIsMadeUp() {
        var p = pacer();
        p.waitNanos(0);
        assertEquals(0, p.waitNanos(10 * MS));
        p.ticked(45 * MS);                                   // a 35 ms tick: due at 20, 30 and 40 are all late
        assertEquals(0, p.waitNanos(45 * MS));
        p.ticked(46 * MS);
        assertEquals(0, p.waitNanos(46 * MS));
        p.ticked(47 * MS);
        assertEquals(0, p.waitNanos(47 * MS));
        p.ticked(48 * MS);
        assertEquals(2 * MS, p.waitNanos(48 * MS), "caught up: the next tick is due at 50");
        assertEquals(0, p.periodsGivenUp());
    }

    @Test
    void latenessBeyondTheLimitIsGivenUpInWholePeriods() {
        var p = pacer();
        p.waitNanos(0);
        assertEquals(0, p.waitNanos(10 * MS));
        p.ticked(137 * MS);                                  // due at 20; 117 ms late is over 5 periods
        assertEquals(0, p.waitNanos(137 * MS), "the remainder, 7 ms, is still late, so the tick runs now");
        assertEquals(11, p.periodsGivenUp());
        p.ticked(138 * MS);
        assertEquals(2 * MS, p.waitNanos(138 * MS), "then due at 140: no burst of eleven ticks");

        // Exactly at the limit nothing is given up.
        var q = pacer();
        q.waitNanos(0);
        q.waitNanos(10 * MS);
        q.ticked(70 * MS);                                   // due at 20; 50 ms late is 5 periods, not more
        assertEquals(0, q.waitNanos(70 * MS));
        assertEquals(0, q.periodsGivenUp());
    }

    @Test
    void theReachedSpeedIsSimulatedTimeOverWallTimeOfAWindow() {
        var p = pacer();
        p.waitNanos(0);
        long now = 0;
        boolean closed = false;
        int ticks = 0;
        while (!closed) {                                    // ticks that take 25 ms each: 50 ms of simulation per 25 ms
            now += 25 * MS;
            p.waitNanos(now);
            closed = p.ticked(now);
            ticks++;
        }
        assertEquals(80, ticks, "the window closes at 2 s");
        assertEquals(2.0, p.reachedSpeed(), 1e-9);
        assertTrue(p.behind(), "2 of 5");
        assertTrue(p.periodsGivenUp() > 0);

        // The next window stands alone: ticks on time bring the speed back.
        closed = false;
        while (!closed) {
            now += 10 * MS;
            p.waitNanos(now);
            closed = p.ticked(now);
        }
        assertEquals(5.0, p.reachedSpeed(), 1e-9);
        assertFalse(p.behind());
    }

    @Test
    void behindIsBelowNineTenthsOfTheSpeed() {
        var p = pacer();
        p.waitNanos(0);
        long now = 0;
        boolean closed = false;
        while (!closed) {                                    // 11 ms a tick: 4.55 of 5, above 4.5
            now += 11 * MS;
            p.waitNanos(now);
            closed = p.ticked(now);
        }
        assertEquals(50.0 / 11.0, p.reachedSpeed(), 0.03);
        assertFalse(p.behind());
    }

    @Test
    void aPeriodOrStepThatIsNotPositiveIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new TickPacer(0, 50 * MS));
        assertThrows(IllegalArgumentException.class, () -> new TickPacer(10 * MS, 0));
        assertThrows(IllegalArgumentException.class, () -> new TickPacer(-1, 50 * MS));
    }
}
