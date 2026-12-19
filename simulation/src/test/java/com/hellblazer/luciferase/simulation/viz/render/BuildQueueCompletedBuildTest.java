/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.lucien.SpatialKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BuildQueue when the build finishes before {@code submit} has attached its completion handler, and
 * when {@code buildKeyed} throws (Luciferase-44a0a). The executors here make those orderings
 * deterministic, with no sleeps.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BuildQueueCompletedBuildTest {

    private static final RegionBuilder.KeyedBuildRequest.Priority VISIBLE =
        RegionBuilder.KeyedBuildRequest.Priority.VISIBLE;

    /** Base for executors that are not a real pool: lifecycle methods only. */
    private abstract static class StubExecutor extends AbstractExecutorService {
        volatile boolean shutdown;
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return new ArrayList<>(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
    }

    /** Runs each task on a fresh thread and waits for it: the build is complete before submit returns,
     *  as when the caller is preempted right after buildPool.submit. */
    private static final class FinishBeforeReturnExecutor extends StubExecutor {
        @Override public void execute(Runnable command) {
            var t = new Thread(command, "fast-build");
            t.start();
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Holds every task until the test runs it. */
    private static final class HeldExecutor extends StubExecutor {
        final List<Runnable> held = new ArrayList<>();
        @Override public void execute(Runnable command) { held.add(command); }
        void runHeld() {
            var batch = new ArrayList<>(held);
            held.clear();
            batch.forEach(Runnable::run);
        }
    }

    /** Rejects the first task, runs later ones inline. */
    private static final class RejectFirstExecutor extends StubExecutor {
        int calls;
        @Override public void execute(Runnable command) {
            if (calls++ == 0) {
                throw new RejectedExecutionException("rejected for the test");
            }
            command.run();
        }
    }

    private static SpatialKey<?> populatedKey(OctreeSpatialIndexFacade facade) {
        facade.put(1L, new Point3f(500, 500, 500));
        return facade.keysContaining(new Point3f(500, 500, 500), 4, 4).iterator().next();
    }

    private static RegionBuilder builderOn(java.util.concurrent.ExecutorService executor) {
        return new RegionBuilder(1, 10, 8, 64, 60_000L, 3, executor);
    }

    @Test
    void buildThatFinishesBeforeSubmitReturnsLeavesNoInFlightEntry() throws Exception {
        var facade = new OctreeSpatialIndexFacade(4, 8);
        var key = populatedKey(facade);
        var tracker = new DirtyTracker();
        tracker.bump(key);
        var delivered = new AtomicInteger();
        try (var builder = builderOn(new FinishBeforeReturnExecutor())) {
            var queue = new BuildQueue(facade, tracker, builder, (k, v, d) -> delivered.incrementAndGet());
            queue.submit(key, VISIBLE);
            queue.awaitBuilds().get(60, TimeUnit.SECONDS);
            assertEquals(1, delivered.get());
            assertFalse(queue.isInFlight(key), "a completed build must not stay in flight");

            tracker.bump(key);
            queue.submit(key, VISIBLE);
            queue.awaitBuilds().get(60, TimeUnit.SECONDS);
            assertEquals(2, delivered.get(), "a second build must run after the key is dirtied again");
        }
    }

    @Test
    void buildKeyedThatThrowsLeavesKeyNotInFlightAndLaterSubmitWorks() throws Exception {
        var facade = new OctreeSpatialIndexFacade(4, 8);
        var key = populatedKey(facade);
        var tracker = new DirtyTracker();
        tracker.bump(key);
        var delivered = new AtomicInteger();
        try (var builder = builderOn(new RejectFirstExecutor())) {
            var queue = new BuildQueue(facade, tracker, builder, (k, v, d) -> delivered.incrementAndGet());
            assertThrows(RejectedExecutionException.class, () -> queue.submit(key, VISIBLE));
            assertFalse(queue.isInFlight(key), "a submit that threw must not leave the key reserved");

            queue.submit(key, VISIBLE);
            queue.awaitBuilds().get(60, TimeUnit.SECONDS);
            assertEquals(1, delivered.get(), "a submit after the failed one must build and deliver");
            assertFalse(queue.isInFlight(key));
        }
    }

    @Test
    void awaitBuildsCompletesOnlyAfterTheResultIsDelivered() throws Exception {
        var facade = new OctreeSpatialIndexFacade(4, 8);
        var key = populatedKey(facade);
        var tracker = new DirtyTracker();
        tracker.bump(key);
        var delivered = new AtomicInteger();
        var executor = new HeldExecutor();
        try (var builder = builderOn(executor)) {
            var queue = new BuildQueue(facade, tracker, builder, (k, v, d) -> delivered.incrementAndGet());
            queue.submit(key, VISIBLE);
            assertTrue(queue.isInFlight(key));
            queue.submit(key, VISIBLE);
            assertEquals(1, executor.held.size(), "a second submit for an in-flight key must not start a build");

            var awaited = queue.awaitBuilds();
            assertFalse(awaited.isDone(), "awaitBuilds must wait while the build is running");
            assertEquals(0, delivered.get());

            executor.runHeld();

            awaited.get(60, TimeUnit.SECONDS);
            assertEquals(1, delivered.get(), "awaitBuilds must return only after the result is in pending and delivered");
            assertFalse(queue.isInFlight(key));
        }
    }

    @Test
    void buildKeyedThatReturnsNullLeavesKeyNotInFlight() throws Exception {
        var facade = new OctreeSpatialIndexFacade(4, 8);
        var key = populatedKey(facade);
        var tracker = new DirtyTracker();
        tracker.bump(key);
        try (var builder = new RegionBuilder(1, 10, 8, 64, 60_000L, 3, new HeldExecutor()) {
            @Override
            public java.util.concurrent.CompletableFuture<BuiltKeyedRegion> buildKeyed(
                    SpatialKey<?> k, SpatialIndexFacade f, long version) {
                return null;
            }
        }) {
            var queue = new BuildQueue(facade, tracker, builder, (k, v, d) -> fail("nothing was built"));
            assertThrows(NullPointerException.class, () -> queue.submit(key, VISIBLE));
            assertFalse(queue.isInFlight(key), "a null build future must not leave the key reserved");
            queue.awaitBuilds().get(60, TimeUnit.SECONDS);
        }
    }
}
