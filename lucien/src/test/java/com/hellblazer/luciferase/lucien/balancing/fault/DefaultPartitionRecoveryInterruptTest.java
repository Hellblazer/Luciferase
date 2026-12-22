/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.hellblazer.luciferase.lucien.balancing.fault.RecoveryAssertions.assertRecovered;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Interrupt handling of {@link DefaultPartitionRecovery}. A common-pool worker keeps its interrupt flag from one task
 * to the next when it runs them back to back, so a recovery that ended with the flag set made the next recovery on
 * that worker fail at its first {@code Thread.sleep}, a few milliseconds in. The tests run the recovery on threads
 * they control, one per recovery.
 */
class DefaultPartitionRecoveryInterruptTest {

    private final PartitionTopology topology = new InMemoryPartitionTopology();
    private final FaultHandler handler = new SimpleFaultHandler(FaultConfiguration.defaultConfig());

    /** One new thread per task; {@code beforeTask} runs on that thread first, {@code afterTask} last. */
    private static Executor threadPerTask(Runnable beforeTask, Runnable afterTask, AtomicReference<Thread> started) {
        return task -> {
            var thread = new Thread(() -> {
                beforeTask.run();
                try {
                    task.run();
                } finally {
                    afterTask.run();
                }
            }, "recovery-test");
            thread.setDaemon(true);
            started.set(thread);
            thread.start();
        };
    }

    private DefaultPartitionRecovery recoveryOn(UUID partitionId, Executor executor) {
        topology.register(partitionId, 0);
        return new DefaultPartitionRecovery(partitionId, topology, FaultConfiguration.defaultConfig(), executor)
            .enableSimulatedRecovery();
    }

    @Test
    void staleInterruptFlagOnTheWorkerDoesNotFailTheRecovery() throws Exception {
        // The worker comes to this recovery with the flag set, as a pool worker does after a task that left it set.
        var partitionId = UUID.randomUUID();
        var recovery = recoveryOn(partitionId,
                                  threadPerTask(() -> Thread.currentThread().interrupt(), () -> { },
                                                new AtomicReference<>()));

        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        assertRecovered(result, "a stale interrupt flag must not fail the recovery");
        assertEquals(RecoveryPhase.COMPLETE, recovery.getCurrentPhase());
    }

    @Test
    void successfulRecoveryLeavesNoInterruptBehind() throws Exception {
        var partitionId = UUID.randomUUID();
        var flagAfter = new AtomicBoolean(true);
        var recovery = recoveryOn(partitionId,
                                  threadPerTask(() -> { }, () -> flagAfter.set(Thread.currentThread().isInterrupted()),
                                                new AtomicReference<>()));

        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        assertRecovered(result, "recovery should succeed");
        awaitTaskEnd(flagAfter, false);
    }

    @Test
    void interruptDuringRecoveryEndsItAsFailedAndLeavesNoInterruptBehind() throws Exception {
        var partitionId = UUID.randomUUID();
        var worker = new AtomicReference<Thread>();
        var flagAfter = new AtomicBoolean(true);
        var taskEnded = new CountDownLatch(1);
        var recovery = recoveryOn(partitionId, threadPerTask(() -> { }, () -> {
            flagAfter.set(Thread.currentThread().isInterrupted());
            taskEnded.countDown();
        }, worker));
        var detecting = new CountDownLatch(1);
        recovery.subscribe(phase -> {
            if (phase == RecoveryPhase.DETECTING) {
                detecting.countDown();
            }
        });

        var future = recovery.recover(partitionId, handler);
        assertTrue(detecting.await(60, TimeUnit.SECONDS), "recovery should reach DETECTING");
        worker.get().interrupt();
        var result = future.get(60, TimeUnit.SECONDS);

        assertFalse(result.success(), "an interrupted recovery must fail");
        assertTrue(result.statusMessage().toLowerCase().contains("interrupted"),
                   "the failure must say it was interrupted: " + result.statusMessage());
        assertEquals(RecoveryPhase.FAILED, recovery.getCurrentPhase());
        assertTrue(taskEnded.await(60, TimeUnit.SECONDS), "task should end");
        assertFalse(flagAfter.get(), "the worker must not keep the interrupt flag after the recovery");
    }

    @Test
    void recoveryOnTheCommonPoolStillWorksWithoutAnExecutor() throws Exception {
        var partitionId = UUID.randomUUID();
        topology.register(partitionId, 0);
        var recovery = new DefaultPartitionRecovery(partitionId, topology).enableSimulatedRecovery();

        var result = recovery.recover(partitionId, handler).get(60, TimeUnit.SECONDS);

        assertRecovered(result, "recovery on the common pool should succeed");
    }

    private static void awaitTaskEnd(AtomicBoolean flagAfter, boolean expected) throws InterruptedException {
        // afterTask runs on the worker just after the future completes; wait for it to publish the flag
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (flagAfter.get() != expected && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(expected, flagAfter.get(), "interrupt flag on the worker after the recovery");
    }
}
