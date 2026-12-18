/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.simulation.ghost;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Scheduler for tests of {@link InMemoryGhostChannel}'s simulated latency. It records each scheduled
 * task and its delay instead of running it, so the test decides when (and whether) the delayed
 * delivery happens. That lets a test show that {@code sendBatch} only schedules the delivery, without
 * measuring how long the call took (Luciferase-8znoq.88).
 *
 * <p>It records only {@code schedule(Runnable, long, TimeUnit)} and returns null for it; the other
 * scheduling overloads run on the real pool.
 */
final class RecordingDelayScheduler extends ScheduledThreadPoolExecutor {
    final List<Runnable> tasks = new ArrayList<>();
    final List<Long> delaysMs = new ArrayList<>();

    RecordingDelayScheduler() {
        super(1);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        tasks.add(command);
        delaysMs.add(unit.toMillis(delay));
        return null;
    }

    /** Run every recorded task on the calling thread, in the order it was scheduled. */
    void runAll() {
        tasks.forEach(Runnable::run);
    }
}
