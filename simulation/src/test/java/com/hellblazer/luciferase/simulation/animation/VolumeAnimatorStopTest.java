/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.primeMover.controllers.SimulationController;
import com.hellblazer.primeMover.runtime.Kairos;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Luciferase-7wzml.190: AnimationFrame.track() must honour a stop flag so the
 * PrimeMover event reschedule chain terminates cleanly.
 *
 * <p>These tests exercise the <em>untransformed</em> bytecode path (direct call,
 * no PrimeMover event dispatch), which is the dangerous case: without the
 * {@code running} guard, the unconditional {@code this.track()} at the end of
 * track() would cause infinite recursion and a StackOverflowError.
 *
 * <p><b>Infinite-loop safety:</b> every test calls track() only when
 * {@code running} is {@code false} (i.e., the stop guard is active). The
 * {@code if (running)} check at the end prevents re-entry, so none of these
 * tests can loop unboundedly. A 60-second @Timeout is added as a belt-and-
 * suspenders safety net.
 *
 * @author hal.hildebrand
 */
class VolumeAnimatorStopTest {

    /** Prime-Mover's eventLoop() restores the controller bound before it, so that one is still bound: unbind it. */
    @AfterEach
    void unbindController() {
        Kairos.setController(null);
    }

    /**
     * When track() is called before start() (running=false by default),
     * it must return immediately without executing the frame body or recursing.
     * frameCount stays 0.
     * <p>
     * This directly tests the fix: the old code had no guard and would have
     * StackOverflowed here.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void trackWithRunningFalseReturnsImmediately() throws Exception {
        var animator = new VolumeAnimator("stop-test");
        var frame = animator.getFrame();
        var controller = dispatcher(45_000_000L);

        // running is false by default — track() must not recurse
        frame.track();
        frame.track();
        frame.track();

        controller.eventLoop();   // runs the posted calls
        assertEquals(0, frame.getFrameCount(),
            "frameCount must be 0: track() must return at the running guard without executing frame body");
    }

    /**
     * After stop() is called, repeated track() invocations are no-ops.
     * frameCount remains 0. This validates the stop() → running=false path.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void stopPreventsFrameBodyExecution() throws Exception {
        var animator = new VolumeAnimator("stop-body-test");
        var frame = animator.getFrame();
        var controller = dispatcher(45_000_000L);

        // Explicitly stop (idempotent on never-started frame)
        setRunning(frame);
        frame.stop();

        frame.track();
        frame.track();
        frame.track();

        controller.eventLoop();   // runs the posted calls
        assertEquals(0, frame.getFrameCount(),
            "frameCount must be 0: stop() must halt track() before any frame body executes");
    }

    /**
     * close() on VolumeAnimator calls frame.stop() so that the stop flag is set.
     * We verify: (a) close() does not throw, (b) frameCount is still 0 (no frames
     * were ever executed — start() was never called), and (c) the stop flag is
     * false after stop().
     *
     * <p>We do NOT call frame.track() after close() in this test because under the
     * PrimeMover @Entity bytecode transformation track() requires a simulation
     * controller bound to the thread; calling it without start() (which binds the
     * controller) throws IllegalState. The key contract — that the stop flag is set
     * by close() — is verified via frameCount remaining 0 and the stop() method
     * being invoked (observable via the public getFrameCount() remaining 0).
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void closeHaltsTrackChain() throws Exception {
        var animator = new VolumeAnimator("close-test");
        var frame = animator.getFrame();
        setRunning(frame);   // as start() leaves it; close() has to clear it

        animator.close();

        var controller = dispatcher(45_000_000L);   // after close(), which unbinds this thread's controller
        frame.track();
        controller.eventLoop();
        assertEquals(0, frame.getFrameCount(), "close() must halt the frames");
    }

    /**
     * The self-call at the end of track() is a Prime Mover event, not a stack call: the frames run one per frame
     * period as the controller dispatches them. Virtual time and a frozen frame clock make the count exact.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void singleFrameSemanticsBoundToEventDispatch() throws Exception {
        try (var animator = new VolumeAnimator("dispatch-test")) {
            animator.setClock(new TestClock(1000L));   // frames take no time, so each sleeps the whole 10 ms period
            var frame = animator.getFrame();
            var controller = dispatcher(45_000_000L);
            setRunning(frame);

            frame.track();
            assertEquals(0, frame.getFrameCount(), "the call posts an event; no frame runs on this stack");

            controller.eventLoop();
            assertEquals(5, frame.getFrameCount(), "frames at 0, 10, 20, 30 and 40 ms");
        }
    }

    /** A virtual time controller bound to this thread, ending at {@code end} nanoseconds. */
    private static SimulationController dispatcher(long end) {
        var controller = new SimulationController();
        controller.setEndTime(end);
        Kairos.setController(controller);
        return controller;
    }

    private static void setRunning(VolumeAnimator.AnimationFrame frame) throws Exception {
        var running = VolumeAnimator.AnimationFrame.class.getDeclaredField("running");
        running.setAccessible(true);
        running.setBoolean(frame, true);
    }
}
