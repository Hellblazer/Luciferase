/**
 * Copyright (C) 2008 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Prime Mover Event Driven Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.animation;

import com.hellblazer.luciferase.simulation.animation.*;

import com.hellblazer.luciferase.simulation.spatial.*;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.tick.ControllerThreads;
import com.hellblazer.luciferase.simulation.tick.EventChain;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.annotations.NonEvent;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * An event controller for a volume of space.
 * <p>
 * Uses Lucien's Tetree (tetrahedral) spatial index for entity tracking instead of Sentry's
 * MutableGrid (Delaunay tetrahedralization). This provides O(log n) position
 * updates instead of O(n log n) per-frame rebuilds.
 * <p>
 * <b>Lifecycle:</b> VolumeAnimator owns a {@link RealTimeController} and must be closed
 * when no longer needed to stop the controller's scheduling thread. Use try-with-resources
 * or call {@link #close()} explicitly.
 * <p>
 * <b>Kairos thread-local scope:</b> {@code Kairos.setController} binds a controller to the
 * calling thread. The constructor binds this animator's controller to the constructing thread.
 * {@link #start()} binds it only while it posts the first frame and then puts the caller's binding
 * back, so the frames run on this animator's controller whatever the thread is bound to, and several
 * animators can be made and started on one thread. {@link #close()} clears the calling thread's
 * binding if it is to this animator's controller. It leaves a binding to another controller alone,
 * and the binding of a thread the controller's events run on, which the event loop sets and the
 * running event posts through. Call {@code close()} on the constructing thread: from another thread
 * the controller is still stopped, but the constructing thread stays bound to it until that thread
 * ends. A WARN log says so.
 *
 * @author hal.hildebrand
 */
public class VolumeAnimator implements AutoCloseable {
    private static final Logger log         = LoggerFactory.getLogger(VolumeAnimator.class);
    private static final byte   LEVEL       = 12; // Spatial resolution level
    private static final float  WORLD_SCALE = 32200f; // Scale for normalizing world coords to [0,1]

    private volatile Clock   clock         = Clock.system();
    private volatile boolean closed; // close() was called: the controller is not started again
    /** The constructing thread, which the constructor leaves bound to the controller. */
    private final Thread     bindingThread = Thread.currentThread();
    /** The frames of the last start(); null before it. */
    private volatile EventChain chain;
    private final List<EventChain> unended = new ArrayList<>(); // runs with a frame maybe queued; guarded by this
    private final Clock wallClock = Clock.system(); // for waits on other threads, which setClock() must not stop
    private static final Duration STOP_WAIT = Duration.ofSeconds(2);
    private volatile Duration stopWait = STOP_WAIT;
    private volatile Runnable idleStart = () -> {
    };

    private final Tetree<LongEntityID, Void> index;
    private final RealTimeController         controller;
    private final ControllerThreads          controllerThreads;
    private final AnimationFrame             frame = new AnimationFrame(100);

    /**
     * Set the clock source for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
        // Re-seed the frame's delay baseline off the injected clock. The AnimationFrame field initializer ran
        // during construction (before any setClock call), seeding lastActive from Clock.system().nanoTime();
        // leaving it would poison the first cumulativeDelay with a wall-clock baseline subtracted from an
        // injected-clock reading (Luciferase-9niuo).
        frame.lastActive = clock.nanoTime();
    }

    /** Package-private seam: how long {@link #close()} waits for the frames of each run. */
    void setStopWaitForTesting(Duration wait) {
        stopWait = wait;
    }

    /**
     * Create VolumeAnimator.
     *
     * @param name Controller name
     */
    public VolumeAnimator(String name) {
        this.controller = new RealTimeController(name);
        this.controllerThreads = ControllerThreads.of(controller);
        this.index = new Tetree<>(new SequentialLongIDGenerator(), 16, (byte) 21);
        controllerThreads.bind();
    }

    /**
     * @deprecated Use {@link #VolumeAnimator(String)} instead.
     *             The Tet cell and Random parameters are no longer needed.
     */
    @Deprecated(forRemoval = true)
    public VolumeAnimator(String name, Object cell, Object entropy) {
        this(name);
    }

    @NonEvent
    public AnimationFrame getFrame() {
        return frame;
    }

