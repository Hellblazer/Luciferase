/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.viz.render.protocol.BinaryFrameCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration tests for Phase 3 viewport tracking and streaming.
 * <p>
 * Day 7 implementation: Tests the complete pipeline from WebSocket connect
 * to binary frame delivery.
 * <p>
 * Coverage:
 * <ul>
 *   <li>Test 1: WebSocket connection/disconnection</li>
 *   <li>Test 2: Client registration with viewport</li>
 *   <li>Test 3: Viewport update message handling</li>
 *   <li>Test 4: Binary frame delivery after region build</li>
 *   <li>Test 5: Multiple clients receiving independent frames</li>
 *   <li>Test 6: Viewport diffing - only changed regions sent</li>
 *   <li>Test 7: Client disconnect cleanup</li>
 *   <li>Test 8: Invalid message error handling</li>
 *   <li>Test 9: Backpressure - slow client handling</li>
 *   <li>Test 10: Streaming performance (throughput validation)</li>
 *   <li>Test 11: Stress test - many clients, many regions</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
class RenderingServerStreamingTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** A guard against a hang, not a bound on speed. */
    private static final int TIMEOUT_SECONDS = 60;

    private RenderingServer server;
    private int port;
    private HttpClient httpClient;
    private List<WebSocket> webSockets;

    @BeforeEach
    void setUp() throws Exception {
        webSockets = new CopyOnWriteArrayList<>(); // tests add to it from several threads

        // Create server with dynamic port and custom streaming config
        var streamingConfig = new StreamingConfig(
            100,                            // streamingIntervalMs
            10,                             // maxClientsPerServer
            10,                             // maxPendingSendsPerClient
            new float[]{50f, 150f, 350f},   // lodThresholds
            3,                              // maxLodLevel
            5_000L,                         // clientTimeoutMs
            60,                             // maxViewportUpdatesPerSecond
            false,                          // rateLimitEnabled (disable for test simplicity)
            100,                            // maxMessagesPerSecond
            65536                           // maxMessageSizeBytes
        );
        var baseConfig = RenderingServerConfig.testing();
        var config = new RenderingServerConfig(
            baseConfig.port(),
            baseConfig.upstreams(),
            baseConfig.regionLevel(),
            baseConfig.security(),
            baseConfig.cache(),
            baseConfig.build(),
            baseConfig.maxEntitiesPerRegion(),
            streamingConfig,  // Custom streaming config
            PerformanceConfig.testing(),
            baseConfig.worldMin(),
            baseConfig.worldMax()
        );

        server = new RenderingServer(config);
        server.start();

        port = server.port();
        httpClient = HttpClient.newHttpClient();

        log("Server started on port {}", port);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            // Close all WebSocket connections
            for (var ws : webSockets) {
                // A socket that the server closed is answered by the client itself, and a second close frame
                // from here would be refused. The input is marked closed before onClose runs.
                if (ws.isOutputClosed() || ws.isInputClosed()) {
                    continue;
                }
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test complete").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
            webSockets.clear();
        } finally {
            // Stop server, also when a close above failed, so it does not run on under the next test
            try {
                if (server != null) {
                    server.close();
                }
            } finally {
                if (httpClient != null) {
                    httpClient.shutdownNow();
                }
            }
        }
    }

    // --- Test 1: WebSocket Connection ---

    @Test
    void testWebSocketConnection() throws Exception {
        var connected = new CompletableFuture<Boolean>();
        var closed = new CompletableFuture<Boolean>();

        var ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    log("WebSocket opened");
                    connected.complete(true);
                    WebSocket.Listener.super.onOpen(webSocket);
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    log("WebSocket closed: code={}, reason={}", statusCode, reason);
                    closed.complete(true);
                    return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
                }
            })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        webSockets.add(ws);

        // Verify connection established
        assertTrue(connected.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), "WebSocket should connect");

        // Close connection
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test complete").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // Verify clean close
        assertTrue(closed.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), "WebSocket should close cleanly");
    }

    // --- Test 2: Client Registration ---

    @Test
    void testClientRegistration() throws Exception {
        var frames = new CopyOnWriteArrayList<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCaptureList(frames);
        server.getRegionManager().updateEntity("entity", 128, 128, 10, "PREY");

        sendRegisterClientWithViewport(ws, "test-client-1", new Point3f(128, 128, 100));

        // the server sends no reply to a registration: the frame of the viewed region is its effect
        awaitFrames(frames, 1);
        assertEquals(List.of(regionKey(128, 128, 10)), keys(frames));
        assertEquals(1, getRegionStreamerFromServer().connectedClientCount(), "Should have 1 connected client");
    }

    // --- Test 3: Viewport Update ---

    @Test
    void testViewportUpdate() throws Exception {
        var frames = new CopyOnWriteArrayList<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCaptureList(frames);
        var regionManager = server.getRegionManager();
        regionManager.updateEntity("near", 128, 128, 10, "PREY");
        regionManager.updateEntity("far", 640, 640, 10, "PREY");

        sendRegisterClientWithViewport(ws, "test-client-2", new Point3f(128, 128, 100));
        awaitFrames(frames, 1);
        assertEquals(List.of(regionKey(128, 128, 10)), keys(frames), "only the viewed region is streamed");

        sendUpdateViewport(ws, "test-client-2", new Point3f(640, 640, 100));

        awaitFrames(frames, 2);
        assertEquals(List.of(regionKey(128, 128, 10), regionKey(640, 640, 10)), keys(frames),
                     "the update brings the region now in view");
    }

    // --- Test 4: Binary Frame Delivery ---

    /**
     * The client registers first and the entities arrive afterwards: the region is new to a client that
     * is already streaming, and its build must reach the client without waiting for the 10 s backfill
     * (Luciferase-8znoq.89). The wait is a guard against a hang, so the test also asserts that no backfill
     * build was scheduled by the time the frame came; a missing frame fails the test.
     */
    @Test
    void testBinaryFrameDelivery() throws Exception {
        var binaryFrameReceived = new CompletableFuture<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCapture(binaryFrameReceived);

        // Register a client whose viewport covers the entities' region
        sendRegisterClientWithViewport(ws, "test-client-3", new Point3f(64, 64, 100));

        // Add entities to trigger region build
        var regionManager = server.getRegionManager();
        for (int i = 0; i < 10; i++) {
            regionManager.updateEntity("entity-" + i, 64 + i, 64 + i, 10, "PREY");
        }

        // The build completes and the frame is sent; a TimeoutException here is a failure
        var frame = binaryFrameReceived.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertNotNull(frame, "Should receive binary frame");
        assertEquals(0, regionManager.backfillBuildsScheduled(), "the frame came from the build on demand, not from a backfill");
        assertTrue(frame.remaining() > 0, "Binary frame should contain data, got 0 bytes");

        // Verify frame has reasonable size (not just 1 byte)
        assertTrue(frame.remaining() >= 16,
            "Frame should contain meaningful data (>= 16 bytes), got " + frame.remaining());

        log("Received binary frame: {} bytes", frame.remaining());
    }

    // --- Test 5: Multiple Clients ---

    @Test
    void testMultipleClientsIndependentFrames() throws Exception {
        var client1Frames = new CopyOnWriteArrayList<ByteBuffer>();
        var client2Frames = new CopyOnWriteArrayList<ByteBuffer>();

        var ws1 = connectWebSocketWithBinaryCaptureList(client1Frames);
        var ws2 = connectWebSocketWithBinaryCaptureList(client2Frames);

        // Register both clients with different viewports
        sendRegisterClientWithViewport(ws1, "client-1", new Point3f(100, 100, 100));
        sendRegisterClientWithViewport(ws2, "client-2", new Point3f(500, 500, 100));

        // Add entities in two different regions
        var regionManager = server.getRegionManager();
        for (int i = 0; i < 5; i++) {
            regionManager.updateEntity("entity-region1-" + i, 100 + i, 100 + i, 10, "PREY");
            regionManager.updateEntity("entity-region2-" + i, 500 + i, 500 + i, 10, "PREDATOR");
        }

        // Each client must receive a frame; wait up to 10 s for both
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((client1Frames.isEmpty() || client2Frames.isEmpty()) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        log("Client 1 received {} frames", client1Frames.size());
        log("Client 2 received {} frames", client2Frames.size());
        assertFalse(client1Frames.isEmpty(), "client 1 must receive a frame for the region it views");
        assertFalse(client2Frames.isEmpty(), "client 2 must receive a frame for the region it views");

        // Frames from different viewports differ
        assertNotEquals(client1Frames.get(0), client2Frames.get(0),
            "Frames for different viewports should be different");
    }

    // --- Test 6: Viewport Diffing ---

    @Test
    void testViewportDiffOnlyChangedRegions() throws Exception {
        var frames = new CopyOnWriteArrayList<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCaptureList(frames);
        var regionManager = server.getRegionManager();
        regionManager.updateEntity("left", 128, 128, 10, "PREY");
        regionManager.updateEntity("right", 384, 128, 10, "PREY");

        sendRegisterClientWithViewport(ws, "diff-client", new Point3f(128, 128, 60));
        awaitFrames(frames, 1);
        assertEquals(List.of(regionKey(128, 128, 10)), keys(frames));

        // widen the view to both regions, keeping the left one at the same level of detail
        sendUpdateViewport(ws, "diff-client", new Point3f(220, 128, 110));

        // a re-send of the cached left frame would be queued ahead of the right one, which has to be built
        awaitFrames(frames, 2);
        assertEquals(List.of(regionKey(128, 128, 10), regionKey(384, 128, 10)), keys(frames),
                     "the region already sent is not sent again");
    }

    // --- Test 7: Client Disconnect Cleanup ---

    @Test
    void testClientDisconnectCleanup() throws Exception {
        var ws = connectWebSocket(new CompletableFuture<>());
        sendRegisterClient(ws, "cleanup-client");

        var streamer = getRegionStreamerFromServer();
        awaitClients(1);

        // Disconnect
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test disconnect").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        awaitClients(0);
        assertEquals(0, streamer.connectedClientCount(), "Should have 0 clients after disconnect");
    }

    // --- Test 8: Invalid Messages ---

    @Test
    void testInvalidMessageHandling() throws Exception {
        var errorReceived = new CompletableFuture<String>();
        var ws = connectWebSocket(errorReceived);

        // Send invalid JSON
        ws.sendText("not valid json", true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        var errorJson = JSON.readTree(errorReceived.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("ERROR", errorJson.get("type").asText(), "Error type should be 'ERROR'");
        assertTrue(errorJson.get("message").asText().startsWith("Invalid JSON"), errorJson.toString());
    }

    // --- Test 9: Backpressure ---

    @Test
    void testBackpressureSlowClient() throws Exception {
        var frames = new CopyOnWriteArrayList<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCaptureList(frames);
        var regionManager = server.getRegionManager();
        for (int x = 0; x < 10; x++) {
            for (int y = 0; y < 10; y++) {
                regionManager.updateEntity("entity-" + x + "-" + y,
                    64 * x + 10, 64 * y + 10, 10, "PREY");
            }
        }

        sendRegisterClient(ws, "slow-client");

        // many builds at once: the client is still served and the server stays up
        awaitFrames(frames, 1);
        assertTrue(server.isStarted(), "Server should still be running after backpressure");
        assertEquals(1, getRegionStreamerFromServer().connectedClientCount());
    }

    // --- Test 10: Streaming Performance ---

    // Asserts only elapsed wall-clock time, so it is a performance test (Luciferase-8znoq.73).
    @Tag("performance")
    @Test
    void testStreamingPerformance() throws Exception {
        var startTime = System.currentTimeMillis();

        var ws = connectWebSocket(new CompletableFuture<>());
        sendRegisterClient(ws, "perf-client");

        // Add entities
        var regionManager = server.getRegionManager();
        for (int i = 0; i < 50; i++) {
            regionManager.updateEntity("perf-entity-" + i, 100 + i, 100 + i, 10, "PREY");
        }

        Thread.sleep(1000);

        var elapsed = System.currentTimeMillis() - startTime;
        log("Performance test completed in {} ms", elapsed);

        assertTrue(elapsed < 5000, "Should complete within 5 seconds");
    }

    // --- Test 11: Stress Test ---

    @Test
    void testStressManyClientsAndRegions() throws Exception {
        var clients = new ArrayList<WebSocket>();

        var frames = new ArrayList<List<ByteBuffer>>();

        // Connect 5 clients
        for (int i = 0; i < 5; i++) {
            var received = new CopyOnWriteArrayList<ByteBuffer>();
            var ws = connectWebSocketWithBinaryCaptureList(received);
            sendRegisterClientWithViewport(ws, "stress-client-" + i,
                new Point3f(100 + i * 100, 100 + i * 100, 100));
            clients.add(ws);
            frames.add(received);
        }

        // Add many entities across multiple regions
        var regionManager = server.getRegionManager();
        var random = new Random(42);
        for (int i = 0; i < 100; i++) {
            regionManager.updateEntity("stress-entity-" + i,
                random.nextFloat() * 1024,
                random.nextFloat() * 1024,
                10, "PREY");
        }
        // one entity under each camera, so that every client has a region to be sent
        for (int i = 0; i < 5; i++) {
            regionManager.updateEntity("under-client-" + i, 100 + i * 100, 100 + i * 100, 10, "PREY");
        }

        for (var received : frames) {
            awaitFrames(received, 1);
        }

        // Verify all clients still connected
        var streamer = getRegionStreamerFromServer();
        assertEquals(5, streamer.connectedClientCount(), "All 5 clients should remain connected");

        // Cleanup
        for (var ws : clients) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test complete").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    // --- Test 12: Edge Case - Client Limit Boundary ---

    @Test
    void testClientLimitBoundary() throws Exception {
        var clients = new ArrayList<WebSocket>();

        // maxClientsPerServer = 10 in test config
        // Connect exactly 10 clients (at limit)
        for (int i = 0; i < 10; i++) {
            var ws = connectWebSocket(new CompletableFuture<>());
            sendRegisterClient(ws, "limit-client-" + i);
            clients.add(ws);
        }

        var streamer = getRegionStreamerFromServer();
        awaitClients(10);
        assertEquals(10, streamer.connectedClientCount(),
            "Should have exactly 10 clients at limit");

        // Attempt 11th connection - should be rejected
        var rejectedFuture = new CompletableFuture<Integer>();
        var ws11 = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    log("11th connection closed: code={}, reason={}", statusCode, reason);
                    rejectedFuture.complete(statusCode);
                    return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
                }
            })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        webSockets.add(ws11);

        // Try to register 11th client
        try {
            sendRegisterClient(ws11, "limit-client-11");
        } catch (Exception e) {
            // May fail during send
        }

        // the 11th is closed by the server, with its "server full" status, and is not counted
        assertEquals(4001, rejectedFuture.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).intValue());
        assertEquals(10, streamer.connectedClientCount(), "the ten within the limit stay");

        // Cleanup
        for (var ws : clients) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test complete").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    // --- Test 13: Edge Case - Empty Viewport ---

    @Test
    void testEmptyViewportNoEntities() throws Exception {
        var emptyFrames = new CopyOnWriteArrayList<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCaptureList(emptyFrames);
        sendRegisterClientWithViewport(ws, "empty-viewport-client", new Point3f(900, 900, 100));

        // a second client with something in view shows that streaming cycles ran after both registered
        var frames = new CopyOnWriteArrayList<ByteBuffer>();
        var other = connectWebSocketWithBinaryCaptureList(frames);
        sendRegisterClientWithViewport(other, "busy-client", new Point3f(128, 128, 100));
        server.getRegionManager().updateEntity("entity", 128, 128, 10, "PREY");
        awaitFrames(frames, 1);

        assertEquals(List.of(), emptyFrames, "nothing is streamed for an empty viewport");
        assertTrue(server.isStarted(), "Server should remain running with empty viewport");
        assertEquals(2, getRegionStreamerFromServer().connectedClientCount(),
            "Client should remain connected with empty viewport");
    }

    // --- Test 14: Edge Case - Concurrent Connection Attempts ---

    @Test
    void testConcurrentConnectionAttempts() throws Exception {
        var latch = new CountDownLatch(5);
        var connectedClients = new AtomicInteger(0);
        var clients = new CopyOnWriteArrayList<WebSocket>();

        // Attempt 5 concurrent connections
        var executor = Executors.newFixedThreadPool(5);
        for (int i = 0; i < 5; i++) {
            final int clientId = i;
            executor.submit(() -> {
                try {
                    var ws = connectWebSocket(new CompletableFuture<>());
                    sendRegisterClient(ws, "concurrent-client-" + clientId);
                    clients.add(ws);
                    connectedClients.incrementAndGet();
                } catch (Exception e) {
                    log("Connection {} failed: {}", clientId, e.getMessage());
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            "All connection attempts should complete within timeout");

        // Verify expected number of clients connected
        awaitClients(5);
        var actualCount = getRegionStreamerFromServer().connectedClientCount();
        assertEquals(5, actualCount,
            "Should have 5 concurrent clients connected, got " + actualCount);

        // Cleanup
        for (var ws : clients) {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test complete").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        executor.shutdown();
    }

    // --- Test 15: Edge Case - Malformed Viewport Data ---

    @Test
    void testMalformedViewportData() throws Exception {
        var errorReceived = new CompletableFuture<String>();
        var ws = connectWebSocket(errorReceived);

        // Send REGISTER_CLIENT with malformed viewport (missing required fields)
        var malformedMsg = Map.of(
            "type", "REGISTER_CLIENT",
            "clientId", "malformed-client",
            "viewport", Map.of(
                "eye", Map.of("x", 0, "y", 0)  // Missing 'z' coordinate
                // Missing lookAt, up, fovY, etc.
            )
        );

        ws.sendText(JSON.writeValueAsString(malformedMsg), true)
          .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // RegionStreamer.parseViewport rejects the missing eye.z / lookAt / up fields and answers with an
        // ERROR message on the same connection (it does not close the socket and does not register a viewport).
        var error = errorReceived.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        var errorJson = JSON.readTree(error);
        assertEquals("ERROR", errorJson.get("type").asText(), "malformed viewport must be answered with an ERROR");
        assertTrue(errorJson.get("message").asText().startsWith("Invalid viewport: Missing eye, lookAt, or up field"),
            "error must name the missing viewport fields, got: " + error);
        log("Received error for malformed viewport: {}", error);

        // The WebSocket session itself stays connected: one session, no streaming started for it
        assertEquals(1, getRegionStreamerFromServer().connectedClientCount(),
            "the connection stays open after the error");
    }

    // --- Test 16: Edge Case - Disconnect During Active Streaming ---

    @Test
    void testDisconnectDuringActiveStreaming() throws Exception {
        var frames = new CopyOnWriteArrayList<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCaptureList(frames);
        var regionManager = server.getRegionManager();
        for (int i = 0; i < 20; i++) {
            regionManager.updateEntity("stream-entity-" + i, 100 + i, 100 + i, 10, "PREY");
        }

        sendRegisterClientWithViewport(ws, "disconnect-during-stream", new Point3f(128, 128, 100));
        awaitFrames(frames, 1);  // streaming is active

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "Abrupt disconnect")
          .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        awaitClients(0);
        assertTrue(server.isStarted(),
            "Server should remain running after disconnect during streaming");
    }

    // --- Test 17: Edge Case - Multiple Viewport Updates Rapid Fire ---

    @Test
    void testRapidViewportUpdates() throws Exception {
        var frames = new CopyOnWriteArrayList<ByteBuffer>();
        var ws = connectWebSocketWithBinaryCaptureList(frames);
        server.getRegionManager().updateEntity("target", 640, 640, 10, "PREY");
        sendRegisterClientWithViewport(ws, "rapid-update-client", new Point3f(128, 128, 100));

        // ten updates back to back, the last one looking at the only occupied region
        for (int i = 0; i < 9; i++) {
            var position = new Point3f(100 + i * 10, 100 + i * 10, 100);
            sendUpdateViewport(ws, "rapid-update-client", position);
        }
        sendUpdateViewport(ws, "rapid-update-client", new Point3f(640, 640, 100));

        awaitFrames(frames, 1);
        assertEquals(List.of(regionKey(640, 640, 10)), keys(frames), "the last viewport is the one in force");
        assertEquals(1, getRegionStreamerFromServer().connectedClientCount(),
            "Client should remain connected after rapid updates");
        assertTrue(server.isStarted(),
            "Server should remain stable after rapid viewport updates");
    }

    // --- Test 18: Edge Case - WebSocket Close Codes ---

    @Test
    void testWebSocketCloseCodes() throws Exception {
        var closedWithCode = new CompletableFuture<Integer>();
        var ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    log("WebSocket closed: code={}, reason={}", statusCode, reason);
                    closedWithCode.complete(statusCode);
                    return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
                }
            })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        webSockets.add(ws);

        // Close with normal closure code
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "Normal close")
          .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        var closeCode = closedWithCode.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals(WebSocket.NORMAL_CLOSURE, closeCode,
            "Should receive NORMAL_CLOSURE code (1000), got " + closeCode);
    }

    // --- Helper Methods ---

    /**
     * Connect a WebSocket and capture binary frames to a single future.
     */
    private WebSocket connectWebSocketWithBinaryCapture(CompletableFuture<ByteBuffer> binaryCapture) throws Exception {
        var ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    log("WebSocket opened");
                    WebSocket.Listener.super.onOpen(webSocket);
                }

                @Override
                public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                    log("Received binary frame: {} bytes", data.remaining());
                    binaryCapture.complete(data);
                    return WebSocket.Listener.super.onBinary(webSocket, data, last);
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    log("WebSocket closed: code={}, reason={}", statusCode, reason);
                    return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
                }
            })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        webSockets.add(ws);
        return ws;
    }

    /**
     * Connect a WebSocket and capture binary frames to a list.
     */
    private WebSocket connectWebSocketWithBinaryCaptureList(List<ByteBuffer> binaryCapture) throws Exception {
        var ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    log("WebSocket opened");
                    WebSocket.Listener.super.onOpen(webSocket);
                }

                @Override
                public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                    log("Received binary frame: {} bytes", data.remaining());
                    // Clone buffer since it may be reused
                    var copy = ByteBuffer.allocate(data.remaining());
                    copy.put(data);
                    copy.flip();
                    binaryCapture.add(copy);
                    return WebSocket.Listener.super.onBinary(webSocket, data, last);
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    log("WebSocket closed: code={}, reason={}", statusCode, reason);
                    return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
                }
            })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        webSockets.add(ws);
        return ws;
    }

    /**
     * Connect a WebSocket and capture text messages.
     */
    private WebSocket connectWebSocket(CompletableFuture<String> messageCapture) throws Exception {
        var ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    log("WebSocket opened");
                    WebSocket.Listener.super.onOpen(webSocket);
                }

                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    log("Received text: {}", data);
                    messageCapture.complete(data.toString());
                    return WebSocket.Listener.super.onText(webSocket, data, last);
                }

                @Override
                public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                    log("Received binary frame: {} bytes", data.remaining());
                    return WebSocket.Listener.super.onBinary(webSocket, data, last);
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    log("WebSocket closed: code={}, reason={}", statusCode, reason);
                    return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    log("WebSocket error: {}", error.getMessage());
                    WebSocket.Listener.super.onError(webSocket, error);
                }
            })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        webSockets.add(ws);
        return ws;
    }

    /**
     * Send REGISTER_CLIENT message.
     */
    private void sendRegisterClient(WebSocket ws, String clientId) throws Exception {
        sendRegisterClientWithViewport(ws, clientId, new Point3f(512, 512, 100));
    }

    /**
     * Send REGISTER_CLIENT message with custom camera position.
     */
    private void sendRegisterClientWithViewport(WebSocket ws, String clientId, Point3f eye) throws Exception {
        var registerMsg = Map.of(
            "type", "REGISTER_CLIENT",
            "clientId", clientId,
            "viewport", createViewportJson(
                eye,
                new Point3f(eye.x, eye.y, 0),  // Look down
                new Vector3f(0, 1, 0),
                (float) Math.toRadians(60.0), 16.0f / 9.0f, 1.0f, 1000.0f
            )
        );

        ws.sendText(JSON.writeValueAsString(registerMsg), true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Send UPDATE_VIEWPORT message.
     */
    private void sendUpdateViewport(WebSocket ws, String clientId, Point3f eye) throws Exception {
        var updateMsg = Map.of(
            "type", "UPDATE_VIEWPORT",
            "clientId", clientId,
            "viewport", createViewportJson(
                eye,
                new Point3f(eye.x, eye.y, 0),
                new Vector3f(0, 1, 0),
                (float) Math.toRadians(60.0), 16.0f / 9.0f, 1.0f, 1000.0f
            )
        );

        ws.sendText(JSON.writeValueAsString(updateMsg), true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Create viewport JSON map.
     */
    private Map<String, Object> createViewportJson(
        Point3f eye, Point3f lookAt, Vector3f up,
        float fovY, float aspectRatio, float nearPlane, float farPlane
    ) {
        return Map.of(
            "eye", Map.of("x", eye.x, "y", eye.y, "z", eye.z),
            "lookAt", Map.of("x", lookAt.x, "y", lookAt.y, "z", lookAt.z),
            "up", Map.of("x", up.x, "y", up.y, "z", up.z),
            "fovY", fovY,
            "aspectRatio", aspectRatio,
            "nearPlane", nearPlane,
            "farPlane", farPlane
        );
    }

    private void awaitClients(int expected) throws InterruptedException {
        TestUtils.awaitCondition(() -> getRegionStreamerFromServer().connectedClientCount() == expected,
                                 expected + " connected clients", Duration.ofSeconds(10));
    }

    private static void awaitFrames(List<ByteBuffer> frames, int expected) throws InterruptedException {
        TestUtils.awaitCondition(() -> frames.size() >= expected, expected + " binary frames",
                                 Duration.ofSeconds(10));
    }

    private long regionKey(float x, float y, float z) {
        return server.getRegionManager().regionForPosition(x, y, z).mortonCode();
    }

    private static List<Long> keys(List<ByteBuffer> frames) {
        return frames.stream().map(frame -> BinaryFrameCodec.decodeHeader(frame.duplicate()).key()).toList();
    }

    /**
     * Get RegionStreamer from server.
     */
    private RegionStreamer getRegionStreamerFromServer() {
        return server.getRegionStreamer();
    }

    private void log(String message, Object... args) {
        System.out.printf("[TEST] " + message + "%n", args);
    }
}
