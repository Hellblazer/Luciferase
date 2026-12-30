/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import com.hellblazer.luciferase.common.time.Clock;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Simulation tick loop execution engine.
 * <p>
 * Manages the simulation execution lifecycle: scheduling, tick counting, start/stop control.
 * Provides deterministic time support via Clock interface for testing.
 * <p>
 * Responsibilities:
 * <ul>
 *   <li>Schedule periodic tick execution at fixed intervals</li>
 *   <li>Track tick count and bucket (for ghost sync)</li>
 *   <li>Provide start/stop lifecycle control</li>
 *   <li>Support deterministic time for testing</li>
 * </ul>
 * <p>
 * Thread-safe for concurrent start/stop operations.
 *
 * @author hal.hildebrand
 */
public class SimulationExecutionEngine implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SimulationExecutionEngine.class);

    /**
     * Default tick interval: 60fps (16.67ms).
     */
    public static final long DEFAULT_TICK_INTERVAL_MS = 16;

    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean running;
    private final AtomicLong tickCount;
    private final AtomicLong currentBucket;
    private volatile Clock clock = Clock.system();
    private final ReentrantLock tickLock = new ReentrantLock();
    private ScheduledFuture<?> tickTask;

    /**
     * Create a new execution engine with default scheduler.
     */
    public SimulationExecutionEngine() {
        this.scheduler = Executors.newScheduledThreadPool(1);
        this.running = new AtomicBoolean(false);
        this.tickCount = new AtomicLong(0);
        this.currentBucket = new AtomicLong(0);
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Get the clock instance.
     *
     * @return Current clock
     */
    public Clock getClock() {
        return clock;
    }

    /**
     * Start the simulation tick loop.
     *
     * @param tickCallback Callback to execute on each tick
     * @throws IllegalStateException if already running
     */
    public void start(Runnable tickCallback) {
        if (running.getAndSet(true)) {
            throw new IllegalStateException("Simulation is already running");
        }

        // Guard tick execution with lock so stop() can wait for in-flight ticks
        var guarded = new PeriodicTask("Simulation tick", log, () -> clock.currentTimeMillis(), () -> {
            tickLock.lock();
            try {
                tickCallback.run();
            } finally {
                tickLock.unlock();
            }
        });

        tickTask = scheduler.scheduleAtFixedRate(
            guarded,
            0,
            DEFAULT_TICK_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        );
    }

    /**
     * Stop the simulation tick loop.
     * <p>
     * Cancels the scheduled tick task and waits for any in-flight tick to complete
     * by acquiring the tick lock. This ensures clean shutdown and prevents race
     * conditions in tests that check simulation state immediately after stop().
     */
    public void stop() {
        if (running.getAndSet(false)) {
            if (tickTask != null) {
                tickTask.cancel(false);
                tickTask = null;
            }
            // Block until any in-flight tick completes — the tick holds this lock while running
            tickLock.lock();
            tickLock.unlock();
        }
    }

    /**
     * Check if simulation is running.
     *
     * @return true if running, false otherwise
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Get current tick count.
     *
     * @return Number of ticks executed
     */
    public long getTickCount() {
        return tickCount.get();
    }

    /**
     * Increment tick count and return new value.
     *
     * @return New tick count
     */
    public long incrementTickCount() {
        return tickCount.incrementAndGet();
    }

    /**
     * Get current bucket (for ghost synchronization).
     *
     * @return Current bucket number
     */
    public long getCurrentBucket() {
        return currentBucket.get();
    }

    /**
     * Increment bucket and return new value.
     *
     * @return New bucket value
     */
    public long incrementBucket() {
        return currentBucket.incrementAndGet();
    }

    /**
     * Close execution engine and release resources.
     */
    @Override
    public void close() {
        stop();
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
