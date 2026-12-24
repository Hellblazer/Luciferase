// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.primeMover.controllers.RealTimeController;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ControllerTime} against a controller that is never started, on a clock the test moves.
 */
class ControllerTimeTest {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private final TestClock          clock      = new TestClock(10_000L);
    private final RealTimeController controller = new RealTimeController("controller-time");
    private final ControllerTime     time       = new ControllerTime(clock);

    @Test
    void resumeMovesControllerTimeOverTheTimeStoodStill() {
        controller.setCurrentTime(SECOND);
        time.observe(controller);

        clock.advance(3_600_000);
        time.resume(controller);

        assertEquals(SECOND + 3600 * SECOND, controller.getCurrentTime());
    }

    @Test
    void resumeNeverMovesControllerTimeBack() {
        controller.setCurrentTime(SECOND);
        time.observe(controller);

        clock.setTime(9_000L); // the clock given steps back a second
        time.resume(controller);

        assertEquals(SECOND, controller.getCurrentTime());
    }

    @Test
    void beforeAnyObservationResumeLeavesTheTimeAlone() {
        controller.setCurrentTime(SECOND);

        assertEquals(0L, time.ahead(controller));
        time.resume(controller);

        assertEquals(SECOND, controller.getCurrentTime());
    }

    /** An event evaluated late says nothing about where the controller's time stands: the promptest one does. */
    @Test
    void aLateEventDoesNotHoldBackTheNextResume() {
        controller.setCurrentTime(SECOND);
        time.observe(controller);
        clock.advance(5_000); // the next event, due 16 ms later, is evaluated 5 s late
        controller.setCurrentTime(SECOND + TimeUnit.MILLISECONDS.toNanos(16));
        time.observe(controller);

        time.resume(controller);

        assertEquals(6 * SECOND, controller.getCurrentTime());
    }

    @Test
    void aheadIsHowFarTheControllerIsPastTheClock() {
        controller.setCurrentTime(SECOND);
        time.observe(controller);

        controller.setCurrentTime(6 * SECOND);
        assertEquals(5 * SECOND, time.ahead(controller));

        clock.advance(2_000);
        assertEquals(3 * SECOND, time.ahead(controller));
    }
}
