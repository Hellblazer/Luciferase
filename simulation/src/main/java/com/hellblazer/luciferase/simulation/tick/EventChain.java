// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.common.time.Clock;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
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

    private final LongSupplier evaluated;
    private final Clock       clock;
    private volatile boolean  stopped;
    private volatile boolean  failed;
    private volatile Thread   evaluating;
    private volatile long     endedAt   = -1;   // the events counted when the last one ran; -1 before that

    /**
     * @param evaluated the controller's {@code getTotalEvents()}: an event is counted once, when its evaluation first
     *                  returns, which for one that blocks is when it blocks. One that throws is not counted
     * @param clock     what the waits for the chain are timed by: its {@code nanoTime()} must advance with real time
     */
    public EventChain(LongSupplier evaluated, Clock clock) {
        this.evaluated = Objects.requireNonNull(evaluated, "evaluated");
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
        evaluating = Thread.currentThread();
        return true;
    }

    /** The running event posts no successor. */
    public void end() {
        endedAt = evaluated.getAsLong();
    }

    /** The running event threw: it posts no successor, and the controller will not count it. */
    public void fail() {
        failed = true;
    }

    /** No further event of this chain does any work. */
    public void stop() {
        stopped = true;
    }

    public boolean isStopped() {
        return stopped;
    }

    /**
     * Whether none is queued or running: the last event of the chain has run and the controller has counted it, or an
     * event threw, which the controller does not count, and its thread has ended.
     */
    public boolean hasEnded() {
        if (failed) {
            var thrower = evaluating;
            return thrower != null && !thrower.isAlive();
        }
        var at = endedAt;
        return at >= 0 && evaluated.getAsLong() > at;
    }

    /**
     * Wait for a stopped chain to end, which takes until its next event falls due. An interrupt does not cut the wait
     * short; the caller finds itself interrupted afterwards.
     *
     * @param bound how long to wait at most
     * @return {@link #hasEnded()}: false if the chain has not ended after {@code bound}, or if the caller is one of its
     * own events
     */
    public boolean awaitEnd(Duration bound) {
        var deadline = clock.nanoTime() + bound.toNanos();
        var interrupted = false;
        try {
            while (!hasEnded()) {
                if (evaluating == Thread.currentThread() || clock.nanoTime() - deadline >= 0) {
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
