package com.hellblazer.luciferase.lucien.balancing.fault;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.function.Supplier;

/**
 * Runs the asynchronous body of a recovery strategy so that a {@link java.util.concurrent.ForkJoinPool} worker does
 * not carry an interrupt flag from one recovery into the next.
 *
 * <p><b>Why.</b> A recovery simulation that sleeps fails at its first {@code Thread.sleep} when the thread's interrupt
 * flag is already set, and reports "interrupted" a few milliseconds in. A pool worker keeps its flag from one task to
 * the next when it runs them back to back (measured on Java 25.0.3: of 200,000 queued tasks, 199,902 started with the
 * flag set after earlier tasks left it set; an idle worker clears it). The simulations restore the flag after an
 * {@link InterruptedException}, so an interrupted recovery can leave it set on its worker.
 *
 * <p><b>What this does.</b> On a {@code ForkJoinWorkerThread}, the one thread type whose flag can outlive a task, it
 * drops a flag found at entry and clears the flag when the body ends. On any other thread it leaves the flag alone,
 * both ways: an interrupt that reached the thread before the body ran (an executor stopped with {@code shutdownNow},
 * a caller that runs the task inline with its own flag set) still fails the recovery as "interrupted" and stays set
 * for the thread's owner. A flag found at entry is logged at WARN with the thread and the executor, on any thread.
 * An interrupt during the body ends the recovery as failed through its result.
 *
 * <p><b>What is established and what is not.</b> That a flag left on a worker fails the next recovery there is shown
 * by tests. That this is what failed
 * {@code Phase43RecoveryIntegrationTest.testGhostLayerValidation_Integration} in CI (2 ms into a recovery that takes
 * 225 ms) is the most likely cause, not a demonstrated one. A fresh enabled recovery has one way to fail before
 * VALIDATING that fast: an interrupt at its first sleep. The test that interrupts a recovery thread
 * ({@code testRecoveryTimeout_HandlesInterruption}) sorts immediately before it in JUnit's default method order, in
 * the same fork, and its helper re-set the flag on a common-pool worker. What was not shown is how the next recovery
 * got that worker: a flagged task followed by one submitted task did not leak the flag in 8,000 trials (gaps of 20
 * microseconds to 10 ms, with and without load); only back-to-back queued tasks do. If it happens again, the WARN
 * line names the thread and executor.
 */
final class RecoveryTask {

    private static final Logger log = LoggerFactory.getLogger(RecoveryTask.class);

    private RecoveryTask() {
    }

    /**
     * @param executor where the body runs; {@code null} for the common pool
     * @param body     the recovery body, which reports its outcome as a result
     */
    static CompletableFuture<RecoveryResult> supplyAsync(Executor executor, Supplier<RecoveryResult> body) {
        Supplier<RecoveryResult> task = () -> {
            var thread = Thread.currentThread();
            var pooled = thread instanceof ForkJoinWorkerThread;
            if (thread.isInterrupted()) {
                log.warn("Recovery found the interrupt flag set at entry on thread {} (executor: {}); {}",
                         thread.getName(), executor == null ? "common pool" : executor.getClass().getName(),
                         pooled ? "dropping it, a ForkJoinPool worker can keep a flag from an earlier task"
                                : "leaving it, so the recovery will report 'interrupted'");
                if (pooled) {
                    Thread.interrupted();
                }
            }
            try {
                return body.get();
            } finally {
                if (pooled) {
                    Thread.interrupted();
                }
            }
        };
        return executor == null ? CompletableFuture.supplyAsync(task) : CompletableFuture.supplyAsync(task, executor);
    }
}
