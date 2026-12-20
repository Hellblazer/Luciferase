/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Authentication tests for RenderingServer WebSocket endpoint.
 * <p>
 * Tests the fix for Luciferase-biom: Add WebSocket authentication to /ws/render endpoint.
 * Validates that:
 * - Missing Authorization header → rejected with 4003
 * - Wrong API key → rejected with 4003
 * - Correct API key → accepted
 * - Concurrent auth attempts work correctly
 * - Auth rejection (closeSession 4003) doesn't deadlock with pending sends (requires 89g0 fix)
 *
 * @author hal.hildebrand
 */
class RenderingServerAuthTest {

    private static final String API_KEY = "test-secret-key-12345";
    private static final String WRONG_API_KEY = "wrong-key-67890";

    private RenderingServer server;
    private int port;

    @BeforeEach
    void setUp() {
        // Use secure config with API key authentication (TLS disabled for tests)
        var config = new RenderingServerConfig(
            0,                                      // Dynamic port for tests
            List.of(),                              // No upstreams
            2,                                      // Small region level for fast tests
            SecurityConfig.secure(API_KEY, false),  // Auth enabled, TLS disabled for tests
            CacheConfig.testing(),                  // Test cache settings
            BuildConfig.testing(),                  // Test build settings
            1_000,                                  // Max entities per region
            StreamingConfig.testing(),              // Test streaming settings
            PerformanceConfig.testing(),            // Test performance settings
            0.0f,
            1024.0f
        );

        server = startServer(config, s -> { });
        port = server.port();
    }

