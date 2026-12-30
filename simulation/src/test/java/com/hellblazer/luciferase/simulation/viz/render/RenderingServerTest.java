/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.time.Duration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for RenderingServer lifecycle and REST endpoints.
 *
 * @author hal.hildebrand
 */
class RenderingServerTest {

    @TempDir
    Path tempDir;

    private RenderingServer server;
    private final ObjectMapper jsonMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void testServerLifecycle() {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);

        assertFalse(server.isStarted(), "Server should not be started initially");
        assertEquals(-1, server.port(), "Port should be -1 before start");

        server.start();

        assertTrue(server.isStarted(), "Server should be started");
        assertTrue(server.port() > 0, "Port should be assigned after start");

        server.stop();

        assertFalse(server.isStarted(), "Server should be stopped");
    }

    /**
     * Luciferase-bshji: the EntityStreamConsumer must be constructed with the server's own {@code clock}
     * field (default Clock.system()), not a separate {@code Clock.system()} literal. Since Clock.system()
     * returns a fresh instance per call, a literal would hand the consumer a different clock object than the
     * server holds, so they could diverge during the construction-to-setClock() window. Asserts the two are
     * the same instance from construction.
     */
    @Test
    void entityConsumerSharesServerClockInstanceAtConstruction() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);

        var serverClockField = RenderingServer.class.getDeclaredField("clock");
        serverClockField.setAccessible(true);
        var serverClock = serverClockField.get(server);

        var consumerField = RenderingServer.class.getDeclaredField("entityConsumer");
        consumerField.setAccessible(true);
        var consumer = consumerField.get(server);
        var consumerClockField = consumer.getClass().getDeclaredField("clock");
        consumerClockField.setAccessible(true);
        var consumerClock = consumerClockField.get(consumer);

        assertSame(serverClock, consumerClock,
                   "EntityStreamConsumer must share the server's clock instance from construction "
                   + "(Luciferase-bshji); a separate Clock.system() literal would diverge");
    }

    @Test
    void testDynamicPortAssignment() {
        var config = RenderingServerConfig.testing();  // port = 0
        server = new RenderingServer(config);

        assertEquals(0, config.port(), "Config should specify dynamic port (0)");

        server.start();

        int actualPort = server.port();
        assertTrue(actualPort > 0 && actualPort < 65536, "Should assign valid port: " + actualPort);

        server.stop();
    }

    @Test
    void testDoubleStartThrows() {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);

        server.start();

        assertThrows(IllegalStateException.class, () -> server.start(),
                    "Starting already-started server should throw");

        server.stop();
    }

    @Test
    void testHealthEndpoint() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "Health endpoint should return 200 OK");

        var json = jsonMapper.readTree(response.body());
        assertTrue(json.has("status"), "Response should have 'status' field");
        assertEquals("healthy", json.get("status").asText(), "Status should be 'healthy'");
        assertTrue(json.has("uptime"), "Response should have 'uptime' field");
        assertTrue(json.has("regions"), "Response should have 'regions' field");

        server.stop();
    }

    @Test
    void testInfoEndpoint() throws Exception {
        var upstreams = List.of(
            new UpstreamConfig(URI.create("ws://localhost:7080/ws/entities"), "upstream1")
        );
        var config = new RenderingServerConfig(
            0,
            upstreams,
            4,
            SecurityConfig.permissive(),
            CacheConfig.defaults(),
            BuildConfig.defaults(),
            10_000,
            StreamingConfig.testing(),
            PerformanceConfig.testing(),
            0.0f,
            1024.0f
        );
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/info"))
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "Info endpoint should return 200 OK");

        var json = jsonMapper.readTree(response.body());
        assertTrue(json.has("version"), "Response should have 'version' field");
        assertTrue(json.has("upstreams"), "Response should have 'upstreams' field");
        assertTrue(json.has("regionLevel"), "Response should have 'regionLevel' field");
        assertEquals(4, json.get("regionLevel").asInt(), "Region level should match config");

        var upstreamsArray = json.get("upstreams");
        assertTrue(upstreamsArray.isArray(), "Upstreams should be array");
        assertEquals(1, upstreamsArray.size(), "Should have 1 upstream");

        server.stop();
    }

    @Test
    void testMetricsEndpoint() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        // Trigger some builds to populate metrics
        var regionManager = server.getRegionManager();
        regionManager.updateEntity("entity1", 100.0f, 100.0f, 100.0f, "PREY");
        var region = regionManager.regionForPosition(100.0f, 100.0f, 100.0f);
        regionManager.scheduleBuild(region, true);

        TestUtils.awaitCondition(() -> server.getRegionCache().get(new RegionCache.CacheKey(region, 0)).isPresent(),
                                 "the build completed", Duration.ofSeconds(10));

        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/metrics"))
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "Metrics endpoint should return 200 OK");

        var json = jsonMapper.readTree(response.body());

        // Verify builder metrics
        assertTrue(json.has("builder"), "Response should have 'builder' field");
        var builder = json.get("builder");
        assertTrue(builder.has("totalBuilds"), "Builder should have 'totalBuilds' field");
        assertEquals(1, builder.get("totalBuilds").asInt(), "the one build is counted");
        assertTrue(builder.has("failedBuilds"), "Builder should have 'failedBuilds' field");
        assertTrue(builder.has("queueDepth"), "Builder should have 'queueDepth' field");
        assertTrue(builder.has("avgBuildTimeMs"), "Builder should have 'avgBuildTimeMs' field");
        assertTrue(builder.get("avgBuildTimeMs").isDouble(), "avgBuildTimeMs should be double");

        // Backfill and build-retry metrics (Luciferase-n4pik)
        var backfill = json.get("backfill");
        assertNotNull(backfill, "Response should have 'backfill' field");
        for (var field : new String[]{"runs", "buildsScheduled", "lastRunBuildsScheduled", "regionsSkipped"}) {
            assertTrue(backfill.has(field) && backfill.get(field).isNumber(), "backfill should have numeric '" + field + "'");
        }
        var streaming = json.get("streaming");
        assertNotNull(streaming, "Response should have 'streaming' field");
        assertEquals(0, streaming.get("buildRetriesExhausted").asLong());
        assertTrue(streaming.has("backpressureSkips"));

        // Verify cache metrics
        assertTrue(json.has("cache"), "Response should have 'cache' field");
        var cache = json.get("cache");
        assertTrue(cache.has("pinnedCount"), "Cache should have 'pinnedCount' field");
        assertTrue(cache.has("unpinnedCount"), "Cache should have 'unpinnedCount' field");
        assertTrue(cache.has("totalCount"), "Cache should have 'totalCount' field");
        assertTrue(cache.has("totalMemoryBytes"), "Cache should have 'totalMemoryBytes' field");
        assertTrue(cache.has("caffeineHitRate"), "Cache should have 'caffeineHitRate' field");
        assertTrue(cache.has("caffeineMissRate"), "Cache should have 'caffeineMissRate' field");
        assertTrue(cache.has("caffeineEvictionCount"), "Cache should have 'caffeineEvictionCount' field");
        assertTrue(cache.has("memoryPressure"), "Cache should have 'memoryPressure' field");
        assertTrue(cache.get("memoryPressure").isDouble(), "memoryPressure should be double");

        // Verify memoryPressure is in valid range [0.0, 1.0]
        double memoryPressure = cache.get("memoryPressure").asDouble();
        assertTrue(memoryPressure >= 0.0 && memoryPressure <= 1.0,
                  "memoryPressure should be between 0.0 and 1.0, got: " + memoryPressure);

        // Verify avgBuildTimeMs is reasonable (not negative, not huge)
        double avgBuildTimeMs = builder.get("avgBuildTimeMs").asDouble();
        assertTrue(avgBuildTimeMs >= 0.0 && avgBuildTimeMs < 10_000.0,
                  "avgBuildTimeMs should be reasonable, got: " + avgBuildTimeMs);

        // Verify cache counts match reality
        long totalCount = cache.get("totalCount").asLong();
        long pinnedCount = cache.get("pinnedCount").asLong();
        long unpinnedCount = cache.get("unpinnedCount").asLong();
        assertEquals(totalCount, pinnedCount + unpinnedCount,
                    "totalCount should equal sum of pinned + unpinned");

        server.stop();
    }

    /**
     * Regression for start-order race: regionStreamer must be started (streaming=true)
     * before the HTTP listener opens. Verified by checking streamer state immediately
     * after app.start() completes (port > 0 means listener is already accepting).
     */
    @Test
    void testStreamerStartedBeforeListenerOpens() {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);

        server.start();

        // Listener is open (port > 0) — verify streamer is already running
        assertTrue(server.port() > 0, "Listener should be open after start()");
        var streamer = server.getRegionStreamer();
        assertNotNull(streamer, "RegionStreamer must be non-null after start()");
        assertTrue(streamer.isStreaming(), "RegionStreamer must be started before listener accepts connections");

        server.stop();
    }

    @Test
    void testWebSocketEndpointAcceptsConnections() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        // Connect WebSocket client (will be simple connection for Phase 1)
        var client = HttpClient.newHttpClient();
        var ws = client.newWebSocketBuilder()
                       .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws/render"),
                                 new java.net.http.WebSocket.Listener() {})
                       .join();

        // the server registers the session on its own thread
        var streamer = server.getRegionStreamer();
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (streamer.connectedClientCount() == 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(1, streamer.connectedClientCount(), "the connection reaches the streamer");

        ws.sendClose(java.net.http.WebSocket.NORMAL_CLOSURE, "Test complete");

        server.stop();
    }

    @Test
    void testGracefulShutdown() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        assertTrue(server.isStarted(), "Server should be started");

        // Make a request while server is running
        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                 .GET()
                                 .build();

        var response1 = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response1.statusCode(), "Should respond before shutdown");

        // Graceful shutdown
        server.stop();

        assertFalse(server.isStarted(), "Server should be stopped");

        // Verify server no longer responds
        assertThrows(Exception.class, () -> {
            client.send(request, HttpResponse.BodyHandlers.ofString());
        }, "Should not respond after shutdown");
    }

    @Test
    void testGetRegionManager() {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);

        var regionManager = server.getRegionManager();
        assertNotNull(regionManager, "Region manager should be accessible");

        server.start();

        // Region manager should still be accessible after start
        assertSame(regionManager, server.getRegionManager(), "Should return same region manager");

        server.stop();
    }

    @Test
    void testTlsEnabled() throws Exception {
        // Configure TLS with a keystore generated for this run
        var keystore = TestTlsKeystore.generate(tempDir, Clock.system());
        var security = new SecurityConfig(
            null,              // No API key
            false,             // No redaction
            true,              // TLS enabled
            keystore.path().toString(),  // Keystore path
            keystore.password(),         // Keystore password
            keystore.password(),         // Key manager password
            false,             // No rate limiting
            0                  // Rate limit N/A
        );

        var config = new RenderingServerConfig(
            0,                          // Dynamic port
            List.of(),
            2,
            security,
            CacheConfig.testing(),
            BuildConfig.testing(),
            1_000,
            StreamingConfig.testing(),
            PerformanceConfig.testing(),
            0.0f,
            1024.0f
        );

        server = new RenderingServer(config);
        server.start();

        int port = server.port();

        // Create trust-all SSL context for testing with self-signed cert
        var trustAllCerts = new javax.net.ssl.TrustManager[]{
            new javax.net.ssl.X509TrustManager() {
                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }

                public void checkClientTrusted(java.security.cert.X509Certificate[] certs, String authType) {
                }

                public void checkServerTrusted(java.security.cert.X509Certificate[] certs, String authType) {
                }
            }
        };

        var sslContext = javax.net.ssl.SSLContext.getInstance("TLS");
        sslContext.init(null, trustAllCerts, new java.security.SecureRandom());

        var client = HttpClient.newBuilder()
                               .sslContext(sslContext)
                               .build();

        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("https://localhost:" + port + "/api/health"))
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), "HTTPS health endpoint should return 200 OK");

        var json = jsonMapper.readTree(response.body());
        assertEquals("healthy", json.get("status").asText(), "Status should be 'healthy'");

        server.stop();
    }

    @Test
    void testRateLimiting() throws Exception {
        // Configure server with rate limiting (5 requests/min for easy testing)
        var security = new SecurityConfig(
            null,     // No API key
            false,    // No redaction
            false,    // No TLS
            null, null, null,
            true,     // Rate limiting enabled
            5         // Limit: 5 requests per minute
        );

        var config = new RenderingServerConfig(
            0, List.of(), 2,
            security,
            CacheConfig.testing(),
            BuildConfig.testing(),
            1_000,
            StreamingConfig.testing(),
            PerformanceConfig.testing(),
            0.0f,
            1024.0f
        );

        server = new RenderingServer(config);
        server.start();

        int port = server.port();
        var client = HttpClient.newHttpClient();

        // Make 5 requests (should all succeed)
        for (int i = 0; i < 5; i++) {
            var request = HttpRequest.newBuilder()
                                     .uri(URI.create("http://localhost:" + port + "/api/health"))
                                     .GET()
                                     .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), "Request " + (i + 1) + " should succeed");
        }

        // 6th request should be rate-limited
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + "/api/health"))
                                 .GET()
                                 .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(429, response.statusCode(), "6th request should be rate-limited (429 Too Many Requests)");

        server.stop();
    }

    @Test
    void testRateLimitingDeterministic() throws Exception {
        // Configure server with rate limiting (5 requests/min)
        var security = new SecurityConfig(
            null,     // No API key
            false,    // No redaction
            false,    // No TLS
            null, null, null,
            true,     // Rate limiting enabled
            5         // Limit: 5 requests per minute
        );

        var config = new RenderingServerConfig(
            0, List.of(), 2,
            security,
            CacheConfig.testing(),
            BuildConfig.testing(),
            1_000,
            StreamingConfig.testing(),
            PerformanceConfig.testing(),
            0.0f,
            1024.0f
        );

        server = new RenderingServer(config);

        // Inject TestClock for deterministic time control
        var testClock = new com.hellblazer.luciferase.common.time.TestClock(1_000_000L);
        testClock.setTime(1000L);
        server.setClock(testClock);

        server.start();

        int port = server.port();
        var client = HttpClient.newHttpClient();

        // Make 5 requests at t=1000ms (should all succeed)
        for (int i = 0; i < 5; i++) {
            var request = HttpRequest.newBuilder()
                                     .uri(URI.create("http://localhost:" + port + "/api/health"))
                                     .GET()
                                     .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), "Request " + (i + 1) + " should succeed");
        }

        // 6th request at t=1000ms should be rate-limited
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + "/api/health"))
                                 .GET()
                                 .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(429, response.statusCode(), "6th request should be rate-limited (429)");

        // Advance time by 61 seconds (past 60s window)
        testClock.setTime(1000L + 61_000L);

        // Request should succeed now (old timestamps expired)
        request = HttpRequest.newBuilder()
                             .uri(URI.create("http://localhost:" + port + "/api/health"))
                             .GET()
                             .build();
        response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "Request after 61s should succeed (window reset)");

        server.stop();
    }

    @Test
    void testInfoRedaction() throws Exception {
        // Configure server with info redaction enabled
        var upstreams = List.of(
            new UpstreamConfig(URI.create("ws://sensitive-server:7080/ws/entities"), "upstream1"),
            new UpstreamConfig(URI.create("ws://internal-host:8080/ws/data"), "upstream2")
        );

        var security = new SecurityConfig(
            null,     // No API key
            true,     // Redaction enabled
            false,    // No TLS
            null, null, null,
            false, 0  // No rate limiting
        );

        var config = new RenderingServerConfig(
            0, upstreams, 2,
            security,
            CacheConfig.testing(),
            BuildConfig.testing(),
            1_000,
            StreamingConfig.testing(),
            PerformanceConfig.testing(),
            0.0f,
            1024.0f
        );

        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/info"))
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        var json = jsonMapper.readTree(response.body());

        // Verify upstreams are redacted (count only, no URIs)
        assertTrue(json.has("upstreamCount"), "Should have upstreamCount field");
        assertEquals(2, json.get("upstreamCount").asInt(), "Should show upstream count");
        assertFalse(json.has("upstreams"), "Should NOT have upstreams field (redacted)");

        // Verify memory info is redacted (if present)
        // The current /api/info doesn't expose memory, but if it did, we'd check for percentages

        server.stop();
    }

    @Test
    void testTlsWithInvalidKeystorePath() {
        // Configure TLS with a keystore path that does not exist
        var missing = tempDir.resolve("absent").resolve("keystore.jks").toString();
        var password = TestTlsKeystore.randomPassword();
        var security = new SecurityConfig(
            null,              // No API key
            false,             // No redaction
            true,              // TLS enabled
            missing,           // Invalid path
            password,          // Keystore password
            password,          // Key manager password
            false,             // No rate limiting
            0                  // Rate limit N/A
        );

        var config = new RenderingServerConfig(
            0,                          // Dynamic port
            List.of(),
            2,
            security,
            CacheConfig.testing(),
            BuildConfig.testing(),
            1_000,
            StreamingConfig.testing(),
            PerformanceConfig.testing(),
            0.0f,
            1024.0f
        );

        server = new RenderingServer(config);

        var exception = assertThrows(IllegalStateException.class, () -> server.start());
        assertTrue(exception.getMessage().contains("Keystore file not found"),
                   "Error message should mention keystore file not found");
        assertTrue(exception.getMessage().contains(missing),
                   "Error message should include the invalid path");
    }

    @Test
    void testRateLimiterMetrics() throws Exception {
        // Configure with rate limiting enabled (5 requests per minute)
        var security = new SecurityConfig(
            null,              // No API key
            false,             // No redaction
            false,             // No TLS
            null,              // No keystore
            null,              // No keystore password
            null,              // No key manager password
            true,              // Rate limiting enabled
            5                  // 5 requests per minute
        );

        var config = new RenderingServerConfig(
            0,                          // Dynamic port
            List.of(),
            2,
            security,
            CacheConfig.testing(),
            BuildConfig.testing(),
            1_000,
            StreamingConfig.testing(),
            PerformanceConfig.testing(),
            0.0f,
            1024.0f
        );

        var testClock = new TestClock(1_000_000L);
        testClock.setTime(1000L);

        server = new RenderingServer(config);
        server.setClock(testClock);
        server.start();

        var client = HttpClient.newHttpClient();

        // Make 5 requests (all should succeed)
        for (int i = 0; i < 5; i++) {
            var request = HttpRequest.newBuilder()
                                     .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                     .GET()
                                     .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), "Request " + (i + 1) + " should succeed");
        }

        // Make 3 more requests (all should be rejected with 429)
        for (int i = 0; i < 3; i++) {
            var request = HttpRequest.newBuilder()
                                     .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                     .GET()
                                     .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(429, response.statusCode(), "Request should be rate limited");
        }

        // Advance time by 61 seconds to reset the rate limit window
        testClock.setTime(1000L + 61_000L);

        // Check metrics endpoint for rejection count (this request should now succeed)
        var metricsRequest = HttpRequest.newBuilder()
                                        .uri(URI.create("http://localhost:" + server.port() + "/api/metrics"))
                                        .GET()
                                        .build();

        var metricsResponse = client.send(metricsRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, metricsResponse.statusCode(), "Metrics endpoint should return 200 OK");

        var json = jsonMapper.readTree(metricsResponse.body());

        // Verify rate limiter metrics
        assertTrue(json.has("rateLimiter"), "Response should have 'rateLimiter' field");
        var rateLimiterMetrics = json.get("rateLimiter");
        assertTrue(rateLimiterMetrics.has("rejectionCount"), "RateLimiter should have 'rejectionCount' field");
        assertEquals(3, rateLimiterMetrics.get("rejectionCount").asLong(),
                     "Should have 3 rejections");

        server.stop();
    }

    @Test
    void testApiKeyAuthentication_validKey() throws Exception {
        // Create server with API key authentication enabled
        var security = new SecurityConfig("test-api-key-12345", false, false, null, null, null, false, 0);
        var config = new RenderingServerConfig(0, List.of(), 2, security,
                                               CacheConfig.testing(), BuildConfig.testing(), 1000,
                                               StreamingConfig.testing(), PerformanceConfig.testing(),
                                               0.0f, 1024.0f);
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();

        // Request with valid API key should succeed
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                 .header("Authorization", "Bearer test-api-key-12345")
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "Valid API key should allow access");

        server.stop();
    }

    @Test
    void testApiKeyAuthentication_missingAuth() throws Exception {
        // Create server with API key authentication enabled
        var security = new SecurityConfig("test-api-key-12345", false, false, null, null, null, false, 0);
        var config = new RenderingServerConfig(0, List.of(), 2, security,
                                               CacheConfig.testing(), BuildConfig.testing(), 1000,
                                               StreamingConfig.testing(), PerformanceConfig.testing(),
                                               0.0f, 1024.0f);
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();

        // Request without Authorization header should fail
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(401, response.statusCode(), "Missing authentication should return 401");

        server.stop();
    }

    @Test
    void testApiKeyAuthentication_invalidKey() throws Exception {
        // Create server with API key authentication enabled
        var security = new SecurityConfig("test-api-key-12345", false, false, null, null, null, false, 0);
        var config = new RenderingServerConfig(0, List.of(), 2, security,
                                               CacheConfig.testing(), BuildConfig.testing(), 1000,
                                               StreamingConfig.testing(), PerformanceConfig.testing(),
                                               0.0f, 1024.0f);
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();

        // Request with invalid API key should fail
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                 .header("Authorization", "Bearer wrong-api-key")
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(401, response.statusCode(), "Invalid API key should return 401");

        server.stop();
    }

    @Test
    void testNoAuthentication_whenDisabled() throws Exception {
        // Create server with authentication disabled (apiKey = null)
        var security = new SecurityConfig(null, false, false, null, null, null, false, 0);
        var config = new RenderingServerConfig(0, List.of(), 2, security,
                                               CacheConfig.testing(), BuildConfig.testing(), 1000,
                                               StreamingConfig.testing(), PerformanceConfig.testing(),
                                               0.0f, 1024.0f);
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();

        // Request without authentication should succeed when auth disabled
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + server.port() + "/api/health"))
                                 .GET()
                                 .build();

        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "Should allow access when auth disabled");

        server.stop();
    }

    @Test
    void testHealthEndpointCaching() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();
        var healthUri = URI.create("http://localhost:" + server.port() + "/api/health");

        // First request - should compute fresh response
        var request1 = HttpRequest.newBuilder().uri(healthUri).GET().build();
        var response1 = client.send(request1, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response1.statusCode());
        String body1 = response1.body();

        // Second request immediately - should return cached response
        var request2 = HttpRequest.newBuilder().uri(healthUri).GET().build();
        var response2 = client.send(request2, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response2.statusCode());
        String body2 = response2.body();

        // Responses should be identical (cached)
        assertEquals(body1, body2, "Response within TTL should be cached");

        // the cached response is replaced once its 1 s TTL has passed: poll for the fresh one
        var latest = new java.util.concurrent.atomic.AtomicReference<>(body1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Exception>();
        TestUtils.awaitCondition(() -> {
            try {
                var response = client.send(HttpRequest.newBuilder().uri(healthUri).GET().build(),
                                           HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                latest.set(response.body());
            } catch (Exception e) {
                failure.set(e);
                return true;
            }
            return !latest.get().equals(body1);
        }, "a freshly computed health response", Duration.ofSeconds(10));
        assertNull(failure.get());
        String body3 = latest.get();

        // Response after TTL should differ (freshly computed with new uptime)
        var json1 = jsonMapper.readTree(body1);
        var json3 = jsonMapper.readTree(body3);
        assertTrue(json3.get("uptime").asLong() > json1.get("uptime").asLong(),
                  "Uptime should increase after TTL expires");

        server.stop();
    }

    @Test
    void testMetricsEndpointCaching() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();
        var metricsUri = URI.create("http://localhost:" + server.port() + "/api/metrics");

        // First request - should compute fresh response
        var request1 = HttpRequest.newBuilder().uri(metricsUri).GET().build();
        var response1 = client.send(request1, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response1.statusCode());
        String body1 = response1.body();

        // Second request immediately - should return cached response
        var request2 = HttpRequest.newBuilder().uri(metricsUri).GET().build();
        var response2 = client.send(request2, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response2.statusCode());
        String body2 = response2.body();

        assertEquals(body1, body2, "Metrics response within TTL should be cached");

        server.stop();
    }

    /**
     * Partial-startup rollback (I2 / Luciferase-7wzml.207): if app.start() throws (port in
     * use), entityConsumer and regionStreamer must be rolled back so they are NOT left running.
     *
     * <p>Verification: after a failed start() the server must be in a clean enough state that
     * a second start() on a free port succeeds — meaning no "already started" on entityConsumer
     * and no live streaming thread leaking in the background.
     */
    @Test
    void testPartialStartupRollbackOnPortConflict() throws Exception {
        // Reserve a port, then try to start the RenderingServer on the same port.
        // app.start(port) will throw because the port is already bound.
        int reservedPort;
        // The server binds loopback, so the port is blocked on loopback (Luciferase-8znoq.67)
        try (var blocker = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            reservedPort = blocker.getLocalPort();

            var config = new RenderingServerConfig(
                reservedPort,       // port already in use → app.start() will throw
                List.of(),
                2,
                SecurityConfig.permissive(),
                CacheConfig.testing(),
                BuildConfig.testing(),
                1_000,
                StreamingConfig.testing(),
                PerformanceConfig.testing(),
                0.0f,
                1024.0f
            );

            server = new RenderingServer(config);

            // start() must throw (port conflict) and NOT leave the server partially running
            assertThrows(Exception.class, () -> server.start(),
                         "start() must throw when port is already bound");

            // Server must report not-started: the rollback must reset the started flag
            assertFalse(server.isStarted(),
                        "isStarted() must be false after a failed start()");
        }
        // blocker is now closed — the port is free again

        // A second start() on a free port must succeed, proving entityConsumer and
        // regionStreamer were properly cleaned up (no "already started" warnings / leaks).
        var config2 = RenderingServerConfig.testing(); // port=0, dynamic
        server = new RenderingServer(config2);
        assertDoesNotThrow(() -> server.start(),
                           "start() on a free port after rollback must succeed");
        assertTrue(server.isStarted(), "Server must be started after recovery start()");
        server.stop();
    }

    /**
     * S1 single-use guard (Luciferase-7wzml.207): after a failed start() (port already in use),
     * a SECOND start() on the SAME object must throw IllegalStateException rather than silently
     * submitting work to the shutdown entityConsumer executor pool.
     * <p>
     * This test verifies the single-use guard path. The existing
     * testPartialStartupRollbackOnPortConflict test covers recovery via a NEW instance.
     */
    @Test
    void testSecondStartAfterFailedStartThrowsIllegalStateException() throws Exception {
        int reservedPort;
        // The server binds loopback, so the port is blocked on loopback (Luciferase-8znoq.67)
        try (var blocker = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            reservedPort = blocker.getLocalPort();

            var config = new RenderingServerConfig(
                reservedPort,
                List.of(),
                2,
                SecurityConfig.permissive(),
                CacheConfig.testing(),
                BuildConfig.testing(),
                1_000,
                StreamingConfig.testing(),
                PerformanceConfig.testing(),
                0.0f,
                1024.0f
            );

            server = new RenderingServer(config);

            // First start() must fail (port in use)
            assertThrows(Exception.class, () -> server.start(),
                         "start() must throw when port is already bound");
            assertFalse(server.isStarted(), "isStarted() must be false after failed start()");

            // Second start() on the SAME object must throw ISE (single-use guard),
            // NOT silently proceed with a dead server backed by shutdown executors.
            var ex = assertThrows(IllegalStateException.class, () -> server.start(),
                                  "Second start() on a failed server must throw IllegalStateException");
            assertTrue(ex.getMessage().contains("single-use"),
                       "Exception message must mention single-use: " + ex.getMessage());
        }
    }

    private static java.util.Set<Thread> liveBackfillThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                     .filter(t -> t.isAlive() && "backfill-retry".equals(t.getName()))
                     .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * shutdownNow() returns before the worker thread has exited, so a bare count taken right after a failed
     * start() can still see it. Join every backfill thread that was not there before, then assert it is gone.
     */
    private static void assertNoNewBackfillThreads(java.util.Set<Thread> before) throws InterruptedException {
        for (var t : liveBackfillThreads()) {
            if (!before.contains(t)) {
                t.join(5_000);
                assertFalse(t.isAlive(), "Backfill executor thread must not outlive a failed start()");
            }
        }
    }

    /**
     * Luciferase-fd59k (1): secureDefaults() enables TLS but supplies no keystore. start() used to call
     * Paths.get(null) and die with an NPE after the backfill executor was created, leaving started=true
     * and the executor thread alive. It must fail with a configuration error that names the missing
     * setting, leave the server stopped, and leave no executor thread behind.
     */
    @Test
    void testSecureDefaultsWithoutKeystoreFailsCleanly() throws InterruptedException {
        var secure = RenderingServerConfig.secureDefaults("a-key");
        var config = new RenderingServerConfig(
            0, secure.upstreams(), secure.regionLevel(), secure.security(), secure.cache(), secure.build(),
            secure.maxEntitiesPerRegion(), secure.streaming(), secure.performance(),
            secure.worldMin(), secure.worldMax());
        server = new RenderingServer(config);
        var threadsBefore = liveBackfillThreads();

        var ex = assertThrows(IllegalStateException.class, () -> server.start(),
                              "TLS without a keystore must fail with a configuration exception, not an NPE");
        assertTrue(ex.getMessage().contains("keystorePath"),
                   "Message must name the missing setting: " + ex.getMessage());

        assertFalse(server.isStarted(), "Server must be left stopped");
        assertNoNewBackfillThreads(threadsBefore);
        assertDoesNotThrow(() -> server.stop(), "stop() on a never-started server is a no-op");

        // start() is not wedged: a retry reports the same configuration error, not 'already started'
        var retry = assertThrows(IllegalStateException.class, () -> server.start());
        assertTrue(retry.getMessage().contains("keystorePath"),
                   "Retry must report the configuration error again: " + retry.getMessage());
        assertNoNewBackfillThreads(threadsBefore);
    }

    /**
     * Luciferase-fd59k (1), other failure points: a failure after the backfill executor is created
     * (here, the port is already bound) must release the executor as well.
     */
    @Test
    void testFailedStartReleasesBackfillExecutor() throws Exception {
        // The server binds loopback, so the port is blocked on loopback (Luciferase-8znoq.67)
        try (var blocker = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            var config = new RenderingServerConfig(
                blocker.getLocalPort(), List.of(), 2, SecurityConfig.permissive(), CacheConfig.testing(),
                BuildConfig.testing(), 1_000, StreamingConfig.testing(), PerformanceConfig.testing(),
                0.0f, 1024.0f);
            server = new RenderingServer(config);
            var threadsBefore = liveBackfillThreads();

            assertThrows(Exception.class, () -> server.start());

            assertFalse(server.isStarted());
            assertNoNewBackfillThreads(threadsBefore);
            assertDoesNotThrow(() -> server.stop());
        }
    }

    @Test
    void testHealthAndMetricsCachedSeparately() throws Exception {
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var client = HttpClient.newHttpClient();
        var healthUri = URI.create("http://localhost:" + server.port() + "/api/health");
        var metricsUri = URI.create("http://localhost:" + server.port() + "/api/metrics");

        // Request health endpoint
        var healthRequest = HttpRequest.newBuilder().uri(healthUri).GET().build();
        var healthResponse = client.send(healthRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, healthResponse.statusCode());

        // Request metrics endpoint - should not return health response
        var metricsRequest = HttpRequest.newBuilder().uri(metricsUri).GET().build();
        var metricsResponse = client.send(metricsRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, metricsResponse.statusCode());

        // Verify responses are different (separate cache keys)
        assertNotEquals(healthResponse.body(), metricsResponse.body(),
                       "Health and metrics should be cached separately");

        server.stop();
    }

    /** The cache expires entries on the server's clock, so a test advances a TestClock instead of waiting. */
    @Test
    void testRegionCacheTtl_followsTheInjectedClock() {
        var ttlMs = RenderingServerConfig.testing().performance().regionCacheTtlMs();
        server = new RenderingServer(RenderingServerConfig.testing());
        var testClock = new TestClock(1_000L);
        server.setClock(testClock);
        server.start();
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var built = new RegionBuilder.BuiltRegion(key.regionId(), 0, RegionBuilder.BuildType.ESVO,
                                                  new byte[100], false, 1L, 1_000L, 1L);
        server.getRegionCache().put(key, RegionCache.CachedRegion.from(built, 1_000L));

        testClock.advance(ttlMs - 1);
        assertTrue(server.getRegionCache().get(key).isPresent(), "inside the TTL the entry is served");
        // The read above counts as an access, so the TTL (expireAfterAccess) starts again from it.
        testClock.advance(ttlMs + 1);

        assertTrue(server.getRegionCache().get(key).isEmpty(), "past the TTL on the injected clock the entry has expired");
    }

    /** A clock with no elapsed-time reading must not break the cache: expiry stays on the system ticker. */
    @Test
    void testRegionCache_withAClockThatCannotMeasureElapsedTime_stillWorks() {
        server = new RenderingServer(RenderingServerConfig.testing());
        server.setClock(com.hellblazer.luciferase.common.time.Clock.fixed(1_000L));
        server.start();
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var built = new RegionBuilder.BuiltRegion(key.regionId(), 0, RegionBuilder.BuildType.ESVO,
                                                  new byte[100], false, 1L, 1_000L, 1L);

        server.getRegionCache().put(key, RegionCache.CachedRegion.from(built, 1_000L));

        assertTrue(server.getRegionCache().get(key).isPresent());
    }

    /** The cache's time base is fixed when the server starts, so a later clock change is refused, not half applied. */
    @Test
    void testSetClock_afterStart_isRefused_andLeavesTheClockAlone() {
        server = new RenderingServer(RenderingServerConfig.testing());
        var first = new TestClock(1_000L);
        server.setClock(first);
        server.start();

        var e = assertThrows(IllegalStateException.class, () -> server.setClock(new TestClock(5_000L)));

        assertTrue(e.getMessage().contains("before start"), e.getMessage());
        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var built = new RegionBuilder.BuiltRegion(key.regionId(), 0, RegionBuilder.BuildType.ESVO,
                                                  new byte[100], false, 1L, 1_000L, 1L);
        server.getRegionCache().put(key, RegionCache.CachedRegion.from(built, 1_000L));
        first.advance(RenderingServerConfig.testing().performance().regionCacheTtlMs() + 1);
        assertTrue(server.getRegionCache().get(key).isEmpty(), "expiry still follows the clock that was set first");
    }

    /** The fallback to the system ticker is silent in behavior, so it logs once at debug. */
    @Test
    void testRegionCache_clockWithoutElapsedTime_logsTheFallbackOnce() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RenderingServer.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        var savedLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        try {
            server = new RenderingServer(RenderingServerConfig.testing());
            server.setClock(Clock.fixed(1_000L));
            server.start();
            var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
            var built = new RegionBuilder.BuiltRegion(key.regionId(), 0, RegionBuilder.BuildType.ESVO,
                                                      new byte[100], false, 1L, 1_000L, 1L);
            server.getRegionCache().put(key, RegionCache.CachedRegion.from(built, 1_000L));
            server.getRegionCache().get(key);
        } finally {
            logger.setLevel(savedLevel);
            logger.detachAppender(appender);
            appender.stop();
        }

        var fallbacks = appender.list.stream()
                                .filter(e -> e.getFormattedMessage().contains("system ticker")).count();
        assertEquals(1, fallbacks, "logged once, however many times the cache reads the time");
    }

    /** After stop() there is no cache, so a clock set then is allowed; it is the one a later start uses. */
    @Test
    void testSetClock_afterStop_isAllowed() {
        server = new RenderingServer(RenderingServerConfig.testing());
        server.start();
        server.stop();

        var later = new TestClock(2_000L);
        assertDoesNotThrow(() -> server.setClock(later));
        server.start();

        var key = new RegionCache.CacheKey(new RegionId(1L, 0), 0);
        var built = new RegionBuilder.BuiltRegion(key.regionId(), 0, RegionBuilder.BuildType.ESVO,
                                                  new byte[100], false, 1L, 2_000L, 1L);
        server.getRegionCache().put(key, RegionCache.CachedRegion.from(built, 2_000L));
        assertTrue(server.getRegionCache().get(key).isPresent());
        later.advance(RenderingServerConfig.testing().performance().regionCacheTtlMs() + 1);
        assertTrue(server.getRegionCache().get(key).isEmpty(), "the later start expires entries on that clock");
    }
}
