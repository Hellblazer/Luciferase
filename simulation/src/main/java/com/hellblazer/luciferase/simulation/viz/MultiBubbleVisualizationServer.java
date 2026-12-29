/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.topology.events.TopologyEventStream;
import com.hellblazer.luciferase.simulation.topology.metrics.DensityMonitor;
import com.hellblazer.luciferase.simulation.viz.camera.CameraStream;
import io.javalin.Javalin;
import io.javalin.websocket.WsContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Function;

/**
 * WebSocket server for visualizing multiple bubbles with entity streaming.
 * <p>
 * Designed for the "grand vision" demo: 2x2x2 tetree grid with 1000 entities,
 * pack hunting predators, and flocking prey.
 * <p>
 * Endpoints:
 * - WebSocket /ws/entities - Real-time entity position stream from all bubbles, with each bubble's entity box and R
 *   (see {@link #publishEntityFrame(long)})
 * - WebSocket /ws/bubbles - Bubble boundary updates
 * - WebSocket /ws/topology - Real-time topology change events (split/merge/move)
 * - WebSocket /ws/camera - To each browser, only the entities near its camera ({@link CameraStream})
 * - GET /api/health - Health check
 * - GET /api/bubbles - Bubble metadata (boundaries, entity counts)
 * - GET /api/density - Density metrics (entity counts, states, ratios)
 * - GET /api/status - The producer's counters, as last given to {@link #publishStatus}; 404 until it gives one
 * <p>
 * Static files served from /web:
 * - predator-prey-grid.html - Three.js visualization
 * - predator-prey-camera.html - The same from inside, by /ws/camera
 * - predator-prey-grid.js - WebSocket client
 */
public class MultiBubbleVisualizationServer {

    private static final Logger log = LoggerFactory.getLogger(MultiBubbleVisualizationServer.class);
    private static final int DEFAULT_PORT = 7081;
    private static final long STREAM_INTERVAL_MS = 33; // ~30fps (lower than single bubble for performance)

    private final Javalin app;
    private final int port;
    private final long streamIntervalMs;
    private final Set<WsContext> entityClients = ConcurrentHashMap.newKeySet();
    private final Set<WsContext> bubbleClients = ConcurrentHashMap.newKeySet();
    private final TopologyEventStream topologyEventStream = new TopologyEventStream();
    private final CameraStream cameraStream = new CameraStream();
    private final AtomicBoolean streaming = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final StampedLock streamingLock = new StampedLock();

    /**
     * The bubble list and its geometry, replaced as one unit. Readers take the reference once, so a
     * client never sees a new bubble list paired with the previous geometry, or a list that changes
     * length while it is being serialized.
     */
    private record Snapshot(List<EnhancedBubble> bubbles, Map<UUID, Point3f[]> vertices, Map<UUID, Byte> types,
                            Map<UUID, Map<String, Object>> spheres) {
        static final Snapshot EMPTY = new Snapshot(List.of(), Map.of(), Map.of(), Map.of());
    }

    /** A whole entity frame, serialized by the producer at one instant. */
    private record EntityFrame(long sequence, String json) {}

    private volatile Snapshot snapshot = Snapshot.EMPTY;

    // Serialises the writers of {@link #snapshot} (publishTopology and the four setters), so a setter
    // that read the old snapshot cannot write it back over a newer one. Readers take no lock.
    private final Object snapshotLock = new Object();
    private volatile EntityFrame publishedFrame;
    // The status last published by the producer ({@link #publishStatus}); null until then.
    private volatile Map<String, Object> publishedStatus;
    private long lastBroadcastSequence = -1;
    private long frameSequence;
    private ScheduledFuture<?> streamTask;
    private DensityMonitor densityMonitor;
    private volatile Function<UUID, String> densityStateProvider;
    // Edge of the world cube [0,worldSize]^3; 0 until a producer sets it, and then left out of messages.
    private volatile float worldSize;

    // Pluggable clock for deterministic testing - defaults to system time
    private volatile Clock clock = Clock.system();
    // One for the server, not one for each start of streaming, so that its bound on the log lines holds across them
    private final PeriodicTask broadcastTask = new PeriodicTask("Entity broadcast", log,
                                                                () -> this.clock.currentTimeMillis(),
                                                                this::broadcastEntities);

    /**
     * Create server with default port.
     */
    public MultiBubbleVisualizationServer() {
        this(DEFAULT_PORT);
    }

