/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * Executor that keeps every submitted build queued until the test runs it. With the builds held, a
 * {@link RegionBuilder}'s queue depth is what the test submitted, whatever the speed of the machine, and
 * a test can change the world between a build starting and finishing (Luciferase-8znoq.88).
 */
final class HeldExecutor extends AbstractExecutorService {
    private final Queue<Runnable> held = new ConcurrentLinkedQueue<>();
    private volatile boolean shutdown;

    private volatile boolean rejecting;

    /** From now on {@code execute} throws RejectedExecutionException, as a pool that has shut down does. */
    void rejectNewTasks() { rejecting = true; }

    @Override public void execute(Runnable command) {
        if (rejecting) {
            throw new java.util.concurrent.RejectedExecutionException("HeldExecutor is rejecting");
        }
        held.add(command);
    }

    /** Number of builds waiting to run. */
    int heldCount() { return held.size(); }

    /** Run the oldest held task only, so a test can change the world between two builds of a chain. */
    boolean runOne() {
        Runnable r = held.poll();
        if (r == null) {
            return false;
        }
        r.run();
        return true;
    }

    /** Drop every held task without running it, as a pool does that is shut down before it reaches them. */
    void discardAll() {
        held.clear();
    }

    /** Run every held task on the calling thread, including tasks submitted while running. */
    void runAll() {
        Runnable r;
        while ((r = held.poll()) != null) {
            r.run();
        }
    }

    @Override public void shutdown() { shutdown = true; }
    @Override public List<Runnable> shutdownNow() { shutdown = true; return new ArrayList<>(held); }
    @Override public boolean isShutdown() { return shutdown; }
    @Override public boolean isTerminated() { return shutdown && held.isEmpty(); }
    @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
}
