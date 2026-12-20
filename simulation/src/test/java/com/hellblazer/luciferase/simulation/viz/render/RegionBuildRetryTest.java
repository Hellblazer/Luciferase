/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A region build that ends without a result must not strand the region (Luciferase-8znoq.89).
 * <p>
 * {@code RegionStreamer} asks for a build on a cache miss and records the region in {@code pendingBuilds}
 * until {@code onRegionBuilt} clears it. The viewport diff reports a region as added once. So every way
 * {@code AdaptiveRegionManager.scheduleBuild} can end without calling {@code onRegionBuilt} left the client
 * with no data for the region until the 10 s backfill. These tests drive each ending deterministically:
 * a {@link HeldExecutor} holds the builds, the test advances a {@link TestClock}, runs the streaming cycle
 * and then runs whatever build the cycle asked for. The cycle counts are bounds on how many times the test
 * asks, not time bounds; there is no sleep and no backfill thread.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RegionBuildRetryTest {

    private static final int MAX_CYCLES = 20;

    private TestClock clock;
    private RegionCache cache;
    private Rig rig;

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000_000L);
        clock.setTime(1000L);
        cache = new RegionCache(16 * 1024 * 1024L, Duration.ofMillis(5000L));
    }

    @AfterEach
    void tearDown() {
        if (rig != null) {
            rig.close();
        }
        cache.close();
    }

    /** A builder whose next {@code failures} calls fail in the chosen way, then build normally. */
    static class ScriptedBuilder extends RegionBuilder {
        enum Failure { QUEUE_FULL, CIRCUIT_OPEN, ERROR_FUTURE }

        final AtomicInteger calls = new AtomicInteger();
        volatile int failures;
        volatile Failure failure = Failure.QUEUE_FULL;

        ScriptedBuilder(HeldExecutor held) {
            super(1, 5, 10, 64, 60_000L, 3, held);
        }

        @Override
        public CompletableFuture<BuiltRegion> build(BuildRequest request)
        throws BuildQueueFullException, CircuitBreakerOpenException {
            calls.incrementAndGet();
            if (failures > 0) {
                failures--;
                switch (failure) {
                    case QUEUE_FULL -> throw new BuildQueueFullException("scripted: queue full");
                    case CIRCUIT_OPEN -> throw new CircuitBreakerOpenException("scripted: circuit open");
                    case ERROR_FUTURE -> {
                        return CompletableFuture.failedFuture(new IOException("scripted: build failed"));
                    }
                }
            }
            return super.build(request);
        }
    }

    /** Manager, builder, cache, streamer and one connected client around the held executor. */
    private class Rig implements AutoCloseable {
        final HeldExecutor held = new HeldExecutor();
        final RegionBuilder builder;
        final AdaptiveRegionManager manager;
        final RegionStreamer streamer;
        final RegionStreamerStreamingTest.FakeWsContext ctx = new RegionStreamerStreamingTest.FakeWsContext("retry-session");
        final RegionId region;

        Rig(java.util.function.Function<HeldExecutor, RegionBuilder> builderFactory) {
            var serverConfig = RenderingServerConfig.testing();   // regionLevel 2: 4 regions per axis, size 256
            var streamingConfig = StreamingConfig.testing();
            builder = builderFactory.apply(held);
            manager = new AdaptiveRegionManager(serverConfig);
            manager.setClock(clock);
            manager.setBuilder(builder);
            manager.setCache(cache);
            manager.updateEntity("entity-1", 32f, 32f, 32f, "PREY");
            region = manager.regionForPosition(32f, 32f, 32f);

            var tracker = new ViewportTracker(manager, streamingConfig);
            tracker.setClock(clock);
            streamer = new RegionStreamer(tracker, cache, manager, streamingConfig);
            streamer.setClock(clock);
            manager.setRegionStreamer(streamer);

            streamer.onConnectInternal(ctx);
            streamer.onMessageInternal(ctx, """
                {"type": "REGISTER_CLIENT", "clientId": "retry-client",
                 "viewport": {"eye": {"x": 128, "y": 128, "z": 90}, "lookAt": {"x": 128, "y": 128, "z": 128},
                              "up": {"x": 0, "y": 1, "z": 0}, "fovY": 1.5, "aspectRatio": 1.0,
                              "nearPlane": 1.0, "farPlane": 2000.0}}
                """);
            assertFalse(ctx.wasClosed);
        }

        /** One streaming cycle (50 ms of test time, so a buffered frame flushes), then the builds it asked for. */
        void step() {
            clock.advance(60L);
            streamer.streamingCycle();
            held.runAll();
        }

        /** Steps until the client has received a frame, at most MAX_CYCLES times; returns whether it did. */
        boolean stepUntilDelivered() {
            for (int cycle = 0; cycle < MAX_CYCLES && ctx.sentBinaryFrames.isEmpty(); cycle++) {
                step();
            }
            // One more cycle flushes a frame the last build buffered.
            clock.advance(60L);
            streamer.streamingCycle();
            return !ctx.sentBinaryFrames.isEmpty();
        }

        RegionCache.CacheKey key() {
            return new RegionCache.CacheKey(region, 0);
        }

        @Override
        public void close() {
            held.runAll();
            builder.close();
        }
    }

    private ScriptedBuilder scripted() {
        return (ScriptedBuilder) rig.builder;
    }

    private void rigWithScriptedBuilder(ScriptedBuilder.Failure failure, int failures) {
        rig = new Rig(held -> {
            var b = new ScriptedBuilder(held);
            b.failure = failure;
            b.failures = failures;
            return b;
        });
    }

    // ----- non-success exits of scheduleBuild -----

    @Test
    void queueFull_clientReceivesRegionOnceQueueDrains() throws Exception {
        rig = new Rig(held -> new RegionBuilder(1, 1, 10, 64, 60_000L, 3, held));
        // Another region's visible build fills the one-slot queue; the executor holds it.
        var other = rig.manager.regionForPosition(900f, 900f, 900f);
        rig.builder.build(new RegionBuilder.BuildRequest(other, List.of(new Point3f(900f, 900f, 900f)),
                                                         rig.manager.boundsForRegion(other), 0, true,
                                                         RegionBuilder.BuildType.ESVO, 1000L));

        clock.advance(60L);
        rig.streamer.streamingCycle();
        assertEquals(0, cache.getStats().totalCount(), "the queue is full: nothing is built yet");
        assertEquals(0, rig.streamer.pendingBuildCount(),
                     "a build the queue refused must not stay recorded as pending");

        rig.held.runAll();   // the filler finishes and frees the slot
        assertTrue(rig.stepUntilDelivered(),
                   "the region must reach the client once the queue has room, without waiting for the backfill");
        assertTrue(cache.get(rig.key()).isPresent());
    }

    @Test
    void circuitOpen_clientReceivesRegionOnceCircuitCloses() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.CIRCUIT_OPEN, 1);

        clock.advance(60L);
        rig.streamer.streamingCycle();
        assertEquals(1, scripted().calls.get());
        assertEquals(0, rig.streamer.pendingBuildCount(),
                     "a build refused by an open circuit must not stay recorded as pending");

        assertTrue(rig.stepUntilDelivered(), "the region must reach the client once builds are accepted again");
        assertEquals(2, scripted().calls.get(), "one refused request and one retry");
    }

    @Test
    void buildError_clientReceivesRegionAfterRetry() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.ERROR_FUTURE, 1);

        clock.advance(60L);
        rig.streamer.streamingCycle();
        assertEquals(1, scripted().calls.get());
        assertEquals(0, rig.streamer.pendingBuildCount(), "a failed build must not stay recorded as pending");

        assertTrue(rig.stepUntilDelivered(), "the region must reach the client after the failed build is retried");
        assertEquals(2, scripted().calls.get(), "one failed build and one retry");
    }

    @Test
    void emptyRegion_doesNotStayPending() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        rig.manager.removeEntity("entity-1");   // the region keeps its state but holds no entity

        clock.advance(60L);
        rig.streamer.streamingCycle();

        assertEquals(0, rig.held.heldCount(), "an empty region is not built");
        assertEquals(0, rig.streamer.pendingBuildCount(), "a skipped build must not stay recorded as pending");
    }

    @Test
    void regionCachedAndCurrent_doesNotStayPending() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        clock.advance(60L);
        rig.streamer.streamingCycle();   // cache miss: the build is requested and held
        assertEquals(1, rig.streamer.pendingBuildCount());

        // The region is built and cached by someone else (a backfill) before the held request is scheduled
        // again: scheduleBuild then skips it, and the streamer must still be told.
        var built = new RegionBuilder.BuiltRegion(rig.region, 0, RegionBuilder.BuildType.ESVO,
                                                  new byte[]{1, 2, 3, 4}, false, 1L, 1000L, 1L);
        cache.put(rig.key(), RegionCache.CachedRegion.from(built, 1000L));
        rig.manager.getRegionState(rig.region).dirty().set(false);
        rig.manager.scheduleBuild(rig.region, true);

        assertEquals(0, rig.streamer.pendingBuildCount(),
                     "a request skipped because the region is cached and current must not stay recorded as pending");
    }

    // ----- retry bound -----

    @Test
    void failingRegion_isRetriedAtMostMaxBuildRetriesTimes() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, Integer.MAX_VALUE);

        for (int cycle = 0; cycle < MAX_CYCLES; cycle++) {
            rig.step();
        }

        assertEquals(1 + RegionStreamer.MAX_BUILD_RETRIES, scripted().calls.get(),
                     "one request and then MAX_BUILD_RETRIES retries; a region that keeps failing must not spin");
        assertEquals(0, rig.streamer.pendingBuildCount());
        assertTrue(rig.ctx.sentBinaryFrames.isEmpty());

        // A region that gave up can still be built later, by the backfill.
        scripted().failures = 0;
        rig.manager.scheduleBuild(rig.region, false);
        rig.held.runAll();
        assertTrue(cache.get(rig.key()).isPresent(), "a later backfill still builds the region");
    }

    // ----- stale discard -----

    @Test
    void staleBuild_isRebuiltAtTheNewModificationCount() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        clock.advance(60L);
        rig.streamer.streamingCycle();
        assertEquals(1, rig.held.heldCount());

        rig.manager.updateEntity("entity-2", 33f, 33f, 32f, "PREY");   // while the build is held
        rig.held.runAll();   // the build finishes stale and is discarded; the manager asks for another

        assertTrue(rig.stepUntilDelivered(), "the client must receive the region without waiting for the backfill");
        var cached = cache.get(rig.key()).orElseThrow().builtRegion();
        assertEquals(2, rig.builder.getTotalBuilds(), "the stale build and the rebuild");
        assertEquals(1L, cached.buildVersion(), "the discarded build took no version");
        assertFalse(rig.manager.getRegionState(rig.region).dirty().get(), "the rebuild was current");
    }

    @Test
    void constantlyChangingRegion_shipsAStaleBuildAfterMaxStaleDiscards() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        clock.advance(60L);
        rig.streamer.streamingCycle();
        assertEquals(1, rig.held.heldCount());

        // Every build is overtaken by an update before it finishes.
        for (int i = 0; i < MAX_CYCLES && cache.getStats().totalCount() == 0; i++) {
            rig.manager.updateEntity("entity-1", 32f + i, 32f, 32f, "PREY");
            rig.held.runOne();   // this build only; the rebuild it asks for waits for the next update
        }

        assertEquals(1, cache.getStats().totalCount(), "a region that never settles must still ship a build");
        assertEquals(1 + AdaptiveRegionManager.MAX_STALE_DISCARDS, rig.builder.getTotalBuilds(),
                     "MAX_STALE_DISCARDS discarded builds, then the next one is kept");
        assertTrue(rig.manager.getRegionState(rig.region).dirty().get(),
                   "the kept build is stale, so the region stays dirty for the next rebuild");
        assertTrue(rig.stepUntilDelivered(), "the client receives the kept build");
    }

    // ----- a cached region whose entities moved -----

    @Test
    void cachedRegionWhoseEntitiesMoved_isRebuiltAndPushed() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertTrue(rig.stepUntilDelivered());
        assertEquals(1L, cache.get(rig.key()).orElseThrow().builtRegion().buildVersion());
        var framesBefore = rig.ctx.sentBinaryFrames.size();

        rig.manager.updateEntity("entity-1", 40f, 40f, 40f, "PREY");   // the entity moves: region is dirty
        rig.manager.backfillDirtyRegions();                           // what the periodic backfill does
        rig.held.runAll();

        assertEquals(2L, cache.get(rig.key()).orElseThrow().builtRegion().buildVersion(),
                     "a dirty region must be rebuilt even though an older build is cached");
        rig.step();
        assertTrue(rig.ctx.sentBinaryFrames.size() > framesBefore, "the viewing client receives the new build");
    }
}
