/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link RecoveryTask} is what NoOpRecoveryImpl and DefaultPartitionRecovery run their bodies through (Barrier and
 * Cascading recovery run on executors of their own): a body does not see an interrupt flag the thread already had,
 * and the thread's flag is clear when the body ends, whether it returns, sets the flag itself or throws.
 */
class RecoveryTaskTest {

    private static final UUID PARTITION = UUID.randomUUID();

    private static RecoveryResult ok() {
        return RecoveryResult.success(PARTITION, 0, "test", 1);
    }

    /** Runs each task on a new thread whose flag is set first, then publishes the flag as the task left it. */
    private static Executor staleFlagThread(AtomicBoolean flagAfter, AtomicBoolean ended) {
        return task -> {
            var thread = new Thread(() -> {
                Thread.currentThread().interrupt();
                try {
                    task.run();
                } finally {
                    flagAfter.set(Thread.currentThread().isInterrupted());
                    ended.set(true);
                }
            }, "recovery-task-test");
            thread.setDaemon(true);
            thread.start();
        };
    }

    private static void awaitEnded(AtomicBoolean ended) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!ended.get() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(ended.get(), "the task thread should end");
    }

    @Test
    void bodyDoesNotSeeAFlagTheThreadAlreadyHad() throws Exception {
        var flagAfter = new AtomicBoolean(true);
        var ended = new AtomicBoolean();
        var seenByBody = new AtomicBoolean(true);

        RecoveryTask.supplyAsync(staleFlagThread(flagAfter, ended), () -> {
            seenByBody.set(Thread.currentThread().isInterrupted());
            return ok();
        }).get(60, TimeUnit.SECONDS);

        assertFalse(seenByBody.get(), "the body must start with a clear flag");
        awaitEnded(ended);
        assertFalse(flagAfter.get());
    }

    @Test
    void flagTheBodySetsIsClearedWhenItEnds() throws Exception {
        var flagAfter = new AtomicBoolean(true);
        var ended = new AtomicBoolean();

        RecoveryTask.supplyAsync(staleFlagThread(flagAfter, ended), () -> {
            Thread.currentThread().interrupt();
            return ok();
        }).get(60, TimeUnit.SECONDS);

        awaitEnded(ended);
        assertFalse(flagAfter.get(), "the flag the body set must not outlive it");
    }

    @Test
    void flagIsClearedWhenTheBodyThrows() {
        var flagAfter = new AtomicBoolean(true);
        var ended = new AtomicBoolean();

        var future = RecoveryTask.supplyAsync(staleFlagThread(flagAfter, ended), () -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("body failed");
        });

        var thrown = assertThrows(java.util.concurrent.ExecutionException.class, () -> future.get(60, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        awaitEnded(ended);
        assertFalse(flagAfter.get());
    }

    @Test
    void nullExecutorRunsOnTheCommonPool() throws Exception {
        var result = RecoveryTask.supplyAsync(null, RecoveryTaskTest::ok).get(60, TimeUnit.SECONDS);

        assertTrue(result.success());
    }
}
