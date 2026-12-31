// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Runs one input on a thread of its own, so that an input the build never ends on fails its test and names itself. The
 * bound is a hang guard, not a speed bound.
 */
final class Watchdog implements AutoCloseable {

    private ExecutorService worker = worker();

    private static ExecutorService worker() {
        return Executors.newSingleThreadExecutor(r -> {
            var thread = new Thread(r, "mesh-watchdog");
            thread.setDaemon(true);
            return thread;
        });
    }

    static <T> T within(int seconds, String input, Supplier<T> work) {
        try (var watchdog = new Watchdog()) {
            return watchdog.run(seconds, input, work);
        }
    }

    <T> T run(int seconds, String input, Supplier<T> work) {
        var result = worker.submit(work::get);
        try {
            return result.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            worker.shutdownNow();
            worker = worker();
            throw new AssertionError("no end in " + seconds + " s: " + input);
        } catch (ExecutionException e) {
            throw new AssertionError("threw on " + input, e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted on " + input, e);
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