    /**
     * Start the frame loop and the controller. Does nothing if it is running. Each start begins a chain of frames of
     * its own: a frame left queued by an earlier {@link AnimationFrame#stop()} does nothing when it falls due. A frame
     * that threw posts no next one, so a start() after it begins a new chain.
     *
     * @throws IllegalStateException after {@link #close()}, which is final: it may leave a thread that stops the
     *                               controller later, and a controller started again after a stop begins its clock at
     *                               zero
     */
    public synchronized void start() {
        if (closed) {
            throw new IllegalStateException("VolumeAnimator has been closed");
        }
        if (frame.running) {
            if (!chain.hasFailed()) {
                return;
            }
            log.warn("A frame of the last start() threw: starting a new chain");
        }
        idleStart.run();
        var run = new EventChain(controller::getTotalEvents, controllerThreads::isCurrent, wallClock);
        unended.removeIf(EventChain::hasEnded);
        unended.add(run);
        chain = run;
        frame.running = true;
        // The frame is an event posted to the controller the calling thread is bound to, which may be another's
        var previous = Kairos.queryController();
        Kairos.setController(controller);
        try {
            frame.track(run);
        } finally {
            Kairos.setController(previous);
        }
        controller.start();
    }

    /** Package-private seam: run by a start() that has found the animator idle, before it begins the frames. */
    @NonEvent
    void onIdleStartForTesting(Runnable hook) {
        idleStart = hook;
    }

    /**
     * Stop the RealTimeController scheduling thread and clear the calling thread's
     * Kairos controller binding, if it is to this animator's controller.
     * <p>
     * The controller is stopped once no frame is queued on it or being evaluated: its {@code stop()} does not wait for
     * the event being evaluated, and drops a queued frame, whose run would then never end ({@link EventChain}). This
     * waits up to two seconds per pending run for that, and not at all on a thread the controller's events run on, from
     * one of its events or a listener callback made there; after that, a thread of its own stops the controller when
     * the frames have ended. Events of the caller's own on this controller are not waited for. The binding the
     * constructor leaves does not make an event of another controller one of this controller's: close() made in an
     * event that built the animator waits for the frames and takes that binding off. An event of another controller can
     * hold this one without being on such a thread ({@link ControllerThreads} has the cases), and waits as any other
     * caller does, for up to the two seconds per run.
     * <p>
     * The Kairos controller binding is thread-local: call this on the thread that constructed the
     * animator. From another thread the controller is still stopped, but the constructing thread's
     * binding stays until it ends, and a WARN log says so. An event of the controller may call
     * this: the binding it runs under is left to it.
     * <p>
     * Safe to call multiple times; {@code controller.stop()} is idempotent.
     * Does not affect other threads' Kairos bindings.
     */
    @Override
    @NonEvent
    public void close() {
        List<EventChain> runs;
        synchronized (this) {
            closed = true;
            frame.stop();
            runs = List.copyOf(unended);
        }
        stopController(runs);
        var bt = bindingThread;
        if (bt != Thread.currentThread()) {
            log.warn("VolumeAnimator.close() called from thread '{}' but Kairos was bound on thread '{}'; "
                     + "the Kairos binding on the original thread cannot be cleared from here.",
                     Thread.currentThread().getName(), bt.getName());
        }
        // Events share the controller's threads, so the binding is told apart by the controller, not by the thread
        if (!controllerThreads.isCurrent() && Kairos.queryController() == controller) {
            Kairos.setController(null);
        }
    }

    private void stopController(List<EventChain> runs) {
        var ended = true;
        for (var run : runs) {
            ended &= run.awaitEnd(stopWait);
        }
        if (ended) {
            controller.stop();
            return;
        }
        Thread.ofVirtual().name("VolumeAnimator-stop").start(() -> {
            while (!runs.stream().allMatch(EventChain::hasEnded)) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            controller.stop();
        });
    }

    /**
     * Track a point in the spatial index.
     *
     * @param p the position to track
     * @return a Cursor for the tracked entity, or null if tracking failed
     */
    public Cursor track(Point3f p) {
        // Normalize position to [0,1] range for tetree
        var normalized = normalizePosition(p);
        if (!isValidPosition(normalized)) {
            return null;
        }

        var entityId = index.insert(normalized, LEVEL, null);

        // Pass WORLD_SCALE so cursor can properly normalize deltas in moveBy/moveTo
        return new SpatialCursor<TetreeKey<?>, LongEntityID, Void>(index, entityId, LEVEL, 10, Float.MAX_VALUE, WORLD_SCALE);
    }

    /**
     * Normalize position to tetree coordinate space [0,1].
     */
    private Point3f normalizePosition(Point3f p) {
        return new Point3f(p.x / WORLD_SCALE, p.y / WORLD_SCALE, p.z / WORLD_SCALE);
    }

    private boolean isValidPosition(Point3f p) {
        return p.x >= 0 && p.x <= 1 && p.y >= 0 && p.y <= 1 && p.z >= 0 && p.z <= 1;
    }