    /**
     * Create server with specified port. Port 0 picks a free port and binds {@code 127.0.0.1} only, so the server is
     * reachable from this machine only; read the port back with {@link #port()}. A chosen port binds every address
     * and {@link #start()} fails when another process holds it on {@code 127.0.0.1}
     * (see {@link EphemeralPortBinding}).
     */
    public MultiBubbleVisualizationServer(int port) {
        this(port, STREAM_INTERVAL_MS);
    }

    /**
     * Create server with specified port and stream timer interval. The timer resends the latest frame to every client;
     * a frame is also sent when it is published, so for a producer that publishes frames a long interval delays only
     * that resend. With no published frame the timer is the only sender, and the interval is the frame period.
     *
     * @param port             0 for a free port on {@code 127.0.0.1} only, or the port to bind on every address
     * @param streamIntervalMs milliseconds between the stream timer's runs, at least 1
     */
    public MultiBubbleVisualizationServer(int port, long streamIntervalMs) {
        if (streamIntervalMs < 1) {
            throw new IllegalArgumentException("stream interval must be at least 1 ms, was " + streamIntervalMs);
        }
        this.port = port;
        this.streamIntervalMs = streamIntervalMs;
        this.app = createApp();
    }

    /**
     * Sets the clock to use for timestamps in API responses.
     * <p>
     * For deterministic testing, inject a {@link com.hellblazer.luciferase.common.time.TestClock}
     * to control time progression.
     *
     * @param clock the clock to use (must not be null)
     * @throws NullPointerException if clock is null
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    private Javalin createApp() {
        var javalin = Javalin.create(config -> {
            config.staticFiles.add("/web");
            config.http.defaultContentType = "application/json";
            EphemeralPortBinding.bindLoopbackWhenEphemeral(config, port);
        });

        // Health check
        javalin.get("/api/health", ctx -> {
            ctx.json(Map.of(
                "status", "ok",
                "bubbles", snapshot.bubbles().size(),
                "entityClients", entityClients.size(),
                "bubbleClients", bubbleClients.size(),
                "cameras", cameraStream.size(),
                "streaming", streaming.get()
            ));
        });

        // Bubble metadata
        javalin.get("/api/bubbles", ctx -> {
            var snap = snapshot;
            if (snap.bubbles().isEmpty()) {
                ctx.status(404).json(Map.of("error", "No bubbles configured"));
                return;
            }
            var bubbleData = snap.bubbles().stream().map(b -> {
                var data = new HashMap<String, Object>();
                data.put("id", b.id().toString());
                data.put("entityCount", b.entityCount());
                data.put("bounds", getBubbleBounds(b, snap.vertices()));

                // Include tetrahedral vertices (4) or box vertices (8) if available
                var verts = snap.vertices().get(b.id());
                if (verts != null && (verts.length == 4 || verts.length == 8)) {
                    var vertexList = new ArrayList<Map<String, Float>>();
                    for (var v : verts) {
                        vertexList.add(Map.of("x", v.x, "y", v.y, "z", v.z));
                    }
                    data.put("vertices", vertexList);
                }

                // Include tetrahedral type if available
                var type = snap.types().get(b.id());
                if (type != null) {
                    data.put("tetType", type);
                }

                // Include inscribed sphere if available
                var sphere = snap.spheres().get(b.id());
                if (sphere != null) {
                    var center = (Point3f) sphere.get("center");
                    var radius = (Float) sphere.get("radius");
                    data.put("sphere", Map.of(
                        "center", Map.of("x", center.x, "y", center.y, "z", center.z),
                        "radius", radius
                    ));
                }

                return data;
            }).toList();
            var body = new HashMap<String, Object>();
            float size = worldSize;
            if (size > 0f) {
                body.put("worldSize", size);
            }
            body.put("bubbles", bubbleData);
            ctx.json(body);
        });

        // Density metrics
        javalin.get("/api/density", ctx -> {
            if (densityMonitor == null) {
                ctx.status(503).json(Map.of("error", "Density monitor not configured"));
                return;
            }
            ctx.json(formatDensityMetrics());
        });

        // The producer's status (counters), as the producer last published it
        javalin.get("/api/status", ctx -> {
            var status = publishedStatus;
            if (status == null) {
                ctx.status(404).json(Map.of("error", "No status published yet"));
                return;
            }
            ctx.json(status);
        });

        // WebSocket for entity streaming
        javalin.ws("/ws/entities", ws -> {
            ws.onConnect(ctx -> {
                // Extend idle timeout to prevent 'Connection Idle Timeout' warnings
                ctx.session.setIdleTimeout(Duration.ofMinutes(5));

                entityClients.add(ctx);
                log.debug("Entity client connected: {} (total: {})", ctx.sessionId(), entityClients.size());

                // Send initial state
                if (!snapshot.bubbles().isEmpty()) {
                    sendEntities(ctx);
                }

                startStreamingIfNeeded();
            });

            ws.onClose(ctx -> {
                entityClients.remove(ctx);
                log.debug("Entity client disconnected: {} (total: {})", ctx.sessionId(), entityClients.size());
                stopStreamingIfNoClients();
            });

            ws.onError(ctx -> {
                log.warn("Entity WebSocket error for {}: {}", ctx.sessionId(), ctx.error());
                entityClients.remove(ctx);
            });
        });

        // WebSocket for bubble boundaries
        javalin.ws("/ws/bubbles", ws -> {
            ws.onConnect(ctx -> {
                // Extend idle timeout to prevent 'Connection Idle Timeout' warnings
                ctx.session.setIdleTimeout(Duration.ofMinutes(5));

                bubbleClients.add(ctx);
                log.debug("Bubble client connected: {} (total: {})", ctx.sessionId(), bubbleClients.size());

                // Send bubble boundaries
                if (!snapshot.bubbles().isEmpty()) {
                    sendBubbleBoundaries(ctx);
                }
            });

            ws.onClose(ctx -> {
                bubbleClients.remove(ctx);
                log.debug("Bubble client disconnected: {} (total: {})", ctx.sessionId(), bubbleClients.size());
            });

            ws.onError(ctx -> {
                log.warn("Bubble WebSocket error for {}: {}", ctx.sessionId(), ctx.error());
                bubbleClients.remove(ctx);
            });
        });

        // WebSocket for topology events
        javalin.ws("/ws/topology", ws -> {
            ws.onConnect(ctx -> {
                // Extend idle timeout to prevent 'Connection Idle Timeout' warnings
                ctx.session.setIdleTimeout(Duration.ofMinutes(5));

                topologyEventStream.addClient(ctx);
                log.debug("Topology event client connected: {} (total clients: {})",
                         ctx.sessionId(), topologyEventStream.getClientCount());
            });

            ws.onClose(ctx -> {
                topologyEventStream.removeClient(ctx);
                log.debug("Topology event client disconnected: {} (total clients: {})",
                         ctx.sessionId(), topologyEventStream.getClientCount());
            });

            ws.onError(ctx -> {
                log.warn("Topology WebSocket error for {}: {}", ctx.sessionId(), ctx.error());
                topologyEventStream.removeClient(ctx);
            });
        });

        // WebSocket for cameras: each browser gets only what is around its own
        javalin.ws("/ws/camera", cameraStream::configure);

        return javalin;
    }

    /**
     * Sets the edge of the world cube {@code [0,worldSize]^3} the bubbles and entities live in. Every
     * bubble message ({@code /ws/bubbles} and {@code /api/bubbles}) then carries it as {@code worldSize},
     * so a page can size its world box, grid and camera from it. Call before {@link #start()} or before
     * the first {@link #publishTopology}; a message built earlier has no {@code worldSize}.
     *
     * @param worldSize the world edge, greater than 0
     */
    public void setWorldSize(float worldSize) {
        if (!(worldSize > 0f) || Float.isInfinite(worldSize)) {
            throw new IllegalArgumentException("worldSize must be a positive number, got " + worldSize);
        }
        this.worldSize = worldSize;
        cameraStream.setWorldSize(worldSize);
    }

