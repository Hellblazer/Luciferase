/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A blocking call that the caller does not wait for past a time of its choosing.
 *
 * @author hal.hildebrand
 */
final class BoundedCall {

    private BoundedCall() {
    }

    /**
     * Run {@code call} on a virtual thread of its own and wait no longer than {@code wait} for it. A call still out
     * when the caller stops waiting, for the time or an interrupt, is interrupted.
     *
     * @throws TimeoutException     if the call did not return in time
     * @throws InterruptedException if the caller was interrupted, or the call ended with this exception
     */
    static <T> T within(Duration wait, String threadName, Callable<T> call)
    throws InterruptedException, TimeoutException {
        return within(wait, threadName, new AtomicBoolean(), call);
    }

    /**
     * As {@link #within(Duration, String, Callable)}, for a call that has to know whether it is still waited for:
     * {@code abandoned} is set when the caller stops waiting, before the call is interrupted. The call may lose the
     * interrupt status of its thread; it cannot lose this.
     */
    static <T> T within(Duration wait, String threadName, AtomicBoolean abandoned, Callable<T> call)
    throws InterruptedException, TimeoutException {
        var task = new FutureTask<>(call);
        Thread.ofVirtual().name(threadName).start(task);
        try {
            return task.get(TimeUnit.NANOSECONDS.convert(wait), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case InterruptedException interrupted -> throw interrupted;
                case RuntimeException failure -> throw failure;
                case Error error -> throw error;
                default -> throw new IllegalStateException(e.getCause());
            }
        } finally {
            abandoned.set(true);
            task.cancel(true); // no effect on a call that has returned
        }
    }

    /** {@code each} taken {@code factor} times, at most the longest wait there is. */
    static Duration times(Duration each, int factor) {
        try {
            return each.multipliedBy(factor);
        } catch (ArithmeticException e) {
            return Duration.ofNanos(Long.MAX_VALUE);
        }
    }
}