    /**
     * Compute the per-frame sleep duration, clamped to be non-negative
     * (Luciferase-0frcy.74). When the frame's work plus event overhead exceeds
     * the frame budget, {@code frameRateNs - duration - eventOverhead} is
     * negative; {@code Kronos.sleep} refuses a negative duration with an
     * {@link IllegalArgumentException}. Mirrors the
     * {@code if (sleepNs > 0)} guard in RealTimeController.tickLoop().
     * Visible-for-testing (public because the @Entity PrimeMover transformation
     * prevents package-private access from cross-package tests).
     */
    public static long frameSleepNs(long frameRateNs, long duration, long eventOverhead) {
        return Math.max(0, frameRateNs - duration - eventOverhead);
    }

    @Entity
    public class AnimationFrame {
        private final long    frameRateNs;
        private       long    frameCount          = 0;
        private       long    cumulativeDurations = 0;
        private       long    cumulativeDelay     = 0;
        private       long    lastActive          = clock.nanoTime();
        private       long    eventOverhead       = 0;
        /**
         * Guard that allows track() to terminate.
         * Set true on first entry; stop() sets it false, which causes the
         * next scheduled invocation to return immediately rather than
         * re-scheduling itself. Under PrimeMover @Entity semantics, the
         * self-call at the end of track() is an event reschedule, NOT a
         * real stack call — the guard ensures that chain terminates when
         * stop() is called.
         */
        private volatile boolean running = false;

        public AnimationFrame(int frameRate) {
            this.frameRateNs = (TimeUnit.NANOSECONDS.convert(1, TimeUnit.SECONDS) / frameRate);
        }

        /**
         * Stop the animation loop. The next scheduled track() invocation will
         * return immediately without rescheduling itself. Safe to call from any
         * thread; volatile write is visible to the event thread.
         */
        @NonEvent
        public void stop() {
            running = false;
            var run = chain;
            if (run != null) {
                run.stop();
            }
        }

        @NonEvent
        public long getCumulativeDelay() {
            return cumulativeDelay;
        }

        @NonEvent
        public long getCumulativeDurations() {
            return cumulativeDurations;
        }

        @NonEvent
        public long getFrameCount() {
            return frameCount;
        }

        /**
         * Per-frame animation tick.
         * <p>
         * Under PrimeMover {@code @Entity} bytecode transformation the self-call at the
         * end of this method becomes an event reschedule, NOT literal recursion. The
         * {@code running} guard is checked first so that calling {@link #stop()} halts
         * the reschedule chain cleanly: the next dispatched invocation returns early.
         * <p>
         * {@code lastActive} and {@code eventOverhead} are updated <em>before</em> the
         * reschedule so they are captured under both interpretations (literal and event).
         */
        public void track() {
            this.track(chain);
        }

        /**
         * One frame of the chain {@code run}, which posts the next. A frame of a chain that is stopped, or that a later
         * {@link VolumeAnimator#start()} has replaced, does nothing and posts nothing.
         *
         * @param run the chain the frame belongs to; null when {@link #track()} is called with no start() before it
         */
        public void track(EventChain run) {
            if (run != null && !run.enter()) {
                return;
            }
            if (!running || run != chain) { // termination guard: stop() was called, or a later start() took over
                end(run);
                return;
            }
            try {
                long duration = recordFrameTiming();
                Kronos.sleep(VolumeAnimator.frameSleepNs(frameRateNs, duration, eventOverhead));
            } catch (RuntimeException | Error e) {
                if (run != null) {
                    run.fail();
                }
                throw e;
            }
            if (running && run == chain) {
                this.track(run); // reschedule next frame (PrimeMover event, not real recursion)
            } else {
                end(run);
            }
        }

        @NonEvent
        private void end(EventChain run) {
            if (run != null) {
                run.end();
            }
        }

        /**
         * Per-frame timing accounting (frameCount, cumulativeDelay, cumulativeDurations, lastActive,
         * eventOverhead), returning this frame's compute duration for the sleep calculation.
         * <p>
         * Extracted from {@link #track()} as a {@link NonEvent @NonEvent} unit so the delay/duration
         * bookkeeping can be exercised deterministically in tests WITHOUT the self-rescheduling {@code track()}
         * loop (which infinite-recurses under untransformed bytecode). All time reads go through the injected
         * {@code clock} (Luciferase-9niuo).
         */
        @NonEvent
        long recordFrameTiming() {
            frameCount++;
            long start = clock.nanoTime();
            cumulativeDelay += start - lastActive;
            // No rebuild needed — SpatialIndex updates are incremental.
            var now = clock.nanoTime();
            var duration = now - start;
            cumulativeDurations += duration;
            // Update accounting BEFORE rescheduling so post-call statements
            // are not dead under literal-recursion semantics.
            lastActive = clock.nanoTime();
            eventOverhead = (lastActive - now) / 2;
            return duration;
        }
    }
}
