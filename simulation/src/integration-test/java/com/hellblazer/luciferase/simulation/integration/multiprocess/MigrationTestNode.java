/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.integration.multiprocess;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.distributed.network.GrpcBubbleNetworkChannel;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import com.hellblazer.luciferase.simulation.examples.benchmarks.Departures;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Node process for multi-process integration tests.
 *
 * <p>Each node runs a simple entity manager with real gRPC networking.
 * Entities migrate between nodes as they cross spatial boundaries. A node holds an entity it has sent until the peer
 * says it took it, and sends it again if the send fails ({@link Departures}), so a dead peer costs no entity.
 *
 * <p>The log lines the tests count ({@code ENTITY_MIGRATED:}, {@code ENTITY_ARRIVED}, {@code ENTITY_COUNT:}) are all
 * printed by the tick thread, so every count agrees with the lines above it.
 *
 * <p>Usage:
 * <pre>
 * java MigrationTestNode <nodeName> <serverPort> <peerPort> <entityCount>
 * </pre>
 *
 * @author hal.hildebrand
 */
public class MigrationTestNode {

    private static final CountDownLatch shutdownLatch = new CountDownLatch(1);
    private static final ConcurrentHashMap<String, Vector3f> velocities = new ConcurrentHashMap<>();
    private static final Queue<Arrival> arrivals = new ConcurrentLinkedQueue<>();
    private static final Set<String> failing = ConcurrentHashMap.newKeySet();
    // Touched by main until the tick thread starts, then by the tick thread
    private static EnhancedBubble bubble;
    private static Departures departures;
    private static final AtomicLong lamportClock = new AtomicLong(0);

    // Spatial bounds for this node (set during initialization)
    private static float minX;
    private static float maxX;

    // Network and peer tracking
    private static GrpcBubbleNetworkChannel networkChannel;
    private static UUID nodeId;
    private static UUID peerNodeId;
    private static String nodeName;

