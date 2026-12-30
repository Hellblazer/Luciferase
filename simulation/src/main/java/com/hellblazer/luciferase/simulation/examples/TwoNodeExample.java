/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.examples;

import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.distributed.network.BubbleNetworkChannel;
import com.hellblazer.luciferase.simulation.distributed.network.GrpcBubbleNetworkChannel;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import com.hellblazer.luciferase.simulation.tick.ControllerThreads;
import com.hellblazer.luciferase.simulation.tick.EventChain;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.annotations.NonEvent;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.time.Duration;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Two-node distributed volumetric animation example.
 *
 * <p>Demonstrates:
 * <ul>
 *   <li>2 separate JVM processes communicating via gRPC
 *   <li>Entity migration across network when crossing spatial boundary
 *   <li>Real-time simulation at 20 TPS (50ms ticks)
 *   <li>EnhancedBubble with GrpcBubbleNetworkChannel integration
 * </ul>
 *
 * <p>Usage:
 * <pre>
 *   java TwoNodeExample <nodeName> <serverPort> <peerPort>
 *
 *   Example (terminal 1):
 *   java TwoNodeExample Node1 9000 9001
 *
 *   Example (terminal 2):
 *   java TwoNodeExample Node2 9001 9000
 * </pre>
 *
 * <p>Node Configuration:
 * <ul>
 *   <li>Node1: Bounds (0-50, 0-50, 0-50), spawns 50 entities
 *   <li>Node2: Bounds (50-100, 0-50, 0-50), receives migrated entities
 * </ul>
 *
 * @author hal.hildebrand
 */
public class TwoNodeExample {

    private static final Logger log = LoggerFactory.getLogger(TwoNodeExample.class);

    private static final long TICK_INTERVAL_NS = 50_000_000; // 50ms = 20 TPS
    private static final Clock CLOCK = Clock.system();
    private static final int ENTITY_COUNT = 50;
    private static final Duration TICK_WAIT = Duration.ofSeconds(2); // shutdown, for the tick in flight
    private static final Random RANDOM = new Random(42);
    private static final CountDownLatch shutdownLatch = new CountDownLatch(1);

    /** How long the shutdown hook may take before the JVM is halted; -Dtwonode.shutdownGraceMs=N. */
    private static final long SHUTDOWN_GRACE_MS = Long.getLong("twonode.shutdownGraceMs", 10_000L);

    /**
     * How long a node started with peer port 0 waits for "PEER &lt;port&gt;" on stdin before it gives up and exits
     * with status 1: one minute, or -Dtwonode.peerPortTimeoutMs=N.
     */
    private static final long PEER_PORT_TIMEOUT_MS = Long.getLong("twonode.peerPortTimeoutMs", 60_000L);

    /** Exit when stdin reaches end of input; set with -Dtwonode.exitOnStdinEof=true (see startCommandReader). */
    private static final boolean EXIT_ON_STDIN_EOF = Boolean.getBoolean("twonode.exitOnStdinEof");

    /**
     * Control protocol on stdin, one command per line, used by a controlling process (TwoNodeExampleTest):
     * <ul>
     *   <li>{@code FREEZE}: stop migrating. The tick loop prints {@code FROZEN} and ends, so this node sends
     *       no more departures. Entities already sent may still be in flight to the peer.
     *   <li>{@code REPORT}: print {@code FINAL_COUNT: n SENT: s RECEIVED: r}, where n is the entities in this
     *       node's bubble, s the departures this node dispatched and r the arrivals it has added to its bubble.
     * </ul>
     * Departures are an async RPC that returns once dispatched, and the peer adds the entity later on its own
     * executor, so FROZEN alone does not mean the population has settled. After freezing both nodes, the
     * population is settled when this node's SENT equals the peer's RECEIVED and the peer's SENT equals this
     * node's RECEIVED; only then do the two counts sum to the spawned total. A SENT larger than the peer's
     * RECEIVED that never closes is a lost entity; a smaller one is a duplicate. The counters are also why
     * the two nodes' independently timed ENTITY_COUNT lines cannot be summed: entities cross x=50 several
     * times a second.
     */
    private static volatile boolean frozen = false;

    /** The one reader of stdin: the peer's port, if it was asked for, and then the control lines. */
    private static final BufferedReader STDIN = new BufferedReader(new InputStreamReader(System.in));

    /** Departures dispatched to the peer (bumped when the send call accepts the event). */
    private static final AtomicInteger sent = new AtomicInteger();

    /** Arrivals from the peer, bumped after the entity is in this node's bubble. */
    private static final AtomicInteger received = new AtomicInteger();

