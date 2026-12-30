/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for RegionStreamer WebSocket handler.
 * Day 5: Core handler lifecycle (Tests 1-9)
 * Day 6: Streaming loop (Tests 10-18)
 *
 * @author hal.hildebrand
 */
class RegionStreamerTest {

    private RegionStreamer streamer;
    private ViewportTracker viewportTracker;
    private AdaptiveRegionManager regionManager;
    private StreamingConfig config;
    private TestClock testClock;

    @BeforeEach
    void setUp() {
        testClock = new TestClock(1_000_000L);
        testClock.setTime(1000L);

        var serverConfig = RenderingServerConfig.testing();
        regionManager = new AdaptiveRegionManager(serverConfig);

        config = StreamingConfig.testing();
        viewportTracker = new ViewportTracker(regionManager, config);
        viewportTracker.setClock(testClock);

        // RegionCache and RegionBuilder not needed for Day 5 tests (used in Day 6 streaming)
        streamer = new RegionStreamer(viewportTracker, null, regionManager, config);
        streamer.setClock(testClock);
    }

    // ===== PHASE 1: Lifecycle Tests (1-3) =====

    /**
     * Test 1: onConnect creates session and registers client with ViewportTracker.
     */
    @Test
    void testOnConnect_createsSession() {
        var ctx = new FakeWsContext("session-1");

        streamer.onConnectInternal(ctx);

        assertEquals(1, streamer.connectedClientCount(), "Should have 1 connected client");
        assertEquals(1, viewportTracker.clientCount(), "ViewportTracker should have 1 registered client");
        assertFalse(ctx.wasClosed, "Connection should not be closed");
    }