    /**
     * The cameras of {@code /ws/camera}. The producer publishes to it after a tick, beside or in place of
     * {@link #publishEntityFrame(long)}: no other frame reaches a camera.
     */
    public CameraStream cameraStream() {
        return cameraStream;
    }

    /**
     * Sends browsers that ask for the camera page to the {@link CameraServer} on {@code port} of this machine, which has the
     * same page. Call it before {@link #start()}.
     */
    void redirectCameraPage(int port) {
        CameraServer.redirect(app, "/predator-prey-camera.html", port);
    }

    /**
     * Replaces the bubble list and all of its geometry in one step and broadcasts the bubble
     * boundaries once. Use this after a topology change: the four separate setters each broadcast, and
     * the first of them pairs new geometry with the old bubble list.
     *
     * @param bubbles  the live bubbles
     * @param vertices vertices per bubble id (4 for a tetrahedron, 8 for a box)
     * @param types    tetrahedron type per bubble id
     * @param spheres  inscribed sphere data per bubble id (center: Point3f, radius: Float)
     */
    public void publishTopology(List<EnhancedBubble> bubbles, Map<UUID, Point3f[]> vertices, Map<UUID, Byte> types,
                                Map<UUID, Map<String, Object>> spheres) {
        var next = new Snapshot(List.copyOf(bubbles), Map.copyOf(vertices), Map.copyOf(types), Map.copyOf(spheres));
        synchronized (snapshotLock) {
            this.snapshot = next;
        }
        log.debug("Topology published: {} bubbles", bubbles.size());
        broadcastBubbleBoundaries();
        startStreamingIfNeeded();
    }

