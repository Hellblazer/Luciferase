/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.portal;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Starts a toolkit once in a JVM and remembers how that went: a start that failed fails every later caller too, so
 * each test class of the fork reports it. It is not tried again, because a second {@code Platform.startup} answers
 * "already initialized" and would pass the dead toolkit as running.
 *
 * @author hal.hildebrand
 */
final class ToolkitStart {

    private final Consumer<Runnable> startup;
    private final Duration           guard;
    private       boolean            started;
    private       Throwable          failure;

    /**
     * @param startup starts the toolkit and runs the runnable once it is up, as {@code Platform::startup} does
     * @param guard   how long to wait for that before calling the start failed
     */
    ToolkitStart(Consumer<Runnable> startup, Duration guard) {
        this.startup = startup;
        this.guard = guard;
    }

    /** Starts the toolkit unless it is up, and throws if starting it has failed, now or earlier. */
    synchronized void ensure() {
        if (!started && failure == null) {
            failure = attempt();
            started = failure == null;
        }
        if (failure != null) {
            throw new IllegalStateException("The JavaFX toolkit did not start", failure);
        }
    }

    synchronized boolean isStarted() {
        return started;
    }

    /** @return why the toolkit is not up, or null */
    private Throwable attempt() {
        var up = new CountDownLatch(1);
        try {
            startup.accept(up::countDown);
        } catch (IllegalStateException alreadyRunning) {
            return null;
        } catch (Throwable t) {
            return t;
        }
        try {
            return up.await(guard.toMillis(), TimeUnit.MILLISECONDS) ? null
                                                                     : new TimeoutException("no answer in " + guard);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }
}
