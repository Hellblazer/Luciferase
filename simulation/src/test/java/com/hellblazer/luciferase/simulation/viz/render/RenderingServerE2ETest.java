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
import com.hellblazer.luciferase.simulation.viz.render.protocol.BinaryFrameCodec;
import com.hellblazer.luciferase.simulation.viz.render.protocol.ProtocolConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end pipeline test proving the complete flow:
 * entity injection → region build → binary frame → WebSocket client.
 * <p>
 * Acceptance criteria (Luciferase-8kx3):
 * <ol>
 *   <li>Start RenderingServer (dynamic port, testing config)</li>
 *   <li>Inject entities into AdaptiveRegionManager</li>
 *   <li>Connect test WebSocket client</li>
 *   <li>Send REGISTER_CLIENT with viewport covering entities</li>
 *   <li>Wait for the binary frame, which only exists once the region build has completed</li>
 *   <li>Verify binary frame received with correct header via BinaryFrameCodec.decodeHeader()</li>
 *   <li>Verify payload decodable via BinaryFrameCodec.extractPayload()</li>
 * </ol>
 * <p>
 * Key assertions that distinguish version counter from nanosecond duration
 * (verifies the A.4 buildVersion fix is end-to-end correct):
 * <ul>
 *   <li>{@code header.buildVersion() == 1} after exactly one build — a nanosecond
 *       duration would be ≥ 100,000</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class RenderingServerE2ETest {

    // World is 0-1024, regionLevel=2 → 4 per axis → regionSize=256.
    // Entities here map to region [0,0,0] (x,y,z all < 256).
    private static final float ENTITY_X = 64f;
    private static final float ENTITY_Y = 64f;
    private static final float ENTITY_Z = 10f;

    // Camera 30 units above entity z-position. Frustum covers region [0,0,0].
    // Build pipeline always produces LOD 0; distance-based LOD is for prioritization only.
    private static final float EYE_Z = 30f;

    private static final ObjectMapper JSON = new ObjectMapper();
    /**
     * Hang guard for every wait in this test. It bounds a hang and never asserts speed
     * (Luciferase-8znoq.88): a runner that is slow still passes.
     */
    private static final int TIMEOUT_SECONDS = 60;

    private RenderingServer server;
    private HttpClient httpClient;

    @BeforeEach
    void setUp() {
        server = new RenderingServer(RenderingServerConfig.testing());
        server.start();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    /**
     * Full pipeline: entity injection → region build → binary frame → client.
     * <p>
     * The entities are injected before the client registers, so the first streaming cycle that sees the
     * region builds it from all five entities. Injecting after registration races the streaming cycle: a
     * build that starts between two {@code updateEntity} calls is discarded as stale and rebuilt, up to
     * three times ({@code AdaptiveRegionManager} MAX_STALE_DISCARDS); injecting after registration still races
     * the first cycle (Luciferase-8znoq.89). The
     * only waits are hang guards on events: the WebSocket connect, the send, and the binary frame, which
     * exists only after the region build has completed and been cached. The test asserts nothing about
     * how long the build takes.
     */
    @Test
    void testFullPipeline_entitiesFlowToClient() throws Exception {
        var binaryFrameReceived = new CompletableFuture<ByteBuffer>();

        // Step 1: Inject entities into AdaptiveRegionManager (region [0,0,0]).
        var regionManager = server.getRegionManager();
        for (int i = 0; i < 5; i++) {
            regionManager.updateEntity("e2e-entity-" + i, ENTITY_X + i, ENTITY_Y + i, ENTITY_Z, "PREY");
        }

        // Step 2: Connect WebSocket client
        var ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws/render"),
                new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                        // Clone buffer: Javalin may reuse the underlying buffer
                        var copy = ByteBuffer.allocate(data.remaining());
                        copy.put(data);
                        copy.flip();
                        binaryFrameReceived.complete(copy);
                        return WebSocket.Listener.super.onBinary(webSocket, data, last);
                    }
                })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // Step 3: Send REGISTER_CLIENT with viewport directly above entity region.
        // Eye at (64, 64, 30) looks down at (64, 64, 0); farPlane=500 covers entities at z=10.
        // fovY must be in radians: π/3 ≈ 1.0472 rad = 60 degrees.
        // ClientViewport and Frustum3D both require radians and throw if value >= π.
        var registerMsg = Map.of(
            "type", "REGISTER_CLIENT",
            "clientId", "e2e-pipeline-client",
            "viewport", Map.of(
                "eye",         Map.of("x", ENTITY_X, "y", ENTITY_Y, "z", EYE_Z),
                "lookAt",      Map.of("x", ENTITY_X, "y", ENTITY_Y, "z", 0.0f),
                "up",          Map.of("x", 0.0f, "y", 1.0f, "z", 0.0f),
                "fovY",        (float) (Math.PI / 3.0),   // 60 degrees in radians
                "aspectRatio", 1.333f,
                "nearPlane",   1.0f,
                "farPlane",    500.0f
            )
        );
        ws.sendText(JSON.writeValueAsString(registerMsg), true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // Step 4: Wait for the streaming cycle to build the region and deliver the binary frame.
        var frame = binaryFrameReceived.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // The frame is served from the cache, so the build must have completed and been cached.
        assertNotNull(server.getRegionCache(), "RegionCache must exist after start()");
        assertTrue(server.getRegionCache().getStats().totalCount() > 0,
            "Region build must have completed and been cached before the frame was sent");

        // Step 5: Verify binary frame header fields
        assertNotNull(frame, "Binary frame must be received");
        assertTrue(frame.remaining() >= ProtocolConstants.FRAME_HEADER_SIZE,
            "Frame must be at least " + ProtocolConstants.FRAME_HEADER_SIZE + " bytes, got " + frame.remaining());

        var header = BinaryFrameCodec.decodeHeader(frame);
        assertNotNull(header, "BinaryFrameCodec.decodeHeader() must succeed");

        assertEquals(ProtocolConstants.FRAME_MAGIC, header.magic(),
            "Frame magic must be 0x45535652 (\"ESVR\")");
        assertEquals(ProtocolConstants.FORMAT_ESVO, header.format(),
            "Format must be FORMAT_ESVO (0x01)");
        // keyType=KEY_TYPE_MORTON (0x01) for all octree-based builds.
        assertEquals(ProtocolConstants.KEY_TYPE_MORTON, header.keyType(),
            "keyType must be KEY_TYPE_MORTON (0x01): build pipeline uses MortonKey spatial indexing");
        assertTrue(header.level() >= 0 && header.level() <= 21,
            "Region level must be in [0, 21], got " + header.level());
        assertTrue(header.dataSize() > 0,
            "Payload data size must be > 0");

        // Key A.4 assertion: buildVersion is a monotonic counter, not a nanosecond duration.
        // After exactly one build the counter == 1; a nanosecond duration would be ≥ 100_000.
        assertEquals(1, header.buildVersion(),
            "buildVersion must be 1 (monotonic counter after first build). " +
            "A value >> 1 means encode() is still writing buildTimeNs instead of buildVersion.");

        // Step 6: Verify payload is extractable
        var payload = BinaryFrameCodec.extractPayload(frame);
        assertNotNull(payload, "BinaryFrameCodec.extractPayload() must return non-null");
        assertEquals(header.dataSize(), payload.length,
            "Extracted payload length must match header.dataSize");
        assertTrue(payload.length > 0, "Payload must not be empty");

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test complete");
    }

    /**
     * Luciferase-n4pik: the stale path on the real server, with real build and streaming threads. An entity
     * joins the region while its first build is finishing, so that build is discarded and the region is
     * built again. The client must receive the rebuilt region, version 1 because a discarded build takes no
     * version, and no backfill may have run: the backfill is the only other thing that rebuilds a region, and
     * it first runs 10 s after start.
     */
    @Test
    void testStaleBuild_isRebuiltWithoutWaitingForTheBackfill() throws Exception {
        var regionManager = server.getRegionManager();
        // Voxel cells are 16 units wide here, so each of these entities fills a cell of its own.
        for (int i = 0; i < 5; i++) {
            regionManager.updateEntity("stale-entity-" + i, 8f + 32f * i, 8f, 8f, "PREY");
        }
        // The sixth entity arrives on the builder thread, after the first build started and before its
        // staleness check.
        regionManager.beforeStaleCheckHook = () -> regionManager.updateEntity("stale-late", 200f, 200f, 200f, "PREY");

        var firstFrame = new CompletableFuture<ByteBuffer>();
        var ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws/render"),
                new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                        var copy = ByteBuffer.allocate(data.remaining());
                        copy.put(data);
                        copy.flip();
                        firstFrame.complete(copy);
                        return WebSocket.Listener.super.onBinary(webSocket, data, last);
                    }
                })
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        var registerMsg = Map.of(
            "type", "REGISTER_CLIENT",
            "clientId", "e2e-stale-client",
            "viewport", Map.of(
                "eye",         Map.of("x", 128f, "y", 128f, "z", -300f),
                "lookAt",      Map.of("x", 128f, "y", 128f, "z", 128f),
                "up",          Map.of("x", 0.0f, "y", 1.0f, "z", 0.0f),
                "fovY",        (float) (Math.PI / 3.0),
                "aspectRatio", 1.0f,
                "nearPlane",   1.0f,
                "farPlane",    2000.0f
            )
        );
        ws.sendText(JSON.writeValueAsString(registerMsg), true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        var frame = firstFrame.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertNull(regionManager.beforeStaleCheckHook, "the hook fired, so the first build was overtaken");
        assertEquals(0, regionManager.backfillRuns(), "the region was rebuilt by the stale path, not by a backfill");
        var header = BinaryFrameCodec.decodeHeader(frame);
        assertNotNull(header);
        assertEquals(1, header.buildVersion(), "the discarded first build took no version");
        assertEquals(2, server.getRegionBuilder().getTotalBuilds(), "the discarded build and the rebuild");

        // The delivered build holds all six entities: the same voxels built outside the server match it,
        // and the five-entity build differs, so the comparison can tell the two apart.
        var delivered = octreeNodeCount(BinaryFrameCodec.extractPayload(frame));
        var sixEntities = expectedNodeCount(true);
        assertNotEquals(expectedNodeCount(false), sixEntities, "control: five and six entities build differently");
        assertEquals(sixEntities, delivered, "the client received the build that includes the late entity");

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "Test complete");
    }

    private static int octreeNodeCount(byte[] payload) throws java.io.IOException {
        var raw = SerializationUtils.isCompressed(payload) ? SerializationUtils.decompress(payload) : payload;
        return SerializationUtils.deserializeESVO(raw).getNodeIndices().length;
    }

    /** Node count of the region built outside the server from the five entities, plus the late one if asked. */
    private static int expectedNodeCount(boolean withLateEntity) throws Exception {
        var positions = new java.util.ArrayList<javax.vecmath.Point3f>();
        for (int i = 0; i < 5; i++) {
            positions.add(new javax.vecmath.Point3f(8f + 32f * i, 8f, 8f));
        }
        if (withLateEntity) {
            positions.add(new javax.vecmath.Point3f(200f, 200f, 200f));
        }
        var config = BuildConfig.testing();
        try (var builder = new RegionBuilder(config)) {
            var region = new AdaptiveRegionManager(RenderingServerConfig.testing()).regionForPosition(8f, 8f, 8f);
            var bounds = new AdaptiveRegionManager(RenderingServerConfig.testing()).boundsForRegion(region);
            var built = builder.build(new RegionBuilder.BuildRequest(region, positions, bounds, 0, true,
                                                                     RegionBuilder.BuildType.ESVO, 0L))
                               .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return octreeNodeCount(built.serializedData());
        }
    }
}