    /**
     * Test 2: REGISTER_CLIENT message transitions state and registers with ViewportTracker.
     */
    @Test
    void testRegisterClient_message() {
        var ctx = new FakeWsContext("session-2");
        streamer.onConnectInternal(ctx);

        var registerJson = """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "client-123",
                "viewport": {
                    "eye": {"x": 512, "y": 512, "z": 100},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;

        regionManager.updateEntity("e1", 512f, 512f, 512f, "PREY");
        streamer.onMessageInternal(ctx, registerJson);

        // ViewportTracker should have the viewport registered
        var visible = viewportTracker.visibleRegions("session-2");
        assertEquals(java.util.List.of(regionManager.regionForPosition(512f, 512f, 512f)),
                     visible.stream().map(v -> v.regionId()).toList(), "the registered viewport sees the region ahead");
    }

    /**
     * A REGISTER_CLIENT whose eye equals its lookAt has no direction: the client gets an ERROR instead of
     * a session that silently streams nothing (Luciferase-x1was, the voxel-viewer registered this way).
     */
    @Test
    void testRegisterClient_eyeEqualToLookAt_getsAnError() {
        var ctx = new FakeWsContext("session-2b");
        streamer.onConnectInternal(ctx);

        streamer.onMessageInternal(ctx, """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "client-degenerate",
                "viewport": {
                    "eye": {"x": 0, "y": 0, "z": 0},
                    "lookAt": {"x": 0, "y": 0, "z": 0},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047, "aspectRatio": 1.777, "nearPlane": 0.1, "farPlane": 1000.0
                }
            }
            """);

        assertEquals(1, ctx.sentMessages.size(), "exactly one reply");
        assertTrue(ctx.sentMessages.get(0).contains("ERROR"), ctx.sentMessages.get(0));
        assertTrue(ctx.sentMessages.get(0).contains("eye and lookAt"), ctx.sentMessages.get(0));
    }

    /**
     * Test 3: onClose removes session and unregisters from ViewportTracker.
     */
    @Test
    void testOnClose_cleansUpSession() {
        var ctx = new FakeWsContext("session-3");
        streamer.onConnectInternal(ctx);

        streamer.onCloseInternal(ctx, 1000, "Normal close");

        assertEquals(0, streamer.connectedClientCount(), "Should have 0 connected clients");
        assertEquals(0, viewportTracker.clientCount(), "ViewportTracker should have 0 clients");
    }

    // ===== PHASE 3: UPDATE_VIEWPORT Tests (4-6) =====

    /**
     * Test 4: UPDATE_VIEWPORT message updates viewport in ViewportTracker.
     */
    @Test
    void testUpdateViewport_updatesTracker() {
        var ctx = new FakeWsContext("session-4");
        streamer.onConnectInternal(ctx);

        // First register
        var registerJson = """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "client-456",
                "viewport": {
                    "eye": {"x": 512, "y": 512, "z": 100},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;
        regionManager.updateEntity("e1", 512f, 512f, 512f, "PREY");
        streamer.onMessageInternal(ctx, registerJson);

        // Then update viewport
        var updateJson = """
            {
                "type": "UPDATE_VIEWPORT",
                "clientId": "client-456",
                "viewport": {
                    "eye": {"x": 256, "y": 256, "z": 50},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;
        streamer.onMessageInternal(ctx, updateJson);

        // ViewportTracker should have updated viewport
        var visible = viewportTracker.visibleRegions("session-4");
        assertEquals(1, visible.size(), "the region stays in view");
        var bounds = regionManager.boundsForRegion(regionManager.regionForPosition(512f, 512f, 512f));
        float dx = bounds.centerX() - 256f, dy = bounds.centerY() - 256f, dz = bounds.centerZ() - 50f;
        assertEquals((float) Math.sqrt(dx * dx + dy * dy + dz * dz), visible.get(0).distance(), 1e-3f,
                     "distance is measured from the updated eye");
    }

    /**
     * Test 5: UPDATE_VIEWPORT with missing clientId field sends ERROR.
     */
    @Test
    void testUpdateViewport_missingClientId() {
        var ctx = new FakeWsContext("session-5");
        streamer.onConnectInternal(ctx);

        var updateJson = """
            {
                "type": "UPDATE_VIEWPORT",
                "viewport": {
                    "eye": {"x": 256, "y": 256, "z": 50},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;
        streamer.onMessageInternal(ctx, updateJson);

        // Should send ERROR response
        assertEquals(1, ctx.sentMessages.size(), "Should send exactly 1 error message");
        var errorMessage = ctx.sentMessages.get(0);
        assertTrue(errorMessage.contains("ERROR") || errorMessage.contains("error"),
            "Error response should contain 'ERROR' or 'error', got: " + errorMessage);
        assertTrue(errorMessage.contains("clientId"),
            "Error should mention missing 'clientId' field, got: " + errorMessage);
    }

    /**
     * Test 6: UPDATE_VIEWPORT with missing viewport field sends ERROR.
     */
    @Test
    void testUpdateViewport_missingViewport() {
        var ctx = new FakeWsContext("session-6");
        streamer.onConnectInternal(ctx);

        var updateJson = """
            {
                "type": "UPDATE_VIEWPORT",
                "clientId": "client-789"
            }
            """;
        streamer.onMessageInternal(ctx, updateJson);

        // Should send ERROR response
        assertEquals(1, ctx.sentMessages.size(), "Should send exactly 1 error message");
        var errorMessage = ctx.sentMessages.get(0);
        assertTrue(errorMessage.contains("ERROR") || errorMessage.contains("error"),
            "Error response should contain 'ERROR' or 'error', got: " + errorMessage);
        assertTrue(errorMessage.contains("viewport"),
            "Error should mention missing 'viewport' field, got: " + errorMessage);
    }

    // ===== PHASE 5: Error Handling Tests (7-9) =====

    /**
     * Test 7: Invalid JSON sends ERROR response.
     */
    @Test
    void testErrorHandling_invalidJson() {
        var ctx = new FakeWsContext("session-7");
        streamer.onConnectInternal(ctx);

        var invalidJson = "{ this is not valid JSON }";
        streamer.onMessageInternal(ctx, invalidJson);

        // Should send ERROR response
        assertEquals(1, ctx.sentMessages.size(), "Should send exactly 1 error message");
        var errorMessage = ctx.sentMessages.get(0);
        assertTrue(errorMessage.contains("ERROR") || errorMessage.contains("error"),
            "Error response should contain 'ERROR' or 'error', got: " + errorMessage);
        assertTrue(errorMessage.contains("Invalid JSON") || errorMessage.contains("JSON"),
            "Error should mention JSON parsing issue, got: " + errorMessage);
    }

    /**
     * Test 8: Unknown message type sends ERROR response.
     */
    @Test
    void testErrorHandling_unknownMessageType() {
        var ctx = new FakeWsContext("session-8");
        streamer.onConnectInternal(ctx);

        var unknownTypeJson = """
            {
                "type": "UNKNOWN_TYPE",
                "someData": "test"
            }
            """;
        streamer.onMessageInternal(ctx, unknownTypeJson);

        // Should send ERROR response
        assertEquals(1, ctx.sentMessages.size(), "Should send exactly 1 error message");
        var errorMessage = ctx.sentMessages.get(0);
        assertTrue(errorMessage.contains("ERROR") || errorMessage.contains("error"),
            "Error response should contain 'ERROR' or 'error', got: " + errorMessage);
        assertTrue(errorMessage.contains("Unknown message type") || errorMessage.contains("unknown"),
            "Error should mention unknown message type, got: " + errorMessage);
    }

    /**
     * Test 9: Missing 'type' field sends ERROR response.
     */
    @Test
    void testErrorHandling_missingTypeField() {
        var ctx = new FakeWsContext("session-9");
        streamer.onConnectInternal(ctx);

        var noTypeJson = """
            {
                "clientId": "client-123",
                "someData": "test"
            }
            """;
        streamer.onMessageInternal(ctx, noTypeJson);

        // Should send ERROR response
        assertEquals(1, ctx.sentMessages.size(), "Should send exactly 1 error message");
        var errorMessage = ctx.sentMessages.get(0);
        assertTrue(errorMessage.contains("ERROR") || errorMessage.contains("error"),
            "Error response should contain 'ERROR' or 'error', got: " + errorMessage);
        assertTrue(errorMessage.contains("type") || errorMessage.contains("missing"),
            "Error should mention missing 'type' field, got: " + errorMessage);
    }

    // ===== DAY 6: Streaming Loop Tests (10-18) =====

    /**
     * Test 10: start() launches streaming thread and sets streaming flag.
     */
    @Test
    void testStreamingStartStop() throws InterruptedException {
        assertFalse(streamer.isStreaming(), "Should not be streaming initially");

        var cycled = countCycles();
        streamer.start();
        assertTrue(streamer.isStreaming(), "Should be streaming after start()");
        assertTrue(cycled.await(10, TimeUnit.SECONDS), "the streaming loop runs");

        streamer.stop();
        assertFalse(streamer.isStreaming(), "Should stop streaming after stop()");
    }

    /**
     * Test 11: streamingCycle() runs periodically when streaming is active.
     */
    @Test
    void testStreamingCycle() throws Exception {
        var loop = new SteppedLoop();
        var sink = new SlowSinkContext("viewer");
        loop.fixture.addRegions(2);
        loop.fixture.connectSeeingEverything(sink);

        loop.start();
        loop.awaitPause();
        assertEquals(2, sink.received.size(), "the first cycle sends what is in view");

        loop.fixture.addRegion(2);
        loop.step();
        assertEquals(3, sink.received.size(), "a later cycle sends what has come into view since");
        assertEquals(loop.fixture.mortonCodes(), new java.util.HashSet<>(sink.receivedMortonCodes));

        loop.stop();
    }

    /**
     * Test 12: Streaming interval is respected (config.streamingIntervalMs()).
     */
    @Test
    void testStreamingInterval() throws Exception {
        var loop = new SteppedLoop();
        var sink = new SlowSinkContext("viewer");
        loop.fixture.connectSeeingEverything(sink);

        loop.start();
        loop.awaitPause();
        loop.fixture.addRegion(0);
        assertEquals(0, sink.received.size(), "nothing is sent while the loop waits out the interval");
        loop.step();
        assertEquals(1, sink.received.size(), "one cycle follows the wait");
        loop.step();

        var interval = StreamingConfig.testing().streamingIntervalMs();
        assertEquals(List.of(interval, interval, interval), loop.waits, "each wait is the configured interval");
        loop.stop();
    }

    /**
     * A streamer whose loop stops at every wait until the test lets it go on. What the loop wrote before a wait is
     * visible to the test once {@link #awaitPause()} returns.
     */
    private static class SteppedLoop {
        final StreamingFixture fixture = new StreamingFixture(20);
        final List<Long> waits = new ArrayList<>();
        private final java.util.concurrent.Semaphore waiting = new java.util.concurrent.Semaphore(0);
        private final java.util.concurrent.Semaphore resume = new java.util.concurrent.Semaphore(0);

        void start() {
            fixture.streamer.pause = millis -> {
                waits.add(millis);
                waiting.release();
                resume.acquire();
            };
            fixture.clock.advance(60L);   // past the 50 ms after which a client's buffer is flushed
            fixture.streamer.start();
        }

        void awaitPause() throws InterruptedException {
            assertTrue(waiting.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS), "no cycle ran");
        }

        /** Let one more cycle run. */
        void step() throws InterruptedException {
            fixture.clock.advance(60L);
            resume.release();
            awaitPause();
        }

        void stop() throws Exception {
            var stopped = java.util.concurrent.CompletableFuture.runAsync(fixture.streamer::stop);
            org.awaitility.Awaitility.await()
                                     .atMost(10, java.util.concurrent.TimeUnit.SECONDS)
                                     .until(() -> !fixture.streamer.isStreaming());
            resume.release();
            stopped.get(60, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    /** Test 13: regions that enter the viewport are sent, each once. */
    @Test
    void testViewportDiff_SendsAddedRegions() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(2);
        var sink = new SlowSinkContext("viewer");
        fixture.connectSeeingEverything(sink);

        fixture.cycle();
        fixture.cycle();   // an unchanged view sends nothing more

        assertEquals(2, sink.received.size());
        assertEquals(fixture.mortonCodes(), new java.util.HashSet<>(sink.receivedMortonCodes));
    }

    /** Test 14: a region that leaves the viewport is unpinned, and no frame is sent for it. */
    @Test
    void testViewportDiff_SkipsRemovedRegions() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(2);
        var sink = new SlowSinkContext("viewer");
        fixture.connectSeeingEverything(sink);
        fixture.cycle();
        assertEquals(2, sink.received.size());

        fixture.lookAway(sink);
        fixture.cycle();
        fixture.cycle();

        assertEquals(2, sink.received.size(), "nothing is sent for a removed region");
        assertEquals(0, fixture.cache.getStats().pinnedCount());
    }

    /** Test 15: a region that stays in view at a different level of detail is sent again. */
    @Test
    void testViewportDiff_HandleLODChanged() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);   // centred on (128, 128, 128)
        var sink = new SlowSinkContext("viewer");
        fixture.streamer.onConnectInternal(sink);
        fixture.lookFromZ(sink, "REGISTER_CLIENT", -1500f);   // 1628 away: the coarsest level
        fixture.cycle();
        assertEquals(1, sink.received.size());

        fixture.lookFromZ(sink, "UPDATE_VIEWPORT", -1400f);   // nearer, still the coarsest level
        fixture.cycle();
        assertEquals(1, sink.received.size(), "the level did not change");

        fixture.lookFromZ(sink, "UPDATE_VIEWPORT", -20f);     // 148 away: a finer level
        fixture.cycle();

        assertEquals(2, sink.received.size(), "the region is sent again");
        assertEquals(sink.receivedMortonCodes.get(0), sink.receivedMortonCodes.get(1));
    }