    /**
     * Serializes every entity of the current bubbles now, on the calling thread, and makes that the
     * frame the stream sends. Call it from the thread that moves the entities, between ticks: the frame
     * then holds each entity exactly once, at its position at the end of that tick. Without a published
     * frame the stream reads the bubbles from its own thread once per stream interval (33 ms by default), which can catch a tick or a
     * topology change half done. The frame carries no tick number.
     *
     * @see #publishEntityFrame(long)
     */
    public void publishEntityFrame() {
        publishFrame(null);
    }

    /**
     * Like {@link #publishEntityFrame()}, and the frame carries {@code tick} as {@code "tick"}.
     * <p>
     * <b>The frame.</b> {@code {"tick":N,"entities":[...],"entityBoxes":[...]}}. {@code entityBoxes} has one entry for
     * each bubble of the current list. An entry is {@code {"id":bubbleId,"empty":true}} when the bubble's
     * {@link EnhancedBubble#entityBox()} is empty, with no corner numbers (the empty box has infinite corners, which
     * JSON cannot hold), and otherwise {@code {"id":bubbleId,"empty":false,"min":{x,y,z},"max":{x,y,z},"r":R}}: the
     * box's corners and R, which is {@link EnhancedBubble#sensingReach()}, the largest sensing radius of the entities
     * the box was built from. The reach of the bubble is that box grown by R; it is not sent. An infinite R (JSON cannot
     * hold it) is sent as {@code "rUnbounded":true} with no {@code "r"}, so it does not read as a bubble that senses nothing;
     * the demo cannot produce one. A NaN or negative-infinite R, which a snapshot never holds, is sent with neither.
     * <p>
     * <b>How current the boxes are.</b> Box and R are the ones recorded at the bubble's last snapshot, read together as one
     * value ({@link EnhancedBubble#boxAndReach()}), not read from the entities, so they always agree with each other. They
     * agree with the advert the bubble sent that tick when it sent one; a leaf a split or collapse made that tick sent
     * none, and its box and R are the ones the demo recorded when it was made. They lag the entities
     * by the moves made since, and the frame shows two stale cases of an older leaf as they are: a leaf that was empty
     * at its snapshot and took entities in the apply phase is sent as {@code {"empty":true}} (its entities are in
     * {@code entities} under its {@code bubbleId}); a leaf emptied by the apply phase keeps its non-empty box and R
     * until the next snapshot. "Empty" never means "holds no entity", only that the box is empty at this publish,
     * read once for the entry. The demo records a snapshot of a leaf a split or collapse made before it publishes, so
     * such a leaf is not sent as empty while it holds entities. Call from the thread that ticks, as for
     * {@link #publishEntityFrame()}: the entities are read on the calling thread.
     */
    public void publishEntityFrame(long tick) {
        publishFrame(tick);
    }

    private void publishFrame(Long tick) {
        var json = frameToJson(snapshot.bubbles(), tick);
        publishedFrame = new EntityFrame(++frameSequence, json);
        // Send it now, on the stream thread, so clients get frames at the publisher's pace. Left to the stream timer
        // alone, a frame waits up to the stream interval (33 ms by default), and frames published 50 ms apart arrive 33 and 66 ms apart.
        if (streaming.get()) {
            try {
                scheduler.execute(this::broadcastEntities);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                // The server was stopped; there is no one to send to.
            }
        }
    }

