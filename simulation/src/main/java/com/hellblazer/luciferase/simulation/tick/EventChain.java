// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.common.time.Clock;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * The events of one run of a tick that reschedules itself on a Prime-Mover controller. Each event calls
 * {@link #enter()} first and goes on only if it returns true; before it posts the next event it looks at
 * {@link #isStopped()}, and calls {@link #end()} instead of posting. A stopped run does no more work, whether or not
 * the controller runs on, and its owner can wait for the event in flight ({@link #awaitIdle}).
 * <p>
 * Stopping the controller is a separate step with two hazards in Prime-Mover 1.0.6. A controller stopped while it
 * evaluates an event drops the event's future, and the evaluating thread then throws a
 * {@code NullPointerException} ({@code Devi.java:678}) on a thread of Prime-Mover's own, where no caller can catch it.
 * A controller started again right after a stop can keep its old event thread, which loses the first event it takes.
 * So an owner stops a controller only when {@link #awaitEnd} or {@link #hasEnded()} has returned true, with nothing of
 * the run queued or being evaluated, and does not start that controller again.
 */
public final class EventChain {

    private final IntSupplier evaluated;
    private volatile boolean  stopped;
    private volatile boolean  failed;
    private volatile Thread   evaluating;
    private volatile int      enteredAt = -1;   // events the controller had finished when the latest event began
    private volatile int      endedAt   = -1;   // the same, for the event that posts no successor

    /**
     * @param evaluated the number of events the controller has finished evaluating
     */
    public EventChain(IntSupplier evaluated) {
        this.evaluated = Objects.requireNonNull(evaluated, "evaluated");
    }

    /**
     * An event of the chain begins.
     *
     * @return false if the chain has been stopped: the event ends it, and does nothing and posts nothing
     */
    public boolean enter() {
        enteredAt = evaluated.getAsInt(); // written before stopped is read: a stopper writes and reads the other way round
        if (stopped) {
            end();
            return false;
        }
        evaluating = Thread.currentThread();
        return true;
    }

    /** The running event posts no successor. */
    public void end() {
        endedAt = evaluated.getAsInt();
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

    /** Whether an event of the chain is being evaluated. */
    public boolean isBusy() {
        var at = enteredAt;
        return !failed && at >= 0 && evaluated.getAsInt() <= at;
    }

    /** Whether the last event of the chain has run and the controller has counted it: none is queued or running. */
    public boolean hasEnded() {
        var at = endedAt;
        return at >= 0 && evaluated.getAsInt() > at;
    }

    /**
     * Wait for the event in flight, if there is one.
     *
     * @param bound how long to wait at most
     * @return false if it is still being evaluated after {@code bound}, if the caller is that event (which cannot wait
     * for itself), or if the caller is interrupted
     */
    public boolean awaitIdle(Duration bound) {
        return await(() -> !isBusy(), bound);
    }

    /**
     * Wait for a stopped chain to end, which takes until its next event falls due.
     *
     * @param bound how long to wait at most
     * @return {@link #hasEnded()}: false if the chain has not ended after {@code bound}, if the caller is one of its
     * own events, if an event of it threw, or if the caller is interrupted
     */
    public boolean awaitEnd(Duration bound) {
        return await(this::hasEnded, bound);
    }

    private boolean await(BooleanSupplier done, Duration bound) {
        var clock = Clock.system();
        var deadline = clock.nanoTime() + bound.toNanos();
        while (!done.getAsBoolean()) {
            if (failed || evaluating == Thread.currentThread() || Thread.currentThread().isInterrupted()
                || clock.nanoTime() - deadline >= 0) {
                return false;
            }
            LockSupport.parkNanos(100_000);
        }
        return true;
    }
}