    /**
     * Test 16: Backpressure - skip send when pendingSends >= maxPendingSendsPerClient (Luciferase-mz3qi).
     * <p>
     * The sink accepts frames but never completes them. After the limit is reached the streamer must stop
     * handing frames to the sink; regions it skipped are not lost, they are sent once the sink drains.
     */
    @Test
    void testBackpressure_SkipsSendWhenFull() {
        final int limit = 3;
        var fixture = new StreamingFixture(limit);
        fixture.addRegions(6);
        var sink = new SlowSinkContext("slow-client");
        fixture.connectSeeingEverything(sink);

        // Cycle 1 buffers frames; cycle 2 (past the 50ms flush window) hands them to the sink.
        fixture.cycle();
        fixture.cycle();

        assertEquals(limit, sink.received.size(),
                     "Sink that never completes must receive at most maxPendingSendsPerClient frames");
        assertTrue(fixture.streamer.backpressureSkipCount() >= 3, "Skipped sends must be counted");

        // The sink drains: the skipped regions must now be delivered, not lost.
        sink.completeAll(null);
        fixture.cycle();
        fixture.cycle();
        sink.completeAll(null);
        fixture.cycle();
        fixture.cycle();
        sink.completeAll(null);

        assertEquals(6, sink.received.size(), "Regions skipped under backpressure must be delivered after the sink drains");
        assertEquals(6, new java.util.HashSet<>(sink.receivedMortonCodes).size(),
                     "All six distinct regions must arrive: a skip that is not deferred loses them for good");
    }

    /**
     * A send that fails must release its slot just like one that succeeds, otherwise a failing sink leaks
     * the counter and the client is starved permanently.
     */
    @Test
    void testBackpressure_FailedSendReleasesSlot() {
        final int limit = 2;
        var fixture = new StreamingFixture(limit);
        fixture.addRegions(4);
        var sink = new SlowSinkContext("failing-client");
        fixture.connectSeeingEverything(sink);

        fixture.cycle();
        fixture.cycle();
        assertEquals(limit, sink.received.size());

        sink.completeAll(new java.io.IOException("connection reset"));
        fixture.cycle();
        fixture.cycle();

        assertEquals(4, sink.received.size(), "Failed sends must free their slots so skipped regions flow");
    }

    /**
     * Test 17: Pin/unpin only when no clients viewing (Fix 1) (Luciferase-mz3qi).
     * <p>
     * A region a client is viewing is pinned and survives eviction pressure; it is unpinned (and so
     * evictable) only when the last viewer leaves its viewport.
     */
    @Test
    void testPinUnpin_UnpinsOnlyWhenNoClients() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var a = new SlowSinkContext("viewer-a");
        var b = new SlowSinkContext("viewer-b");
        fixture.connectSeeingEverything(a);
        fixture.connectSeeingEverything(b);

        fixture.cycle();

        assertEquals(1, fixture.cache.getStats().pinnedCount(), "A region in view must be pinned");

        fixture.fillWithEvictionPressure();
        assertTrue(fixture.cache.get(fixture.regionKeys.get(0)).isPresent(),
                   "Pinned region must survive eviction pressure");
        assertTrue(fixture.cache.getStats().caffeineEvictionCount() > 0,
                   "Control: the same pressure must evict unpinned entries, or surviving proves nothing");

        fixture.lookAway(a);
        fixture.cycle();
        assertEquals(1, fixture.cache.getStats().pinnedCount(),
                     "Region stays pinned while another client still views it");