    /**
     * Makes {@code status} the body of {@code GET /api/status}. The caller builds the map on the thread that changes
     * the numbers in it and does not change it afterwards: it is read from the server's threads, as it was handed over.
     *
     * @param status a map Jackson can write; null removes the status
     */
    public void publishStatus(Map<String, Object> status) {
        this.publishedStatus = status;
    }

    /**
     * Set the bubbles to visualize (typically from TetreeBubbleGrid).
     */
    public void setBubbles(List<EnhancedBubble> bubbles) {
        synchronized (snapshotLock) {
            var old = snapshot;
            this.snapshot = new Snapshot(List.copyOf(bubbles), old.vertices(), old.types(), old.spheres());
        }
        log.debug("Bubbles set: {} bubbles", bubbles.size());

        // Broadcast bubble boundaries to connected clients
        broadcastBubbleBoundaries();

        startStreamingIfNeeded();
    }

    /**
     * Set the tetrahedral vertices for each bubble (for proper visualization).
     * @param vertices Map from bubble UUID to array of 4 Point3f vertices
     */
    public void setBubbleVertices(Map<UUID, Point3f[]> vertices) {
        synchronized (snapshotLock) {
            var old = snapshot;
            this.snapshot = new Snapshot(old.bubbles(), Map.copyOf(vertices), old.types(), old.spheres());
        }
        log.debug("Bubble vertices set: {} bubbles with tetrahedral geometry", vertices.size());

        // Re-broadcast bubble boundaries with vertices
        broadcastBubbleBoundaries();
    }

    /**
     * Get the current bubble vertices.
     * @return Map from bubble UUID to vertex arrays (4 for tetrahedra, 8 for boxes)
     */
    public Map<UUID, Point3f[]> getBubbleVertices() {
        return new HashMap<>(snapshot.vertices());
    }

    /**
     * Set the tetrahedral types for each bubble (0-5 for S0-S5 subdivision).
     * @param types Map from bubble UUID to tetrahedral type (0-5)
     */
    public void setBubbleTypes(Map<UUID, Byte> types) {
        synchronized (snapshotLock) {
            var old = snapshot;
            this.snapshot = new Snapshot(old.bubbles(), old.vertices(), Map.copyOf(types), old.spheres());
        }
        log.debug("Bubble types set: {} bubbles with type information", types.size());

        // Re-broadcast bubble boundaries with types
        broadcastBubbleBoundaries();
    }

    /**
     * Set the inscribed sphere data for each bubble (center and radius).
     * @param spheres Map from bubble UUID to sphere data (center: Point3f, radius: float)
     */
    public void setBubbleSpheres(Map<UUID, Map<String, Object>> spheres) {
        synchronized (snapshotLock) {
            var old = snapshot;
            this.snapshot = new Snapshot(old.bubbles(), old.vertices(), old.types(), Map.copyOf(spheres));
        }
        log.debug("Bubble spheres set: {} bubbles with inscribed sphere data", spheres.size());

        // Re-broadcast bubble boundaries with spheres
        broadcastBubbleBoundaries();
    }

    /**
     * Get the configured bubbles.
     */
    public List<EnhancedBubble> getBubbles() {
        return new ArrayList<>(snapshot.bubbles());
    }

    /**
     * Get the topology event stream for wiring up topology event producers.
     * <p>
     * Use this to register TopologyExecutor and DensityMonitor as listeners:
     * <pre>{@code
     * topologyExecutor.addListener(server.getTopologyEventStream());
     * densityMonitor.addListener(server.getTopologyEventStream());
     * }</pre>
     *
     * @return the topology event stream
     */
    public TopologyEventStream getTopologyEventStream() {
        return topologyEventStream;
    }

    /**
     * Set the density monitor for metrics API.
     * <p>
     * Enables the /api/density endpoint to return real-time density metrics.
     *
     * @param monitor the density monitor
     */
    public void setDensityMonitor(DensityMonitor monitor) {
        this.densityMonitor = monitor;
    }

    /**
     * Replaces the state name {@code /api/density} reports for a bubble (default: the density monitor's
     * state). Counts and ratios still come from the monitor. A caller whose bubbles cannot all split or
     * collapse uses this so the page shows what will actually happen to each bubble.
     *
     * @param provider bubble id to state name, for example {@code NORMAL}; a null result reports {@code NORMAL}
     */
    public void setDensityStateProvider(Function<UUID, String> provider) {
        this.densityStateProvider = provider;
    }

