package com.hellblazer.luciferase.lucien.balancing.fault;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Runs the asynchronous body of a recovery strategy so that it neither inherits an interrupt from the thread it lands
 * on nor leaves one behind.
 *
 * <p>A recovery runs on the common {@link java.util.concurrent.ForkJoinPool} unless the strategy was given an
 * executor. A pool worker does not clear its interrupt status between two tasks that run back to back: a task that
 * ends with the flag set (a recovery that caught {@link InterruptedException} and restored the flag, as the sleeping
 * simulations do) hands it to the next task on that worker, whose first {@code Thread.sleep} then throws at once and
 * reports a recovery failure after a few milliseconds. The recovery owns the thread's interrupt status while its body
 * runs: a stale flag at entry is dropped, an interrupt during the body ends the recovery as failed through the result
 * (the strategies report "interrupted"), and the flag is cleared on the way out.
 */
final class RecoveryTask {

    private RecoveryTask() {
    }

    /**
     * @param executor where the body runs; {@code null} for the common pool
     * @param body     the recovery body, which reports its outcome as a result
     */
    static CompletableFuture<RecoveryResult> supplyAsync(Executor executor, Supplier<RecoveryResult> body) {
        Supplier<RecoveryResult> task = () -> {
            Thread.interrupted();
            try {
                return body.get();
            } finally {
                Thread.interrupted();
            }
        };
        return executor == null ? CompletableFuture.supplyAsync(task) : CompletableFuture.supplyAsync(task, executor);
    }
}