        fixture.lookAway(b);
        fixture.cycle();
        assertEquals(0, fixture.cache.getStats().pinnedCount(), "Last viewer leaving must unpin the region");
        assertEquals(0, fixture.cache.getPinnedMemoryBytes());
    }

    /**
     * A viewer that disconnects (rather than looking away) must release its pin too.
     */
    @Test
    void testPinUnpin_DisconnectOfLastViewerUnpins() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var a = new SlowSinkContext("viewer-a");
        fixture.connectSeeingEverything(a);
        fixture.cycle();
        assertEquals(1, fixture.cache.getStats().pinnedCount());

        fixture.streamer.onCloseInternal(a, 1000, "bye");

        assertEquals(0, fixture.cache.getStats().pinnedCount(), "Disconnect of the last viewer must unpin");
    }

    /**
     * A build completing between two viewport updates must not consume the viewport diff. onRegionBuilt
     * used to call visibleRegions(), which overwrites the tracker's last-visible set: a region that left
     * the viewport was then never reported removed (its pin leaked), and one that entered was never
     * reported added (never sent).
     */
    @Test
    void testOnRegionBuilt_doesNotConsumeViewportDiff_removedRegionIsUnpinned() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(2);
        var sink = new SlowSinkContext("viewer");
        fixture.connectSeeingEverything(sink);
        fixture.cycle();
        assertEquals(2, fixture.cache.getStats().pinnedCount());

        fixture.lookAway(sink);
        fixture.streamer.onRegionBuilt(fixture.regionKeys.get(0).regionId(), fixture.builtFor(0));
        fixture.cycle();

        assertEquals(0, fixture.cache.getStats().pinnedCount(),
                     "Regions that left the viewport must be unpinned even if a build completed in between");
    }

    @Test
    void testOnRegionBuilt_doesNotConsumeViewportDiff_enteredRegionIsSent() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(2);
        var sink = new SlowSinkContext("viewer");
        fixture.connectSeeingEverything(sink);
        fixture.lookAway(sink);
        fixture.cycle();
        assertEquals(0, sink.received.size());

        fixture.lookAt(sink);
        fixture.streamer.onRegionBuilt(fixture.regionKeys.get(0).regionId(), fixture.builtFor(0));
        fixture.cycle();
        fixture.cycle();
        sink.completeAll(null);

        assertEquals(2, new java.util.HashSet<>(sink.receivedMortonCodes).size(),
                     "Both regions that entered the viewport must be sent, not only the one that was built");
    }

    /**
     * A region deferred by another thread (onRegionBuilt on the build thread) while the streaming cycle is
     * between reading the deferred set and draining it must survive the drain and be sent on a later cycle.
     * Draining with clear() erased it.
     */
    @Test
    void testDeferredRegionAddedDuringDrain_isStillDelivered() {
        var fixture = new StreamingFixture(1);
        fixture.addRegions(3);
        var sink = new SlowSinkContext("drain-client");
        fixture.connectSeeingEverything(sink);

        fixture.cycle();               // sends the nearest region, defers the other two
        sink.completeAll(null);
        var deferred = fixture.streamer.sessions.get("drain-client").deferred;
        assertEquals(2, deferred.size());
        var late = deferred.values().iterator().next();
        deferred.remove(late.regionId());  // as if the build thread had not deferred it yet

        // The build thread defers it exactly between the cycle's read and its drain.
        fixture.streamer.deferredDrainHook = () -> deferred.put(late.regionId(), late);
        for (int i = 0; i < 6; i++) {
            fixture.cycle();
            sink.completeAll(null);
        }

        assertEquals(3, new java.util.HashSet<>(sink.receivedMortonCodes).size(),
                     "A region deferred during the drain must not be lost");
    }

    /**
     * A build completing for a client that closes in the middle of it must not pin the region: the pin
     * would have no viewer left to release it.
     */
    @Test
    void testCloseRacingBuild_leavesNoPin() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var sink = new SlowSinkContext("racing-client");
        fixture.connectSeeingEverything(sink);

        fixture.streamer.buildNotifyHook = () -> fixture.streamer.onCloseInternal(sink, 1000, "bye");
        fixture.streamer.onRegionBuilt(fixture.regionKeys.get(0).regionId(), fixture.builtFor(0));

        assertEquals(0, fixture.cache.getStats().pinnedCount(), "A closed client must not leave a pin behind");
    }

    // ===== Pooled buffer lifecycle (Luciferase-mz3qi) =====

    /** A frame's pooled buffer goes back to the pool only once the send completes, and exactly once. */
    @Test
    void testPooledBuffer_notReturnedBeforeSendCompletes_thenReturnedOnce_onSuccess() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var sink = new SlowSinkContext("pool-client");
        fixture.connectSeeingEverything(sink);
        fixture.cycle();
        fixture.cycle();   // flushed to the sink, not completed
        assertEquals(1, sink.inFlight.size());

        var stats = fixture.streamer.bufferPool.getStats();
        assertEquals(1, stats.borrowCount());
        assertEquals(0, stats.returnCount(), "Buffer must stay out of the pool while the send is in flight");

        var completion = sink.inFlight.get(0);
        completion.accept(null);
        completion.accept(null);   // a sink that reports twice must not double-return
        assertEquals(1, fixture.streamer.bufferPool.getStats().returnCount(), "Returned exactly once on success");
    }

    @Test
    void testPooledBuffer_returnedOnce_onFailedSend() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var sink = new SlowSinkContext("pool-fail");
        fixture.connectSeeingEverything(sink);
        fixture.cycle();
        fixture.cycle();
        assertEquals(0, fixture.streamer.bufferPool.getStats().returnCount());

        var completion = sink.inFlight.get(0);
        completion.accept(new java.io.IOException("reset"));
        completion.accept(new java.io.IOException("reset again"));

        assertEquals(1, fixture.streamer.bufferPool.getStats().returnCount(), "Returned exactly once on failure");
    }

    /** A sink that throws before it accepts the frame must still release the slot and the buffer, once. */
    @Test
    void testPooledBuffer_andSlot_releasedWhenTheSinkThrowsSynchronously() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var sink = new SlowSinkContext("pool-throws") {
            @Override
            public void sendBinary(java.nio.ByteBuffer data, java.util.function.Consumer<Throwable> onComplete) {
                throw new IllegalStateException("socket closed under us");
            }
        };
        fixture.connectSeeingEverything(sink);

        fixture.cycle();
        fixture.cycle();   // flushed: the sink throws

        var session = fixture.streamer.sessions.get("pool-throws");
        assertEquals(0, session.pendingSends.get(), "the send slot of a frame the sink refused is released");
        var stats = fixture.streamer.bufferPool.getStats();
        assertEquals(1, stats.borrowCount());
        assertEquals(stats.borrowCount(), stats.returnCount(), "the buffer goes back exactly once");
    }

    /** A frame that cannot be encoded never reaches the buffer: its slot and its pooled buffer are released at once. */
    @Test
    void testEncodeFailure_releasesTheSlotAndTheBuffer() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        // A cached region with no region id cannot be encoded (the codec reads its level and morton code),
        // and it fails after the buffer has been borrowed.
        var key = fixture.regionKeys.get(0);
        var broken = new RegionBuilder.BuiltRegion(null, 0, RegionBuilder.BuildType.ESVO, new byte[100], false, 1L, 1000L, 1L);
        fixture.cache.put(key, RegionCache.CachedRegion.from(broken, 1000L));
        var sink = new SlowSinkContext("encode-fails");
        fixture.connectSeeingEverything(sink);

        fixture.cycle();
        fixture.cycle();

        var session = fixture.streamer.sessions.get("encode-fails");
        assertEquals(0, session.pendingSends.get(), "no slot is held for a frame that was never buffered");
        assertEquals(0, sink.received.size(), "nothing reached the sink");
        var stats = fixture.streamer.bufferPool.getStats();
        assertTrue(stats.borrowCount() >= 1, "control: the failing path did borrow a buffer");
        assertEquals(stats.borrowCount(), stats.returnCount(), "and returned it");
    }

    /** Frames still buffered when the client closes are flushed to the sink, then returned once on completion. */
    @Test
    void testPooledBuffer_returnedOnce_afterClose() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var sink = new SlowSinkContext("pool-close");
        fixture.connectSeeingEverything(sink);
        fixture.streamer.streamingCycle();   // clock not advanced: the frame stays in the session buffer
        assertEquals(0, sink.received.size());

        fixture.streamer.onCloseInternal(sink, 1006, "gone");
        assertEquals(1, sink.inFlight.size(), "Close flushes the buffered frame to the sink");
        assertEquals(0, fixture.streamer.bufferPool.getStats().returnCount(), "Still in flight after close");

        sink.completeAll(new java.io.IOException("closed"));
        assertEquals(1, fixture.streamer.bufferPool.getStats().returnCount(), "Returned exactly once after close");
    }

    /** Test 18: the frame sent is BinaryFrameCodec's encoding of the cached region. */
    @Test
    void testBinaryFrameEncoding() {
        var fixture = new StreamingFixture(20);
        fixture.addRegions(1);
        var sink = new SlowSinkContext("viewer");
        fixture.connectSeeingEverything(sink);

        fixture.cycle();

        assertEquals(1, sink.received.size());
        assertEquals(com.hellblazer.luciferase.simulation.viz.render.protocol.BinaryFrameCodec.encode(fixture.builtFor(0)),
                     sink.received.get(0));
    }

    /**
     * Test 19: Resource cleanup on close() (Luciferase-gzte).
     * Verify that close() properly closes all WebSocket sessions and is idempotent.
     */
    @Test
    void testClose_closesAllSessions() {
        // Connect 3 clients
        var ctx1 = new FakeWsContext("session-1");
        var ctx2 = new FakeWsContext("session-2");
        var ctx3 = new FakeWsContext("session-3");

        streamer.onConnectInternal(ctx1);
        streamer.onConnectInternal(ctx2);
        streamer.onConnectInternal(ctx3);

        assertEquals(3, streamer.connectedClientCount());
        assertFalse(ctx1.wasClosed);
        assertFalse(ctx2.wasClosed);
        assertFalse(ctx3.wasClosed);

        // Close the streamer
        streamer.close();

        // All sessions should be closed with status 1001 (Going Away)
        assertTrue(ctx1.wasClosed, "Session 1 should be closed");
        assertTrue(ctx2.wasClosed, "Session 2 should be closed");
        assertTrue(ctx3.wasClosed, "Session 3 should be closed");
        assertEquals(1001, ctx1.closeCode, "Should use status 1001 (Going Away)");
        assertEquals(1001, ctx2.closeCode, "Should use status 1001 (Going Away)");
        assertEquals(1001, ctx3.closeCode, "Should use status 1001 (Going Away)");

        // Sessions map should be cleared
        assertEquals(0, streamer.connectedClientCount());

        // Second close() should be idempotent (no errors)
        assertDoesNotThrow(() -> streamer.close());
    }

    /**
     * Test 20: Rate limiting enforcement (Luciferase-heam).
     * Verify that messages exceeding the rate limit are rejected.
     */
    @Test
    void testRateLimiting_exceedsLimit() {
        // Create config with rate limiting enabled (5 messages/sec)
        var rateLimitedConfig = new StreamingConfig(
            50, 10, 20,
            new float[]{50f, 150f, 350f}, 3,
            5_000L, 60,
            true,  // Rate limiting enabled
            5,     // 5 messages/sec
            65536  // 64KB max message size
        );
        var rateLimitedStreamer = new RegionStreamer(viewportTracker, null, regionManager, rateLimitedConfig);
        rateLimitedStreamer.setClock(testClock);

        // Connect a client
        var ctx = new FakeWsContext("rate-test");
        rateLimitedStreamer.onConnectInternal(ctx);

        // Send 5 messages - should all succeed
        for (int i = 0; i < 5; i++) {
            rateLimitedStreamer.onMessageInternal(ctx, "{\"type\":\"REGISTER_CLIENT\",\"clientId\":\"test\"}");
        }
        assertEquals(5, ctx.sentMessages.size(), "First 5 messages should succeed");

        // Send 6th message - should fail (rate limit exceeded)
        rateLimitedStreamer.onMessageInternal(ctx, "{\"type\":\"REGISTER_CLIENT\",\"clientId\":\"test\"}");
        assertEquals(6, ctx.sentMessages.size(), "Should receive error message for rate limit");
        assertTrue(ctx.sentMessages.get(5).contains("ERROR"), "Should receive ERROR type message");
        assertTrue(ctx.sentMessages.get(5).contains("Rate limit exceeded"), "Error should mention rate limit");

        rateLimitedStreamer.close();
    }

    /**
     * Test 21: Message size limit enforcement (Luciferase-heam).
     * Verify that messages exceeding the size limit are rejected.
     */
    @Test
    void testMessageSizeLimit_exceedsLimit() {
        // Create config with small message size limit (1KB)
        var sizeLimitedConfig = new StreamingConfig(
            50, 10, 20,
            new float[]{50f, 150f, 350f}, 3,
            5_000L, 60,
            false, // Rate limiting disabled
            100,
            1024   // 1KB max message size
        );
        var sizeLimitedStreamer = new RegionStreamer(viewportTracker, null, regionManager, sizeLimitedConfig);
        sizeLimitedStreamer.setClock(testClock);

        // Connect a client
        var ctx = new FakeWsContext("size-test");
        sizeLimitedStreamer.onConnectInternal(ctx);

        // Send small message - should succeed
        sizeLimitedStreamer.onMessageInternal(ctx, "{\"type\":\"REGISTER_CLIENT\",\"clientId\":\"test\"}");
        assertFalse(ctx.wasClosed, "Small message should not close connection");

        // Send large message (2KB) - should be rejected and connection closed
        var largeMessage = "{\"type\":\"REGISTER_CLIENT\",\"data\":\"" + "x".repeat(2000) + "\"}";
        sizeLimitedStreamer.onMessageInternal(ctx, largeMessage);
        assertTrue(ctx.wasClosed, "Large message should close connection");
        assertEquals(4002, ctx.closeCode, "Should use status 4002 (Message size limit exceeded)");

        sizeLimitedStreamer.close();
    }

    /**
     * Test 21b: Unicode message size validation (Luciferase-us4t).
     * Verify that multi-byte UTF-8 characters are correctly counted by byte size, not character count.
     *
     * Before fix: message.length() counted characters, allowing 100 Chinese characters (≈300 bytes) to bypass 1KB limit
     * After fix: message.getBytes().length counts actual bytes, correctly enforces size limit
     */
    @Test
    void testMessageSizeLimit_unicodeByteCountCorrect() {
        // Create config with 1KB message size limit
        var sizeLimitedConfig = new StreamingConfig(
            50, 10, 20,
            new float[]{50f, 150f, 350f}, 3,
            5_000L, 60,
            false, // Rate limiting disabled
            100,
            1024   // 1KB max message size
        );
        var sizeLimitedStreamer = new RegionStreamer(viewportTracker, null, regionManager, sizeLimitedConfig);
        sizeLimitedStreamer.setClock(testClock);

        // Connect a client
        var ctx = new FakeWsContext("unicode-size-test");
        sizeLimitedStreamer.onConnectInternal(ctx);

        // Test 1: Chinese characters (3 bytes each in UTF-8)
        // 400 Chinese characters × 3 bytes = 1200 bytes > 1024 byte limit
        // Old bug: 400 characters < 1024 limit, would incorrectly pass
        // New fix: 1200 bytes > 1024 limit, correctly rejected
        var chineseMessage = "{\"type\":\"REGISTER_CLIENT\",\"data\":\"" + "你".repeat(400) + "\"}";
        sizeLimitedStreamer.onMessageInternal(ctx, chineseMessage);
        assertTrue(ctx.wasClosed, "Chinese message (1200 bytes) should be rejected");
        assertEquals(4002, ctx.closeCode, "Should use status 4002 (Message size limit exceeded)");

        // Test 2: Emoji characters (4 bytes each in UTF-8)
        ctx = new FakeWsContext("unicode-emoji-test");
        sizeLimitedStreamer.onConnectInternal(ctx);

        // 300 emoji × 4 bytes = 1200 bytes > 1024 byte limit
        // Old bug: 300 characters < 1024 limit, would incorrectly pass
        // New fix: 1200 bytes > 1024 limit, correctly rejected
        var emojiMessage = "{\"type\":\"REGISTER_CLIENT\",\"data\":\"" + "😀".repeat(300) + "\"}";
        sizeLimitedStreamer.onMessageInternal(ctx, emojiMessage);
        assertTrue(ctx.wasClosed, "Emoji message (1200 bytes) should be rejected");
        assertEquals(4002, ctx.closeCode, "Should use status 4002 (Message size limit exceeded)");

        // Test 3: ASCII message under limit should still work
        ctx = new FakeWsContext("ascii-ok-test");
        sizeLimitedStreamer.onConnectInternal(ctx);

        var asciiMessage = "{\"type\":\"REGISTER_CLIENT\",\"data\":\"" + "x".repeat(900) + "\"}";
        sizeLimitedStreamer.onMessageInternal(ctx, asciiMessage);
        assertFalse(ctx.wasClosed, "ASCII message (900 bytes) should be accepted");

        sizeLimitedStreamer.close();
    }

    /**
     * Test 22: Rate limiting window reset (Luciferase-heam).
     * Verify that rate limit resets after 1 second.
     */
    @Test
    void testRateLimiting_windowReset() {
        // Create config with rate limiting enabled (3 messages/sec)
        var rateLimitedConfig = new StreamingConfig(
            50, 10, 20,
            new float[]{50f, 150f, 350f}, 3,
            5_000L, 60,
            true,  // Rate limiting enabled
            3,     // 3 messages/sec
            65536
        );
        var rateLimitedStreamer = new RegionStreamer(viewportTracker, null, regionManager, rateLimitedConfig);
        rateLimitedStreamer.setClock(testClock);

        // Connect a client
        var ctx = new FakeWsContext("reset-test");
        rateLimitedStreamer.onConnectInternal(ctx);

        int messagesBefore = ctx.sentMessages.size();

        // Send 3 messages - should all succeed (trigger rate limit check but don't fail)
        for (int i = 0; i < 3; i++) {
            rateLimitedStreamer.onMessageInternal(ctx, "{\"type\":\"UNKNOWN\"}");  // Unknown type → generates error but counts against rate limit
        }
        // Each unknown message generates an ERROR response
        assertEquals(messagesBefore + 3, ctx.sentMessages.size(), "First 3 messages should get responses");

        // Send 4th message - should fail with rate limit error
        rateLimitedStreamer.onMessageInternal(ctx, "{\"type\":\"UNKNOWN\"}");
        assertTrue(ctx.sentMessages.get(ctx.sentMessages.size() - 1).contains("Rate limit exceeded"),
            "4th message should hit rate limit");

        // Advance time by more than 1 second to ensure window reset
        testClock.advance(1001);

        int messagesBeforeReset = ctx.sentMessages.size();

        // Send another message - should succeed (window reset), will get "Unknown message type" error but not rate limit error
        rateLimitedStreamer.onMessageInternal(ctx, "{\"type\":\"UNKNOWN\"}");
        assertEquals(messagesBeforeReset + 1, ctx.sentMessages.size(), "Should get response after window reset");
        var lastMessage = ctx.sentMessages.get(ctx.sentMessages.size() - 1);
        assertTrue(lastMessage.contains("Unknown message type") || lastMessage.contains("ERROR"),
            "Should get ERROR for unknown type, not rate limit");
        assertFalse(lastMessage.contains("Rate limit exceeded"), "Should not hit rate limit after window reset");

        rateLimitedStreamer.close();
    }

    /**
     * Test 23: Concurrent client limit enforcement (Luciferase-1026).
     * Verify that when maxClientsPerServer concurrent connection attempts occur,
     * exactly maxClientsPerServer succeed and the rest are rejected.
     * This test validates the fix for the race condition in computeIfAbsent.
     */
    @Test
    void testConcurrentClientLimitEnforcement() throws InterruptedException {
        // Set up config with limit=10 (using testing() defaults)
        var limitedConfig = StreamingConfig.testing();  // maxClientsPerServer = 10
        var limitedStreamer = new RegionStreamer(viewportTracker, null, regionManager, limitedConfig);
        limitedStreamer.setClock(testClock);

        // Attempt 100 concurrent connections (10x the limit)
        int attemptedConnections = 100;
        var latch = new java.util.concurrent.CountDownLatch(attemptedConnections);
        var successfulConnections = new java.util.concurrent.atomic.AtomicInteger(0);
        var rejectedConnections = new java.util.concurrent.atomic.AtomicInteger(0);

        // Spawn 100 threads that all try to connect simultaneously
        var executor = java.util.concurrent.Executors.newFixedThreadPool(50);
        for (int i = 0; i < attemptedConnections; i++) {
            final String sessionId = "session-" + i;
            executor.submit(() -> {
                try {
                    var ctx = new FakeWsContext(sessionId);
                    limitedStreamer.onConnectInternal(ctx);

                    if (ctx.wasClosed) {
                        rejectedConnections.incrementAndGet();
                    } else {
                        successfulConnections.incrementAndGet();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        // Wait for all threads to complete
        boolean completed = latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
        executor.shutdown();
        assertTrue(completed, "All connection attempts should complete within 5 seconds");

        // CRITICAL ASSERTION: Exactly 10 connections should succeed
        assertEquals(10, successfulConnections.get(),
            "Exactly maxClientsPerServer connections should succeed");
        assertEquals(90, rejectedConnections.get(),
            "Remaining connections should be rejected");

        // Verify all rejected connections received proper error code
        // (This is validated by checking ctx.wasClosed in the thread above)

        limitedStreamer.close();
    }

    /**
     * Test 24: Rapid viewport updates stress test.
     * Verify that rapid viewport updates are handled correctly without dropped updates or errors.
     */
    @Test
    void testRapidViewportUpdates() {
        var ctx = new FakeWsContext("rapid-update-test");
        streamer.onConnectInternal(ctx);

        // First register
        var registerJson = """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "rapid-client",
                "viewport": {
                    "eye": {"x": 512, "y": 512, "z": 100},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;
        streamer.onMessageInternal(ctx, registerJson);

        int initialMessages = ctx.sentMessages.size();

        // Send 20 rapid viewport updates
        for (int i = 0; i < 20; i++) {
            var updateJson = String.format("""
                {
                    "type": "UPDATE_VIEWPORT",
                    "clientId": "rapid-client",
                    "viewport": {
                        "eye": {"x": %d, "y": 512, "z": 100},
                        "lookAt": {"x": 512, "y": 512, "z": 512},
                        "up": {"x": 0, "y": 1, "z": 0},
                        "fovY": 1.047,
                        "aspectRatio": 1.777,
                        "nearPlane": 0.1,
                        "farPlane": 1000.0
                    }
                }
                """, 100 + i * 20);
            streamer.onMessageInternal(ctx, updateJson);
        }

        // Should not have received any error messages
        assertEquals(initialMessages, ctx.sentMessages.size(),
            "Rapid updates should not generate error messages");
        assertFalse(ctx.wasClosed, "Connection should remain open after rapid updates");

        // ViewportTracker should have the latest viewport registered
        var visible = viewportTracker.visibleRegions(ctx.sessionId());
        assertNotNull(visible, "Should have visibility info after rapid updates");
    }

    /**
     * Test 25: Concurrent registration attempts with duplicate clientId.
     * Verify that duplicate clientId registrations are handled gracefully.
     */
    @Test
    void testDuplicateClientIdRegistration() {
        var ctx1 = new FakeWsContext("session-dup-1");
        var ctx2 = new FakeWsContext("session-dup-2");

        streamer.onConnectInternal(ctx1);
        streamer.onConnectInternal(ctx2);

        // Both sessions register with the same clientId
        var registerJson = """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "duplicate-id",
                "viewport": {
                    "eye": {"x": 512, "y": 512, "z": 100},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;

        streamer.onMessageInternal(ctx1, registerJson);
        streamer.onMessageInternal(ctx2, registerJson);

        // Both sessions should be connected (clientId is per-session, not global)
        assertEquals(2, streamer.connectedClientCount(),
            "Both sessions should remain connected with duplicate clientId");
        assertFalse(ctx1.wasClosed, "First session should not be closed");
        assertFalse(ctx2.wasClosed, "Second session should not be closed");

        // ViewportTracker should have both sessions registered
        assertEquals(2, viewportTracker.clientCount(),
            "ViewportTracker should have both sessions registered");
    }

    /**
     * Test 26: Invalid viewport vector values.
     * Verify that malformed viewport vectors (NaN, Infinity) don't crash the server.
     * Current implementation uses lenient JSON parsing (accepts strings where numbers expected).
     */
    @Test
    void testInvalidViewportVectorValues() {
        var ctx = new FakeWsContext("invalid-vector-test");
        streamer.onConnectInternal(ctx);

        // Try to register with NaN eye position
        var invalidEyeJson = """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "invalid-eye",
                "viewport": {
                    "eye": {"x": "NaN", "y": 512, "z": 100},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;

        // Should not crash (lenient parsing accepts malformed JSON)
        assertDoesNotThrow(() -> streamer.onMessageInternal(ctx, invalidEyeJson),
            "Server should handle malformed eye position without crashing");
        assertFalse(ctx.wasClosed, "Connection should not be closed for malformed viewport");

        // Try to register with Infinity lookAt position
        var invalidLookAtJson = """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "invalid-lookat",
                "viewport": {
                    "eye": {"x": 512, "y": 512, "z": 100},
                    "lookAt": {"x": 512, "y": "Infinity", "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;

        // Should not crash (lenient parsing)
        assertDoesNotThrow(() -> streamer.onMessageInternal(ctx, invalidLookAtJson),
            "Server should handle malformed lookAt position without crashing");
        assertFalse(ctx.wasClosed, "Connection should not be closed for malformed viewport");

        // Note: Current lenient behavior accepts malformed JSON. Future enhancement
        // could add strict validation to reject NaN/Infinity values and send ERROR responses.
    }

    /**
     * Test 27: Session cleanup during active streaming.
     * Verify that closing a session during active streaming cleans up resources properly.
     */
    @Test
    void testSessionCleanupDuringStreaming() throws InterruptedException {
        var ctx = new FakeWsContext("streaming-cleanup-test");
        streamer.onConnectInternal(ctx);

        // Register client
        var registerJson = """
            {
                "type": "REGISTER_CLIENT",
                "clientId": "cleanup-client",
                "viewport": {
                    "eye": {"x": 512, "y": 512, "z": 100},
                    "lookAt": {"x": 512, "y": 512, "z": 512},
                    "up": {"x": 0, "y": 1, "z": 0},
                    "fovY": 1.047,
                    "aspectRatio": 1.777,
                    "nearPlane": 0.1,
                    "farPlane": 1000.0
                }
            }
            """;
        streamer.onMessageInternal(ctx, registerJson);

        // Start streaming
        var cycled = countCycles();
        streamer.start();
        assertTrue(streamer.isStreaming(), "Streaming should be active");

        assertTrue(cycled.await(10, TimeUnit.SECONDS), "a streaming cycle ran with the session connected");

        // Close session while streaming is active
        streamer.onCloseInternal(ctx, 1000, "Normal close during streaming");

        // Session should be cleaned up
        assertEquals(0, streamer.connectedClientCount(),
            "Session should be removed from connected clients");
        assertEquals(0, viewportTracker.clientCount(),
            "ViewportTracker should have removed the client");

        // Stop streaming
        streamer.stop();
        assertFalse(streamer.isStreaming(), "Streaming should stop cleanly");
    }

    /** A latch released when the streaming loop has finished a cycle. */
    private CountDownLatch countCycles() {
        var cycled = new CountDownLatch(1);
        var pause = streamer.pause;
        streamer.pause = millis -> {
            cycled.countDown();
            pause.pause(millis);
        };
        return cycled;
    }

    // Fake WsContextWrapper for testing
    /**
     * Sink whose sends do not complete until the test says so. The async-completion entry point is
     * sendBinary(ByteBuffer, Consumer); the single-argument form records too, so a streamer that still
     * uses it is seen delivering everything at once.
     */
    private static class SlowSinkContext implements RegionStreamer.WsContextWrapper {
        final String id;
        final List<java.nio.ByteBuffer> received = new ArrayList<>();
        final List<Long> receivedMortonCodes = new ArrayList<>();
        final List<java.util.function.Consumer<Throwable>> inFlight = new ArrayList<>();

        SlowSinkContext(String id) {
            this.id = id;
        }

        @Override public String sessionId() { return id; }
        @Override public void send(String message) { }
        @Override public void closeSession(int statusCode, String reason) { }

        @Override
        public void sendBinary(java.nio.ByteBuffer data) {
            received.add(data.asReadOnlyBuffer());
            receivedMortonCodes.add(data.getLong(8));  // frame header bytes 8-15: region morton code
        }

        @Override
        public void sendBinary(java.nio.ByteBuffer data, java.util.function.Consumer<Throwable> onComplete) {
            received.add(data.asReadOnlyBuffer());
            receivedMortonCodes.add(data.getLong(8));
            inFlight.add(onComplete);
        }

        void completeAll(Throwable failure) {
            var pending = new ArrayList<>(inFlight);
            inFlight.clear();
            pending.forEach(c -> c.accept(failure));
        }
    }

    /** A streamer over a real cache and region manager, with N cached regions all visible to the client. */
    private static class StreamingFixture {
        final TestClock clock = new TestClock(1_000_000L);
        // No pinned cap: these tests count pins of a few 1 KB regions in a 2 KB cache, and are not about the cap.
        final RegionCache cache = new RegionCache(2_000, java.time.Duration.ofMinutes(5),
                                                  com.github.benmanes.caffeine.cache.Ticker.systemTicker(), Long.MAX_VALUE);
        final AdaptiveRegionManager regions = new AdaptiveRegionManager(RenderingServerConfig.testing());
        final List<RegionCache.CacheKey> regionKeys = new ArrayList<>();
        final RegionStreamer streamer;

        StreamingFixture(int maxPendingSends) {
            clock.setTime(1000L);
            regions.setClock(clock);
            var base = StreamingConfig.testing();
            var cfg = new StreamingConfig(base.streamingIntervalMs(), base.maxClientsPerServer(), maxPendingSends,
                                          base.lodThresholds(), base.maxLodLevel(), base.clientTimeoutMs(),
                                          base.maxViewportUpdatesPerSecond(), base.rateLimitEnabled(),
                                          base.maxMessagesPerSecond(), base.maxMessageSizeBytes());
            var tracker = new ViewportTracker(regions, cfg);
            tracker.setClock(clock);
            streamer = new RegionStreamer(tracker, cache, regions, cfg);
            streamer.setClock(clock);
        }

        /** Regions are 256 wide (level 2): spread entities across x then y so each lands in its own region. */
        void addRegions(int n) {
            for (int i = 0; i < n; i++) {
                addRegion(i);
            }
        }

        void addRegion(int i) {
            float x = 32f + 256f * (i % 4);
            float y = 32f + 256f * (i / 4);
            regions.updateEntity("entity-" + i, x, y, 32f, "PREY");
            var id = regions.regionForPosition(x, y, 32f);
            var built = new RegionBuilder.BuiltRegion(id, 0, RegionBuilder.BuildType.ESVO,
                                                      new byte[100], false, 1L, 1000L, 1L);
            var key = new RegionCache.CacheKey(id, 0);
            cache.put(key, RegionCache.CachedRegion.from(built, 1000L));
            regionKeys.add(key);
        }

        void connectSeeingEverything(RegionStreamer.WsContextWrapper ctx) {
            streamer.onConnectInternal(ctx);
            streamer.onMessageInternal(ctx, viewportJson("REGISTER_CLIENT", -1500f, 128f));
        }

        void lookAt(RegionStreamer.WsContextWrapper ctx) {
            streamer.onMessageInternal(ctx, viewportJson("UPDATE_VIEWPORT", -1500f, 128f));
        }

        RegionBuilder.BuiltRegion builtFor(int index) {
            return new RegionBuilder.BuiltRegion(regionKeys.get(index).regionId(), 0, RegionBuilder.BuildType.ESVO,
                                                 new byte[100], false, 1L, 1000L, 1L);
        }

        void lookAway(RegionStreamer.WsContextWrapper ctx) {
            streamer.onMessageInternal(ctx, viewportJson("UPDATE_VIEWPORT", -1500f, -3000f));
        }

        java.util.Set<Long> mortonCodes() {
            return regionKeys.stream()
                             .map(k -> k.regionId().mortonCode())
                             .collect(java.util.stream.Collectors.toSet());
        }

        /** Look straight along z at the centre of the first region from the given depth. */
        void lookFromZ(RegionStreamer.WsContextWrapper ctx, String type, float eyeZ) {
            streamer.onMessageInternal(ctx, """
                {"type": "%s", "clientId": "c",
                 "viewport": {"eye": {"x": 128, "y": 128, "z": %f},
                              "lookAt": {"x": 128, "y": 128, "z": 128},
                              "up": {"x": 0, "y": 1, "z": 0},
                              "fovY": 1.5, "aspectRatio": 1.0, "nearPlane": 1.0, "farPlane": 4000.0}}
                """.formatted(type, eyeZ));
        }

        /** One streaming cycle, 60ms after the previous one so the 50ms buffer-flush window has elapsed. */
        void cycle() {
            clock.advance(60L);
            streamer.streamingCycle();
        }

        /** Put enough 1KB regions in to push the unpinned tier over its limit, then force maintenance. */
        void fillWithEvictionPressure() {
            for (int i = 0; i < 5; i++) {
                var id = new RegionId(1000L + i, 2);
                var built = new RegionBuilder.BuiltRegion(id, 0, RegionBuilder.BuildType.ESVO,
                                                          new byte[1000], false, 1L, 1000L, 1L);
                cache.put(new RegionCache.CacheKey(id, 0), RegionCache.CachedRegion.from(built, 1000L));
            }
            cache.getUnpinnedMemoryBytes(true);
        }

        private static String viewportJson(String type, float eyeZ, float lookAtZ) {
            return """
                {"type": "%s", "clientId": "c",
                 "viewport": {"eye": {"x": 512, "y": 256, "z": %f},
                              "lookAt": {"x": 512, "y": 256, "z": %f},
                              "up": {"x": 0, "y": 1, "z": 0},
                              "fovY": 1.5, "aspectRatio": 1.0, "nearPlane": 1.0, "farPlane": 4000.0}}
                """.formatted(type, eyeZ, lookAtZ);
        }
    }

    private static class FakeWsContext implements RegionStreamer.WsContextWrapper {
        final String sessionIdValue;
        final List<String> sentMessages = new ArrayList<>();
        final List<java.nio.ByteBuffer> sentBinaryFrames = new ArrayList<>();  // Day 6
        boolean wasClosed = false;
        int closeCode = -1;
        String closeReason = null;

        FakeWsContext(String sessionId) {
            this.sessionIdValue = sessionId;
        }

        @Override
        public String sessionId() {
            return sessionIdValue;
        }

        @Override
        public void send(String message) {
            sentMessages.add(message);
        }

        @Override
        public void sendBinary(java.nio.ByteBuffer data) {
            // Store a copy since ByteBuffer position may change
            var copy = java.nio.ByteBuffer.allocate(data.remaining());
            copy.put(data);
            copy.flip();
            sentBinaryFrames.add(copy);
        }

        @Override
        public void closeSession(int statusCode, String reason) {
            wasClosed = true;
            closeCode = statusCode;
            closeReason = reason;
        }
    }
}
