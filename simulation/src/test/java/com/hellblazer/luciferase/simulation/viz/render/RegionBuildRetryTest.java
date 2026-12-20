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

        /** One cycle of test time, then the streaming cycle; no held build is run. */
        void cycleAfter(long ms) {
            clock.advance(ms);
            streamer.streamingCycle();
        }

        /** The client turns its camera away from the region. */
        void lookAway() {
            streamer.onMessageInternal(ctx, """
                {"type": "UPDATE_VIEWPORT", "clientId": "retry-client",
                 "viewport": {"eye": {"x": 900, "y": 900, "z": 900}, "lookAt": {"x": 1000, "y": 1000, "z": 1000},
                              "up": {"x": 0, "y": 1, "z": 0}, "fovY": 0.3, "aspectRatio": 1.0,
                              "nearPlane": 1.0, "farPlane": 2000.0}}
                """);
        }

        /** The client turns its camera back to the region. */
        void lookBack() {
            streamer.onMessageInternal(ctx, """
                {"type": "UPDATE_VIEWPORT", "clientId": "retry-client",
                 "viewport": {"eye": {"x": 128, "y": 128, "z": 90}, "lookAt": {"x": 128, "y": 128, "z": 128},
                              "up": {"x": 0, "y": 1, "z": 0}, "fovY": 1.5, "aspectRatio": 1.0,
                              "nearPlane": 1.0, "farPlane": 2000.0}}
                """);
        }

        /** A second client that sees the same region. */
        RegionStreamerStreamingTest.FakeWsContext connectSecondClient() {
            var second = new RegionStreamerStreamingTest.FakeWsContext("retry-session-2");
            streamer.onConnectInternal(second);
            streamer.onMessageInternal(second, """
                {"type": "REGISTER_CLIENT", "clientId": "retry-client-2",
                 "viewport": {"eye": {"x": 128, "y": 128, "z": 90}, "lookAt": {"x": 128, "y": 128, "z": 128},
                              "up": {"x": 0, "y": 1, "z": 0}, "fovY": 1.5, "aspectRatio": 1.0,
                              "nearPlane": 1.0, "farPlane": 2000.0}}
                """);
            return second;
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

        // Every cycle comes after the longest backoff, so each one is due: the bound is the retry budget,
        // not the clock.
        for (int cycle = 0; cycle < 2 * RegionStreamer.MAX_BUILD_RETRIES + 5; cycle++) {
            rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);
            rig.held.runAll();
        }

        assertEquals(1 + RegionStreamer.MAX_BUILD_RETRIES, scripted().calls.get(),
                     "one request and then MAX_BUILD_RETRIES retries; a region that keeps failing must not spin");
        assertEquals(1L, rig.streamer.buildRetriesExhaustedCount(),
                     "the run that used every retry is counted once, not once per cycle");
        assertEquals(0, rig.streamer.pendingBuildCount());
        assertTrue(rig.ctx.sentBinaryFrames.isEmpty());

        // A region that gave up can still be built later, by the backfill.
        scripted().failures = 0;
        rig.manager.scheduleBuild(rig.region, false);
        rig.held.runAll();
        assertTrue(cache.get(rig.key()).isPresent(), "a later backfill still builds the region");
    }

    /** Luciferase-n4pik: the wait between asks grows, so a region behind an open circuit is not asked every cycle. */
    @Test
    void failingRegion_isAskedAgainOnlyAfterTheBackoff() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, Integer.MAX_VALUE);
        assertEquals(100L, RegionStreamer.retryDelayMs(1));
        assertEquals(200L, RegionStreamer.retryDelayMs(2));
        assertEquals(RegionStreamer.BUILD_RETRY_MAX_MS, RegionStreamer.retryDelayMs(RegionStreamer.MAX_BUILD_RETRIES));

        rig.cycleAfter(60L);                       // t=60: the first request fails
        assertEquals(1, scripted().calls.get());
        rig.cycleAfter(60L);                       // t=120: 100 ms have not passed since the failure
        assertEquals(1, scripted().calls.get(), "still waiting out the first backoff");
        rig.cycleAfter(60L);                       // t=180: due
        assertEquals(2, scripted().calls.get());
        for (int i = 0; i < 3; i++) {              // t=240, 300, 360: the second backoff is 200 ms
            rig.cycleAfter(60L);
            assertEquals(2, scripted().calls.get(), "still waiting out the second backoff at +" + (i + 1) * 60);
        }
        rig.cycleAfter(60L);                       // t=420: due
        assertEquals(3, scripted().calls.get());
        assertEquals(1, rig.manager.getRegionState(rig.region).entities().size());
    }

    /** Luciferase-n4pik: a client that newly sees a region that ran out of retries gets a fresh run. */
    @Test
    void newViewer_restartsTheRetriesOfAnExhaustedRegion() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, Integer.MAX_VALUE);
        for (int cycle = 0; cycle < 2 * RegionStreamer.MAX_BUILD_RETRIES + 5; cycle++) {
            rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);
        }
        int exhaustedCalls = scripted().calls.get();
        assertEquals(1 + RegionStreamer.MAX_BUILD_RETRIES, exhaustedCalls);

        var second = rig.connectSecondClient();
        assertFalse(second.wasClosed);
        rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);

        assertTrue(scripted().calls.get() > exhaustedCalls,
                   "the new viewer's cycle must ask for the region again");
        assertEquals(1L, rig.streamer.buildRetriesExhaustedCount(), "the first run was counted once");
    }

    /**
     * The backfill builds only dirty regions. A region that is clean (built, then its cache entry evicted) and
     * whose on-demand builds all fail would be stranded once the retries run out, so exhaustion marks it dirty.
     */
    @Test
    void exhaustedRetries_markTheRegionDirty_soTheBackfillBuildsIt() {
        rig = new Rig(held -> new ScriptedBuilder(held));
        assertTrue(rig.stepUntilDelivered());
        assertFalse(rig.manager.getRegionState(rig.region).dirty().get(), "control: built, so clean");
        cache.invalidate(rig.key());   // evicted
        scripted().failure = ScriptedBuilder.Failure.QUEUE_FULL;
        scripted().failures = Integer.MAX_VALUE;
        rig.lookAway();                // the viewport diff reports a region once: the client must see it anew
        rig.cycleAfter(60L);
        rig.lookBack();

        for (int cycle = 0; cycle < 2 * RegionStreamer.MAX_BUILD_RETRIES + 5; cycle++) {
            rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);
        }

        assertEquals(1L, rig.streamer.buildRetriesExhaustedCount());
        assertTrue(rig.manager.getRegionState(rig.region).dirty().get(), "left to the backfill, which sees only dirty regions");
        scripted().failures = 0;
        rig.manager.backfillDirtyRegions();
        rig.held.runAll();
        assertTrue(cache.get(rig.key()).isPresent(), "the backfill rebuilt the stranded region");
    }

    /** Once out of retries the streamer stops asking, even if the builder would now succeed. */
    @Test
    void exhaustedRegion_isNotAskedAgain_evenWhenTheBuilderWouldNowSucceed() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, Integer.MAX_VALUE);
        for (int cycle = 0; cycle < 2 * RegionStreamer.MAX_BUILD_RETRIES + 5; cycle++) {
            rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);
        }
        int calls = scripted().calls.get();
        scripted().failures = 0;   // the builder would build now

        for (int cycle = 0; cycle < 5; cycle++) {
            rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);
            rig.held.runAll();
        }

        assertEquals(calls, scripted().calls.get(), "an exhausted region is not requested again by the streaming cycle");
        assertTrue(rig.ctx.sentBinaryFrames.isEmpty());
    }

    /**
     * Retry state of a region nobody views is dropped once its last failure is older than the longest backoff, so
     * the map holds no entry for a region that stopped failing or stopped being viewed.
     */
    @Test
    void retryState_ofARegionNobodyViews_isSweptAwayOnceItsLastFailureIsOld() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, Integer.MAX_VALUE);
        rig.cycleAfter(60L);
        assertEquals(1, rig.streamer.buildRetryStateCount(), "control: the failed request left retry state");

        rig.lookAway();
        rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);

        assertEquals(0, rig.streamer.buildRetryStateCount(), "nobody sees the region and its last failure is old");
    }

    /**
     * A client that looks away from a failing region and back must not restart its backoff: that would let a
     * camera move drive the build rate. The state stays while the last failure is younger than the longest backoff,
     * and a look-back inside the window is held to the schedule.
     */
    @Test
    void lookingAwayAndBack_doesNotRestartTheBackoffOfAFailingRegion() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, Integer.MAX_VALUE);
        rig.cycleAfter(60L);                       // t=60: the first request fails
        assertEquals(1, scripted().calls.get());
        rig.cycleAfter(60L);
        rig.cycleAfter(60L);                       // t=180: due, the second request fails
        assertEquals(2, scripted().calls.get());

        rig.lookAway();
        rig.cycleAfter(60L);
        assertEquals(1, rig.streamer.buildRetryStateCount(), "a young failure keeps its state when nobody views the region");
        rig.lookBack();
        rig.cycleAfter(60L);

        assertEquals(2, scripted().calls.get(), "the look-back did not ask again: the 200 ms backoff has not passed");
        assertEquals(1, rig.streamer.buildRetryStateCount());

        rig.cycleAfter(200L);                      // the backoff has passed
        assertEquals(3, scripted().calls.get(), "and the region is asked for again on schedule");
    }

    /** An exhausted region stays exhausted for a client that looks back within the window; after it, a fresh run. */
    @Test
    void lookingBackAfterExhaustion_restartsTheRunOnlyOutsideTheWindow() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, Integer.MAX_VALUE);
        for (int cycle = 0; cycle < 2 * RegionStreamer.MAX_BUILD_RETRIES && rig.streamer.buildRetriesExhaustedCount() == 0; cycle++) {
            rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);
        }
        assertEquals(1L, rig.streamer.buildRetriesExhaustedCount(), "control: the run is exhausted, in the cycle just run");
        int exhaustedCalls = scripted().calls.get();

        rig.lookAway();
        rig.cycleAfter(60L);
        rig.lookBack();
        rig.cycleAfter(60L);
        assertEquals(exhaustedCalls, scripted().calls.get(), "inside the window the exhausted region is not asked for again");

        rig.lookAway();
        rig.cycleAfter(RegionStreamer.BUILD_RETRY_MAX_MS + 1);
        rig.lookBack();
        rig.cycleAfter(60L);
        assertTrue(scripted().calls.get() > exhaustedCalls, "outside the window a new look starts a fresh run");
    }

    /**
     * A retry is deferred from a callback thread. If the client turns away and a streaming cycle drains between the
     * pin and the deferred entry, the entry must still release the pin on its next drain.
     */
    @Test
    void retryDeferredWhileTheClientTurnsAway_doesNotLeakItsPin() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertTrue(rig.stepUntilDelivered());
        assertEquals(1, cache.getStats().pinnedCount(), "control: the delivered region is pinned");

        rig.streamer.betweenPinAndDeferHook = () -> {
            rig.lookAway();
            rig.streamer.streamingCycle();   // the cycle that drains and unpins runs inside the window
        };
        rig.streamer.onBuildNotCompleted(rig.region, true);
        rig.cycleAfter(60L);                 // the entry published after the window is drained here

        assertEquals(0, cache.getStats().pinnedCount(), "no pin is left for a region the client no longer sees");
    }

    /** Luciferase-n4pik: a failed backfill build is not the streamer's request and must not touch its state. */
    @Test
    void failedBackfillBuild_doesNotClearTheStreamersPendingRequest() {
        rig = new Rig(held -> new RegionBuilder(1, 1, 10, 64, 60_000L, 3, held));
        rig.cycleAfter(60L);   // the streamer requests a visible build; it fills the one-slot queue and is held
        assertEquals(1, rig.streamer.pendingBuildCount());
        assertEquals(1, rig.held.heldCount());

        rig.manager.scheduleBuild(rig.region, false);   // a backfill build for the same region: queue full

        assertEquals(1, rig.streamer.pendingBuildCount(),
                     "the streamer's own request is still in flight, so it must stay pending");
        assertEquals(1, rig.held.heldCount(), "no second build was started");
        rig.held.runAll();
        assertTrue(rig.stepUntilDelivered());
    }

    /** Luciferase-n4pik: a cached, clean region met by a request is offered to the waiting client again. */
    @Test
    void cachedAndCurrent_isOfferedToTheClientAgain() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        rig.cycleAfter(60L);   // cache miss: the build is requested and held
        var built = new RegionBuilder.BuiltRegion(rig.region, 0, RegionBuilder.BuildType.ESVO,
                                                  new byte[]{1, 2, 3, 4}, false, 1L, 1000L, 1L);
        cache.put(rig.key(), RegionCache.CachedRegion.from(built, 1000L));   // finished before the request was scheduled
        rig.manager.getRegionState(rig.region).dirty().set(false);
        rig.manager.scheduleBuild(rig.region, true);   // skipped: cached and current
        // The build held from the first cycle never runs, so the cached frame can reach the client only through the
        // retry the skipped request asked for. Without the retry the client would wait for a build nobody will do.
        rig.held.discardAll();

        assertTrue(rig.stepUntilDelivered(), "the client must be offered the cached frame it was waiting for");
    }

    // ----- a region that emptied or refilled (Luciferase-7qreh) -----

    private static int nodeCount(RegionBuilder.BuiltRegion built) throws IOException {
        var raw = built.compressed() ? SerializationUtils.decompress(built.serializedData()) : built.serializedData();
        return SerializationUtils.deserializeESVO(raw).getNodeIndices().length;
    }

    @Test
    void emptiedRegion_clientReceivesAnEmptyFrame() throws Exception {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertTrue(rig.stepUntilDelivered());
        assertTrue(nodeCount(cache.get(rig.key()).orElseThrow().builtRegion()) > 0, "control: the first frame has voxels");
        int framesBefore = rig.ctx.sentBinaryFrames.size();

        rig.manager.removeEntity("entity-1");   // the last entity leaves the region
        assertEquals(1, rig.held.heldCount(), "a client views the region, so it is rebuilt now, not at the backfill");
        rig.held.runAll();

        var cached = cache.get(rig.key()).orElseThrow().builtRegion();
        assertEquals(0, nodeCount(cached), "the cached frame of an emptied region has no voxels");
        assertEquals(2L, cached.buildVersion(), "the empty frame is newer than the one it replaces");
        assertFalse(rig.manager.getRegionState(rig.region).dirty().get());
        rig.step();
        assertTrue(rig.ctx.sentBinaryFrames.size() > framesBefore, "the client receives the empty frame");
    }

    /** The last entity of a built region moves to another region: the region is emptied, and its viewers are told. */
    @Test
    void entityMovingOutOfASingleEntityRegion_rebuildsTheEmptiedRegionForItsViewers() throws Exception {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertTrue(rig.stepUntilDelivered());
        assertTrue(nodeCount(cache.get(rig.key()).orElseThrow().builtRegion()) > 0);

        rig.manager.updateEntity("entity-1", 700f, 700f, 700f, "PREY");   // crosses into another region

        assertEquals(1, rig.held.heldCount(), "the emptied region is rebuilt now, not at the backfill");
        rig.held.runAll();
        assertEquals(0, nodeCount(cache.get(rig.key()).orElseThrow().builtRegion()),
                     "the cached frame of the region the entity left has no voxels");
    }

    @Test
    void refilledRegion_clientReceivesItWithoutWaitingForTheBackfill() throws Exception {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertTrue(rig.stepUntilDelivered());
        rig.manager.removeEntity("entity-1");
        rig.held.runAll();
        assertEquals(0, nodeCount(cache.get(rig.key()).orElseThrow().builtRegion()));
        int framesBefore = rig.ctx.sentBinaryFrames.size();

        rig.manager.updateEntity("entity-9", 40f, 40f, 40f, "PREY");   // the herd comes back
        assertEquals(1, rig.held.heldCount(), "the refill triggers a build; no backfill ran");
        rig.held.runAll();

        var cached = cache.get(rig.key()).orElseThrow().builtRegion();
        assertTrue(nodeCount(cached) > 0, "the refilled region has voxels again");
        assertEquals(3L, cached.buildVersion());
        rig.step();
        assertTrue(rig.ctx.sentBinaryFrames.size() > framesBefore, "the client receives the refilled region");
    }

    @Test
    void emptiedRegionNoClientViews_isLeftToTheBackfill() throws Exception {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertTrue(rig.stepUntilDelivered());
        rig.lookAway();
        rig.step();   // the diff reports the region gone

        rig.manager.removeEntity("entity-1");
        assertEquals(0, rig.held.heldCount(), "no client views the region, so nothing is built now");
        assertTrue(rig.manager.getRegionState(rig.region).dirty().get());

        rig.manager.backfillDirtyRegions();   // the periodic backfill
        rig.held.runAll();
        assertEquals(0, nodeCount(cache.get(rig.key()).orElseThrow().builtRegion()),
                     "the backfill replaces the cached frame with the empty one");
    }

    // ----- entity change racing a build's dirty clear (Luciferase-n4pik) -----

    @Test
    void changeBetweenTheCheckAndTheDirtyClear_leavesTheRegionDirty() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        rig.cycleAfter(60L);
        assertEquals(1, rig.held.heldCount());
        rig.manager.beforeDirtyClearHook = () -> rig.manager.updateEntity("entity-2", 33f, 33f, 32f, "PREY");

        rig.held.runAll();

        assertTrue(rig.manager.getRegionState(rig.region).dirty().get(),
                   "a change the build did not include must leave the region dirty for the next rebuild");
        assertNull(rig.manager.beforeDirtyClearHook, "the hook fired");
    }

    @Test
    void staleDiscardRun_endsWhenTheRebuildIsNotCompleted() {
        rigWithScriptedBuilder(ScriptedBuilder.Failure.QUEUE_FULL, 0);
        rig.cycleAfter(60L);
        assertEquals(1, rig.held.heldCount());
        rig.manager.updateEntity("entity-2", 33f, 33f, 32f, "PREY");   // overtakes the held build
        scripted().failures = 1;                                       // the rebuild is refused

        rig.held.runAll();

        assertEquals(0, rig.manager.getRegionState(rig.region).staleDiscards().get(),
                     "a rebuild that never ran ends the run of stale discards");
    }

    // ----- deferred retry for a region the client has left (Luciferase-n4pik) -----

    @Test
    void retryDeferredAfterTheClientLookedAway_isNotSentAndReleasesItsPin() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertTrue(rig.stepUntilDelivered());
        assertEquals(1, cache.getStats().pinnedCount(), "control: the delivered region is pinned");
        int framesBefore = rig.ctx.sentBinaryFrames.size();

        rig.streamer.onBuildNotCompleted(rig.region, true);   // defers the retry; the client still sees the region
        // The client turns away between the diff of the next cycle and the drain of its deferred regions.
        rig.streamer.deferredDrainHook = rig::lookAway;
        rig.cycleAfter(60L);

        assertEquals(framesBefore, rig.ctx.sentBinaryFrames.size(), "a region the client no longer sees is not sent");
        assertEquals(0, cache.getStats().pinnedCount(), "its pin is released with the deferral");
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

    /** Luciferase-n4pik: the backfill reports how many builds each run asked for. */
    @Test
    void backfill_countsTheBuildsItSchedules() {
        rig = new Rig(held -> new RegionBuilder(1, 5, 10, 64, 60_000L, 3, held));
        assertEquals(0, rig.manager.backfillRuns());

        rig.manager.backfillDirtyRegions();   // entity-1's region is dirty

        assertEquals(1, rig.manager.backfillRuns());
        assertEquals(1, rig.manager.lastBackfillScheduled());
        assertEquals(1, rig.manager.backfillBuildsScheduled());
        assertEquals(0, rig.manager.backfillRegionsSkipped());
        rig.held.runAll();
        rig.manager.backfillDirtyRegions();   // clean now: nothing found, nothing counted
        assertEquals(1, rig.manager.backfillRuns());
    }
}
