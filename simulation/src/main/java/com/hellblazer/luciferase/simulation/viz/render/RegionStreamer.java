/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.common.time.Clock;
import io.javalin.websocket.WsContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * WebSocket handler for streaming ESVO/ESVT region data to clients.
 * <p>
 * Manages client connections, processes viewport updates via JSON messages,
 * and pushes binary WebSocket frames containing compressed voxel data.
 * <p>
 * Day 5 implementation: Core WebSocket lifecycle and JSON message handling.
 * Day 6 implementation: Streaming loop and binary frame delivery (deferred).
 *
 * @author hal.hildebrand
 */
public class RegionStreamer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RegionStreamer.class);
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    /**
     * The LOD level always produced by the build pipeline (A.2 invariant).
     * All cache lookups must normalize to this level. If the pipeline is ever
     * extended to produce LOD-specific entries, update all usages of this constant.
     */
    static final int PIPELINE_CANONICAL_LOD = 0;

    // --- Dependencies ---
    private final ViewportTracker viewportTracker;
    private final RegionCache regionCache;
    private final AdaptiveRegionManager regionManager;
    private final StreamingConfig config;

    // --- Client Sessions ---
    final ConcurrentHashMap<String, ClientSession> sessions;  // Package-private for benchmark access

    // --- Rate Limiting (Luciferase-heam) ---
    private final ConcurrentHashMap<String, ClientRateLimiter> rateLimiters;

    // --- Build Deduplication (Luciferase-bm5e) ---
    // Prevents multiple clients from submitting duplicate build requests for the
    // same uncached region in the same streaming cycle. Cleared in onRegionBuilt().
    private final ConcurrentHashMap<RegionId, Boolean> pendingBuilds;

    /** Regions with a build requested and not yet completed or abandoned; test hook. */
    int pendingBuildCount() {
        return pendingBuilds.size();
    }

    /**
     * Times one region is asked for again after its build request ended without a build (queue full,
     * circuit open, build error), counted from the last success or from a new viewer more than
     * {@link #BUILD_RETRY_MAX_MS} after the last failure (a client that looks away and back sooner does not
     * restart the run)
     * (Luciferase-8znoq.89, Luciferase-n4pik). The wait before each ask grows from
     * {@link #BUILD_RETRY_BASE_MS} (one default streaming interval) and doubles up to
     * {@link #BUILD_RETRY_MAX_MS}, so the twelve asks span 62.7 s (100 ms doubling to the cap: 12.7 s for
     * the first seven asks, 10 s each for the other five). That is a little longer than the 60 s a circuit
     * breaker stays open by default, and not one build request per cycle for a region that keeps failing.
     * The cap equals the period of the backfill, which asks for dirty regions at that rate anyway.
     * <p>
     * The schedule is not derived from {@code BuildConfig}: a deployment that raises the breaker's timeout
     * above about 62 s exhausts the retries before the breaker closes. The region is then marked dirty and the
     * periodic backfill builds it once the breaker allows, so the region is late, not lost. After the last
     * ask the region is counted in {@link #buildRetriesExhaustedCount()}.
     */
    static final int MAX_BUILD_RETRIES = 12;

    /** Wait before the first ask again; one default streaming interval. */
    static final long BUILD_RETRY_BASE_MS = 100L;

    /** Longest wait between two asks. */
    static final long BUILD_RETRY_MAX_MS = 10_000L;

    /**
     * Where one region stands in its run of failed build requests: how many ended without a build, and
     * the time before which it is not asked for again, and when the last request ended. At
     * {@code attempts > MAX_BUILD_RETRIES} the run is exhausted. The last-attempt time keeps a client from
     * restarting the run by looking away and back: see {@link #restartRetriesOnNewViewer}.
     */
    private record RetryState(int attempts, long notBeforeMs, long lastAttemptMs) {
        boolean exhausted() {
            return attempts > MAX_BUILD_RETRIES;
        }
    }

    // Failed build requests per region; removed on success, on a cached frame being sent, on an occupancy
    // change, and for a new viewer or an unviewed region only once the last failure is BUILD_RETRY_MAX_MS old.
    // Bounded: a region has an entry only while it fails, and an unviewed one loses it within BUILD_RETRY_MAX_MS.
    private final ConcurrentHashMap<RegionId, RetryState> buildRetries = new ConcurrentHashMap<>();

    // Regions whose build requests failed MAX_BUILD_RETRIES times in a row and were left to the backfill.
    private final AtomicLong buildRetriesExhausted = new AtomicLong();

    /** Wait before ask number {@code attempt} (1-based). */
    static long retryDelayMs(int attempt) {
        int shift = Math.min(attempt - 1, 20);
        return Math.min(BUILD_RETRY_BASE_MS << shift, BUILD_RETRY_MAX_MS);
    }

    /** Times a region ran out of retries and was left to the backfill. */
    public long buildRetriesExhaustedCount() {
        return buildRetriesExhausted.get();
    }

    // --- Streaming State (Day 6) ---
    private final AtomicBoolean streaming;
    private volatile Thread streamingThread;

    /** The wait between two streaming cycles. */
    @FunctionalInterface
    interface Pause {
        void pause(long millis) throws InterruptedException;
    }

    /** Package-private so that a test can step the streaming loop instead of timing it. */
    volatile Pause pause = Thread::sleep;
    private final AtomicBoolean closed;  // Luciferase-gzte: Idempotent close() support

    // --- Test seams (package-private, fire once): deterministic interleaving of two threads' steps ---
    volatile Runnable deferredDrainHook;  // between reading and draining a session's deferred set
    volatile Runnable buildNotifyHook;    // in onRegionBuilt, after a session is found to need the region

    private static void runOnce(Runnable hook, java.util.function.Consumer<Runnable> clear) {
        if (hook != null) {
            clear.accept(hook);
            hook.run();
        }
    }

    // --- Pin ownership: sessions viewing each region (Luciferase-mz3qi) ---
    private final ConcurrentHashMap<RegionId, java.util.Set<String>> viewers = new ConcurrentHashMap<>();

    // --- Backpressure (Luciferase-mz3qi) ---
    // Sends skipped because a client already had maxPendingSendsPerClient frames queued or in flight.
    private final AtomicLong backpressureSkips = new AtomicLong();

    // --- Clock ---
    private volatile Clock clock = Clock.system();

    // --- ByteBuffer Pool (Luciferase-8db0) ---
    final ByteBufferPool bufferPool;  // Package-private for benchmark access

    /**
     * Create a region streamer.
     *
     * @param viewportTracker Viewport tracking for frustum culling
     * @param regionCache     Region cache for built region retrieval (nullable for Day 5 tests)
     * @param regionManager   Region manager for region metadata
     * @param config          Streaming configuration
     */
    public RegionStreamer(
        ViewportTracker viewportTracker,
        RegionCache regionCache,
        AdaptiveRegionManager regionManager,
        StreamingConfig config
    ) {
        this.viewportTracker = Objects.requireNonNull(viewportTracker, "viewportTracker");
        this.regionCache = regionCache;  // Nullable for Day 5 tests
        this.regionManager = Objects.requireNonNull(regionManager, "regionManager");
        this.config = Objects.requireNonNull(config, "config");

        this.sessions = new ConcurrentHashMap<>();
        this.rateLimiters = new ConcurrentHashMap<>();
        this.pendingBuilds = new ConcurrentHashMap<>();
        this.streaming = new AtomicBoolean(false);
        this.closed = new AtomicBoolean(false);
        this.bufferPool = new ByteBufferPool();  // Luciferase-8db0: ByteBuffer pooling
    }

    // --- Public WebSocket Lifecycle Methods ---

    /**
     * Handle new WebSocket connection (public Javalin handler).
     */
    public void onConnect(WsContext ctx) {
        onConnectInternal(WsContextWrapper.wrap(ctx));
    }

    /**
     * Handle incoming JSON message (public Javalin handler).
     */
    public void onMessage(WsContext ctx, String message) {
        onMessageInternal(WsContextWrapper.wrap(ctx), message);
    }

    /**
     * Handle client disconnect (public Javalin handler).
     */
    public void onClose(WsContext ctx, int statusCode, String reason) {
        onCloseInternal(WsContextWrapper.wrap(ctx), statusCode, reason);
    }

    /**
     * Handle WebSocket error.
     */
    public void onError(WsContext ctx) {
        var sessionId = ctx.sessionId();
        log.error("WebSocket error for session {}", sessionId);
        // Cleanup handled by onClose which Javalin calls after error
    }

    // --- Internal Testable Handlers ---

    /**
     * Internal connect handler (testable with fake WsContextWrapper).
     */
    void onConnectInternal(WsContextWrapper ctx) {
        var sessionId = ctx.sessionId();
        ClientSession session;

        // CRITICAL FIX (Luciferase-1026): Atomic client limit enforcement using synchronized block.
        // Previous computeIfAbsent pattern was racy: computeIfAbsent only provides
        // atomicity for a single key, not across all keys. Multiple threads with
        // different sessionIds could both see size=N-1, both pass the check, and
        // both add sessions, exceeding maxClientsPerServer=N.
        //
        // The synchronized block ensures the size check and session insertion
        // are atomic across all concurrent connection attempts.
        synchronized (sessions) {
            if (sessions.size() >= config.maxClientsPerServer()) {
                log.warn("Client limit reached ({}), rejecting connection {}",
                    config.maxClientsPerServer(), sessionId);
                ctx.closeSession(4001, "Server full");
                return;
            }
            session = new ClientSession(sessionId, ctx, clock.currentTimeMillis());
            sessions.put(sessionId, session);
        }

        viewportTracker.registerClient(sessionId);

        log.info("Client connected: {} (total: {})", sessionId, sessions.size());
    }

    /**
     * Internal message handler (testable with fake WsContextWrapper).
     * <p>
     * Luciferase-heam: Added rate limiting and message size limits to prevent DoS attacks.
     */
    void onMessageInternal(WsContextWrapper ctx, String message) {
        var sessionId = ctx.sessionId();
        var session = sessions.get(sessionId);
        if (session == null) {
            log.warn("Received message from unknown session {}", sessionId);
            return;
        }

        // Luciferase-heam: Check message size limit before processing
        // Luciferase-us4t: Count actual bytes, not characters (multi-byte UTF-8 fix)
        var messageSizeBytes = message.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (messageSizeBytes > config.maxMessageSizeBytes()) {
            log.warn("Message size limit exceeded for {}: {} bytes (max: {})",
                sessionId, messageSizeBytes, config.maxMessageSizeBytes());
            ctx.closeSession(4002, "Message size limit exceeded");
            return;
        }

        // Luciferase-heam: Check rate limit before processing
        if (config.rateLimitEnabled()) {
            var rateLimiter = rateLimiters.computeIfAbsent(sessionId,
                id -> new ClientRateLimiter(config.maxMessagesPerSecond(), clock));

            if (!rateLimiter.allowMessage()) {
                log.warn("Rate limit exceeded for {}: {} messages/sec", sessionId, config.maxMessagesPerSecond());
                sendError(session, "Rate limit exceeded");
                return;
            }
        }

        session.lastActivityMs.set(clock.currentTimeMillis());

        try {
            var json = JSON_MAPPER.readTree(message);
            var type = json.get("type");
            if (type == null) {
                sendError(session, "Missing 'type' field");
                return;
            }

            switch (type.asText()) {
                case "REGISTER_CLIENT" -> handleRegisterClient(ctx, session, json);
                case "UPDATE_VIEWPORT" -> handleUpdateViewport(ctx, session, json);
                default -> sendError(session, "Unknown message type: " + type.asText());
            }

        } catch (Exception e) {
            log.error("Error processing message from {}: {}", sessionId, e.getMessage(), e);
            sendError(session, "Invalid JSON: " + e.getMessage());
        }
    }

    /**
     * Internal close handler (testable with fake WsContextWrapper).
     * <p>
     * Luciferase-r2ky: Flush any pending buffered messages before disconnect.
     */
    void onCloseInternal(WsContextWrapper ctx, int statusCode, String reason) {
        var sessionId = ctx.sessionId();
        var session = sessions.remove(sessionId);
        if (session != null) {
            // Luciferase-r2ky: Flush buffer before disconnect. A frame buffered by a send that races this
            // close can land after the flush: it is dropped with the session and its pooled buffer is left
            // to the GC, by design (the pool only recycles, it does not own the buffers).
            synchronized (session) {
                flushBuffer(session);
            }

            // Cleanup rate limiter to prevent memory leak on abnormal disconnect
            rateLimiters.remove(sessionId);

            session.state = ClientSessionState.DISCONNECTING;
            viewportTracker.removeClient(sessionId);
            // Luciferase-mz3qi: regions only this client was viewing lose their pin with it
            releaseAllViewers(session);
            log.info("Client disconnected: {} (code={}, reason={})", sessionId, statusCode, reason);
        }
    }

    // --- Message Handlers ---

    /**
     * Handle REGISTER_CLIENT message.
     */
    private void handleRegisterClient(WsContextWrapper ctx, ClientSession session, JsonNode json) {
        var clientId = json.get("clientId");
        if (clientId == null) {
            sendError(session, "Missing 'clientId' field");
            return;
        }

        var viewportNode = json.get("viewport");
        if (viewportNode == null) {
            sendError(session, "Missing 'viewport' field");
            return;
        }

        try {
            var viewport = parseViewport(viewportNode);
            viewportTracker.updateViewport(session.sessionId, viewport);
            session.state = ClientSessionState.STREAMING;
            session.lastViewport = viewport;  // Day 6: Store for diffing

            log.debug("Registered client {} with viewport", session.sessionId);

        } catch (Exception e) {
            log.error("Error parsing viewport for {}: {}", session.sessionId, e.getMessage());
            sendError(session, "Invalid viewport: " + e.getMessage());
        }
    }

    /**
     * Handle UPDATE_VIEWPORT message.
     */
    private void handleUpdateViewport(WsContextWrapper ctx, ClientSession session, JsonNode json) {
        var clientId = json.get("clientId");
        if (clientId == null) {
            sendError(session, "Missing 'clientId' field");
            return;
        }

        var viewportNode = json.get("viewport");
        if (viewportNode == null) {
            sendError(session, "Missing 'viewport' field");
            return;
        }

        try {
            var viewport = parseViewport(viewportNode);
            viewportTracker.updateViewport(session.sessionId, viewport);
            session.lastViewport = viewport;  // Day 6: Store for diffing

            log.debug("Updated viewport for client {}", session.sessionId);

        } catch (Exception e) {
            log.error("Error parsing viewport for {}: {}", session.sessionId, e.getMessage());
            sendError(session, "Invalid viewport: " + e.getMessage());
        }
    }

    /**
     * Parse viewport from JSON node.
     */
    private ClientViewport parseViewport(JsonNode viewportNode) {
        var eyeNode = viewportNode.get("eye");
        var lookAtNode = viewportNode.get("lookAt");
        var upNode = viewportNode.get("up");

        if (eyeNode == null || lookAtNode == null || upNode == null) {
            throw new IllegalArgumentException("Missing eye, lookAt, or up field");
        }

        // mppj: Null checks for nested coordinate fields
        var eyeX = eyeNode.get("x");
        var eyeY = eyeNode.get("y");
        var eyeZ = eyeNode.get("z");
        if (eyeX == null || eyeY == null || eyeZ == null) {
            throw new IllegalArgumentException("Missing eye.x, eye.y, or eye.z field");
        }

        var eye = new Point3f(
            (float) eyeX.asDouble(),
            (float) eyeY.asDouble(),
            (float) eyeZ.asDouble()
        );

        var lookAtX = lookAtNode.get("x");
        var lookAtY = lookAtNode.get("y");
        var lookAtZ = lookAtNode.get("z");
        if (lookAtX == null || lookAtY == null || lookAtZ == null) {
            throw new IllegalArgumentException("Missing lookAt.x, lookAt.y, or lookAt.z field");
        }

        var lookAt = new Point3f(
            (float) lookAtX.asDouble(),
            (float) lookAtY.asDouble(),
            (float) lookAtZ.asDouble()
        );

        var upX = upNode.get("x");
        var upY = upNode.get("y");
        var upZ = upNode.get("z");
        if (upX == null || upY == null || upZ == null) {
            throw new IllegalArgumentException("Missing up.x, up.y, or up.z field");
        }

        var up = new Vector3f(
            (float) upX.asDouble(),
            (float) upY.asDouble(),
            (float) upZ.asDouble()
        );

        // mppj: Null checks for top-level viewport fields
        var fovYNode = viewportNode.get("fovY");
        var aspectRatioNode = viewportNode.get("aspectRatio");
        var nearPlaneNode = viewportNode.get("nearPlane");
        var farPlaneNode = viewportNode.get("farPlane");

        if (fovYNode == null || aspectRatioNode == null || nearPlaneNode == null || farPlaneNode == null) {
            throw new IllegalArgumentException("Missing fovY, aspectRatio, nearPlane, or farPlane field");
        }

        var fovY = (float) fovYNode.asDouble();
        var aspectRatio = (float) aspectRatioNode.asDouble();
        var nearPlane = (float) nearPlaneNode.asDouble();
        var farPlane = (float) farPlaneNode.asDouble();

        return new ClientViewport(eye, lookAt, up, fovY, aspectRatio, nearPlane, farPlane);
    }

    /**
     * Send error response to client (thread-safe).
     */
    private void sendError(ClientSession session, String message) {
        try {
            // fr0y: Safe JSON serialization (prevents injection attacks)
            var errorResponse = Map.of(
                "type", "ERROR",
                "message", message
            );
            var errorJson = JSON_MAPPER.writeValueAsString(errorResponse);
            sendSafe(session, errorJson);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // Serialization failure is a critical internal error
            log.error("Failed to serialize error message, closing connection: {}", e.getMessage());
            session.wsContext.closeSession(1011, "Internal error");
        } catch (Exception e) {
            log.error("Failed to send error response: {}", e.getMessage());
        }
    }

    /**
     * Thread-safe send wrapper (Fix 2 from architecture).
     * <p>
     * CRITICAL FIX: Synchronize on ClientSession, not WsContextWrapper.
     * Each wrap() call creates a new instance, so synchronizing on ctx
     * provides no actual thread-safety.
     */
    private void sendSafe(ClientSession session, String json) {
        synchronized (session) {
            session.wsContext.send(json);
        }
    }

    // --- Streaming Loop (Day 6) ---

    /**
     * Start the background streaming thread.
     * <p>
     * Idempotent: does nothing if already streaming.
     */
    public void start() {
        if (streaming.compareAndSet(false, true)) {
            streamingThread = new Thread(this::streamingLoop, "RegionStreamer-" + hashCode());
            streamingThread.setDaemon(true);
            streamingThread.start();
            log.info("RegionStreamer started");
        }
    }

    /**
     * Stop the background streaming thread.
     * <p>
     * Blocks until thread terminates (up to 5 seconds).
     */
    public void stop() {
        if (streaming.compareAndSet(true, false)) {
            var thread = streamingThread;
            if (thread != null) {
                try {
                    thread.join(5000);
                    if (thread.isAlive()) {
                        log.warn("Streaming thread did not terminate within 5 seconds");
                        thread.interrupt();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.error("Interrupted while stopping streaming thread", e);
                }
                streamingThread = null;
            }
            log.info("RegionStreamer stopped");
        }
    }

    /**
     * Check if streaming is active.
     *
     * @return true if streaming thread is running
     */
    public boolean isStreaming() {
        return streaming.get();
    }

    /**
     * Main streaming loop - runs periodically to send binary frames to clients.
     */
    private void streamingLoop() {
        log.debug("Streaming loop started");
        while (streaming.get()) {
            try {
                streamingCycle();
                pause.pause(config.streamingIntervalMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.debug("Streaming loop interrupted");
                break;
            } catch (Exception e) {
                log.error("Error in streaming cycle: {}", e.getMessage(), e);
                // Continue loop - don't crash on single cycle error
            } catch (Error e) {
                log.error("Streaming loop ended by an Error, the streamer has stopped", e);
                if (Thread.currentThread() == streamingThread) {
                    streaming.set(false);
                }
                throw e;
            }
        }
        log.debug("Streaming loop terminated");
    }

    /**
     * Execute one streaming cycle: compute viewport diffs and send binary frames.
     * <p>
     * Luciferase-r2ky: Added timeout-based buffer flush (50ms).
     * <p>
     * Package-private for benchmark access.
     * <p>
     * Algorithm:
     * <ol>
     *   <li>For each STREAMING client:</li>
     *   <li>  Compute viewport diff (added/removed/LOD-changed regions)</li>
     *   <li>  For each added region:</li>
     *   <li>    Check backpressure (pendingSends < maxPendingSendsPerClient)</li>
     *   <li>    Build region on-demand via RegionBuilder</li>
     *   <li>    Encode to binary frame via BinaryFrameCodec</li>
     *   <li>    Send asynchronously</li>
     *   <li>  Unpin removed regions (only if no other clients viewing)</li>
     *   <li>  Flush buffer if 50ms elapsed since last flush</li>
     * </ol>
     */
    void streamingCycle() {
        var now = clock.currentTimeMillis();

        // Retry state for a region nobody sees is dead weight once its last failure is older than the longest
        // backoff: a new viewer then starts a fresh run anyway. Younger state stays, so a client that looks away
        // and back cannot restart the backoff of a region that keeps failing.
        buildRetries.entrySet().removeIf(e -> now - e.getValue().lastAttemptMs() >= BUILD_RETRY_MAX_MS
                                              && !viewedByAnyClient(e.getKey()));

        for (var session : sessions.values()) {
            if (session.state != ClientSessionState.STREAMING) {
                continue;
            }

            try {
                streamToClient(session);

                // Luciferase-r2ky: Flush buffer if 50ms elapsed since last flush
                synchronized (session) {
                    var elapsed = now - session.lastFlushMs.get();
                    if (elapsed >= 50 && !session.messageBuffer.isEmpty()) {
                        flushBuffer(session);
                    }
                }
            } catch (Exception e) {
                log.error("Error streaming to client {}: {}", session.sessionId, e.getMessage(), e);
                // Continue to next client - don't crash entire cycle
            }
        }
    }

    /**
     * Stream binary frames to a single client.
     *
     * @param session Client session
     */
    private void streamToClient(ClientSession session) {
        // Compute viewport diff
        var diff = viewportTracker.diffViewport(session.sessionId);

        if (diff.isEmpty() && session.deferred.isEmpty()) {
            return; // No changes since last cycle
        }

        // A region that left the viewport no longer needs its deferred send.
        for (var removedId : diff.removed()) {
            session.deferred.remove(removedId);
        }

        // A client that newly sees a region gives it a fresh run of build retries: an earlier client's
        // failures must not leave this one without any (Luciferase-n4pik). Not within BUILD_RETRY_MAX_MS of the
        // last failure, so looking away and back cannot restart the backoff of a region that keeps failing.
        for (var added : diff.added()) {
            restartRetriesOnNewViewer(added.regionId());
        }

        // Regions skipped under backpressure earlier are retried first: the viewport diff reports a region
        // as added only once, so a skipped region would otherwise never be sent (Luciferase-mz3qi).
        var toSend = new java.util.ArrayList<VisibleRegion>(session.deferred.size() + diff.added().size());
        var snapshot = new java.util.ArrayList<Map.Entry<RegionId, VisibleRegion>>(session.deferred.size());
        session.deferred.forEach((id, region) -> snapshot.add(Map.entry(id, region)));
        runOnce(deferredDrainHook, h -> deferredDrainHook = null);
        // Drain entry by entry: onRegionBuilt defers from another thread, and clear() would erase a region it
        // added after the snapshot. remove(key, value) takes only what was read, and a value replaced since
        // stays for the next cycle.
        for (var entry : snapshot) {
            if (session.deferred.remove(entry.getKey(), entry.getValue())) {
                if (viewportTracker.isRegionVisible(session.sessionId, entry.getKey())) {
                    toSend.add(entry.getValue());
                } else {
                    // Deferred from a callback thread after the diff reported the region gone, so nothing
                    // else will release the pin that deferral took (Luciferase-n4pik).
                    removeViewer(session, entry.getKey());
                }
            }
        }
        toSend.addAll(diff.added());
        java.util.Collections.sort(toSend);  // closest first

        for (var visibleRegion : toSend) {
            // Backpressure check: pendingSends counts frames queued or in flight, released on completion
            if (session.pendingSends.get() >= config.maxPendingSendsPerClient()) {
                deferForBackpressure(session, visibleRegion);
                continue;
            }

            if (regionCache != null) {
                // A.2 (Luciferase-ct58): Normalize to PIPELINE_CANONICAL_LOD. The build
                // pipeline always produces LOD 0 entries. Streaming delivers the same data
                // regardless of client LOD — the LOD level in VisibleRegion only informs
                // which regions are worth building, not which cache bucket to look up.
                var cacheKey = new RegionCache.CacheKey(visibleRegion.regionId(), PIPELINE_CANONICAL_LOD);
                var cached = regionCache.get(cacheKey);

                if (cached.isPresent()) {
                    buildRetries.remove(visibleRegion.regionId());
                    addViewer(session, visibleRegion.regionId());  // in view: pinned against eviction
                    sendBinaryFrameAsync(session, cached.get());
                } else {
                    // A.1 (Luciferase-06qb): Cache miss — trigger an on-demand build.
                    // Previously this only logged a trace message, so regions were never
                    // built unless the 10s backfill cycle happened to run first.
                    var retry = buildRetries.get(visibleRegion.regionId());
                    if (retry != null && retry.exhausted()) {
                        continue;   // out of retries: the periodic backfill builds it
                    }
                    if (retry != null && clock.currentTimeMillis() < retry.notBeforeMs()) {
                        deferForRetry(session, visibleRegion);   // still waiting out the backoff
                        continue;
                    }
                    requestBuild(visibleRegion.regionId());
                }
            }
        }

        // Handle LOD-changed regions (same region, different LOD)
        for (var visibleRegion : diff.lodChanged()) {
            if (session.pendingSends.get() >= config.maxPendingSendsPerClient()) {
                deferForBackpressure(session, visibleRegion);
                continue;
            }

            if (regionCache != null) {
                // A.2: same PIPELINE_CANONICAL_LOD normalization as the added-regions path above.
                // S-3: No scheduleBuild() on cache miss here because lodChanged() only contains
                // regions that were previously visible via added() — a build is already pending
                // or the region is cached. ViewportTracker guarantees lodChanged() ⊆ prev-visible.
                var cacheKey = new RegionCache.CacheKey(visibleRegion.regionId(), PIPELINE_CANONICAL_LOD);
                var cached = regionCache.get(cacheKey);

                if (cached.isPresent()) {
                    addViewer(session, visibleRegion.regionId());
                    sendBinaryFrameAsync(session, cached.get());
                }
            }
        }

        // Handle removed regions - unpin if no other clients viewing (Fix 1)
        for (var removedId : diff.removed()) {
            removeViewer(session, removedId);
        }
    }

    /**
     * Ask for a visible build of a region unless one is already pending.
     * Luciferase-bm5e: Deduplicate across clients — only submit one build request even if N clients all
     * see the same uncached region simultaneously.
     */
    private void requestBuild(RegionId regionId) {
        if (pendingBuilds.putIfAbsent(regionId, Boolean.TRUE) == null) {
            regionManager.scheduleBuild(regionId, true);
        }
    }

    /** Regions with retry state: ones whose builds failed and that someone still views (test and metrics seam). */
    int buildRetryStateCount() {
        return buildRetries.size();
    }

    /** Whether any streaming client currently sees the region in its viewport. */
    private boolean viewedByAnyClient(RegionId regionId) {
        for (var session : sessions.values()) {
            if (session.state == ClientSessionState.STREAMING
                && viewportTracker.isRegionVisible(session.sessionId, regionId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Give a region a fresh run of build retries because a client newly sees it, unless its last failed
     * request is younger than {@link #BUILD_RETRY_MAX_MS}: the state then stays, with its backoff, so a client
     * cannot drive the build rate of a failing region by moving its camera.
     */
    private void restartRetriesOnNewViewer(RegionId regionId) {
        var now = clock.currentTimeMillis();
        buildRetries.computeIfPresent(regionId,
            (id, state) -> now - state.lastAttemptMs() >= BUILD_RETRY_MAX_MS ? null : state);
    }

    /**
     * Callback from AdaptiveRegionManager when a region that was built has just emptied or been refilled
     * (Luciferase-7qreh). A client viewing the region is told now: the region is rebuilt, an empty build
     * replaces the cached frame so the client stops showing entities that left, and a refill does not wait
     * for the periodic backfill. With no viewer the backfill is enough.
     *
     * @param regionId Region whose occupancy changed
     */
    public void onRegionOccupancyChanged(RegionId regionId) {
        if (regionCache == null || !viewedByAnyClient(regionId)) {
            return;
        }
        buildRetries.remove(regionId);   // a new reason to build: start a fresh run of retries
        requestBuild(regionId);
    }

    /**
     * Remember a region the client could not take because it was at its pending-send limit, and count it.
     */
    private void deferForBackpressure(ClientSession session, VisibleRegion region) {
        deferForRetry(session, region);
        backpressureSkips.incrementAndGet();
        log.debug("Deferring region {} for client {} - backpressure (pending: {})",
            region.regionId(), session.sessionId, session.pendingSends.get());
    }

    /** Retry the region for this session on the next streaming cycle, before any newly visible region. */
    private void deferForRetry(ClientSession session, VisibleRegion region) {
        // Pin first, then publish the deferred entry. The streaming thread drains an entry for a region that has
        // left the view and releases its viewer: published first, a drain between the two lines would find no
        // viewer to release and the pin added next would be held until the session closed.
        // Still in view, so still protected from eviction until the retry sends it.
        addViewer(session, region.regionId());
        runOnce(betweenPinAndDeferHook, h -> betweenPinAndDeferHook = null);
        session.deferred.put(region.regionId(), region);
    }

    /** Test seam: runs once in {@link #deferForRetry} after the viewer is added and before the entry is published. */
    volatile Runnable betweenPinAndDeferHook;

    /**
     * Number of sends deferred so far because a client was at its pending-send limit.
     */
    public long backpressureSkipCount() {
        return backpressureSkips.get();
    }

    /**
     * Send binary frame asynchronously to client.
     * <p>
     * Luciferase-r2ky: Accumulates messages in buffer, flushes when threshold reached.
     * Increments pendingSends counter, encodes to binary frame, adds to buffer.
     * Decrements counter on completion.
     * <p>
     * Package-private for benchmark access.
     *
     * @param session Client session
     * @param cachedRegion Cached region to send
     */
    void sendBinaryFrameAsync(ClientSession session, RegionCache.CachedRegion cachedRegion) {
        // The slot is held from here until the sink reports the frame complete (see flushBuffer), so
        // pendingSends counts frames that are buffered or in flight.
        session.pendingSends.incrementAndGet();
        java.nio.ByteBuffer frame = null;
        boolean buffered = false;

        try {
            var builtRegion = cachedRegion.builtRegion();

            // Luciferase-8db0: Borrow buffer from pool
            var data = builtRegion.serializedData();
            int requiredSize = com.hellblazer.luciferase.simulation.viz.render.protocol.ProtocolConstants.FRAME_HEADER_SIZE + data.length;
            frame = bufferPool.borrow(requiredSize);

            // Encode to binary WebSocket frame using pooled buffer
            com.hellblazer.luciferase.simulation.viz.render.protocol.BinaryFrameCodec.encode(
                builtRegion, frame
            );

            // Luciferase-r2ky: Add to buffer instead of sending immediately
            synchronized (session) {
                session.messageBuffer.add(frame);
                buffered = true;

                // Flush if buffer reaches 10 messages
                if (session.messageBuffer.size() >= 10) {
                    flushBuffer(session);
                }
            }

            log.trace("Buffered binary frame for region {} LOD {} to client {} ({} bytes)",
                builtRegion.regionId(), builtRegion.lodLevel(), session.sessionId, frame.remaining());

        } catch (Exception e) {
            log.error("Failed to buffer binary frame for client {}: {}", session.sessionId, e.getMessage());
            if (!buffered) {
                // The frame never reached the buffer, so flushBuffer will never complete it: release here.
                session.pendingSends.decrementAndGet();
                if (frame != null) {
                    bufferPool.returnBuffer(frame);
                }
            }
        }
    }

    /**
     * Flush buffered messages to client (Luciferase-r2ky).
     * <p>
     * Sends all buffered binary frames and clears buffer.
     * Luciferase-8db0: Returns ByteBuffers to pool after send.
     * Must be called with session lock held.
     * <p>
     * Package-private for benchmark access.
     *
     * @param session Client session
     */
    void flushBuffer(ClientSession session) {
        if (session.messageBuffer.isEmpty()) {
            return;
        }

        var count = session.messageBuffer.size();
        var now = clock.currentTimeMillis();

        try {
            for (var frame : session.messageBuffer) {
                // Completion releases the client's send slot and returns the pooled buffer. It runs at most
                // once per frame, whether the send succeeds, fails, or throws before the sink accepts it
                // (Luciferase-mz3qi). The buffer must not go back to the pool before the sink is done with it.
                var done = new AtomicBoolean();
                java.util.function.Consumer<Throwable> onComplete = failure -> {
                    if (!done.compareAndSet(false, true)) {
                        return;
                    }
                    session.pendingSends.decrementAndGet();
                    bufferPool.returnBuffer(frame);
                    if (failure != null) {
                        log.debug("Binary frame send failed for client {}: {}", session.sessionId, failure.toString());
                    }
                };
                try {
                    session.wsContext.sendBinary(frame, onComplete);
                } catch (Exception e) {
                    onComplete.accept(e);
                }
            }

            log.trace("Flushed {} buffered messages to client {} (elapsed: {}ms)",
                count, session.sessionId, now - session.lastFlushMs.get());

        } finally {
            session.messageBuffer.clear();
            session.lastFlushMs.set(now);
        }
    }

    // --- Pin ownership (Luciferase-mz3qi) ---
    //
    // The streamer owns which sessions view each region. A region is pinned while it has at least one viewer
    // and unpinned when the last viewer leaves, whether by looking away or by closing. All changes to one
    // session's viewing set take that session's pinLock, so a session that has closed (closing = true) can
    // never gain a pin from a late build or deferral on another thread.

    /** Record that {@code session} is viewing {@code regionId} and pin it if cached. No-op once closed. */
    private void addViewer(ClientSession session, RegionId regionId) {
        if (regionCache == null) {
            return;
        }
        var key = new RegionCache.CacheKey(regionId, PIPELINE_CANONICAL_LOD);
        synchronized (session.pinLock) {
            if (session.closing) {
                return;
            }
            viewers.compute(regionId, (id, set) -> {
                var viewing = set != null ? set : new java.util.HashSet<String>();
                viewing.add(session.sessionId);
                // pin() reports false while the region is not built yet; the build completing pins it
                regionCache.pin(key);
                return viewing;
            });
            session.viewing.add(regionId);
        }
    }

    /** {@code session} stopped viewing {@code regionId}; unpin it if that was the last viewer. */
    private void removeViewer(ClientSession session, RegionId regionId) {
        if (regionCache == null) {
            return;
        }
        synchronized (session.pinLock) {
            if (session.viewing.remove(regionId)) {
                releaseViewer(session.sessionId, regionId);
            }
        }
    }

    /** The session closed: release every region it viewed and refuse further pins for it. */
    private void releaseAllViewers(ClientSession session) {
        if (regionCache == null) {
            return;
        }
        synchronized (session.pinLock) {
            session.closing = true;
            for (var regionId : session.viewing) {
                releaseViewer(session.sessionId, regionId);
            }
            session.viewing.clear();
        }
    }

    private void releaseViewer(String sessionId, RegionId regionId) {
        viewers.computeIfPresent(regionId, (id, set) -> {
            set.remove(sessionId);
            if (set.isEmpty()) {
                // A.2 invariant: only LOD 0 entries are ever stored in the cache, so one unpin is enough.
                regionCache.unpin(new RegionCache.CacheKey(regionId, PIPELINE_CANONICAL_LOD));
                log.debug("Unpinned region {} - no remaining viewer", regionId);
                return null;
            }
            return set;
        });
    }

    // --- Lifecycle Methods ---

    /**
     * Get the number of connected clients.
     */
    public int connectedClientCount() {
        return sessions.size();
    }

    /**
     * Callback from AdaptiveRegionManager when a region build completes (Phase 3 Day 7).
     * <p>
     * This allows RegionStreamer to immediately send the built region to waiting clients
     * without polling the cache.
     *
     * @param regionId     Region that was built
     * @param builtRegion  The built region data
     */
    public void onRegionBuilt(RegionId regionId, RegionBuilder.BuiltRegion builtRegion) {
        // Luciferase-bm5e: Clear pending flag so future cache misses (e.g. after eviction)
        // can trigger a new build.
        pendingBuilds.remove(regionId);
        buildRetries.remove(regionId);
        log.debug("Region {} built, notifying streaming clients", regionId);

        // Find all clients that need this region and send it immediately
        for (var session : sessions.values()) {
            if (session.state != ClientSessionState.STREAMING) {
                continue;
            }

            // Check if this client is viewing this region.
            // A.2 (Luciferase-ct58): Do NOT filter by lodLevel. The build pipeline only
            // produces LOD 0 entries. A client viewing this region at LOD 3 still needs
            // the LOD 0 frame — matching only on regionId is correct.
            // peek, not visibleRegions(): this runs on the build thread and must not advance the baseline
            // the streaming cycle diffs against (a region that entered or left would be missed).
            var visible = viewportTracker.peekVisibleRegions(session.sessionId);
            var needsRegion = visible.stream()
                .anyMatch(vr -> vr.regionId().equals(regionId));

            if (needsRegion) {
                runOnce(buildNotifyHook, h -> buildNotifyHook = null);
            }
            if (needsRegion && session.pendingSends.get() >= config.maxPendingSendsPerClient()) {
                // Luciferase-mz3qi: no slot now; retry on the next streaming cycle rather than drop it.
                visible.stream().filter(vr -> vr.regionId().equals(regionId)).findFirst()
                       .ifPresent(vr -> deferForBackpressure(session, vr));
            } else if (needsRegion) {
                // Send immediately without waiting for next streaming cycle
                if (regionCache != null) {
                    // A.2 invariant: the build pipeline only stores LOD 0 entries,
                    // and the streaming cycle (line ~558) and unpin both look up at
                    // PIPELINE_CANONICAL_LOD. Using builtRegion.lodLevel() here
                    // would miss the cache for any non-zero lodLevel and silently
                    // drop the completed build (Luciferase-0frcy.69).
                    if (builtRegion.lodLevel() != PIPELINE_CANONICAL_LOD) {
                        log.warn("BuiltRegion {} has non-canonical lodLevel {} (expected {}); "
                                 + "normalizing cache key to canonical LOD",
                                 regionId, builtRegion.lodLevel(), PIPELINE_CANONICAL_LOD);
                    }
                    var cacheKey = new RegionCache.CacheKey(regionId, PIPELINE_CANONICAL_LOD);
                    var cached = regionCache.get(cacheKey);
                    cached.ifPresent(cachedRegion -> {
                        addViewer(session, regionId);
                        sendBinaryFrameAsync(session, cachedRegion);
                    });
                }
            }
        }
    }

    /**
     * Callback from AdaptiveRegionManager when a build this streamer asked for ended without a built
     * region: the queue refused it, the circuit was open, the build failed, or the region needed no build
     * (Luciferase-8znoq.89).
     * <p>
     * Clears the pending mark so the region can be requested again. With {@code retry} set, every client
     * viewing the region has it deferred, and the streaming cycle asks again once the backoff has passed
     * ({@link #retryDelayMs(int)}), up to {@link #MAX_BUILD_RETRIES} times in a row; a client only learns of
     * a region through the viewport diff once, so without the retry the region would stay empty until the
     * periodic backfill. A run that uses every retry is counted in {@link #buildRetriesExhaustedCount()}.
     *
     * @param regionId Region whose build request ended
     * @param retry    Whether to ask again later
     */
    public void onBuildNotCompleted(RegionId regionId, boolean retry) {
        pendingBuilds.remove(regionId);
        if (!retry) {
            return;
        }
        var now = clock.currentTimeMillis();
        var justExhausted = new boolean[1];
        var state = buildRetries.compute(regionId, (id, previous) -> {
            int before = previous == null ? 0 : previous.attempts();
            justExhausted[0] = before == MAX_BUILD_RETRIES;
            int attempt = Math.min(before + 1, MAX_BUILD_RETRIES + 1);
            return new RetryState(attempt, now + retryDelayMs(attempt), now);
        });
        if (state.exhausted()) {
            if (justExhausted[0]) {
                buildRetriesExhausted.incrementAndGet();
                log.warn("Region {} build request failed {} times in a row, leaving it to the backfill",
                         regionId, MAX_BUILD_RETRIES + 1);
                // The backfill rebuilds only dirty regions; a clean region whose cache entry is gone would
                // otherwise stay empty until a viewer looked away and back.
                regionManager.markDirty(regionId);
            }
            return;
        }
        for (var session : sessions.values()) {
            if (session.state != ClientSessionState.STREAMING) {
                continue;
            }
            viewportTracker.peekVisibleRegions(session.sessionId).stream()
                            .filter(vr -> vr.regionId().equals(regionId))
                            .findFirst()
                            .ifPresent(vr -> deferForRetry(session, vr));
        }
    }

    /**
     * Set clock for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Close the streamer and clean up all resources (Luciferase-gzte).
     * <p>
     * - Closes all WebSocket sessions with status 1001 (Going Away)
     * - Clears sessions map
     * - Idempotent: safe to call multiple times
     */
    @Override
    public void close() {
        // Idempotent check: only run cleanup once
        if (!closed.compareAndSet(false, true)) {
            log.debug("close() already called, skipping cleanup");
            return;
        }

        log.info("Closing RegionStreamer, cleaning up {} sessions", sessions.size());

        // Stop streaming first
        stop();

        // Close all WebSocket sessions with status 1001 (Going Away)
        for (var session : sessions.values()) {
            try {
                session.wsContext.closeSession(1001, "Server shutdown");
            } catch (Exception e) {
                // Handle exceptions gracefully - one session failure shouldn't prevent others from closing
                log.warn("Failed to close session {}: {}", session.sessionId, e.getMessage());
            }
        }

        // Clear sessions map
        sessions.clear();

        log.info("RegionStreamer closed, all resources released");
    }

    // --- Inner Classes ---

    /**
     * Per-client WebSocket session state.
     */
    static class ClientSession {
        final String sessionId;
        final WsContextWrapper wsContext;
        volatile ClientSessionState state;
        final AtomicLong lastViewportUpdateMs;
        final AtomicLong lastActivityMs;
        final AtomicInteger pendingSends;
        volatile ClientViewport lastViewport;  // Day 6: Track last viewport for diffing

        // Luciferase-mz3qi: regions skipped under backpressure, retried each cycle until the sink has room
        final ConcurrentHashMap<RegionId, VisibleRegion> deferred = new ConcurrentHashMap<>();

        // Luciferase-mz3qi: regions this session is pinned as a viewer of; closing refuses further pins.
        // Both guarded by pinLock.
        final Object pinLock = new Object();
        final java.util.Set<RegionId> viewing = new java.util.HashSet<>();
        boolean closing;

        // Luciferase-r2ky: Message batching optimization
        final java.util.List<java.nio.ByteBuffer> messageBuffer;
        final AtomicLong lastFlushMs;

        ClientSession(String sessionId, WsContextWrapper wsContext, long currentTimeMs) {
            this.sessionId = sessionId;
            this.wsContext = wsContext;
            this.state = ClientSessionState.CONNECTED;
            this.lastViewportUpdateMs = new AtomicLong(0);
            this.lastActivityMs = new AtomicLong(currentTimeMs);
            this.pendingSends = new AtomicInteger(0);
            this.lastViewport = null;

            // Luciferase-r2ky: Initialize message buffer
            this.messageBuffer = new java.util.ArrayList<>(10);
            this.lastFlushMs = new AtomicLong(currentTimeMs);
        }
    }

    /**
     * Client session state machine.
     */
    enum ClientSessionState {
        /** Connected but not yet registered. */
        CONNECTED,
        /** Registered with viewport, actively streaming. */
        STREAMING,
        /** Disconnecting (cleanup in progress). */
        DISCONNECTING
    }

    /**
     * Minimal abstraction over WsContext for testing.
     * Allows easy faking without Mockito limitations on final methods.
     */
    interface WsContextWrapper {
        String sessionId();
        void send(String message);
        void sendBinary(java.nio.ByteBuffer data);  // Day 6: Binary frame delivery

        /**
         * Send a binary frame and report completion. {@code onComplete} receives null on success or the
         * failure; it must be invoked exactly once per frame, and the buffer stays untouched until then.
         * The default sends synchronously and completes immediately; the real wrapper completes when the
         * WebSocket has written (or failed to write) the frame (Luciferase-mz3qi).
         */
        default void sendBinary(java.nio.ByteBuffer data, java.util.function.Consumer<Throwable> onComplete) {
            try {
                sendBinary(data);
            } catch (Exception e) {
                onComplete.accept(e);
                return;
            }
            onComplete.accept(null);
        }
        void closeSession(int statusCode, String reason);

        /**
         * Wrap a real WsContext.
         */
        static WsContextWrapper wrap(WsContext ctx) {
            return new WsContextWrapper() {
                @Override
                public String sessionId() {
                    return ctx.sessionId();
                }

                @Override
                public void send(String message) {
                    ctx.send(message);
                }

                @Override
                public void sendBinary(java.nio.ByteBuffer data) {
                    ctx.send(data);
                }

                @Override
                public void sendBinary(java.nio.ByteBuffer data, java.util.function.Consumer<Throwable> onComplete) {
                    ctx.session.getRemote().sendBytes(data, new org.eclipse.jetty.websocket.api.WriteCallback() {
                        @Override
                        public void writeFailed(Throwable x) {
                            onComplete.accept(x);
                        }

                        @Override
                        public void writeSuccess() {
                            onComplete.accept(null);
                        }
                    });
                }

                @Override
                public void closeSession(int statusCode, String reason) {
                    ctx.closeSession(statusCode, reason);
                }
            };
        }
    }
}
