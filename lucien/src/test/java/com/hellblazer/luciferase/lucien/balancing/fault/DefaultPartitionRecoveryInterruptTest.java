/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.hellblazer.luciferase.lucien.balancing.fault.RecoveryAssertions.assertRecovered;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Interrupt handling of {@link DefaultPartitionRecovery}. A ForkJoinPool worker keeps its interrupt flag from one
 * task to the next when it runs them back to back, so a recovery that ended with the flag set made the next recovery
 * on that worker fail at its first {@code Thread.sleep}, a few milliseconds in (see {@link RecoveryTask} for what is
 * and is not established about the CI failure this was written for). The recoveries here run on threads the test
 * controls: one-thread pools, and the calling thread.
 */
class DefaultPartitionRecoveryInterruptTest {

    private final PartitionTopology topology = new InMemoryPartitionTopology();
    private final FaultHandler handler = new SimpleFaultHandler(FaultConfiguration.defaultConfig());
    private final List<ForkJoinPool> pools = new ArrayList<>();

    @AfterEach
    void shutDownPools() {
        pools.forEach(ForkJoinPool::shutdownNow);
    }

    private ForkJoinPool onePool() {
        var pool = new ForkJoinPool(1);
        pools.add(pool);
        return pool;
    }

    private DefaultPartitionRecovery recoveryOn(UUID partitionId, Executor executor) {
        topology.register(partitionId, 0);
        return new DefaultPartitionRecovery(partitionId, topology, FaultConfiguration.defaultConfig(), executor)
            .enableSimulatedRecovery();
    }

    /** Runs each task on the pool's worker, after setting that worker's flag; reports the flag as the task left it. */
    private static Executor flaggedWorker(ForkJoinPool pool, AtomicBoolean flagAfter, CountDownLatch ended) {
        return task -> pool.execute(() -> {
            Thread.currentThread().interrupt();
            try {
                task.run();
            } finally {
                flagAfter.set(Thread.currentThread().isInterrupted());
                ended.countDown();
            }
        });
    }

    @Test
    void staleFlagOnAForkJoinWorkerDoesNotFailTheRecovery() throws Exception {
        var partitionId = UUID.randomUUID();
        var recovery = recoveryOn(partitionId, flaggedWorker(onePool(), new AtomicBoolean(), new CountDownLatch(1)));

        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        assertRecovered(result, "a stale interrupt flag on a ForkJoinPool worker must not fail the recovery");
        assertEquals(RecoveryPhase.COMPLETE, recovery.getCurrentPhase());
    }

    @Test
    void flagLeftByAnEarlierTaskOnTheSameWorkerDoesNotFailTheRecovery() throws Exception {
        // The mechanism itself: the worker runs a task that ends with the flag set, then takes the queued recovery
        // without going idle.
        var pool = onePool();
        var workerBusy = new CountDownLatch(1);
        var releaseWorker = new CountDownLatch(1);
        pool.execute(() -> {
            workerBusy.countDown();
            try {
                releaseWorker.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            Thread.currentThread().interrupt();
        });
        assertTrue(workerBusy.await(60, TimeUnit.SECONDS), "worker should be running the first task");
        var partitionId = UUID.randomUUID();
        var recovery = recoveryOn(partitionId, pool);

        var future = recovery.recover(partitionId, handler);
        releaseWorker.countDown();
        var result = future.get(60, TimeUnit.SECONDS);

        assertRecovered(result, "a flag left by the previous task must not fail the recovery");
    }

    @Test
    void interruptDuringRecoveryEndsItAsFailedAndLeavesNoFlagOnTheWorker() throws Exception {
        var partitionId = UUID.randomUUID();
        var flagAfter = new AtomicBoolean(true);
        var ended = new CountDownLatch(1);
        var pool = onePool();
        var recovery = recoveryOn(partitionId, task -> pool.execute(() -> {
            try {
                task.run();
            } finally {
                flagAfter.set(Thread.currentThread().isInterrupted());
                ended.countDown();
            }
        }));
        // Interrupt from the worker itself, in the DETECTING listener, just before the first sleep.
        recovery.subscribe(phase -> {
            if (phase == RecoveryPhase.DETECTING) {
                Thread.currentThread().interrupt();
            }
        });

        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        assertFalse(result.success(), "an interrupted recovery must fail");
        assertTrue(result.statusMessage().toLowerCase().contains("interrupted"),
                   "the failure must say it was interrupted: " + result.statusMessage());
        assertEquals(RecoveryPhase.FAILED, recovery.getCurrentPhase());
        assertTrue(ended.await(60, TimeUnit.SECONDS), "task should end");
        assertFalse(flagAfter.get(), "the worker must not keep the interrupt flag after the recovery");
    }

    @Test
    void directExecutorKeepsTheCallersFlagAndFailsTheRecovery() throws Exception {
        var partitionId = UUID.randomUUID();
        var recovery = recoveryOn(partitionId, Runnable::run);

        Thread.currentThread().interrupt();
        try {
            var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

            assertFalse(result.success(), "the caller's own flag ends the recovery");
            assertTrue(result.statusMessage().toLowerCase().contains("interrupted"), result.statusMessage());
            assertTrue(Thread.currentThread().isInterrupted(), "the flag stays set for the caller");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void poolStoppedByShutdownNowBeforeTheTaskStartsGetsAFailedRecovery() throws Exception {
        // shutdownNow interrupts the worker just before its task runs; the task must not run through to COMPLETE.
        var partitionId = UUID.randomUUID();
        var stopped = new AtomicReference<ThreadPoolExecutor>();
        var executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            @Override
            protected void beforeExecute(Thread t, Runnable r) {
                stopped.get().shutdownNow();
            }
        };
        stopped.set(executor);
        try {
            var recovery = recoveryOn(partitionId, executor);

            var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

            assertFalse(result.success(), "a recovery whose executor was stopped must fail");
            assertTrue(result.statusMessage().toLowerCase().contains("interrupted"), result.statusMessage());
            assertEquals(RecoveryPhase.FAILED, recovery.getCurrentPhase());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void recoveryWithoutAnExecutorRunsOnTheCommonPool() throws Exception {
        var partitionId = UUID.randomUUID();
        topology.register(partitionId, 0);
        var recovery = new DefaultPartitionRecovery(partitionId, topology).enableSimulatedRecovery();
        var worker = new AtomicReference<Thread>();
        recovery.subscribe(phase -> worker.compareAndSet(null, Thread.currentThread()));

        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        assertRecovered(result, "recovery on the common pool should succeed");
        var thread = worker.get();
        assertNotNull(thread, "a phase listener should have run");
        assertNotSame(Thread.currentThread(), thread, "the recovery runs on another thread");
        if (ForkJoinPool.getCommonPoolParallelism() > 1) {
            assertInstanceOf(ForkJoinWorkerThread.class, thread);
            assertSame(ForkJoinPool.commonPool(), ((ForkJoinWorkerThread) thread).getPool());
        }
    }
}
