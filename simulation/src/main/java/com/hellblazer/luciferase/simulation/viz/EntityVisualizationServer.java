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
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.behavior.RandomWalkBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.bubble.SimulationBubble;
import io.javalin.Javalin;
import io.javalin.websocket.WsContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.StampedLock;

/**
 * WebSocket server for real-time entity visualization.
 * <p>
 * Streams entity positions from a VonBubble to connected browser clients.
 * Follows the BubbleBoundsServer pattern with Javalin + WebSocket streaming.
 * <p>
 * Endpoints:
 * - WebSocket /ws/entities - Real-time entity position stream
 * - GET /api/entities - One-time entity snapshot
 * - GET /api/health - Health check
 * <p>
 * Static files served from /web:
 * - entity-viz.html - Three.js visualization
 * - entity-viz.js - WebSocket client
 */
public class EntityVisualizationServer {

    private static final Logger log = LoggerFactory.getLogger(EntityVisualizationServer.class);
    private static final int DEFAULT_PORT = 7080;
    private static final long STREAM_INTERVAL_MS = 16; // ~60fps

    private final Javalin app;
    private final int port;
    private final Set<WsContext> clients = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean streaming = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final StampedLock streamingLock = new StampedLock();

    private EnhancedBubble bubble;
    private SimulationBubble simulation;
    private ScheduledFuture<?> streamTask;
    private volatile Clock clock = Clock.system();
    // One for the server, not one for each start of streaming, so that its bound on the log lines holds across them
    private final PeriodicTask broadcastTask = new PeriodicTask("Entity broadcast", log,
                                                                () -> this.clock.currentTimeMillis(),
                                                                this::broadcastEntities);

    /**
     * Create server with default port.
     */
    public EntityVisualizationServer() {
        this(DEFAULT_PORT);
    }