    /**
     * Start the server.
     *
     * @throws io.javalin.util.JavalinBindException when the port is already in use
     */
    public void start() {
        EphemeralPortBinding.requireLoopbackPortFree(port);
        app.start(port);
        var boundPort = app.port();
        log.info("MultiBubbleVisualizationServer started on http://localhost:{}", boundPort);
        log.info("Open http://localhost:{}/predator-prey-grid.html to view", boundPort);
    }

    /**
     * Stop the server.
     */
    public void stop() {
        stopStreamingInternal();
        app.stop();
        cameraStream.stop();
        scheduler.shutdown();
        log.info("MultiBubbleVisualizationServer stopped");
    }

    /** The Javalin app, for the tests that inspect what the server is bound to. */
    Javalin app() {
        return app;
    }

    /**
     * Get the actual port (useful when using port 0).
     */
    public int port() {
        return app.port();
    }

    // ========== Streaming Methods ==========

    private void startStreamingIfNeeded() {
        long stamp = streamingLock.writeLock();
        try {
            if (!entityClients.isEmpty() && !snapshot.bubbles().isEmpty() && !streaming.get()) {
                startStreamingInternal();
            }
        } finally {
            streamingLock.unlockWrite(stamp);
        }
    }

    private void stopStreamingIfNoClients() {
        long stamp = streamingLock.writeLock();
        try {
            if (entityClients.isEmpty() && streaming.get()) {
                stopStreamingInternal();
            }
        } finally {
            streamingLock.unlockWrite(stamp);
        }
    }

    private void startStreamingInternal() {
        if (streaming.compareAndSet(false, true)) {
            streamTask = scheduler.scheduleAtFixedRate(
                broadcastTask,
                0,
                streamIntervalMs,
                TimeUnit.MILLISECONDS
            );
            log.debug("Multi-bubble entity streaming started ({}ms interval)", streamIntervalMs);
        }
    }

    private void stopStreamingInternal() {
        if (streaming.compareAndSet(true, false)) {
            if (streamTask != null) {
                streamTask.cancel(false);
                streamTask = null;
            }
            log.debug("Multi-bubble entity streaming stopped");
        }
    }

    private void broadcastEntities() {
        if (entityClients.isEmpty() || snapshot.bubbles().isEmpty()) {
            return;
        }

        String json;
        var frame = publishedFrame;
        if (frame != null) {
            if (frame.sequence() == lastBroadcastSequence) {
                return; // nothing new since the last send
            }
            lastBroadcastSequence = frame.sequence();
            json = frame.json();
        } else {
            json = frameToJson(snapshot.bubbles(), null);
        }

        var disconnected = new ArrayList<WsContext>();
        for (var client : entityClients) {
            try {
                client.send(json);
            } catch (Exception e) {
                log.warn("Failed to send to client {}: {}", client.sessionId(), e.getMessage());
                disconnected.add(client);
            }
        }

        disconnected.forEach(entityClients::remove);
    }

    private void sendEntities(WsContext ctx) {
        var frame = publishedFrame;
        var json = frame != null ? frame.json() : frameToJson(snapshot.bubbles(), null);
        try {
            ctx.send(json);
        } catch (Exception e) {
            log.warn("Failed to send initial entities to {}: {}", ctx.sessionId(), e.getMessage());
        }
    }

    private void broadcastBubbleBoundaries() {
        if (bubbleClients.isEmpty() || snapshot.bubbles().isEmpty()) {
            return;
        }

        var json = bubbleBoundariesToJson();

        for (var client : bubbleClients) {
            try {
                client.send(json);
            } catch (Exception e) {
                log.warn("Failed to send bubble boundaries to {}: {}", client.sessionId(), e.getMessage());
            }
        }
    }

    private void sendBubbleBoundaries(WsContext ctx) {
        var json = bubbleBoundariesToJson();
        try {
            ctx.send(json);
        } catch (Exception e) {
            log.warn("Failed to send bubble boundaries to {}: {}", ctx.sessionId(), e.getMessage());
        }
    }

    // ========== JSON Serialization ==========

