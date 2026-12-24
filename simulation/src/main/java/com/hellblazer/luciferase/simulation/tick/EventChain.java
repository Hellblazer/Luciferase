// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.common.time.Clock;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * The events of one run of a tick that reschedules itself on a Prime-Mover controller. Each event calls
 * {@link #enter()} first and goes on only if it returns true; before it posts the next event it looks at
 * {@link #isStopped()}, and calls {@link #end()} instead of posting. A stopped run does no more work, whether or not
 * the controller runs on. An owner that must know the event in flight is done holds a lock over the event's work and
 * calls {@link #awaitRelease}: that answers for every run on the controller, not the latest alone.
 * <p>
 * Stopping the controller is a separate step with hazards in Prime-Mover 1.0.6. A controller stopped while it
 * evaluates an event drops the event's future, and the evaluating thread then throws a
 * {@code NullPointerException} ({@code Devi.java:678}) on a thread of Prime-Mover's own, where no caller can catch it.
 * And a controller must not be started again after a stop: {@code stop()} interrupts the animator without joining it;
 * the loop checks only {@code running}, so a quick {@code start()} keeps the old thread; its next {@code evaluate()}
 * fails {@code acquire()} on the interrupt flag, drops the event, counts it, and releases a permit it never took.
 * {@code Devi.evaluate()} releases its {@code serializer} in a {@code finally} that runs whether or not the acquire
 * succeeded, so the controller then holds two permits where it had one, and two events can run at once.
 * So an owner stops a controller only where the stop cannot catch an event: once {@link #awaitEnd} or
 * {@link #hasEnded()} has returned true, with nothing of the run queued or being evaluated, or while no event is being
 * evaluated and the queued one is not due for a while, as {@code SimulationBubble} does with a long tick interval. It
 * does not start that controller again.
 */
public final class EventChain {

    private final IntSupplier evaluated;
    private final Clock       clock;
    private volatile boolean  stopped;
    private volatile boolean  failed;
    private volatile Thread   evaluating;
    private volatile int      endedAt   = -1;   // the events evaluated when the last one ran; -1 before that

    /**
     * @param evaluated the number of events the controller has finished evaluating
     * @param clock     what the waits for the chain are timed by: its {@code nanoTime()} must advance with real time
     */
    public EventChain(IntSupplier evaluated, Clock clock) {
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

    /** Whether an event of the chain threw, after which none of it is posted. */
    public boolean hasFailed() {
        return failed;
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
        return at >= 0 && evaluated.getAsInt() > at;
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