    public static void main(String[] args) {
        if (args.length != 3) {
            System.err.println("Usage: TwoNodeExample <nodeName> <serverPort> <peerPort>");
            System.err.println("  nodeName: Node1 or Node2");
            System.err.println("  serverPort: gRPC port for this node");
            System.err.println("  peerPort: gRPC port for peer node; 0 to read \"PEER <port>\" from stdin once this");
            System.err.println("            node has printed \"LISTENING <port>\"; the node exits with status 1");
            System.err.println("            if none arrives within a minute");
            System.exit(1);
        }

        var nodeName = args[0];
        var serverPort = Integer.parseInt(args[1]);
        var peerPortArg = Integer.parseInt(args[2]);

        log.info("[{}] Starting TwoNodeExample", nodeName);
        log.info("[{}] Server port: {}, Peer port: {}", nodeName, serverPort, peerPortArg);

        try {
            // Phase 1: Initialize network channel
            var nodeId = UUID.randomUUID();
            var peerNodeId = UUID.randomUUID();
            // Explicit plaintext opt-in for demo (Luciferase-7wzml.200; mTLS: Luciferase-l9dny).
            var networkChannel = new GrpcBubbleNetworkChannel(true);
            networkChannel.initialize(nodeId, "localhost:" + serverPort);
            var peerPort = peerPortArg == 0 ? askForPeerPort(nodeName, networkChannel.getLocalAddress())
                                            : peerPortArg;
            networkChannel.registerNode(peerNodeId, "localhost:" + peerPort);

            log.info("[{}] Network channel initialized", nodeName);

            // Phase 2: Create bubble with appropriate bounds
            var bubble = createBubble(nodeName, nodeId);
            log.info("[{}] Bubble created with bounds: {}", nodeName, describeBounds(nodeName));

            // Phase 3: Initialize shared state
            var behavior = new PreyBehavior();
            var velocities = new ConcurrentHashMap<String, Vector3f>();

            // Phase 4: Set up network event listeners
            setupNetworkListeners(nodeName, networkChannel, bubble, peerNodeId, velocities, behavior);

            // Phase 5: Wait for peer to be ready
            waitForPeer(nodeName, networkChannel, peerNodeId);

            // Emit READY marker for test
            System.out.println("[" + nodeName + "] READY");
            log.info("[{}] Node ready", nodeName);

            // Phase 6: Start simulation
            var controller = new RealTimeController(nodeName);

            // Spawn entities (Node1 only)
            if (nodeName.equals("Node1")) {
                spawnEntities(bubble, velocities, behavior);
                System.out.println("[" + nodeName + "] ENTITIES_SPAWNED");
                log.info("[{}] Spawned {} entities", nodeName, ENTITY_COUNT);
            }

            // Start simulation entity
            var entity = new SimulationEntity(
                nodeName,
                bubble,
                velocities,
                behavior,
                networkChannel,
                peerNodeId
            );

            startCommandReader(nodeName, bubble);

            Kairos.setController(controller);
            var controllerThreads = ControllerThreads.of(controller);
            controller.start();
            var ticks = new EventChain(controller::getTotalEvents, controllerThreads::isCurrent, CLOCK);
            entity.simulationTick(ticks);

            log.info("[{}] Simulation running at 20 TPS", nodeName);

            // Set up shutdown hook. A hook that hangs (controller.stop() or the channel close) would
            // keep the JVM alive after SIGTERM or a closed stdin, so a watchdog halts the JVM when the
            // hook has not finished within the grace period (see runShutdown).
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                log.info("[{}] Shutdown signal received", nodeName);
                runShutdown(nodeName, () -> shutDownNode(nodeName, ticks, controller, networkChannel),
                            SHUTDOWN_GRACE_MS, () -> Runtime.getRuntime().halt(1));
                shutdownLatch.countDown();
            }));

            // Wait for shutdown
            shutdownLatch.await();
            log.info("[{}] Exiting", nodeName);

        } catch (Exception e) {
            log.error("[{}] ERROR: {}", nodeName, e.getMessage(), e);
            System.exit(1);
        }
    }

    /** Report the bound port, then take the peer's from stdin. */
    private static int askForPeerPort(String nodeName, String boundAddress) throws IOException {
        System.out.println("[" + nodeName + "] LISTENING " + boundAddress.substring(boundAddress.indexOf(':') + 1));
        var line = lineWithin(nodeName, PEER_PORT_TIMEOUT_MS);
        if (line == null || !line.startsWith("PEER ")) {
            throw new IOException("Expected PEER <port> on stdin, got: " + line);
        }
        return Integer.parseInt(line.substring("PEER ".length()).trim());
    }

    /**
     * The next line of stdin, null at end of input. A read of stdin cannot be interrupted, so it runs on a daemon
     * thread that is left behind when the time is up.
     */
    private static String lineWithin(String nodeName, long timeoutMs) throws IOException {
        var read = new CompletableFuture<String>();
        var reader = new Thread(() -> {
            try {
                read.complete(STDIN.readLine());
            } catch (IOException e) {
                read.completeExceptionally(e);
            }
        }, "peer-port-reader-" + nodeName);
        reader.setDaemon(true);
        reader.start();
        try {
            return read.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IOException("No PEER <port> on stdin within " + timeoutMs + " ms");
        } catch (ExecutionException e) {
            throw new IOException("Reading stdin failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for PEER <port>", e);
        }
    }

    /**
     * Stop the node's ticks, then the controller and the network channel. The controller is stopped only once no tick is
     * queued on it or being evaluated: its {@code stop()} does not wait for the running tick, and drops a queued one,
     * after which the ticks never read ended ({@link EventChain}). A tick still running after two seconds leaves it
     * running: the JVM is on its way out.
     */
    static void shutDownNode(String nodeName, EventChain ticks, RealTimeController controller, Object networkChannel) {
        ticks.stop();
        if (ticks.awaitEnd(TICK_WAIT)) {
            controller.stop();
        }
        try {
            if (networkChannel instanceof AutoCloseable closeable) {
                closeable.close();
            }
        } catch (Exception e) {
            log.error("[{}] Error during shutdown", nodeName, e);
        }
    }

    /**
     * Run {@code shutdown} with a watchdog behind it: when it has not returned after {@code graceMs}, call
     * {@code onTimeout} (the hook passes {@code Runtime.halt}, which does not wait for anything). A shutdown
     * that returns in time releases the watchdog without calling it. The watchdog is a daemon thread, so it
     * never keeps the JVM alive itself.
     */
    static void runShutdown(String nodeName, Runnable shutdown, long graceMs, Runnable onTimeout) {
        var done = new CountDownLatch(1);
        var watchdog = new Thread(() -> {
            try {
                if (!done.await(graceMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    log.error("[{}] Shutdown did not finish within {} ms, halting", nodeName, graceMs);
                    onTimeout.run();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "shutdown-watchdog-" + nodeName);
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            shutdown.run();
        } finally {
            done.countDown();
        }
    }

    /**
     * Read control lines from stdin (FREEZE and REPORT, see {@link #frozen}). Stdin is a pipe when a
     * controlling process spawns the node. End of input ends the reader and, when the node was started with
     * {@code -Dtwonode.exitOnStdinEof=true} (TwoNodeExampleTest does), shuts the node down, so that a
     * controlling process that dies leaves no orphan. It is off by default: a node run in the background
     * or under a service manager has an empty stdin and must keep running.
     */
    private static void startCommandReader(String nodeName, EnhancedBubble bubble) {
        var reader = new Thread(() -> {
            try (var in = STDIN) {
                String line;
                while ((line = in.readLine()) != null) {
                    switch (line.trim()) {
                        case "FREEZE" -> frozen = true;
                        case "REPORT" -> {
                            // RECEIVED first: an arrival is added to the bubble before it is counted, so
                            // the count read next includes every arrival this RECEIVED claims.
                            var receivedNow = received.get();
                            var count = bubble.getAllEntityRecords().size();
                            System.out.println("[" + nodeName + "] FINAL_COUNT: " + count
                                               + " SENT: " + sent.get() + " RECEIVED: " + receivedNow);
                        }
                        default -> log.debug("[{}] Ignoring command line: {}", nodeName, line);
                    }
                }
            } catch (IOException e) {
                log.warn("[{}] Command reader stopped: {}", nodeName, e.getMessage());
            }
            // End of input: the controlling process closed its end of the pipe or died. Without this exit the
            // node would run forever, since main waits on a latch only the shutdown hook counts down.
            if (EXIT_ON_STDIN_EOF) {
                log.info("[{}] Stdin closed, shutting down", nodeName);
                System.exit(0);
            }
        }, "command-reader-" + nodeName);
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * Create bubble with bounds appropriate for this node.
     */
    private static EnhancedBubble createBubble(String nodeName, UUID nodeId) {
        byte spatialLevel = 10;
        long targetFrameMs = 50;

        return new EnhancedBubble(nodeId, spatialLevel, targetFrameMs);
    }

    /**
     * Describe bounds for this node (for logging).
     */
    private static String describeBounds(String nodeName) {
        if (nodeName.equals("Node1")) {
            return "(0-50, 0-50, 0-50)";
        } else {
            return "(50-100, 0-50, 0-50)";
        }
    }

    /**
     * Set up network event listeners for entity migration.
     */
    private static void setupNetworkListeners(
        String nodeName,
        BubbleNetworkChannel networkChannel,
        EnhancedBubble bubble,
        UUID peerNodeId,
        ConcurrentHashMap<String, Vector3f> velocities,
        PreyBehavior behavior
    ) {
        // Listen for incoming entity departures (arrivals from peer)
        networkChannel.setEntityDepartureListener((sourceNodeId, event) -> {
            log.info("[{}] Received EntityDepartureEvent: entity={}", nodeName, event.getEntityId());
            System.out.println("[" + nodeName + "] ENTITY_ARRIVED");

            // Use UUID string directly to avoid hash collision (birthday paradox: 50 entities
            // in a mod-1000 space gives ~70% collision probability, causing entity loss).
            var entityIdStr = event.getEntityId().toString();

            // Generate new position in receiving node's bounds
            // Node2 bounds: (50-100, 0-50, 0-50), Node1 bounds: (0-50, 0-50, 0-50)
            float minX = nodeName.equals("Node2") ? 50f : 0f;
            float maxX = nodeName.equals("Node2") ? 100f : 50f;
            var position = randomPosition(minX, maxX);
            var velocity = randomVelocity(behavior.getMaxSpeed());

            // Add entity to bubble
            bubble.addEntity(entityIdStr, position, EntityType.PREY);
            velocities.put(entityIdStr, velocity);
            received.incrementAndGet();

            log.info("[{}] Entity {} arrived and added to bubble at position ({}, {}, {})",
                nodeName, entityIdStr, position.x, position.y, position.z);
        });
    }

    /**
     * Wait for peer node to be reachable.
     */
    private static void waitForPeer(
        String nodeName,
        BubbleNetworkChannel networkChannel,
        UUID peerNodeId
    ) throws InterruptedException {
        log.info("[{}] Waiting for peer to be reachable...", nodeName);

        for (int attempts = 0; attempts < 30; attempts++) {
            if (networkChannel.isNodeReachable(peerNodeId)) {
                log.info("[{}] Peer is reachable", nodeName);
                return;
            }
            Thread.sleep(500);
        }

        log.warn("[{}] Peer not reachable after 15 seconds, continuing anyway", nodeName);
    }

    /**
     * Spawn entities in Node1 bubble.
     */
    private static void spawnEntities(
        EnhancedBubble bubble,
        ConcurrentHashMap<String, Vector3f> velocities,
        PreyBehavior behavior
    ) {
        // Spawn entities in Node1 bounds (0-50)
        for (int i = 0; i < ENTITY_COUNT; i++) {
            var entityId = "entity-" + i;
            var position = randomPosition(0, 50);
            var velocity = randomVelocity(behavior.getMaxSpeed());

            bubble.addEntity(entityId, position, EntityType.PREY);
            velocities.put(entityId, velocity);
        }
    }

    /**
     * PrimeMover simulation entity.
     */
    @Entity
    public static class SimulationEntity {
        private static final float DELTA_TIME = TICK_INTERVAL_NS / 1_000_000_000.0f;
        private static final float BOUNDARY_X = 50.0f; // Migration boundary

        private final String nodeName;
        private final EnhancedBubble bubble;
        private final ConcurrentHashMap<String, Vector3f> velocities;
        private final PreyBehavior behavior;
        private final BubbleNetworkChannel networkChannel;
        private final UUID peerNodeId;

        private int currentTick = 0;

        public SimulationEntity(
            String nodeName,
            EnhancedBubble bubble,
            ConcurrentHashMap<String, Vector3f> velocities,
            PreyBehavior behavior,
            BubbleNetworkChannel networkChannel,
            UUID peerNodeId
        ) {
            this.nodeName = nodeName;
            this.bubble = bubble;
            this.velocities = velocities;
            this.behavior = behavior;
            this.networkChannel = networkChannel;
            this.peerNodeId = peerNodeId;
        }

        @NonEvent
        public int getCurrentTick() {
            return currentTick;
        }

        /**
         * Execute one simulation tick and schedule the next.
         *
         * @param ticks the chain the tick belongs to; a stopped one ends
         */
        public void simulationTick(EventChain ticks) {
            if (!ticks.enter()) {
                return;
            }
            if (frozen) {
                System.out.println("[" + nodeName + "] FROZEN");
                ticks.end();
                return;
            }
            try {
                tick();
            } catch (RuntimeException | Error e) {
                ticks.fail();
                throw e;
            }
            if (ticks.isStopped()) {
                ticks.end();
                return;
            }

            // Schedule next tick
            Kronos.sleep(TICK_INTERVAL_NS);
            this.simulationTick(ticks);
        }

        @NonEvent
        private void tick() {

            // Update all entities
            behavior.swapVelocityBuffers();

            var entities = bubble.getAllEntityRecords();
            for (var entity : entities) {
                var entityId = entity.id();
                var position = entity.position();
                var velocity = velocities.getOrDefault(entityId, new Vector3f(0, 0, 0));

                // Compute new velocity
                var newVelocity = behavior.computeVelocity(
                    entityId, position, velocity, bubble, DELTA_TIME
                );

                // Update position
                var newPosition = new Point3f(
                    position.x + newVelocity.x * DELTA_TIME,
                    position.y + newVelocity.y * DELTA_TIME,
                    position.z + newVelocity.z * DELTA_TIME
                );

                // Clamp to world bounds (0-100)
                newPosition.x = Math.max(0, Math.min(100, newPosition.x));
                newPosition.y = Math.max(0, Math.min(100, newPosition.y));
                newPosition.z = Math.max(0, Math.min(100, newPosition.z));

                // Check for boundary crossing
                if (shouldMigrate(position, newPosition)) {
                    migrateEntity(entityId, newPosition);
                } else {
                    bubble.updateEntityPosition(entityId, newPosition, newVelocity);
                    velocities.put(entityId, newVelocity);
                }
            }

            // Log entity count every 10 ticks (500ms) for test visibility
            if (currentTick % 10 == 0) {
                var count = bubble.getAllEntityRecords().size();
                System.out.println("[" + nodeName + "] ENTITY_COUNT: " + count);
            }

            currentTick++;
        }

        /**
         * Determine if entity should migrate to peer node.
         */
        private boolean shouldMigrate(Point3f oldPos, Point3f newPos) {
            // Node1 → Node2: entity crosses x=50 going right
            if (nodeName.equals("Node1") && oldPos.x < BOUNDARY_X && newPos.x >= BOUNDARY_X) {
                return true;
            }

            // Node2 → Node1: entity crosses x=50 going left
            if (nodeName.equals("Node2") && oldPos.x >= BOUNDARY_X && newPos.x < BOUNDARY_X) {
                return true;
            }

            return false;
        }

        /**
         * Migrate entity to peer node.
         */
        private void migrateEntity(String entityId, Point3f position) {
            log.info("[{}] Migrating entity {} to peer at position ({}, {}, {})",
                nodeName, entityId, position.x, position.y, position.z);

            // Create departure event
            var event = new com.hellblazer.luciferase.simulation.events.EntityDepartureEvent(
                UUID.fromString(padToUUID(entityId)),
                bubble.id(),
                peerNodeId,
                com.hellblazer.luciferase.simulation.causality.EntityMigrationState.MIGRATING_OUT,
                CLOCK.nanoTime()
            );

            // Send via network
            var success = networkChannel.sendEntityDeparture(peerNodeId, event);
            if (success) {
                sent.incrementAndGet();
                // Remove from local bubble
                bubble.removeEntity(entityId);
                velocities.remove(entityId);
                log.debug("[{}] Entity {} migrated successfully", nodeName, entityId);
            } else {
                log.warn("[{}] Failed to migrate entity {}", nodeName, entityId);
            }
        }
    }

    /**
     * Generate random position within bounds.
     */
    private static Point3f randomPosition(float min, float max) {
        var range = max - min;
        return new Point3f(
            min + RANDOM.nextFloat() * range,
            min + RANDOM.nextFloat() * range,
            min + RANDOM.nextFloat() * range
        );
    }

    /**
     * Generate random velocity.
     */
    private static Vector3f randomVelocity(float maxSpeed) {
        var speed = RANDOM.nextFloat() * maxSpeed;
        var theta = RANDOM.nextFloat() * (float) (2 * Math.PI);
        var phi = RANDOM.nextFloat() * (float) Math.PI;

        return new Vector3f(
            speed * (float) (Math.sin(phi) * Math.cos(theta)),
            speed * (float) (Math.sin(phi) * Math.sin(theta)),
            speed * (float) Math.cos(phi)
        );
    }

    /**
     * Convert string ID to UUID format.
     */
    private static String padToUUID(String id) {
        var hash = String.format("%032x", id.hashCode() & 0xFFFFFFFFL);
        return hash.substring(0, 8) + "-" + hash.substring(8, 12) + "-" +
               hash.substring(12, 16) + "-" + hash.substring(16, 20) + "-" + hash.substring(20, 32);
    }
}