    public static void main(String[] args) {
        if (args.length != 4) {
            System.err.println("Usage: MigrationTestNode <nodeName> <serverPort> <peerPort> <entityCount>");
            System.exit(1);
        }

        nodeName = args[0];
        var serverPort = Integer.parseInt(args[1]);
        var peerPort = Integer.parseInt(args[2]);
        var entityCount = Integer.parseInt(args[3]);

        nodeId = UUID.randomUUID();

        // Define spatial bounds based on port (lower port = left half, higher port = right half)
        if (serverPort < peerPort) {
            minX = 0f;
            maxX = 50f;
            System.out.println("[" + nodeName + "] Spatial bounds: X ∈ [0, 50]");
        } else {
            minX = 50f;
            maxX = 100f;
            System.out.println("[" + nodeName + "] Spatial bounds: X ∈ [50, 100]");
        }

        System.out.println("[" + nodeName + "] Starting node " + nodeId);
        System.out.println("[" + nodeName + "]   Server port: " + serverPort);
        System.out.println("[" + nodeName + "]   Peer port: " + peerPort);
        System.out.println("[" + nodeName + "]   Entity count: " + entityCount);

        try {
            // Create network channel — plaintext opt-in required (Luciferase-7wzml.200 I1).
            // This test node runs without TLS; full mTLS is tracked in Luciferase-l9dny.
            networkChannel = new GrpcBubbleNetworkChannel(true);
            networkChannel.initialize(nodeId, "localhost:" + serverPort);
            System.out.println("[" + nodeName + "] gRPC server initialized");

            // Register peer node
            peerNodeId = UUID.randomUUID(); // In real setup, peer ID would be known
            networkChannel.registerNode(peerNodeId, "localhost:" + peerPort);
            System.out.println("[" + nodeName + "] Registered peer node at localhost:" + peerPort);

            bubble = new EnhancedBubble(nodeId, (byte) 10, 10);
            departures = new Departures(bubble);

            // Set up entity departure listener: the tick thread takes the entity in
            networkChannel.setEntityDepartureListener(
                (sourceNodeId, event) -> arrivals.add(new Arrival(sourceNodeId, event)));

            // Spawn initial entities if requested
            if (entityCount > 0) {
                spawnEntities(nodeName, entityCount);
                System.out.println("[" + nodeName + "] ENTITIES_SPAWNED: " + entityCount);
            }

            // Signal ready
            System.out.println("[" + nodeName + "] READY");

            // Start simple simulation loop
            var executor = Executors.newSingleThreadScheduledExecutor();
            executor.scheduleAtFixedRate(() -> {
                try {
                    // Increment lamport clock
                    var clock = lamportClock.incrementAndGet();

                    takeArrivals();
                    reportMigrated();

                    // Update all entities and check for boundary crossing
                    for (var entity : bubble.getAllEntityRecords()) {
                        var entityId = entity.id();
                        var position = entity.position();
                        var next = move(position, velocities.get(entityId), 0.01f);
                        if (next.x < minX || next.x > maxX) {
                            migrate(entityId, position, clock);
                        } else {
                            bubble.updateEntityPosition(entityId, next);
                        }
                    }
                    reportMigrated();

                    // Periodically report entity count and lamport clock
                    if (clock % 100 == 0) { // Every 100 ticks = 1 second
                        System.out.println("[" + nodeName + "] ENTITY_COUNT: " + departures.ids().size());
                        System.out.println("[" + nodeName + "] LAMPORT_CLOCK: " + clock);
                    }
                } catch (Exception e) {
                    System.err.println("[" + nodeName + "] Update error: " + e.getMessage());
                }
            }, 10, 10, TimeUnit.MILLISECONDS); // 100 Hz

            System.out.println("[" + nodeName + "] Simulation loop started");

            // Set up shutdown hook
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("[" + nodeName + "] Shutdown signal received");
                executor.shutdown();
                try {
                    networkChannel.close();
                } catch (Exception e) {
                    System.err.println("[" + nodeName + "] Error during shutdown: " + e.getMessage());
                }
                shutdownLatch.countDown();
            }));

            // Wait for shutdown (max 60 seconds for test)
            System.out.println("[" + nodeName + "] Running... (waiting for shutdown signal)");
            shutdownLatch.await(60, TimeUnit.SECONDS);

            System.out.println("[" + nodeName + "] Final ENTITY_COUNT: " + departures.ids().size());
            System.out.println("[" + nodeName + "] Exiting");
            System.exit(0);

        } catch (Exception e) {
            System.err.println("[" + nodeName + "] ERROR: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    /** Take in the entities that have arrived: in the middle of this node's territory, moving away from the boundary. */
    private static void takeArrivals() {
        var random = new Random();
        for (var arrival = arrivals.poll(); arrival != null; arrival = arrivals.poll()) {
            var event = arrival.event();
            lamportClock.updateAndGet(current -> Math.max(current, event.getLamportClock()) + 1);

            var entityId = event.getEntityId().toString();
            // Away from the boundary, to prevent ping-pong: node 1 holds [0, 50], node 2 [50, 100]
            var xVelocity = (minX == 0f) ? -0.5f : 0.5f;
            velocities.put(entityId, new Vector3f(xVelocity,
                                                  (random.nextFloat() - 0.5f) * 0.2f,
                                                  (random.nextFloat() - 0.5f) * 0.2f));
            bubble.addEntity(entityId, new Point3f((minX + maxX) / 2f, 50f, 50f), EntityType.PREY);

            System.out.println("[" + nodeName + "] ENTITY_ARRIVED from " + arrival.source());
            System.out.println("[" + nodeName + "]   Entity: " + entityId);
            System.out.println("[" + nodeName + "]   Lamport: " + event.getLamportClock());
            System.out.println("[" + nodeName + "] ENTITY_COUNT: " + departures.ids().size());
        }
    }

    /** Send an entity that crossed the boundary, holding it until the peer says it took it. */
    private static void migrate(String entityId, Point3f position, long clock) {
        var event = new EntityDepartureEvent(UUID.fromString(entityId), nodeId, peerNodeId,
                                             EntityMigrationState.MIGRATING_OUT, clock);
        var sent = networkChannel.sendEntityDepartureConfirmed(peerNodeId, event)
                                 .whenComplete((taken, error) -> {
                                     if (error == null && taken) {
                                         failing.remove(entityId);
                                     } else if (failing.add(entityId)) {
                                         // Once per entity: it is sent again every tick until the peer takes it
                                         System.out.println("[" + nodeName + "] MIGRATION_FAILED: " + entityId);
                                     }
                                 });
        departures.depart(entityId, position, sent);
    }

    /** Apply the finished sends and report the entities the peer took. */
    private static void reportMigrated() {
        var before = departures.ids();
        if (departures.settle() == 0) {
            return;
        }
        var held = departures.ids();
        for (var entityId : before) {
            if (!held.contains(entityId)) {
                velocities.remove(entityId);
                System.out.println("[" + nodeName + "] ENTITY_MIGRATED: " + entityId);
            }
        }
    }

    /** Where an entity is after {@code dt}. Y and Z wrap around: they are not migration boundaries. */
    private static Point3f move(Point3f position, Vector3f velocity, float dt) {
        var y = position.y + velocity.y * dt;
        var z = position.z + velocity.z * dt;
        return new Point3f(position.x + velocity.x * dt, y < 0f ? 100f : y > 100f ? 0f : y,
                           z < 0f ? 100f : z > 100f ? 0f : z);
    }

    /**
     * Spawn initial entities within this node's spatial bounds.
     */
    private static void spawnEntities(String nodeName, int count) {
        var random = new Random(42); // Fixed seed for reproducibility

        for (int i = 0; i < count; i++) {
            var entityId = UUID.randomUUID().toString();

            // Random position within this node's spatial bounds
            var x = minX + random.nextFloat() * (maxX - minX);  // Within [minX, maxX]
            var y = random.nextFloat() * 100f;
            var z = random.nextFloat() * 100f;
            var position = new Point3f(x, y, z);

            // Random velocity (bias towards boundary to encourage migration)
            var vx = (random.nextFloat() - 0.5f) * 2f; // -1 to 1
            var vy = (random.nextFloat() - 0.5f) * 2f;
            var vz = (random.nextFloat() - 0.5f) * 2f;

            velocities.put(entityId, new Vector3f(vx, vy, vz));
            bubble.addEntity(entityId, position, EntityType.PREY);
        }

        System.out.println("[" + nodeName + "] Spawned " + count + " entities in bounds [" + minX + ", " + maxX + "]");
    }

    private record Arrival(UUID source, EntityDepartureEvent event) {
    }
}
