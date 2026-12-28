/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.util.List;
import java.util.ArrayList;
import java.nio.ByteBuffer;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for Luciferase-0frcy.69: onRegionBuilt() cache-key LOD mismatch
 * silently drops completed builds when builtRegion.lodLevel() != PIPELINE_CANONICAL_LOD.
 */
class RegionStreamerLodRemediationWave3Test {

    private static final String REGISTER = """
        {"type": "REGISTER_CLIENT", "clientId": "c",
         "viewport": {"eye": {"x": 512, "y": 512, "z": 100},
                      "lookAt": {"x": 512, "y": 512, "z": 512},
                      "up": {"x": 0, "y": 1, "z": 0},
                      "fovY": 1.047, "aspectRatio": 1.777, "nearPlane": 0.1, "farPlane": 1000.0}}
        """;

    private static RegionBuilder.BuiltRegion built(RegionId id, int lod) {
        return new RegionBuilder.BuiltRegion(
            id, lod, RegionBuilder.BuildType.ESVO,
            new byte[]{1, 2, 3, 4}, false, 1L, 1L, 1L);
    }

    @Test
    void cacheKeyLodMismatchMissesEntryStoredAtCanonicalLod() {
        try (var cache = new RegionCache(1L << 20, Duration.ofMinutes(5))) {
            var regionId = new RegionId(42L, 4);

            // Build pipeline stores at PIPELINE_CANONICAL_LOD (0).
            var canonicalKey = new RegionCache.CacheKey(regionId, RegionStreamer.PIPELINE_CANONICAL_LOD);
            cache.put(canonicalKey, RegionCache.CachedRegion.from(
                built(regionId, RegionStreamer.PIPELINE_CANONICAL_LOD), 1L));

            // A lookup with the canonical LOD hits...
            assertTrue(cache.get(canonicalKey).isPresent(),
                       "entry stored at canonical LOD must be retrievable at canonical LOD");

            // ...but a lookup keyed by a non-zero builtRegion.lodLevel() MISSES.
            // This is the exact mechanism by which the pre-fix onRegionBuilt
            // silently dropped completed builds.
            var mismatchedKey = new RegionCache.CacheKey(regionId, 3);
            assertTrue(cache.get(mismatchedKey).isEmpty(),
                       "non-canonical LOD key must miss — proving why builtRegion.lodLevel() dropped builds");
        }
    }

    @Test
    void onRegionBuiltWithNonCanonicalLodDoesNotThrowAndClearsPending() {
        var clock = new TestClock(1_000L);
        var config = RenderingServerConfig.testing();
        var mgr = new AdaptiveRegionManager(config);
        mgr.setClock(clock);
        var viewport = new ViewportTracker(mgr, config.streaming());
        viewport.setClock(clock);
        try (var cache = new RegionCache(1L << 20, Duration.ofMinutes(5))) {
            var streamer = new RegionStreamer(viewport, cache, mgr, config.streaming());
            streamer.setClock(clock);
            mgr.updateEntity("e1", 512f, 512f, 512f, "PREY");
            var regionId = mgr.regionForPosition(512f, 512f, 512f);
            var sent = new ArrayList<Long>();
            var client = client("viewer", sent);
            streamer.onConnectInternal(client);
            streamer.onMessageInternal(client, REGISTER);
            clock.advance(60L);
            streamer.streamingCycle();   // nothing cached: a build is asked for
            assertEquals(1, streamer.pendingBuildCount());

            // The pipeline caches at the canonical LOD. A result that claims another LOD must still be delivered
            cache.put(new RegionCache.CacheKey(regionId, RegionStreamer.PIPELINE_CANONICAL_LOD),
                      RegionCache.CachedRegion.from(built(regionId, RegionStreamer.PIPELINE_CANONICAL_LOD),
                                                    clock.currentTimeMillis()));
            assertDoesNotThrow(() -> streamer.onRegionBuilt(regionId, built(regionId, 3)));
            clock.advance(60L);
            streamer.streamingCycle();

            assertEquals(0, streamer.pendingBuildCount(), "the pending flag is cleared");
            assertEquals(List.of(regionId.mortonCode()), sent, "the region is delivered, not dropped");
        }
    }

    /** A client that records the morton code of every frame sent to it (header bytes 8-15). */
    private static RegionStreamer.WsContextWrapper client(String id, List<Long> sent) {
        return new RegionStreamer.WsContextWrapper() {
            @Override public String sessionId() { return id; }
            @Override public void send(String message) { }
            @Override public void closeSession(int statusCode, String reason) { }

            @Override
            public void sendBinary(ByteBuffer data) {
                sent.add(data.getLong(8));
            }
        };
    }
}
