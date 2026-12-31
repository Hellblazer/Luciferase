// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.common.time.Clock;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * The events of one run of a tick that reschedules itself on a Prime-Mover controller. Each event calls
 * {@link #enter()} first and goes on only if it returns true; before it posts the next event it looks at
 * {@link #isStopped()}, and calls {@link #end()} instead of posting. A stopped run does no more work, whether or not
 * the controller runs on. An owner that must know the event in flight is done holds a lock over the event's work and
 * calls {@link #awaitRelease}: that answers for every run on the controller, not the latest alone.
 * <p>
 * A chain's events must not make blocking calls ({@code Kronos.blockingSleep}, or an entity's event method that is
 * {@code @Blocking} or returns a value). Prime-Mover counts an event that blocks when it first blocks, and not again
 * when it is resumed, so the count that {@link #end()} records after such a call already includes the event, and
 * {@link #hasEnded()} stays false unless the controller counts a further one.
 * <p>
 * Stopping the controller is a separate step. {@code RealTimeController.stop()} does not wait for the event being
 * evaluated, which runs to its end, and it drops the queued events: a chain whose queued event is dropped never reads
 * ended. So an owner stops a controller once {@link #awaitEnd} or {@link #hasEnded()} has returned true, with nothing
 * of the run queued or being evaluated, or while no event is being evaluated and the queued one is not due for a while,
 * as {@code SimulationBubble} does at shutdown with a long tick interval, after which it asks nothing of the run.
 * A controller can be started again, and what was posted to it after its stop is still queued then: stop the chain
 * first, so that such an event finds {@link #isStopped()} and does nothing.
 */
public final class EventChain {

    private final LongSupplier    evaluated;
    private final BooleanSupplier onControllerThread;
    private final Clock           clock;
    private volatile boolean      stopped;
    private volatile boolean      failed;
    private volatile long         endedAt = -1;   // the events counted when the last one ran; -1 before that

    /**
     * @param evaluated          the controller's {@code getTotalEvents()}: an event is counted once, when its evaluation
     *                           first returns or throws, which for one that blocks is when it blocks
     * @param onControllerThread whether the caller is on a thread the controller's events run on, as
     *                           {@link ControllerThreads#isCurrent()} answers. A wait asks once, so the answer must be
     *                           one that nothing changes while the calling thread waits
     * @param clock              what the waits for the chain are timed by: its {@code nanoTime()} must advance with real
     *                           time
     */
    public EventChain(LongSupplier evaluated, BooleanSupplier onControllerThread, Clock clock) {
        this.evaluated = Objects.requireNonNull(evaluated, "evaluated");
        this.onControllerThread = Objects.requireNonNull(onControllerThread, "onControllerThread");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * An event of the chain begins.
     *
     * @return false if the chain has been stopped: the event ends it, and does nothing and posts nothing
     */
    public boolean enter() {
        if (stopped) {
            end();
            return false;
        }
        return true;
    }

    /** The running event posts no successor, whether it goes on to return or to throw. */
    public void end() {
        endedAt = evaluated.getAsLong();
    }

    /** As {@link #end()}, for an event that is about to throw: {@link #hasFailed()} says so from here on. */
    public void fail() {
        failed = true;
        end();
    }

    /** No further event of this chain does any work. */
    public void stop() {
        stopped = true;
    }

    public boolean isStopped() {
        return stopped;
    }

    /** Whether an event of the chain threw, after which none of it is posted. */
    public boolean hasFailed() {
        return failed;
    }

    /**
     * Whether none is queued or running: the last event of the chain has run, to its return or its throw, and the
     * controller has counted it.
     */
    public boolean hasEnded() {
        var at = endedAt;
        return at >= 0 && evaluated.getAsLong() > at;
    }

    /**
     * Wait for a stopped chain to end, which takes until its next event falls due. An interrupt does not cut the wait
     * short; the caller finds itself interrupted afterwards.
     * <p>
     * A caller that is not on one of the controller's threads may hold the controller all the same, as the running event
     * of a controller that is running on its own does while an event of this controller closes that controller or waits
     * in its {@code eventLoop()} ({@link ControllerThreads} has the cases). The wait is made there, and holds both for up
     * to {@code bound}.
     *
     * @param bound how long to wait at most
     * @return {@link #hasEnded()}: false if the chain has not ended after {@code bound}, or, at once, if the caller is
     * on a thread the controller's events run on: the chain cannot go on while such a caller waits
     */
    public boolean awaitEnd(Duration bound) {
        var deadline = clock.nanoTime() + bound.toNanos();
        // Asked once: a caller that runs one of the controller's events goes on running it for as long as it waits here
        if (!hasEnded() && onControllerThread.getAsBoolean()) {
            return false;
        }
        var interrupted = false;
        try {
            while (!hasEnded()) {
                if (clock.nanoTime() - deadline >= 0) {
                    return false;
                }
                LockSupport.parkNanos(100_000);
                interrupted |= Thread.interrupted(); // or the next park would not park
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Wait until no other thread holds {@code lock}, which an owner holds over the work of each event. A caller that
     * holds it is that work, and does not wait for itself. An interrupt does not cut the wait short; the caller finds
     * itself interrupted afterwards.
     *
     * @param lock  the lock over the events' work
     * @param bound how long to wait at most
     * @param clock what the wait is timed by
     * @return true if the lock was seen free; false if the caller holds it, or if it was still held after {@code bound}
     */
    public static boolean awaitRelease(ReentrantLock lock, Duration bound, Clock clock) {
        if (lock.isHeldByCurrentThread()) {
            return false;
        }
        var deadline = clock.nanoTime() + bound.toNanos();
        var interrupted = false;
        try {
            while (true) {
                try {
                    if (lock.tryLock(Math.max(0, deadline - clock.nanoTime()), TimeUnit.NANOSECONDS)) {
                        lock.unlock();
                        return true;
                    }
                    return false;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