    /**
     * The entity frame for {@code bubbles}: every entity once, and one entity-box entry per bubble (see
     * {@link #publishEntityFrame(long)}). Each bubble's records are read once, and its box is read once, so the entry
     * for a bubble is one value: "empty" and the corners come from the same read, and R comes from the snapshot.
     */
    private String frameToJson(List<EnhancedBubble> bubbles, Long tick) {
        var entities = new StringBuilder();
        var boxes = new StringBuilder();
        boolean firstEntity = true;
        for (int i = 0; i < bubbles.size(); i++) {
            var bubble = bubbles.get(i);
            var records = bubble.getAllEntityRecords();
            var boxAndReach = bubble.boxAndReach(); // one read: the entry below is this value, box and R together
            var box = boxAndReach.box();
            for (var record : records) {
                if (!firstEntity) entities.append(",");
                firstEntity = false;
                var type = record.content() instanceof EntityType entityType ? entityType.name() : "DEFAULT";
                entities.append("{\"id\":");
                appendJsonString(entities, record.id());
                entities.append(",")
                        .append("\"x\":").append(record.position().x).append(",")
                        .append("\"y\":").append(record.position().y).append(",")
                        .append("\"z\":").append(record.position().z).append(",")
                        .append("\"type\":\"").append(type).append("\",")
                        .append("\"bubbleId\":\"").append(bubble.id()).append("\"}");
            }
            if (i > 0) boxes.append(",");
            boxes.append("{\"id\":\"").append(bubble.id()).append("\",");
            if (box.empty()) {
                boxes.append("\"empty\":true}");
            } else {
                var min = box.min();
                var max = box.max();
                boxes.append("\"empty\":false,")
                     .append("\"min\":{\"x\":").append(min.x).append(",\"y\":").append(min.y).append(",\"z\":").append(min.z).append("},")
                     .append("\"max\":{\"x\":").append(max.x).append(",\"y\":").append(max.y).append(",\"z\":").append(max.z).append("}");
                // R is never negative or NaN in a snapshot. If one were, it is not a number JSON can hold, and 0 would read as
                // "senses nothing": a finite R is sent as "r", positive infinity as the marker "rUnbounded", and anything else
                // (NaN, negative infinity: not a reach) as neither, so the entry carries its box and no R. The page leaves
                // an entry with neither out (readEntityBoxes), so no leaf is drawn with an invented reach.
                float reach = boxAndReach.reach();
                if (Float.isFinite(reach)) {
                    boxes.append(",\"r\":").append(reach);
                } else if (reach == Float.POSITIVE_INFINITY) {
                    boxes.append(",\"rUnbounded\":true");
                }
                boxes.append("}");
            }
        }
        var sb = new StringBuilder(entities.length() + boxes.length() + 64);
        sb.append("{");
        if (tick != null) {
            sb.append("\"tick\":").append(tick).append(",");
        }
        sb.append("\"entities\":[").append(entities).append("],\"entityBoxes\":[").append(boxes).append("]}");
        return sb.toString();
    }

    /** Appends {@code value} as a JSON string: quoted, with {@code "}, {@code \\} and control characters escaped. */
    static void appendJsonString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    private String bubbleBoundariesToJson() {
        var snap = snapshot;
        var bubbles = snap.bubbles();
        var sb = new StringBuilder();
        sb.append("{");
        float size = worldSize;
        if (size > 0f) {
            sb.append("\"worldSize\":").append(size).append(",");
        }
        sb.append("\"bubbles\":[");

        for (int i = 0; i < bubbles.size(); i++) {
            if (i > 0) sb.append(",");
            var bubble = bubbles.get(i);
            var bounds = getBubbleBounds(bubble, snap.vertices());

            sb.append("{");
            sb.append("\"id\":\"").append(bubble.id()).append("\",");
            sb.append("\"min\":{");
            sb.append("\"x\":").append(bounds.get("minX")).append(",");
            sb.append("\"y\":").append(bounds.get("minY")).append(",");
            sb.append("\"z\":").append(bounds.get("minZ"));
            sb.append("},");
            sb.append("\"max\":{");
            sb.append("\"x\":").append(bounds.get("maxX")).append(",");
            sb.append("\"y\":").append(bounds.get("maxY")).append(",");
            sb.append("\"z\":").append(bounds.get("maxZ"));
            sb.append("},");
            sb.append("\"entityCount\":").append(bubble.entityCount());

            // Add tetrahedral vertices (4) or box vertices (8) if available
            var vertices = snap.vertices().get(bubble.id());
            if (vertices != null && (vertices.length == 4 || vertices.length == 8)) {
                sb.append(",\"vertices\":[");
                for (int v = 0; v < vertices.length; v++) {
                    if (v > 0) sb.append(",");
                    sb.append("{\"x\":").append(vertices[v].x);
                    sb.append(",\"y\":").append(vertices[v].y);
                    sb.append(",\"z\":").append(vertices[v].z).append("}");
                }
                sb.append("]");
            }

            // Add tetrahedral type if available (0-5 for S0-S5 subdivision)
            var type = snap.types().get(bubble.id());
            if (type != null) {
                sb.append(",\"tetType\":").append(type);
            }

            // Add inscribed sphere if available (center and radius)
            var sphere = snap.spheres().get(bubble.id());
            if (sphere != null) {
                var center = (Point3f) sphere.get("center");
                var radius = (Float) sphere.get("radius");
                sb.append(",\"sphere\":{");
                sb.append("\"center\":{\"x\":").append(center.x);
                sb.append(",\"y\":").append(center.y);
                sb.append(",\"z\":").append(center.z).append("}");
                sb.append(",\"radius\":").append(radius);
                sb.append("}");
            }

            sb.append("}");
        }

        sb.append("]}");
        return sb.toString();
    }