    /**
     * Create server with specified port.
     * Port 0 picks a free port (useful for testing) and binds {@code 127.0.0.1} only, so the server is reachable from
     * this machine only. A chosen port binds every address and {@link #start()} fails when another process holds it on
     * {@code 127.0.0.1} (see {@link EphemeralPortBinding}).
     */
    public EntityVisualizationServer(int port) {
        this.port = port;
        this.app = createApp();
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use
     */
    public void setClock(Clock clock) {
        this.clock = clock;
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
                "bubble", bubble != null,
                "clients", clients.size(),
                "streaming", streaming.get()
            ));
        });

        // One-time entity snapshot
        javalin.get("/api/entities", ctx -> {
            if (bubble == null) {
                ctx.status(404).json(Map.of("error", "No bubble configured"));
                return;
            }
            ctx.json(Map.of("entities", getEntityDTOs()));
        });

        // Simulation metrics endpoint
        javalin.get("/api/metrics", ctx -> {
            if (simulation == null) {
                ctx.status(404).json(Map.of("error", "No simulation configured"));
                return;
            }
            var metrics = simulation.getMetrics();
            ctx.json(Map.of(
                "totalTicks", metrics.getTotalTicks(),
                "averageFrameTimeMs", metrics.getAverageFrameTimeMs(),
                "maxFrameTimeMs", metrics.getMaxFrameTimeMs(),
                "lastFrameTimeMs", metrics.getLastFrameTimeMs(),
                "lastEntityCount", metrics.getLastEntityCount(),
                "averageEntitiesPerTick", metrics.getAverageEntitiesPerTick(),
                "ticksPerSecond", metrics.getTicksPerSecond(),
                "clients", clients.size(),
                "streaming", streaming.get()
            ));
        });

        // WebSocket for real-time streaming
        javalin.ws("/ws/entities", ws -> {
            ws.onConnect(ctx -> {
                clients.add(ctx);
                log.info("Client connected: {} (total: {})", ctx.sessionId(), clients.size());

                // Send initial state
                if (bubble != null) {
                    sendEntities(ctx);
                }

                // Start streaming if conditions met (thread-safe)
                startStreamingIfNeeded();
            });

            ws.onClose(ctx -> {
                clients.remove(ctx);
                log.info("Client disconnected: {} (total: {})", ctx.sessionId(), clients.size());

                // Stop streaming if no clients (thread-safe)
                stopStreamingIfNoClients();
            });

            ws.onError(ctx -> {
                log.warn("WebSocket error for {}: {}", ctx.sessionId(), ctx.error());
                clients.remove(ctx);
            });
        });

        return javalin;
    }

    /**
     * Set the bubble to visualize.
     *
     * @param bubble EnhancedBubble (or VonBubble which extends it)
     */
    public void setBubble(EnhancedBubble bubble) {
        this.bubble = bubble;
        log.info("Bubble set: {}", bubble.id());

        // Start streaming if conditions met (thread-safe)
        startStreamingIfNeeded();
    }

    /**
     * Get the configured bubble.
     */
    public EnhancedBubble getBubble() {
        return bubble;
    }

    /**
     * Set the simulation bubble.
     * Also sets the bubble from the simulation.
     *
     * @param simulation SimulationBubble to run
     */
    public void setSimulation(SimulationBubble simulation) {
        this.simulation = simulation;
        this.bubble = simulation.getBubble();
        log.info("Simulation set: {} entities", bubble.entityCount());
    }

    /**
     * Get the simulation bubble.
     */
    public SimulationBubble getSimulation() {
        return simulation;
    }

    /**
     * Start the simulation if one is configured.
     */
    public void startSimulation() {
        if (simulation != null && !simulation.isRunning()) {
            simulation.start();
        }
    }

    /**
     * Stop the simulation if one is running.
     */
    public void stopSimulation() {
        if (simulation != null && simulation.isRunning()) {
            simulation.stop();
        }
    }

    /**
     * Start the server.
     */
    public void start() {
        EphemeralPortBinding.requireLoopbackPortFree(port);
        app.start(port);
        var actualPort = app.port();
        log.info("=".repeat(70));
        log.info("Entity Visualization Server started on http://localhost:{}", actualPort);
        log.info("Endpoints:");
        log.info("  - WebSocket: ws://localhost:{}/ws/entities", actualPort);
        log.info("  - Entities:  GET /api/entities");
        log.info("  - Health:    GET /api/health");
        log.info("  - Web UI:    http://localhost:{}/entity-viz.html", actualPort);
        log.info("=".repeat(70));
    }

    /**
     * Stop the server and cleanup resources.
     */
    public void stop() {
        log.info("Stopping Entity Visualization Server...");
        stopStreaming();
        if (simulation != null) {
            simulation.shutdown();
        }
        scheduler.shutdownNow();
        app.stop();
        clients.clear();
        log.info("Server stopped");
    }

    /**
     * Get the actual port the server is running on.
     */
    public int port() {
        return app.port();
    }

    /**
     * Get the Javalin app instance (for testing).
     */
    public Javalin app() {
        return app;
    }

    /**
     * Get connected client count.
     */
    public int clientCount() {
        return clients.size();
    }

    /**
     * Check if streaming is active.
     */
    public boolean isStreaming() {
        return streaming.get();
    }

    // ========== Streaming Methods ==========

    /**
     * Start streaming if conditions are met (clients connected and bubble available).
     * <p>
     * Luciferase-t0v1: Refactored from synchronized to StampedLock.writeLock()
     * for flexible concurrency control (modifies streaming state).
     */
    private void startStreamingIfNeeded() {
        long stamp = streamingLock.writeLock();
        try {
            if (!clients.isEmpty() && bubble != null && !streaming.get()) {
                startStreamingInternal();
            }
        } finally {
            streamingLock.unlockWrite(stamp);
        }
    }

    /**
     * Stop streaming if no clients are connected.
     * <p>
     * Luciferase-t0v1: Refactored from synchronized to StampedLock.writeLock()
     * for flexible concurrency control (modifies streaming state).
     */
    private void stopStreamingIfNoClients() {
        long stamp = streamingLock.writeLock();
        try {
            if (clients.isEmpty() && streaming.get()) {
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
                STREAM_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            );
            log.info("Entity streaming started ({}ms interval)", STREAM_INTERVAL_MS);
        }
    }

    private void stopStreamingInternal() {
        if (streaming.compareAndSet(true, false)) {
            if (streamTask != null) {
                streamTask.cancel(false);
                streamTask = null;
            }
            log.info("Entity streaming stopped");
        }
    }

    /**
     * Forcibly stop streaming (for shutdown).
     * <p>
     * Luciferase-t0v1: Refactored from synchronized to StampedLock.writeLock()
     * for flexible concurrency control (modifies streaming state).
     */
    private void stopStreaming() {
        long stamp = streamingLock.writeLock();
        try {
            stopStreamingInternal();
        } finally {
            streamingLock.unlockWrite(stamp);
        }
    }

    private void broadcastEntities() {
        if (bubble == null || clients.isEmpty()) {
            return;
        }

        var json = buildEntityJson();

        // Send to all connected clients
        var deadClients = new ArrayList<WsContext>();
        for (var client : clients) {
            try {
                if (client.session.isOpen()) {
                    client.send(json);
                } else {
                    deadClients.add(client);
                }
            } catch (Exception e) {
                log.trace("Failed to send to client {}: {}", client.sessionId(), e.getMessage());
                deadClients.add(client);
            }
        }

        // Cleanup dead clients
        clients.removeAll(deadClients);
    }

    private void sendEntities(WsContext ctx) {
        if (bubble == null) {
            return;
        }

        try {
            ctx.send(buildEntityJson());
        } catch (Exception e) {
            log.warn("Failed to send initial entities to {}: {}", ctx.sessionId(), e.getMessage());
        }
    }

    private String buildEntityJson() {
        var entities = getEntityDTOs();
        var sb = new StringBuilder();
        sb.append("{\"entities\":[");

        boolean first = true;
        for (var entity : entities) {
            if (!first) sb.append(",");
            first = false;
            sb.append("{\"id\":\"").append(entity.id()).append("\",");
            sb.append("\"x\":").append(entity.x()).append(",");
            sb.append("\"y\":").append(entity.y()).append(",");
            sb.append("\"z\":").append(entity.z()).append(",");
            sb.append("\"type\":\"").append(entity.type()).append("\"}");
        }

        sb.append("],\"timestamp\":").append(clock.currentTimeMillis()).append("}");
        return sb.toString();
    }

    private List<EntityDTO> getEntityDTOs() {
        if (bubble == null) {
            return List.of();
        }

        var records = bubble.getAllEntityRecords();
        var dtos = new ArrayList<EntityDTO>(records.size());

        for (var record : records) {
            var pos = record.position();
            String type = (record.content() instanceof com.hellblazer.luciferase.simulation.entity.EntityType entityType)
                ? entityType.name()
                : "DEFAULT";
            dtos.add(new EntityDTO(record.id(), pos.x, pos.y, pos.z, type));
        }

        return dtos;
    }

    // ========== DTO ==========

    public record EntityDTO(String id, float x, float y, float z, String type) {}

    // ========== Main ==========

    /** The seed named by the fourth argument, or null when there is none. */
    static Long seedArgument(String[] args) {
        return args.length > 3 ? Long.valueOf(args[3]) : null;
    }

    /**
     * The flocking behaviour of the demo: seeded when {@code seed} is given, so a run repeats; unseeded (the earlier
     * behaviour) when it is null.
     */
    @SuppressWarnings("deprecation")  // the unseeded constructor is the demo's default
    static FlockingBehavior flocking(Long seed) {
        return seed != null ? new FlockingBehavior(new Random(seed)) : new FlockingBehavior();
    }

    /**
     * Main entry point for standalone server with demo data.
     * <p>
     * Usage: java EntityVisualizationServer [port] [entityCount] [behavior] [seed]
     * <p>
     * behavior: "flock" (default), "random", or "predator-prey"
     * <p>
     * seed: a number that seeds the flocking behaviour's wander, so a run repeats (entity placement and the random
     * walk are always seeded with 42). Without it the flocking behaviour's wander is unseeded, as it always was.
     */
    public static void main(String[] args) {
        var port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        var entityCount = args.length > 1 ? Integer.parseInt(args[1]) : 100;
        var behaviorType = args.length > 2 ? args[2] : "flock";
        var flockingSeed = seedArgument(args);
        var server = new EntityVisualizationServer(port);

        // Use centralized world bounds configuration
        var worldBounds = WorldBounds.DEFAULT;
        var spawnMargin = 20f;
        var spawnRange = worldBounds.size() - (2 * spawnMargin);

        // Create demo bubble
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16);
        var random = new Random(42);

        // Create behavior based on type
        EntityBehavior behavior;
        if ("random".equalsIgnoreCase(behaviorType)) {
            // Random walk - all entities wander randomly
            for (int i = 0; i < entityCount; i++) {
                var position = new Point3f(
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange
                );
                bubble.addEntity("entity-" + i, position, null);
            }
            behavior = new RandomWalkBehavior(42);
            log.info("Using RandomWalkBehavior");

        } else if ("predator-prey".equalsIgnoreCase(behaviorType)) {
            // Predator-prey simulation
            int predatorCount = Math.max(1, entityCount / 10);  // 10% predators
            int preyCount = entityCount - predatorCount;

            // Add prey entities (blue)
            for (int i = 0; i < preyCount; i++) {
                var position = new Point3f(
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange
                );
                bubble.addEntity("prey-" + i, position, com.hellblazer.luciferase.simulation.entity.EntityType.PREY);
            }

            // Add predator entities (red) - distributed around the edges
            for (int i = 0; i < predatorCount; i++) {
                var position = new Point3f(
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange
                );
                bubble.addEntity("predator-" + i, position, com.hellblazer.luciferase.simulation.entity.EntityType.PREDATOR);
            }

            // Create composite behavior
            var composite = new com.hellblazer.luciferase.simulation.behavior.CompositeEntityBehavior(flocking(flockingSeed));
            composite.addBehavior(com.hellblazer.luciferase.simulation.entity.EntityType.PREY,
                                  new com.hellblazer.luciferase.simulation.behavior.PreyBehavior());
            composite.addBehavior(com.hellblazer.luciferase.simulation.entity.EntityType.PREDATOR,
                                  new com.hellblazer.luciferase.simulation.behavior.PackHuntingBehavior());

            behavior = composite;
            log.info("Using Pack Hunting Predator-Prey behavior ({} prey, {} predators)", preyCount, predatorCount);

        } else {
            // Default: flocking
            for (int i = 0; i < entityCount; i++) {
                var position = new Point3f(
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange,
                    worldBounds.min() + spawnMargin + random.nextFloat() * spawnRange
                );
                bubble.addEntity("entity-" + i, position, null);
            }
            behavior = flocking(flockingSeed);
            log.info("Using FlockingBehavior (separation/alignment/cohesion)");
        }

        var simulation = new SimulationBubble(bubble, behavior);

        server.setSimulation(simulation);
        server.start();
        server.startSimulation();

        log.info("Demo running with {} entities using {} behavior", entityCount, behaviorType);
        log.info("World bounds: {} to {}", worldBounds.min(), worldBounds.max());
        log.info("Open http://localhost:{}/entity-viz.html to view", port);
        log.info("Metrics: http://localhost:{}/api/metrics", port);

        // Add shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
    }
}
