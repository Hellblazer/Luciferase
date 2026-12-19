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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deduplicating build dispatcher. At most one in-flight build per SpatialKey<?>.
 * Positions are fetched from facade AT BUILD TIME (not submission time).
 *
 * <p>When a build completes, the result is stored in a pending map. Callbacks are
 * delivered — with a staleness check — when {@link #awaitBuilds()} completes. This
 * deferred delivery ensures that any version bumps which occur after submission but
 * before {@code awaitBuilds()} are visible at check time, making staleness detection
 * reliable regardless of how quickly a build executes.
 *
 * <p>Delivery ordering guarantee: {@code pending.put} always precedes
 * {@code inFlight.remove} so that any call to {@code awaitBuilds()} made after
 * {@code inFlight} is cleared is guaranteed to see the result in {@code pending}.
 *
 * @author hal.hildebrand
 */
public final class BuildQueue {

    private static final Logger log = LoggerFactory.getLogger(BuildQueue.class);

    @FunctionalInterface
    public interface BuildCompleteCallback {
        void onComplete(SpatialKey<?> key, long buildVersion, byte[] data);
    }

    private final SpatialIndexFacade facade;
    private final DirtyTracker dirtyTracker;
    private final RegionBuilder builder;
    private final BuildCompleteCallback callback;
    private final ConcurrentHashMap<SpatialKey<?>, CompletableFuture<Void>> inFlight =
        new ConcurrentHashMap<>();
    /**
     * Holds completed-but-undelivered build results. Populated by the build
     * completion handler; consumed and cleared by {@link #awaitBuilds()}.
     */
    private final ConcurrentHashMap<SpatialKey<?>, RegionBuilder.BuiltKeyedRegion> pending =
        new ConcurrentHashMap<>();
    /**
     * Lifetime count of builds that completed exceptionally (Luciferase-8pygn). A failed build is
     * swallowed — it produces no {@code pending} entry, so {@code deliverPending} never updates the
     * cache for that key and the region stays stale until a later resubmit succeeds. Without a surfaced
     * count, a persistently-failing region (e.g. an {@code IOException} in ESVO serialization under
     * memory pressure) would silently never receive cache updates. Exposed via
     * {@link #getTotalBuildFailures()} so callers/monitors can detect the condition.
     */
    private final AtomicLong totalBuildFailures = new AtomicLong(0);

    public BuildQueue(SpatialIndexFacade facade, DirtyTracker dirtyTracker,
                      RegionBuilder builder, BuildCompleteCallback callback) {
        this.facade = facade;
        this.dirtyTracker = dirtyTracker;
        this.builder = builder;
        this.callback = callback;
    }

    /**
     * Submit a build for key if not already in-flight.
     * No-op if a build for this key is already running.
     *
     * @param key      the spatial key to build
     * @param priority the priority for scheduling this build
     */
    public void submit(SpatialKey<?> key, RegionBuilder.KeyedBuildRequest.Priority priority) {
        // TODO: wire priority into build executor ordering (Task 6.1 follow-up)
        // Reserve the key first and start the build outside the map (Luciferase-44a0a). A build can
        // finish before whenComplete is attached, for instance when this thread is preempted after
        // buildPool.submit; the completion handler then runs on this thread, before submit returns. If
        // that happened inside computeIfAbsent, inFlight.remove(key) would throw "Recursive update" or
        // find nothing, and computeIfAbsent would then install the finished future: the key would stay
        // in flight for good and its region would never be rebuilt. Do not call buildKeyed or attach
        // handlers inside a ConcurrentHashMap compute function.
        var done = new CompletableFuture<Void>();
        if (inFlight.putIfAbsent(key, done) != null) {
            return;
        }
        try {
            var expectedVersion = dirtyTracker.version(key);
            builder.buildKeyed(key, facade, expectedVersion).whenComplete((result, err) -> {
                try {
                    // Store result BEFORE removing from inFlight. This guarantees that any
                    // awaitBuilds() caller observing an empty inFlight will always find the result
                    // already in pending.
                    if (result != null) {
                        pending.put(key, result);
                    } else if (err != null) {
                        // Swallowed failure: no pending entry → cache stays stale for this key
                        // until a later resubmit succeeds. Count it and log at error so the
                        // otherwise-silent staleness is observable (Luciferase-8pygn).
                        long failureCount = totalBuildFailures.incrementAndGet();
                        log.error("Build failed for key {} (cache left stale, lifetime failures={}): {}",
                                  key, failureCount, err.getMessage(), err);
                    }
                } finally {
                    // Always release the key, even if the body above throws, or awaitBuilds hangs.
                    inFlight.remove(key, done);
                    done.complete(null);
                }
            });
        } catch (Throwable e) {
            // Any exit before the handler is attached (buildKeyed threw or returned null) leaves
            // the reservation; release it so a later submit for this key can run. Both calls are
            // no-ops if the handler has already released it.
            inFlight.remove(key, done);
            done.complete(null);
            throw e;
        }
    }

    /**
     * Returns a future that completes when all currently in-flight builds finish,
     * then delivers pending results to the callback after performing staleness checks.
     *
     * <p>The stale check runs AFTER all in-flight futures resolve, so any version bumps
     * made by the caller before invoking this method are visible to the check. A result
     * whose {@code buildVersion} no longer matches the current {@link DirtyTracker}
     * version is silently discarded.
     *
     * <p>Safe to call from tests: takes a snapshot of inFlight at call time.
     *
     * @return a future that completes once all in-flight builds are done and pending
     *         results have been delivered or discarded
     */
    public CompletableFuture<Void> awaitBuilds() {
        // Shield each future so that a single build failure cannot poison allOf
        // and prevent deliverPending() from running for the other successful builds.
        var futures = inFlight.values().stream()
            .map(f -> f.exceptionally(e -> null))
            .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(futures).thenRun(this::deliverPending);
    }

    /**
     * Returns true if a build for this key is currently in-flight.
     * Used by StreamingCycle to avoid redundant re-submissions.
     *
     * @param key the spatial key to check
     * @return true if a build is running for this key
     */
    public boolean isInFlight(SpatialKey<?> key) {
        return inFlight.containsKey(key);
    }

    /**
     * Lifetime count of builds that completed exceptionally (Luciferase-8pygn). A non-zero, growing
     * value means region builds are failing and their cache entries are going stale — a monitor/supervisor
     * can alarm on this rather than discovering the silent staleness only via missing visual updates.
     *
     * @return the number of failed builds since this queue was created
     */
    public long getTotalBuildFailures() {
        return totalBuildFailures.get();
    }

    /**
     * Process all pending build results: deliver fresh ones, discard stale ones.
     * A result is stale if the DirtyTracker version for its key no longer matches
     * the version that was current when the build was dispatched.
     */
    private void deliverPending() {
        pending.forEach((k, result) -> {
            // Conditional remove ensures each result is delivered at most once,
            // even if deliverPending() is called concurrently.
            if (pending.remove(k, result)) {
                if (dirtyTracker.version(k) == result.buildVersion()) {
                    callback.onComplete(k, result.buildVersion(), result.serializedData());
                }
            }
        });
    }
}