    /**
     * Compute the axis-aligned bounding box of a bubble from its tetrahedral vertices
     * (Luciferase-0frcy.118).
     * <p>
     * The bubble's 4 tetrahedral vertices are tracked in {@link #bubbleVertices} (set
     * via {@link #setBubbleVertices}). When present, the AABB is the per-axis min/max
     * over those vertices, so each bubble reports its true geometry instead of a shared
     * hardcoded cube. If vertices have not been registered for this bubble (e.g. a demo
     * configuration that never called {@code setBubbleVertices}), fall back to the
     * legacy {@code +/-100} stub and warn so the missing geometry is observable.
     */
    private Map<String, Float> getBubbleBounds(EnhancedBubble bubble, Map<UUID, Point3f[]> bubbleVertices) {
        var vertices = bubbleVertices.get(bubble.id());
        if (vertices == null || vertices.length == 0) {
            log.warn("No tetrahedral vertices registered for bubble {}; reporting stub +/-100 bounds",
                     bubble.id());
            return Map.of(
                "minX", -100f, "minY", -100f, "minZ", -100f,
                "maxX", 100f, "maxY", 100f, "maxZ", 100f
            );
        }

        var minX = Float.POSITIVE_INFINITY;
        var minY = Float.POSITIVE_INFINITY;
        var minZ = Float.POSITIVE_INFINITY;
        var maxX = Float.NEGATIVE_INFINITY;
        var maxY = Float.NEGATIVE_INFINITY;
        var maxZ = Float.NEGATIVE_INFINITY;
        for (var v : vertices) {
            if (v == null) {
                continue;
            }
            minX = Math.min(minX, v.x);
            minY = Math.min(minY, v.y);
            minZ = Math.min(minZ, v.z);
            maxX = Math.max(maxX, v.x);
            maxY = Math.max(maxY, v.y);
            maxZ = Math.max(maxZ, v.z);
        }

        return Map.of(
            "minX", minX, "minY", minY, "minZ", minZ,
            "maxX", maxX, "maxY", maxY, "maxZ", maxZ
        );
    }

    /**
     * Format density metrics for JSON response.
     * <p>
     * Returns metrics for all tracked bubbles with current density state,
     * entity count, and density ratio.
     *
     * @return formatted density metrics
     */
    private Map<String, Object> formatDensityMetrics() {
        var metrics = new ArrayList<Map<String, Object>>();

        for (var bubble : snapshot.bubbles()) {
            var bubbleId = bubble.id();
            var provider = densityStateProvider;
            var state = provider != null ? Objects.requireNonNullElse(provider.apply(bubbleId), "NORMAL")
                                         : densityMonitor.getState(bubbleId).name();
            var entityCount = densityMonitor.getEntityCount(bubbleId);
            var densityRatio = densityMonitor.getSplitRatio(bubbleId);

            metrics.add(Map.of(
                "bubbleId", bubbleId.toString(),
                "entityCount", entityCount,
                "state", state,
                "densityRatio", densityRatio
            ));
        }

        return Map.of(
            "density", metrics,
            "timestamp", clock.currentTimeMillis()
        );
    }
}
