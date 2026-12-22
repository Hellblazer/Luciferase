/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link RecoveryTask}: on a ForkJoinPool worker a flag found at entry is dropped and the flag is clear when the body
 * ends; on any other thread the flag is left alone; a flag found at entry is logged at WARN.
 */
class RecoveryTaskTest {

    private static final UUID PARTITION = UUID.randomUUID();

    private final List<ForkJoinPool> pools = new ArrayList<>();
    private ListAppender<ILoggingEvent> logged;
    private ch.qos.logback.classic.Logger taskLogger;

    @BeforeEach
    void captureLog() {
        taskLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(RecoveryTask.class);
        logged = new ListAppender<>();
        logged.start();
        taskLogger.addAppender(logged);
    }

    @AfterEach
    void cleanUp() {
        taskLogger.detachAppender(logged);
        pools.forEach(ForkJoinPool::shutdownNow);
    }

    private static RecoveryResult ok() {
        return RecoveryResult.success(PARTITION, 0, "test", 1);
    }

    /** Runs each task on a one-thread pool's worker, flag set first; reports the flag as the task left it. */
    private Executor flaggedWorker(AtomicBoolean flagAfter, CountDownLatch ended) {
        var pool = new ForkJoinPool(1);
        pools.add(pool);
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

    /** Runs each task on a new plain thread, flag set first; reports the flag as the task left it. */
    private static Executor flaggedPlainThread(AtomicBoolean flagAfter, CountDownLatch ended) {
        return task -> {
            var thread = new Thread(() -> {
                Thread.currentThread().interrupt();
                try {
                    task.run();
                } finally {
                    flagAfter.set(Thread.currentThread().isInterrupted());
                    ended.countDown();
                }
            }, "plain-recovery-thread");
            thread.setDaemon(true);
            thread.start();
        };
    }

    @Test
    void forkJoinWorkerBodyDoesNotSeeAFlagTheWorkerAlreadyHad() throws Exception {
        var flagAfter = new AtomicBoolean(true);
        var ended = new CountDownLatch(1);
        var seenByBody = new AtomicBoolean(true);

        RecoveryTask.supplyAsync(flaggedWorker(flagAfter, ended), () -> {
            seenByBody.set(Thread.currentThread().isInterrupted());
            return ok();
        }).get(60, TimeUnit.SECONDS);

        assertFalse(seenByBody.get(), "the body must start with a clear flag");
        assertTrue(ended.await(60, TimeUnit.SECONDS));
        assertFalse(flagAfter.get());
    }

    @Test
    void forkJoinWorkerFlagTheBodySetsIsClearedWhenItEnds() throws Exception {
        var flagAfter = new AtomicBoolean(true);
        var ended = new CountDownLatch(1);

        RecoveryTask.supplyAsync(flaggedWorker(flagAfter, ended), () -> {
            Thread.currentThread().interrupt();
            return ok();
        }).get(60, TimeUnit.SECONDS);

        assertTrue(ended.await(60, TimeUnit.SECONDS));
        assertFalse(flagAfter.get(), "the flag the body set must not outlive it");
    }

    @Test
    void forkJoinWorkerFlagIsClearedWhenTheBodyThrows() throws Exception {
        var flagAfter = new AtomicBoolean(true);
        var ended = new CountDownLatch(1);

        var future = RecoveryTask.supplyAsync(flaggedWorker(flagAfter, ended), () -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("body failed");
        });

        var thrown = assertThrows(ExecutionException.class, () -> future.get(60, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        assertTrue(ended.await(60, TimeUnit.SECONDS));
        assertFalse(flagAfter.get());
    }

    @Test
    void plainThreadKeepsItsFlagAtEntryAndAtExit() throws Exception {
        var flagAfter = new AtomicBoolean();
        var ended = new CountDownLatch(1);
        var seenByBody = new AtomicBoolean();

        RecoveryTask.supplyAsync(flaggedPlainThread(flagAfter, ended), () -> {
            seenByBody.set(Thread.currentThread().isInterrupted());
            return ok();
        }).get(60, TimeUnit.SECONDS);

        assertTrue(seenByBody.get(), "a flag on a thread that is not a pool worker reaches the body");
        assertTrue(ended.await(60, TimeUnit.SECONDS));
        assertTrue(flagAfter.get(), "and stays set for the thread's owner");
    }

    @Test
    void flagFoundAtEntryIsLoggedAtWarnWithThreadAndExecutor() throws Exception {
        var executor = flaggedWorker(new AtomicBoolean(), new CountDownLatch(1));

        RecoveryTask.supplyAsync(executor, RecoveryTaskTest::ok).get(60, TimeUnit.SECONDS);

        var warnings = logged.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertEquals(1, warnings.size(), "one WARN for the flag at entry: " + logged.list);
        var line = warnings.get(0).getFormattedMessage();
        assertTrue(line.contains("interrupt flag set at entry"), line);
        assertTrue(line.contains(executor.getClass().getName()), "names the executor: " + line);
        assertTrue(line.contains("ForkJoinPool"), "names the thread: " + line);
    }

    @Test
    void noWarningWhenTheFlagIsClearAtEntry() throws Exception {
        var pool = new ForkJoinPool(1);
        pools.add(pool);

        RecoveryTask.supplyAsync(pool, RecoveryTaskTest::ok).get(60, TimeUnit.SECONDS);

        assertTrue(logged.list.stream().noneMatch(e -> e.getLevel() == Level.WARN), "no WARN: " + logged.list);
    }

    @Test
    void nullExecutorRunsOnTheCommonPool() throws Exception {
        var thread = new java.util.concurrent.atomic.AtomicReference<Thread>();

        var result = RecoveryTask.supplyAsync(null, () -> {
            thread.set(Thread.currentThread());
            return ok();
        }).get(60, TimeUnit.SECONDS);

        assertTrue(result.success());
        assertNotSame(Thread.currentThread(), thread.get());
        if (ForkJoinPool.getCommonPoolParallelism() > 1) {
            assertInstanceOf(ForkJoinWorkerThread.class, thread.get());
            assertSame(ForkJoinPool.commonPool(), ((ForkJoinWorkerThread) thread.get()).getPool());
        }
    }
}
