/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The real Jetty {@code WriteCallback} wrapper against a peer that does not read (Luciferase-x1was).
 * <p>
 * The other backpressure tests drive a fake sink that completes frames when the test says so. These tests put a
 * real Javalin WebSocket and a raw TCP client behind {@link RegionStreamer}: the client completes the handshake
 * and then stops reading, so once the socket buffers are full the frames the streamer sends stay in flight.
 * They assert that each in-flight frame holds one of the client's send slots and one pooled buffer, and that both
 * come back, once each, when the client reads again and when it goes away. Waits are polls with a long deadline
 * on the state under test; nothing sleeps for a fixed interval and then asserts.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class RegionStreamerSlowReaderTest {

    private static final int FRAME_PAYLOAD_BYTES = 1 << 20;
    private static final int MAX_FRAMES = 400;
    private static final long DEADLINE_SECONDS = 60;

    private Javalin app;
    private RegionCache cache;
    private RegionStreamer streamer;
    private StreamingConfig streamingConfig;
    private Socket peer;
    private Thread drainer;
    private final AtomicBoolean draining = new AtomicBoolean();

    @BeforeEach
    void setUp() throws Exception {
        streamingConfig = StreamingConfig.testing();   // maxPendingSendsPerClient = 20
        var manager = new AdaptiveRegionManager(RenderingServerConfig.testing());
        var tracker = new ViewportTracker(manager, streamingConfig);
        cache = new RegionCache(64L * 1024 * 1024, Duration.ofMinutes(5));
        streamer = new RegionStreamer(tracker, cache, manager, streamingConfig);

        app = Javalin.create(config -> config.showJavalinBanner = false);
        app.ws("/ws", ws -> {
            ws.onConnect(streamer::onConnect);
            ws.onMessage(ctx -> streamer.onMessage(ctx, ctx.message()));
            ws.onClose(ctx -> streamer.onClose(ctx, ctx.status(), ctx.reason()));
        });
        app.start(InetAddress.getLoopbackAddress().getHostAddress(), 0);

        // No small receive buffer. An earlier version set one of 4 KiB here; it passed on macOS and the drain
        // timed out on a Linux CI runner (the 60 s deadline). The cause is inferred from the CI log and the
        // mechanism, not reproduced on a Linux host: with Linux loopback segments of 64 KiB, a window under one
        // segment would reopen only through delayed ACKs and window updates, and a drain of 25 MiB at that pace
        // would outlast the deadline. The throughput and delay figures (about 200 KiB/s, about 40 ms) and the
        // size of the kernel buffers are estimates and were not measured.
        peer = new Socket(InetAddress.getLoopbackAddress(), app.port());
        handshake(peer);
        await("the server registers the session", () -> !streamer.sessions.isEmpty());
    }

    @AfterEach
    void tearDown() throws Exception {
        draining.set(false);
        if (drainer != null) {
            drainer.join(60_000);
            assertFalse(drainer.isAlive(), "thread did not finish");
        }
        if (peer != null) {
            peer.close();
        }
        if (app != null) {
            app.stop();
        }
        if (streamer != null) {
            streamer.close();
        }
        if (cache != null) {
            cache.close();
        }
    }

    @Test
    void slowPeer_holdsSlotsAndBuffers_andReleasesThemWhenItReads() throws Exception {
        var session = streamer.sessions.values().iterator().next();
        var region = bigRegion();

        // One snapshot: the in-flight count at the limit, with the pool's outstanding buffers equal to it, so
        // every in-flight frame still holds its pooled buffer.
        int inFlight = sendUntilBackpressure(session, region);
        assertTrue(inFlight >= streamingConfig.maxPendingSendsPerClient());

        startDraining();
        await("every frame completes once the peer reads", () -> session.pendingSends.get() == 0);

        var stats = streamer.bufferPool.getStats();
        assertEquals(stats.borrowCount(), stats.returnCount(), "every buffer came back, once");
        assertEquals(0, session.pendingSends.get(), "no slot was released twice");
    }

    @Test
    void peerThatDisconnects_releasesEverySlotAndBuffer() throws Exception {
        var session = streamer.sessions.values().iterator().next();
        var region = bigRegion();

        sendUntilBackpressure(session, region);

        peer.setSoLinger(true, 0);   // reset the connection instead of a graceful close
        peer.close();

        await("the failed writes release their slots", () -> session.pendingSends.get() == 0);
        var stats = streamer.bufferPool.getStats();
        assertEquals(stats.borrowCount(), stats.returnCount(), "every buffer came back, once");
        assertEquals(0, session.pendingSends.get());
    }

    // ----- helpers -----

    private RegionCache.CachedRegion bigRegion() {
        var built = new RegionBuilder.BuiltRegion(new RegionId(1L, 0), 0, RegionBuilder.BuildType.ESVO,
                                                  new byte[FRAME_PAYLOAD_BYTES], false, 1L, 1L, 1L);
        return RegionCache.CachedRegion.from(built, 1L);
    }

    /**
     * Send frames to the session until its send slots are exhausted, as the streaming cycle would see it, and
     * return the in-flight count of one stable snapshot (see {@link #stableInFlight}).
     */
    private int sendUntilBackpressure(RegionStreamer.ClientSession session, RegionCache.CachedRegion region) {
        int sent = 0;
        int inFlight;
        do {
            while (session.pendingSends.get() < streamingConfig.maxPendingSendsPerClient() && sent < MAX_FRAMES) {
                streamer.sendBinaryFrameAsync(session, region);
                synchronized (session) {
                    streamer.flushBuffer(session);
                }
                sent++;
            }
            // A write the socket still had room for completes after the slots were full: send into the slot it freed
            inFlight = stableInFlight(session);
        } while (inFlight < streamingConfig.maxPendingSendsPerClient() && sent < MAX_FRAMES);
        assertTrue(inFlight >= streamingConfig.maxPendingSendsPerClient(),
                   "the socket buffers never filled after " + sent + " frames of " + FRAME_PAYLOAD_BYTES
                   + " bytes; frames in flight: " + inFlight);
        return inFlight;
    }

    /**
     * One reading of the in-flight count that the pool's outstanding-buffer count agrees with. The count is read
     * before and after the pool statistics and the three must match, so a completion between the reads makes the
     * attempt run again instead of flipping an assertion.
     */
    private int stableInFlight(RegionStreamer.ClientSession session) {
        var snapshot = new int[]{-1};
        await("the in-flight count and the pool's outstanding buffers agree", () -> {
            int before = session.pendingSends.get();
            var stats = streamer.bufferPool.getStats();
            int after = session.pendingSends.get();
            if (before == after && before == stats.borrowCount() - stats.returnCount()) {
                snapshot[0] = before;
                return true;
            }
            return false;
        });
        return snapshot[0];
    }

    private void startDraining() {
        draining.set(true);
        drainer = new Thread(() -> {
            var buffer = new byte[64 * 1024];
            try {
                var in = peer.getInputStream();
                peer.setSoTimeout(100);
                while (draining.get()) {
                    try {
                        if (in.read(buffer) < 0) {
                            return;
                        }
                    } catch (java.net.SocketTimeoutException idle) {
                        // nothing to read yet; the loop checks the stop flag
                    }
                }
            } catch (IOException closed) {
                // the test is over
            }
        }, "slow-reader-drain");
        drainer.setDaemon(true);
        drainer.start();
    }

    private static void handshake(Socket socket) throws IOException {
        var request = "GET /ws HTTP/1.1\r\n"
                      + "Host: localhost\r\n"
                      + "Upgrade: websocket\r\n"
                      + "Connection: Upgrade\r\n"
                      + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                      + "Sec-WebSocket-Version: 13\r\n\r\n";
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        var response = readHeaders(socket.getInputStream());
        assertTrue(response.startsWith("HTTP/1.1 101"), "the upgrade was accepted: " + response);
    }

    /** Read up to and including the blank line that ends the HTTP response headers, one byte at a time. */
    private static String readHeaders(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("connection closed during the handshake");
            }
            out.write(b);
            matched = (b == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return out.toString(StandardCharsets.US_ASCII);
    }

    private static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(DEADLINE_SECONDS).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting for: " + what);
            }
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
    }
}