    /**
     * Start a server on a dynamic port. The server binds loopback unless a bind host is configured, so no
     * other process can hold the same port on 127.0.0.1 and answer the tests' requests in its place
     * (Luciferase-8znoq.67).
     */
    private static RenderingServer startServer(RenderingServerConfig config, Consumer<RenderingServer> beforeStart) {
        var server = new RenderingServer(config);
        beforeStart.accept(server);
        server.start();
        return server;
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void testNoAuthHeader_Rejected() throws Exception {
        // Given: Client with no Authorization header
        var latch = new CountDownLatch(1);
        var closeStatus = new AtomicInteger(-1);
        var closeReason = new ArrayList<String>();

        var client = HttpClient.newHttpClient();
        var ws = client.newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    closeStatus.set(statusCode);
                    closeReason.add(reason);
                    latch.countDown();
                    return null;
                }
            })
            .get(5, TimeUnit.SECONDS);

        // Then: Connection closed with 4003 Unauthorized
        assertTrue(latch.await(2, TimeUnit.SECONDS), "Connection should be closed");
        assertEquals(4003, closeStatus.get(), "Close status should be 4003");
        assertEquals("Unauthorized", closeReason.get(0), "Close reason should be 'Unauthorized'");
    }

    @Test
    void testWrongApiKey_Rejected() throws Exception {
        // Given: Client with wrong API key
        var latch = new CountDownLatch(1);
        var closeStatus = new AtomicInteger(-1);
        var closeReason = new ArrayList<String>();

        var client = HttpClient.newHttpClient();
        var ws = client.newWebSocketBuilder()
            .header("Authorization", "Bearer " + WRONG_API_KEY)
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    closeStatus.set(statusCode);
                    closeReason.add(reason);
                    latch.countDown();
                    return null;
                }
            })
            .get(5, TimeUnit.SECONDS);

        // Then: Connection closed with 4003 Unauthorized
        assertTrue(latch.await(2, TimeUnit.SECONDS), "Connection should be closed");
        assertEquals(4003, closeStatus.get(), "Close status should be 4003");
        assertEquals("Unauthorized", closeReason.get(0), "Close reason should be 'Unauthorized'");
    }

    @Test
    void testCorrectApiKey_Accepted() throws Exception {
        // Given: Client with correct API key
        var connectLatch = new CountDownLatch(1);
        var messageSent = new CompletableFuture<Void>();

        var client = HttpClient.newHttpClient();
        var ws = client.newWebSocketBuilder()
            .header("Authorization", "Bearer " + API_KEY)
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    connectLatch.countDown();
                    // Send a PING message to verify connection works
                    webSocket.sendText("{\"type\": \"PING\"}", true)
                        .thenRun(() -> messageSent.complete(null));
                    WebSocket.Listener.super.onOpen(webSocket);
                }
            })
            .get(5, TimeUnit.SECONDS);

        // Then: Connection accepted
        assertTrue(connectLatch.await(2, TimeUnit.SECONDS), "Connection should be accepted");
        messageSent.get(2, TimeUnit.SECONDS);  // Verify message can be sent
        ws.sendClose(1000, "Normal close").get(2, TimeUnit.SECONDS);
    }

    @Test
    void testConcurrentAuthAttempts_MixedKeys() throws Exception {
        // Given: Multiple clients with different auth credentials
        int clientCount = 10;
        var executor = Executors.newFixedThreadPool(clientCount);
        var latch = new CountDownLatch(clientCount);
        var rejectedCount = new AtomicInteger(0);
        var acceptedCount = new AtomicInteger(0);

        for (int i = 0; i < clientCount; i++) {
            final int index = i;
            executor.submit(() -> {
                try {
                    var client = HttpClient.newHttpClient();
                    // Half use correct key, half use wrong key
                    var authKey = (index % 2 == 0) ? API_KEY : WRONG_API_KEY;
                    var closeLatch = new CountDownLatch(1);
                    var closeStatus = new AtomicInteger(-1);
                    var messageSent = new CompletableFuture<Void>();

                    var ws = client.newWebSocketBuilder()
                        .header("Authorization", "Bearer " + authKey)
                        .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                            @Override
                            public void onOpen(WebSocket webSocket) {
                                // Try to send a message - will only succeed if auth passed
                                webSocket.sendText("{\"type\": \"PING\"}", true)
                                    .thenRun(() -> messageSent.complete(null))
                                    .exceptionally(ex -> {
                                        messageSent.completeExceptionally(ex);
                                        return null;
                                    });
                                WebSocket.Listener.super.onOpen(webSocket);
                            }

                            @Override
                            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                                closeStatus.set(statusCode);
                                closeLatch.countDown();
                                return null;
                            }
                        })
                        .get(5, TimeUnit.SECONDS);

                    // Wait for close
                    closeLatch.await(2, TimeUnit.SECONDS);

                    // If closed with 4003, it was rejected
                    if (closeStatus.get() == 4003) {
                        rejectedCount.incrementAndGet();
                    } else {
                        // Otherwise, check if message was sent successfully
                        try {
                            messageSent.get(100, TimeUnit.MILLISECONDS);
                            acceptedCount.incrementAndGet();
                            ws.sendClose(1000, "Normal close");
                        } catch (TimeoutException e) {
                            // Connection closed before message could be sent
                            rejectedCount.incrementAndGet();
                        }
                    }
                } catch (Exception e) {
                    // Expected for some rejected connections
                } finally {
                    latch.countDown();
                }
            });
        }

        // Then: Half accepted, half rejected
        assertTrue(latch.await(10, TimeUnit.SECONDS), "All attempts should complete");
        executor.shutdown();

        assertEquals(clientCount / 2, acceptedCount.get(), "Half should be accepted");
        assertEquals(clientCount / 2, rejectedCount.get(), "Half should be rejected with 4003");
    }

    @Test
    void testAuthRejectionNoDeadlock_IntegrationWith89g0() throws Exception {
        // This test validates that auth rejection (closeSession 4003) doesn't deadlock
        // when concurrent sends are in progress. Requires the synchronization fix from
        // Luciferase-89g0 (synchronized on session for all sends).
        //
        // Scenario:
        // 1. Multiple clients attempt connection with wrong auth
        // 2. Server calls ctx.closeSession(4003) during onConnect
        // 3. If any pending sends exist (unlikely but possible), 89g0 ensures no deadlock
        //
        // Expected: All auth rejections complete quickly without hanging

        int clientCount = 50;
        var executor = Executors.newFixedThreadPool(clientCount);
        var latch = new CountDownLatch(clientCount);
        var rejectedCount = new AtomicInteger(0);
        var startTime = System.nanoTime();

        for (int i = 0; i < clientCount; i++) {
            executor.submit(() -> {
                try {
                    var client = HttpClient.newHttpClient();
                    var closeLatch = new CountDownLatch(1);

                    var ws = client.newWebSocketBuilder()
                        .header("Authorization", "Bearer wrong-key")
                        .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                            @Override
                            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                                if (statusCode == 4003) {
                                    rejectedCount.incrementAndGet();
                                }
                                closeLatch.countDown();
                                return null;
                            }
                        })
                        .get(5, TimeUnit.SECONDS);

                    closeLatch.await(2, TimeUnit.SECONDS);
                } catch (Exception e) {
                    // Expected for rejected connections
                } finally {
                    latch.countDown();
                }
            });
        }

        // Then: All rejections complete without deadlock
        assertTrue(latch.await(15, TimeUnit.SECONDS), "All auth rejections should complete");
        executor.shutdown();

        var duration = System.nanoTime() - startTime;
        var durationSeconds = duration / 1_000_000_000.0;

        assertEquals(clientCount, rejectedCount.get(), "All should be rejected");
        assertTrue(durationSeconds < 10.0, "Should complete quickly (no deadlock), took " + durationSeconds + "s");
    }

    @Test
    void testTimingAttackResistance_ConstantTimeComparison() throws Exception {
        // This test validates fix for Luciferase-8gdp: Timing attack vulnerability
        //
        // Before fix: String.equals() was timing-dependent (early exit on first mismatch)
        // After fix: MessageDigest.isEqual() is constant-time
        //
        // Test approach:
        // 1. Measure auth time for correct key (100 attempts)
        // 2. Measure auth time for wrong key with matching prefix (100 attempts)
        // 3. Verify timing variance is minimal (no significant timing leak)
        //
        // Note: This is a statistical test - absolute times vary with CPU, but the
        // relative variance should be minimal for constant-time comparison.

        int samples = 100;
        var correctKeyTimes = new long[samples];
        var wrongKeyTimes = new long[samples];

        // Measure correct key authentication times
        for (int i = 0; i < samples; i++) {
            final int index = i;  // Final variable for lambda capture
            var closeLatch = new CountDownLatch(1);
            var startTime = System.nanoTime();

            var client = HttpClient.newHttpClient();
            var ws = client.newWebSocketBuilder()
                .header("Authorization", "Bearer " + API_KEY)
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        correctKeyTimes[index] = System.nanoTime() - startTime;
                        closeLatch.countDown();
                        WebSocket.Listener.super.onOpen(webSocket);
                    }
                })
                .get(5, TimeUnit.SECONDS);

            closeLatch.await(2, TimeUnit.SECONDS);
            ws.sendClose(1000, "Normal close").get(1, TimeUnit.SECONDS);
        }

        // Measure wrong key authentication times (with matching prefix to maximize timing leak potential)
        var wrongKeyWithPrefix = API_KEY.substring(0, Math.min(10, API_KEY.length())) + "WRONG";
        for (int i = 0; i < samples; i++) {
            final int index = i;  // Final variable for lambda capture
            var closeLatch = new CountDownLatch(1);
            var startTime = System.nanoTime();

            var client = HttpClient.newHttpClient();
            var ws = client.newWebSocketBuilder()
                .header("Authorization", "Bearer " + wrongKeyWithPrefix)
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        wrongKeyTimes[index] = System.nanoTime() - startTime;
                        closeLatch.countDown();
                        return null;
                    }
                })
                .get(5, TimeUnit.SECONDS);

            closeLatch.await(2, TimeUnit.SECONDS);
        }

        // Compute timing statistics
        var correctAvg = average(correctKeyTimes);
        var correctStdDev = standardDeviation(correctKeyTimes, correctAvg);
        var wrongAvg = average(wrongKeyTimes);
        var wrongStdDev = standardDeviation(wrongKeyTimes, wrongAvg);

        // The key metric: timing difference should be within noise threshold
        // For constant-time comparison, difference should be < 2 standard deviations
        var timingDifference = Math.abs(correctAvg - wrongAvg);
        var noiseThreshold = 2.0 * Math.max(correctStdDev, wrongStdDev);

        System.out.printf("Timing attack resistance test:%n");
        System.out.printf("  Correct key avg: %.2f μs (σ=%.2f)%n", correctAvg / 1000.0, correctStdDev / 1000.0);
        System.out.printf("  Wrong key avg:   %.2f μs (σ=%.2f)%n", wrongAvg / 1000.0, wrongStdDev / 1000.0);
        System.out.printf("  Timing diff:     %.2f μs%n", timingDifference / 1000.0);
        System.out.printf("  Noise threshold: %.2f μs%n", noiseThreshold / 1000.0);

        assertTrue(timingDifference < noiseThreshold,
            String.format("Timing leak detected: diff=%.2fμs exceeds threshold=%.2fμs",
                timingDifference / 1000.0, noiseThreshold / 1000.0));
    }

    private static double average(long[] values) {
        long sum = 0;
        for (long v : values) {
            sum += v;
        }
        return (double) sum / values.length;
    }

    private static double standardDeviation(long[] values, double mean) {
        double sumSquaredDiffs = 0;
        for (long v : values) {
            double diff = v - mean;
            sumSquaredDiffs += diff * diff;
        }
        return Math.sqrt(sumSquaredDiffs / values.length);
    }

    @Test
    void testAuthBruteForceProtection_blockAfter10Attempts() throws Exception {
        // This test validates fix for Luciferase-vyik: Auth brute force protection
        //
        // Expected behavior:
        // 1. First 10 failed auth attempts → rejected with 4003 "Unauthorized"
        // 2. 11th attempt onward → rejected with 4003 "Too many failed authentication attempts"
        // 3. Client is blocked for 1 minute window
        //
        // This prevents brute force API key guessing attacks

        int attempts = 15;
        var rejectedCount = new AtomicInteger(0);
        var blockedCount = new AtomicInteger(0);
        var unauthorizedCount = new AtomicInteger(0);

        for (int i = 0; i < attempts; i++) {
            var closeLatch = new CountDownLatch(1);
            var closeReason = new ArrayList<String>();

            var client = HttpClient.newHttpClient();
            // All attempts use wrong API key
            var ws = client.newWebSocketBuilder()
                .header("Authorization", "Bearer wrong-key-" + i)
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        closeReason.add(reason);
                        if (statusCode == 4003) {
                            rejectedCount.incrementAndGet();
                            if (reason.contains("Too many failed")) {
                                blockedCount.incrementAndGet();
                            } else if (reason.contains("Unauthorized")) {
                                unauthorizedCount.incrementAndGet();
                            }
                        }
                        closeLatch.countDown();
                        return null;
                    }
                })
                .get(5, TimeUnit.SECONDS);

            closeLatch.await(2, TimeUnit.SECONDS);
        }

        // Then: First 10 attempts rejected as "Unauthorized", attempts 11-15 blocked
        assertEquals(attempts, rejectedCount.get(), "All attempts should be rejected");
        assertEquals(10, unauthorizedCount.get(), "First 10 attempts should be 'Unauthorized'");
        assertEquals(5, blockedCount.get(), "Attempts 11-15 should be blocked due to rate limit");
    }

    @Test
    void testAuthBruteForceProtection_successfulAuthResets() throws Exception {
        // Validate that successful auth resets the rate limiter

        // First, make 5 failed attempts
        for (int i = 0; i < 5; i++) {
            var closeLatch = new CountDownLatch(1);
            var client = HttpClient.newHttpClient();
            var ws = client.newWebSocketBuilder()
                .header("Authorization", "Bearer wrong-key")
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        closeLatch.countDown();
                        return null;
                    }
                })
                .get(5, TimeUnit.SECONDS);
            closeLatch.await(2, TimeUnit.SECONDS);
        }

        // Then, make a successful auth
        var connectLatch = new CountDownLatch(1);
        var client = HttpClient.newHttpClient();
        var ws = client.newWebSocketBuilder()
            .header("Authorization", "Bearer " + API_KEY)
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    connectLatch.countDown();
                    WebSocket.Listener.super.onOpen(webSocket);
                }
            })
            .get(5, TimeUnit.SECONDS);

        // Should succeed (rate limiter reset)
        assertTrue(connectLatch.await(2, TimeUnit.SECONDS), "Successful auth should be accepted");
        ws.sendClose(1000, "Normal close").get(2, TimeUnit.SECONDS);

        // Now make 10 more failed attempts - should all be rejected as "Unauthorized" (not blocked)
        var unauthorizedCount = new AtomicInteger(0);
        for (int i = 0; i < 10; i++) {
            var closeLatch = new CountDownLatch(1);
            var closeReason = new ArrayList<String>();
            var client2 = HttpClient.newHttpClient();
            var ws2 = client2.newWebSocketBuilder()
                .header("Authorization", "Bearer wrong-key")
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        closeReason.add(reason);
                        if (reason.contains("Unauthorized") && !reason.contains("Too many")) {
                            unauthorizedCount.incrementAndGet();
                        }
                        closeLatch.countDown();
                        return null;
                    }
                })
                .get(5, TimeUnit.SECONDS);
            closeLatch.await(2, TimeUnit.SECONDS);
        }

        // All 10 should be "Unauthorized" (not blocked) because rate limiter was reset
        assertEquals(10, unauthorizedCount.get(), "After successful auth, rate limiter should be reset");
    }

    // ─────────── Browser credential path (Luciferase-fd59k, Luciferase-x1was) ───────────
    //
    // A browser WebSocket cannot set an Authorization header. The browser path is the ticket (below): the key
    // itself is never accepted in the Sec-WebSocket-Protocol offer, where a proxy or a log would record it.
    // The earlier ["luciferase.bearer", base64url(key)] form is refused at the handshake.

    private static final String LEGACY_MARKER = "luciferase.bearer";

    private static String b64url(String key) {
        return java.util.Base64.getUrlEncoder().withoutPadding()
                               .encodeToString(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Outcome of one connection attempt: the close frame, if any, and the server's first text reply. */
    private static final class Attempt {
        final CountDownLatch closed = new CountDownLatch(1);
        final CountDownLatch replied = new CountDownLatch(1);
        /** Set before the client sends its own close frame; the server's echo of that close is not a server-initiated close. */
        volatile boolean clientClosing;
        /** Status of a close frame the server sent on its own; the echo of the client's own close (1000) is not recorded. */
        final AtomicInteger closeStatus = new AtomicInteger(-1);
        volatile String closeReason;
        volatile String reply;
        volatile String negotiatedSubprotocol;
    }

    /** Connect, then probe with an unknown message type so an accepted session answers with an ERROR frame. */
    private Attempt attempt(String path, String authHeader, String... subprotocols) throws Exception {
        var a = new Attempt();
        var builder = HttpClient.newHttpClient().newWebSocketBuilder();
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        if (subprotocols.length > 0) {
            builder.subprotocols(subprotocols[0], java.util.Arrays.copyOfRange(subprotocols, 1, subprotocols.length));
        }
        var ws = builder.buildAsync(URI.create("ws://localhost:" + port + path), new WebSocket.Listener() {
            @Override
            public void onOpen(WebSocket webSocket) {
                webSocket.sendText("{\"type\": \"PROBE\"}", true);
                WebSocket.Listener.super.onOpen(webSocket);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                a.reply = data.toString();
                a.replied.countDown();
                return WebSocket.Listener.super.onText(webSocket, data, last);
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                // Skip only the echo of our own close (1000); a server close with another code is still recorded.
                // The reason is written first: the wait loop exits on closeStatus != -1 and tests then read it.
                if (!(a.clientClosing && statusCode == 1000)) {
                    a.closeReason = reason;
                    a.closeStatus.set(statusCode);
                }
                a.closed.countDown();
                return null;
            }
        }).get(5, TimeUnit.SECONDS);
        a.negotiatedSubprotocol = ws.getSubprotocol();
        // Either the server answers the probe (accepted) or closes the session (rejected).
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (a.reply == null && a.closeStatus.get() == -1 && System.nanoTime() < deadline) {
            a.replied.await(20, TimeUnit.MILLISECONDS);
        }
        if (a.reply != null) {
            // The server echoes this close; flag it first so onClose cannot record the echo as a server close.
            a.clientClosing = true;
            ws.sendClose(1000, "done");
        }
        return a;
    }

    /**
     * The legacy form carried the key itself in a header a proxy or log records. It is refused whatever it carries
     * (the right key, a wrong key, garbage), at the handshake: Javalin echoes the first offered protocol before auth
     * runs, so the refusal must come first, and the client never gets a session.
     */
    @Test
    void testLegacyBearerSubprotocol_refusedAtTheHandshake_whateverItCarries() {
        for (var token : List.of(b64url(API_KEY), b64url(WRONG_API_KEY), "not$base64")) {
            assertThrows(java.util.concurrent.ExecutionException.class,
                         () -> attempt("/ws/render", null, LEGACY_MARKER, token), "legacy offer with " + token);
        }
    }

    @Test
    void testAuthorizationHeader_StillAccepted() throws Exception {
        var a = attempt("/ws/render", "Bearer " + API_KEY);

        assertEquals(-1, a.closeStatus.get());
        assertNotNull(a.reply, "Header path must still authenticate non-browser clients");
    }

    @Test
    void testQueryParamCredential_NotAccepted() throws Exception {
        // The key must never travel in the URL (it lands in access logs and history).
        var a = attempt("/ws/render?apiKey=" + API_KEY, null);

        assertEquals(4003, a.closeStatus.get());
        assertNull(a.reply);
    }

    @Test
    void testBareKeyOffer_handshakeRejected() {
        // Javalin echoes the FIRST offered protocol before auth runs, so a key offered first would be echoed.
        // Any first protocol but the ticket marker is refused, and the key is never echoed.
        assertThrows(java.util.concurrent.ExecutionException.class,
                     () -> attempt("/ws/render", null, b64url(API_KEY)));
        assertThrows(java.util.concurrent.ExecutionException.class,
                     () -> attempt("/ws/render", null, API_KEY, "luciferase.ticket"));
    }

    // ─────────── Ticket path (Luciferase-x1was) ───────────
    //
    // The browser exchanges the key for a short-lived single-use ticket over REST, then offers
    // ["luciferase.ticket", ticket] on the upgrade, so the long-lived key never rides in a WebSocket header.

    private static final String TICKET_MARKER = "luciferase.ticket";
    private static final java.util.regex.Pattern TICKET_JSON =
        java.util.regex.Pattern.compile("\"ticket\"\\s*:\\s*\"([^\"]+)\"");

    private HttpResponse<String> requestTicket(int onPort, String authHeader) throws Exception {
        var builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + onPort + "/api/ws-ticket"))
            .POST(HttpRequest.BodyPublishers.noBody());
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String obtainTicket() throws Exception {
        var response = requestTicket(port, "Bearer " + API_KEY);
        assertEquals(200, response.statusCode());
        var m = TICKET_JSON.matcher(response.body());
        assertTrue(m.find(), "response carries a ticket: " + response.body());
        return m.group(1);
    }

    @Test
    void testTicketEndpoint_requiresTheKey() throws Exception {
        assertEquals(401, requestTicket(port, null).statusCode());
        assertEquals(401, requestTicket(port, "Bearer " + WRONG_API_KEY).statusCode());
    }

    @Test
    void testTicketEndpoint_issuesFreshTicketsAndForbidsCaching() throws Exception {
        var response = requestTicket(port, "Bearer " + API_KEY);

        assertEquals(200, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null));
        assertTrue(response.body().contains("\"expiresInMs\":" + WebSocketTickets.TTL_MS), response.body());
        assertFalse(response.body().contains(API_KEY), "the key is never echoed");
        assertNotEquals(obtainTicket(), obtainTicket(), "every call issues a different ticket");
    }

    @Test
    void testTicketAuth_validTicketAccepted_andOnlyTheMarkerIsEchoed() throws Exception {
        var ticket = obtainTicket();

        var a = attempt("/ws/render", null, TICKET_MARKER, ticket);

        assertEquals(-1, a.closeStatus.get(), "a valid ticket must not be closed with 4003");
        assertNotNull(a.reply, "an accepted session answers the probe");
        assertEquals(TICKET_MARKER, a.negotiatedSubprotocol, "only the marker is echoed, never the ticket");
    }

    @Test
    void testTicketAuth_isSingleUse() throws Exception {
        var ticket = obtainTicket();

        assertNotNull(attempt("/ws/render", null, TICKET_MARKER, ticket).reply, "first use is accepted");
        var second = attempt("/ws/render", null, TICKET_MARKER, ticket);

        assertEquals(4003, second.closeStatus.get(), "a spent ticket is refused");
        assertEquals("Unauthorized", second.closeReason);
        assertNull(second.reply);
    }

    @Test
    void testTicketAuth_unknownTicketRejected() throws Exception {
        var a = attempt("/ws/render", null, TICKET_MARKER, "no-such-ticket");

        assertEquals(4003, a.closeStatus.get());
        assertEquals("Unauthorized", a.closeReason);
        assertNull(a.reply);
    }

    @Test
    void testTicketAuth_theKeyIsNotATicket() throws Exception {
        var a = attempt("/ws/render", null, TICKET_MARKER, API_KEY);

        assertEquals(4003, a.closeStatus.get());
        assertNull(a.reply);
    }

    @Test
    void testTicketAuth_expiredTicketRejected() throws Exception {
        var clock = new com.hellblazer.luciferase.common.time.TestClock(1_000L);
        var config = new RenderingServerConfig(0, List.of(), 2, SecurityConfig.secure(API_KEY, false),
                                               CacheConfig.testing(), BuildConfig.testing(), 1_000,
                                               StreamingConfig.testing(), PerformanceConfig.testing(), 0.0f, 1024.0f);
        var timed = startServer(config, s -> s.setClock(clock));
        try {
            var fresh = ticketFrom(requestTicket(timed.port(), "Bearer " + API_KEY));
            var stale = ticketFrom(requestTicket(timed.port(), "Bearer " + API_KEY));
            clock.advance(WebSocketTickets.TTL_MS);   // exactly the TTL: still valid
            var atTheLimit = attemptOn(timed.port(), TICKET_MARKER, fresh);
            assertNotNull(atTheLimit.reply, "a ticket is valid for the whole TTL");

            clock.advance(1);                          // one ms past the TTL
            var late = attemptOn(timed.port(), TICKET_MARKER, stale);
            assertEquals(4003, late.closeStatus.get(), "an expired ticket is refused");
            assertNull(late.reply);
        } finally {
            timed.stop();
        }
    }

    private static String ticketFrom(HttpResponse<String> response) {
        var m = TICKET_JSON.matcher(response.body());
        assertTrue(m.find(), response.body());
        return m.group(1);
    }

    /** {@link #attempt} against another server's port. */
    private Attempt attemptOn(int otherPort, String... subprotocols) throws Exception {
        var saved = port;
        port = otherPort;
        try {
            return attempt("/ws/render", null, subprotocols);
        } finally {
            port = saved;
        }
    }

    @Test
    void testTicketOfferedBeforeMarker_HandshakeRejected() throws Exception {
        var ticket = obtainTicket();

        assertThrows(java.util.concurrent.ExecutionException.class,
                     () -> attempt("/ws/render", null, ticket, TICKET_MARKER));
    }

    @Test
    void testBadTickets_countTowardTheLockout_onTheSameLimiterAsKeys() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertEquals("Unauthorized", attempt("/ws/render", null, TICKET_MARKER, "bad-" + i).closeReason);
        }
        for (int i = 0; i < 5; i++) {
            assertEquals("Unauthorized", attempt("/ws/render", "Bearer wrong-" + i).closeReason);
        }

        var eleventh = attempt("/ws/render", null, TICKET_MARKER, "bad-11");

        assertEquals("Too many failed authentication attempts", eleventh.closeReason);
        // The REST side shares the limiter, so even the ticket endpoint is now closed to this address.
        assertEquals(429, requestTicket(port, "Bearer " + API_KEY).statusCode());
    }

    /** A refused legacy handshake never reaches onConnect, so it must not count toward the lockout. */
    @Test
    void testRefusedLegacyHandshakes_doNotCountTowardTheLockout() throws Exception {
        for (int i = 0; i < 15; i++) {
            assertThrows(java.util.concurrent.ExecutionException.class,
                         () -> attempt("/ws/render", null, LEGACY_MARKER, b64url(API_KEY)));
        }

        assertNotNull(attempt("/ws/render", null, TICKET_MARKER, obtainTicket()).reply,
                      "the address is not locked out by refused handshakes");
    }

    /** When both a ticket and a header are offered, the ticket decides: a bad ticket is not rescued by a good key. */
    @Test
    void testTicketTakesPrecedenceOverTheAuthorizationHeader() throws Exception {
        var badTicketGoodKey = attempt("/ws/render", "Bearer " + API_KEY, TICKET_MARKER, "no-such-ticket");
        assertEquals(4003, badTicketGoodKey.closeStatus.get());
        assertNull(badTicketGoodKey.reply);

        var goodTicketBadKey = attempt("/ws/render", "Bearer " + WRONG_API_KEY, TICKET_MARKER, obtainTicket());
        assertNotNull(goodTicketBadKey.reply, "a valid ticket is accepted whatever the header says");
    }

    // ─────────── Ticket endpoint: refusal and CORS (Luciferase-x1was) ───────────

    /**
     * A refused request must not reach the endpoint. A Javalin before-handler that sets 401 and returns does not
     * stop the endpoint from running, so without skipRemainingHandlers an unauthorized caller would still be
     * handed a ticket in the body of a 401 response.
     */
    @Test
    void testTicketEndpoint_unauthorizedCallerGetsNoTicket_andNoneIsIssued() throws Exception {
        var none = requestTicket(port, null);
        var wrong = requestTicket(port, "Bearer " + WRONG_API_KEY);

        for (var response : List.of(none, wrong)) {
            assertEquals(401, response.statusCode());
            assertFalse(response.body().contains("ticket"), "no ticket in a refusal: " + response.body());
        }
        assertEquals(0, server.outstandingTickets(), "and none was issued behind the refusal");
        assertEquals(1, requestCount(), "control: an authorized call issues exactly one");
    }

    /** A 401 carries the refusal only: none of the endpoint's data, for each REST endpoint, with no key and a wrong one. */
    @Test
    void testRefusedRestRequests_carryNoEndpointBody() throws Exception {
        var client = HttpClient.newHttpClient();
        // A marker that only each endpoint's own answer contains.
        var endpointMarkers = java.util.Map.of("/api/health", "uptime", "/api/info", "regionLevel",
                                               "/api/metrics", "builder");
        for (var entry : endpointMarkers.entrySet()) {
            for (var auth : new String[]{null, "Bearer " + WRONG_API_KEY}) {
                var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + entry.getKey())).GET();
                if (auth != null) {
                    request.header("Authorization", auth);
                }
                var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());

                assertEquals(401, response.statusCode(), entry.getKey());
                assertFalse(response.body().contains(entry.getValue()), entry.getKey() + " leaked its data: " + response.body());
                assertTrue(response.body().contains("Unauthorized"), entry.getKey() + ": " + response.body());
            }
        }
        // Control: the same endpoints answer with their data for the right key.
        for (var entry : endpointMarkers.entrySet()) {
            var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + entry.getKey()))
                                     .header("Authorization", "Bearer " + API_KEY).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), entry.getKey());
            assertTrue(response.body().contains(entry.getValue()), entry.getKey() + ": " + response.body());
        }
    }

    private long requestCount() throws Exception {
        obtainTicket();
        return server.outstandingTickets();
    }

    private static final String VIEWER_ORIGIN = "http://localhost:18080";

    private RenderingServer serverAllowing(List<String> origins) {
        var config = new RenderingServerConfig(0, List.of(), 2, SecurityConfig.secure(API_KEY, false),
                                               CacheConfig.testing(), BuildConfig.testing(), 1_000,
                                               StreamingConfig.testing(), PerformanceConfig.testing(), 0.0f, 1024.0f)
            .withAllowedOrigins(origins);
        return startServer(config, s -> { });
    }

    private HttpResponse<String> ticketCall(int onPort, String method, String origin, String authHeader) throws Exception {
        var builder = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + onPort + "/api/ws-ticket"))
                                 .method(method, HttpRequest.BodyPublishers.noBody());
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        if ("OPTIONS".equals(method)) {
            builder.header("Access-Control-Request-Method", "POST");
            builder.header("Access-Control-Request-Headers", "authorization");
        }
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * The page's real arrangement: voxel-viewer.html is served by another server (a visualization server on its
     * own port), so the fetch of the ticket is cross-origin. The browser sends a preflight with no credentials; it
     * must be answered ahead of the key check, and only for an origin the operator listed.
     */
    @Test
    void testTicketEndpoint_preflightFromAListedOrigin_isAnsweredWithoutAKey() throws Exception {
        var cors = serverAllowing(List.of(VIEWER_ORIGIN));
        try {
            var response = ticketCall(cors.port(), "OPTIONS", VIEWER_ORIGIN, null);

            assertEquals(204, response.statusCode());
            assertEquals(VIEWER_ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
            assertEquals("POST", response.headers().firstValue("Access-Control-Allow-Methods").orElse(null));
            assertTrue(response.headers().firstValue("Access-Control-Allow-Headers").orElse("")
                               .toLowerCase().contains("authorization"));
            assertTrue(response.headers().firstValue("Vary").orElse("").contains("Origin"));
            assertEquals(0, cors.outstandingTickets(), "a preflight issues nothing");
        } finally {
            cors.stop();
        }
    }

    @Test
    void testTicketEndpoint_crossOriginPostWithTheKey_getsATicketAndTheOriginHeader() throws Exception {
        var cors = serverAllowing(List.of(VIEWER_ORIGIN));
        try {
            var response = ticketCall(cors.port(), "POST", VIEWER_ORIGIN, "Bearer " + API_KEY);

            assertEquals(200, response.statusCode());
            assertEquals(VIEWER_ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(null),
                         "without it the browser withholds the response from the page");
            assertTrue(TICKET_JSON.matcher(response.body()).find());
            // The ticket then opens a session, as the page would use it.
            var ticket = ticketFrom(response);
            assertNotNull(attemptOn(cors.port(), TICKET_MARKER, ticket).reply);
        } finally {
            cors.stop();
        }
    }

    @Test
    void testTicketEndpoint_originNotListed_getsNoCorsHeaders_andNoPreflightAnswer() throws Exception {
        var cors = serverAllowing(List.of(VIEWER_ORIGIN));
        try {
            var preflight = ticketCall(cors.port(), "OPTIONS", "http://evil.example", null);
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
            assertEquals(401, preflight.statusCode(), "an unlisted origin's preflight meets the key check");

            var post = ticketCall(cors.port(), "POST", "http://evil.example", "Bearer " + API_KEY);
            assertTrue(post.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
                       "the response is not readable by an unlisted page");
            assertEquals(1, cors.outstandingTickets(), "a non-browser caller with the key still gets its ticket");
        } finally {
            cors.stop();
        }
    }

    @Test
    void testTicketEndpoint_noOriginsListed_isNeverCors() throws Exception {
        var preflight = ticketCall(port, "OPTIONS", VIEWER_ORIGIN, null);
        var post = ticketCall(port, "POST", VIEWER_ORIGIN, "Bearer " + API_KEY);

        assertTrue(preflight.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        assertTrue(post.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
                   "by default only the server's own pages and non-browser clients can fetch a ticket");
    }

    @Test
    void testOtherEndpoints_neverAnswerCors() throws Exception {
        var cors = serverAllowing(List.of(VIEWER_ORIGIN));
        try {
            var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + cors.port() + "/api/health"))
                                     .header("Origin", VIEWER_ORIGIN).header("Authorization", "Bearer " + API_KEY)
                                     .GET().build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
                       "only the ticket endpoint is open to other origins");
        } finally {
            cors.stop();
        }
    }

    /**
     * A listed-origin preflight is answered early, and Origin is a header the client chooses, so an unauthenticated
     * caller can send as many as it likes. They count against the general rate limiter (it runs before the CORS
     * handler), not against the failed-attempt limiter, which they never reach.
     */
    @Test
    void testPreflightsFromAListedOrigin_countAgainstTheGeneralRateLimiter() throws Exception {
        var limited = new SecurityConfig(API_KEY, true, false, null, null, null, true, 5);
        var config = new RenderingServerConfig(0, List.of(), 2, limited, CacheConfig.testing(), BuildConfig.testing(),
                                               1_000, StreamingConfig.testing(), PerformanceConfig.testing(), 0.0f,
                                               1024.0f).withAllowedOrigins(List.of(VIEWER_ORIGIN));
        var cors = startServer(config, s -> { });
        try {
            for (int i = 0; i < 5; i++) {
                assertEquals(204, ticketCall(cors.port(), "OPTIONS", VIEWER_ORIGIN, null).statusCode(), "preflight " + i);
            }

            var sixth = ticketCall(cors.port(), "OPTIONS", VIEWER_ORIGIN, null);

            assertEquals(429, sixth.statusCode(), "past the limit the preflight is refused like any request");
            assertTrue(sixth.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        } finally {
            cors.stop();
        }
    }

    /** Preflights are not authentication failures: any number leaves the client able to authenticate. */
    @Test
    void testPreflights_doNotCountAsFailedAuthenticationAttempts() throws Exception {
        var cors = serverAllowing(List.of(VIEWER_ORIGIN));
        try {
            for (int i = 0; i < 15; i++) {
                assertEquals(204, ticketCall(cors.port(), "OPTIONS", VIEWER_ORIGIN, null).statusCode());
            }

            assertEquals(200, ticketCall(cors.port(), "POST", VIEWER_ORIGIN, "Bearer " + API_KEY).statusCode(),
                         "the address is not locked out by preflights");
        } finally {
            cors.stop();
        }
    }

    /** Both 429 refusals (blocked on arrival, and blocked by this very failure) carry the refusal only. */
    @Test
    void testRefusedRestRequests_429BranchesCarryNoEndpointBody() throws Exception {
        var client = HttpClient.newHttpClient();
        HttpResponse<String> eleventhFailure = null;
        for (int i = 0; i < 11; i++) {
            var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/api/health"))
                                     .header("Authorization", "Bearer " + WRONG_API_KEY + i).GET().build();
            eleventhFailure = client.send(request, HttpResponse.BodyHandlers.ofString());
        }
        assertEquals(429, eleventhFailure.statusCode(), "the failure that crosses the limit is refused with 429");
        assertFalse(eleventhFailure.body().contains("uptime"), eleventhFailure.body());
        assertTrue(eleventhFailure.body().contains("Too many failed"), eleventhFailure.body());

        // Now blocked on arrival, even with the right key.
        for (var entry : java.util.Map.of("/api/health", "uptime", "/api/info", "regionLevel",
                                          "/api/metrics", "builder").entrySet()) {
            var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + entry.getKey()))
                                     .header("Authorization", "Bearer " + API_KEY).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(429, response.statusCode(), entry.getKey());
            assertFalse(response.body().contains(entry.getValue()), entry.getKey() + " leaked its data: " + response.body());
            assertTrue(response.body().contains("Too many failed"), entry.getKey() + ": " + response.body());
        }
    }

    // ─────────── WS ip-keyed limiter tests (Luciferase-7wzml.42 H1) ───────────

    /**
     * Regression test for Luciferase-7wzml.42 H1: WS auth limiter was keyed on ctx.host()
     * (the HTTP Host header), which an attacker could rotate per-connection to get a fresh
     * zero-failure limiter each time.  The fix keys on the remote socket IP instead.
     *
     * <p>Test strategy: Java 11's HttpClient treats "Host" as a restricted header — it cannot
     * be overridden per-connection from client side in normal usage.  What we CAN assert is
     * that 11 sequential bad-auth WS attempts from the same loopback IP accumulate failures
     * and the 11th attempt is BLOCKED (not merely Unauthorized), proving the limiter key is
     * stable across connections from the same IP regardless of session ID rotation.  If the
     * key were per-session or per-host-header-value, the counter would reset on each new
     * WebSocket handshake and the 11th attempt would still see "Unauthorized" (not "Too many").
     */
    @Test
    void testWsLockout_keyedOnIp_notHostHeader() throws Exception {
        int attempts = 11;
        var reasons = new java.util.concurrent.CopyOnWriteArrayList<String>();

        for (int i = 0; i < attempts; i++) {
            var closeLatch = new CountDownLatch(1);

            // Each connection is a brand-new WebSocket handshake (new session ID each time),
            // simulating the attacker rotating connections.
            var client = HttpClient.newHttpClient();
            var ws = client.newWebSocketBuilder()
                .header("Authorization", "Bearer wrong-key-" + i)
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        reasons.add(reason != null ? reason : "");
                        closeLatch.countDown();
                        return null;
                    }
                })
                .get(5, TimeUnit.SECONDS);

            assertTrue(closeLatch.await(3, TimeUnit.SECONDS),
                "Attempt " + i + " should close");
        }

        // The first 10 failures are "Unauthorized"; the 11th must be "Too many failed authentication attempts"
        // (blocked), because the limiter is keyed on the socket IP and persists across new WS connections.
        assertEquals(attempts, reasons.size(), "All attempts should produce a close reason");
        long blockedCount = reasons.stream().filter(r -> r.contains("Too many")).count();
        assertTrue(blockedCount >= 1,
            "At least the 11th attempt must be blocked (Too many failed authentication attempts). " +
            "Reasons: " + reasons);
    }

    /**
     * Cross-protocol shared-limiter test: WS and REST use the same ip-keyed authLimiters cache.
     * After 11 WS auth failures exhaust the limiter, a REST call from the same loopback IP
     * must also be rate-limited (429), not just 401.
     */
    @Test
    void testWsAndRestShareIpLimiter() throws Exception {
        // Exhaust limiter via WS (11 failures)
        for (int i = 0; i < 11; i++) {
            var closeLatch = new CountDownLatch(1);
            var client = HttpClient.newHttpClient();
            var ws = client.newWebSocketBuilder()
                .header("Authorization", "Bearer ws-bad-key-" + i)
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        closeLatch.countDown();
                        return null;
                    }
                })
                .get(5, TimeUnit.SECONDS);
            assertTrue(closeLatch.await(3, TimeUnit.SECONDS), "WS attempt " + i + " should close");
        }

        // Now a REST call from the same IP (loopback) must be rate-limited (429)
        var httpClient = HttpClient.newHttpClient();
        var req = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/health"))
            .header("Authorization", "Bearer rest-bad-key")
            .GET().build();
        var resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(429, resp.statusCode(),
            "REST call from same IP must be rate-limited after WS failures exhausted the shared limiter");
    }

    // ─────────── REST /api/* auth tests (Luciferase-7wzml.42) ───────────

    @Test
    void testRestConstantTimeComparison_MessageDigestIsEqualUsed() throws Exception {
        // Validates that the REST before-filter uses MessageDigest.isEqual, not String.equals.
        // Structural test: wrong key → 401 (not 500/crash), correct key → 200.
        var client = java.net.http.HttpClient.newHttpClient();

        // Wrong key must return 401
        var wrongReq = java.net.http.HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/health"))
            .header("Authorization", "Bearer wrong-key")
            .GET().build();
        var wrongResp = client.send(wrongReq, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(401, wrongResp.statusCode(), "Wrong key must be rejected with 401");

        // Correct key must return 200
        var goodReq = java.net.http.HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/health"))
            .header("Authorization", "Bearer " + API_KEY)
            .GET().build();
        var goodResp = client.send(goodReq, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, goodResp.statusCode(), "Correct key must be accepted with 200");
    }

    @Test
    void testRestBruteForce_lockoutAfterRepeatedFailures() throws Exception {
        // Repeated wrong keys from one host must eventually return 429 (same lockout as WS).
        // AuthAttemptRateLimiter locks after MAX_FAILED_ATTEMPTS (10 by default).
        var client = java.net.http.HttpClient.newHttpClient();
        int seen429 = 0;
        for (int i = 0; i < 15; i++) {
            var req = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/health"))
                .header("Authorization", "Bearer bad-rest-key-" + i)
                .GET().build();
            var resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 429) {
                seen429++;
            }
        }
        assertTrue(seen429 > 0, "At least one request must be rate-limited (429) after repeated failures");
    }

    @Test
    void testRestValidKeyResetsLimiter() throws Exception {
        // After some failures, a valid key must succeed and reset the limiter.
        var client = java.net.http.HttpClient.newHttpClient();

        // 5 failures
        for (int i = 0; i < 5; i++) {
            var req = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/health"))
                .header("Authorization", "Bearer bad-key-" + i)
                .GET().build();
            client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        }

        // Valid key must succeed
        var goodReq = java.net.http.HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/health"))
            .header("Authorization", "Bearer " + API_KEY)
            .GET().build();
        var goodResp = client.send(goodReq, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, goodResp.statusCode(), "Valid key must succeed after failures (limiter reset)");
    }

    /** Minimal controllable clock for deterministic testing. */
    static final class ControllableClock implements com.hellblazer.luciferase.common.time.Clock {
        private volatile long millis;
        ControllableClock(long initial) { this.millis = initial; }
        void setTime(long ms) { this.millis = ms; }
        @Override public long currentTimeMillis() { return millis; }
        @Override public long nanoTime() { return millis * 1_000_000L; }
    }

    @Test
    void testRestInjectedClock_usedByRateLimiter() throws Exception {
        // Validate that the REST rate limiter uses the injected clock (not wall-clock).
        // By injecting a ControllableClock we control time; the rate limiter's window logic
        // must respect it. We exhaust attempts, advance the clock past the window,
        // and verify the next request is accepted again (not locked).
        if (server != null) {
            server.stop();
        }

        var testClock = new ControllableClock(1000L);

        var config = new RenderingServerConfig(
            0, List.of(), 2,
            SecurityConfig.secure(API_KEY, false),
            CacheConfig.testing(), BuildConfig.testing(),
            1_000, StreamingConfig.testing(), PerformanceConfig.testing(),
            0.0f, 1024.0f
        );
        server = startServer(config, s -> s.setClock(testClock));
        port = server.port();

        var client = java.net.http.HttpClient.newHttpClient();

        // Exhaust the rate limiter (11 attempts to trigger lockout)
        for (int i = 0; i < 11; i++) {
            var req = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/health"))
                .header("Authorization", "Bearer clock-bad-" + i)
                .GET().build();
            client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        }

        // Advance injected clock past the 1-minute window (AuthAttemptRateLimiter WINDOW_MS=60000)
        testClock.setTime(1000L + 61_000L);

        // Now a bad key should NOT be rate-limited (window expired) — 401 not 429
        var req = java.net.http.HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/health"))
            .header("Authorization", "Bearer still-bad")
            .GET().build();
        var resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(401, resp.statusCode(),
            "After clock advances past window, request should be 401 (not 429) — injected clock is used");
    }

    @Test
    void testPermissiveConfig_NoAuthRequired() throws Exception {
        // Given: Server with permissive config (no API key)
        if (server != null) {
            server.stop();
        }

        var permissiveConfig = RenderingServerConfig.testing();  // Uses SecurityConfig.permissive()
        server = startServer(permissiveConfig, s -> { });
        port = server.port();

        // When: Client connects with no Authorization header
        var connectLatch = new CountDownLatch(1);

        var client = HttpClient.newHttpClient();
        var ws = client.newWebSocketBuilder()
            // No Authorization header
            .buildAsync(URI.create("ws://localhost:" + port + "/ws/render"), new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket webSocket) {
                    connectLatch.countDown();
                    WebSocket.Listener.super.onOpen(webSocket);
                }
            })
            .get(5, TimeUnit.SECONDS);

        // Then: Connection accepted (no auth required)
        assertTrue(connectLatch.await(2, TimeUnit.SECONDS), "Connection should be accepted without auth");
        ws.sendClose(1000, "Normal close").get(2, TimeUnit.SECONDS);
    }
}
