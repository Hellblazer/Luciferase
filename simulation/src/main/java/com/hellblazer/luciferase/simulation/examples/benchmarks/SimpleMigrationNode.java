/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.examples.benchmarks;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.distributed.network.GrpcBubbleNetworkChannel;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.annotations.NonEvent;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Simplified benchmark node for migration throughput measurement.
 * Minimal dependencies, based on TwoNodeExample pattern.
 */
public class SimpleMigrationNode {

    private static final long TICK_INTERVAL_NS = 10_000_000; // 10ms = 100 TPS
    private static final Clock CLOCK = Clock.system();
    private static final Random RANDOM = new Random(42);
    private static final AtomicInteger migrationsOut = new AtomicInteger(0);
    private static final AtomicInteger migrationsIn = new AtomicInteger(0);

    private static String nodeName;
    private static UUID nodeId;
    private static UUID peerNodeId;
    private static EnhancedBubble bubble;
    private static GrpcBubbleNetworkChannel networkChannel;
    private static Half half;
    // Built at startup and not stepped: this node's tick moves its prey on the trajectories set at spawn
    // and measures the store and the network without the cost of deciding where to go. It is here for a variant of
    // the benchmark that includes that cost.
    private static PreyBehavior behavior;

    /**
     * One node's half of the world and the prey in it. The lower node holds x in [0, 50], the upper [50, 100]; a prey
     * crosses at 50, bounces off the far wall and comes back. An entity's id is a UUID, the one its departure event
     * carries, so it is the same entity on whichever node holds it.
     */
    static final class Half {
        private static final float DELTA_TIME = 0.01f;
        private static final float BOUNDARY_X = 50f;
        private static final float FROM_BOUNDARY = 5f;
        private static final float SPEED = 25f;

        private final EnhancedBubble bubble;
        private final UUID peerNodeId;
        private final Map<String, Vector3f> velocities = new ConcurrentHashMap<>();
        private final boolean lower;
        // Sent and not yet known to have arrived: where each one was, so that it can be put back
        private final Map<String, Point3f> inFlight = new ConcurrentHashMap<>();
        private final Queue<Outcome> outcomes = new ConcurrentLinkedQueue<>();

        Half(EnhancedBubble bubble, UUID peerNodeId, boolean lower) {
            this.bubble = bubble;
            this.peerNodeId = peerNodeId;
            this.lower = lower;
        }

        /** The ids of the entities held now, those being sent included. */
        Set<String> ids() {
            var ids = bubble.getAllEntityRecords().stream().map(record -> record.id()).collect(Collectors.toSet());
            ids.addAll(inFlight.keySet());
            return ids;
        }

        /** The positions of the entities held now. */
        List<Point3f> positions() {
            return bubble.getAllEntityRecords().stream().map(record -> record.position()).toList();
        }

        /** Where an entity of this node starts or arrives: just inside its own region. */
        private float insideX() {
            return lower ? BOUNDARY_X - FROM_BOUNDARY : BOUNDARY_X + FROM_BOUNDARY;
        }

        /** The x velocity that heads for this node's boundary. */
        private float towardBoundary() {
            return lower ? SPEED : -SPEED;
        }

        /** Put {@code count} prey just inside the boundary, heading for it, spread over a 10 by 10 face. */
        void spawn(int count) {
            for (int i = 0; i < count; i++) {
                var entityId = UUID.nameUUIDFromBytes(("entity-" + i).getBytes(StandardCharsets.UTF_8)).toString();
                var position = new Point3f(insideX(), (i / 10 % 10) * 10f + 5f, (i % 10) * 10f + 5f);
                velocities.put(entityId, new Vector3f(towardBoundary(), 0f, 0f));
                bubble.addEntity(entityId, position, EntityType.PREY);
            }
        }

        /** Take in an entity the other node sent: just inside this region, heading for the far wall. */
        void arrive(EntityDepartureEvent event) {
            var entityId = event.getEntityId().toString();
            var position = new Point3f(insideX(), RANDOM.nextFloat() * 100f, RANDOM.nextFloat() * 100f);
            velocities.put(entityId, new Vector3f(-towardBoundary(), 0f, 0f));
            bubble.addEntity(entityId, position, EntityType.PREY);
        }

        /**
         * Move every entity one tick and hand the ones that crossed the boundary to {@code send}. An entity being sent
         * is out of the world but still held here until the send is known to have succeeded; if it failed, the entity
         * goes back where it was and crosses again.
         *
         * @param send dispatches a departure to the other node; its result is true once the other node has taken it
         * @return the number of departures that have succeeded since the last call
         */
        int step(Function<EntityDepartureEvent, CompletableFuture<Boolean>> send) {
            var departed = settle();
            for (var entity : bubble.getAllEntityRecords()) {
                var entityId = entity.id();
                var position = entity.position();
                var velocity = velocities.getOrDefault(entityId, new Vector3f(0, 0, 0));

                // Update position
                var newPosition = new Point3f(
                    position.x + velocity.x * DELTA_TIME,
                    position.y + velocity.y * DELTA_TIME,
                    position.z + velocity.z * DELTA_TIME
                );

                // Bounce off outer walls (x=0 and x=100) to create oscillation
                if (newPosition.x < 0.0f || newPosition.x > 100.0f) {
                    velocity.x *= -1;  // Reverse direction
                    newPosition.x = Math.max(0.0f, Math.min(100.0f, newPosition.x));
                }

                // Clamp coordinates to positive values (Tetree requirement)
                newPosition.y = Math.max(0.0f, Math.min(100.0f, newPosition.y));
                newPosition.z = Math.max(0.0f, Math.min(100.0f, newPosition.z));

                if (lower ? newPosition.x > BOUNDARY_X : newPosition.x < BOUNDARY_X) {
                    var departureEvent = new EntityDepartureEvent(
                        UUID.fromString(entityId),
                        bubble.id(),
                        peerNodeId,
                        EntityMigrationState.MIGRATING_OUT,
                        CLOCK.nanoTime()
                    );
                    inFlight.put(entityId, position);
                    bubble.removeEntity(entityId);
                    send.apply(departureEvent)
                        .whenComplete((delivered, error) -> outcomes.add(
                        new Outcome(entityId, error == null && delivered)));
                } else {
                    bubble.updateEntityPosition(entityId, newPosition);
                }
            }
            return departed + settle();
        }

        /** Apply the outcomes of sends, on the caller's thread: they arrive on the channel's. */
        private int settle() {
            var delivered = 0;
            for (var outcome = outcomes.poll(); outcome != null; outcome = outcomes.poll()) {
                var position = inFlight.remove(outcome.entityId());
                if (position == null) {
                    continue;
                }
                if (outcome.delivered()) {
                    delivered++;
                } else {
                    bubble.addEntity(outcome.entityId(), position, EntityType.PREY);
                }
            }
            return delivered;
        }

        private record Outcome(String entityId, boolean delivered) {
        }
    }

    @Entity
    public static class SimulationEntity {
        private final String name;
        private int tickCount = 0;

        public SimulationEntity(String name) {
            this.name = name;
        }

        public void simulationTick() {
            // Update entities
            migrationsOut.addAndGet(half.step(event -> networkChannel.sendEntityDepartureConfirmed(peerNodeId, event)));

            tickCount++;

            // Emit migration count every 100 ticks
            if (tickCount % 100 == 0) {
                System.out.println("[" + name + "] MIGRATION_COUNT: " + migrationsOut.get());
                System.out.println("[" + name + "] ENTITY_COUNT: " + half.ids().size());
            }

            // Schedule next tick
            Kronos.sleep(TICK_INTERVAL_NS);
            this.simulationTick();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            System.err.println("Usage: SimpleMigrationNode <nodeName> <serverPort> <peerPort> <entityCount>");
            System.exit(1);
        }

        nodeName = args[0];
        var serverPort = Integer.parseInt(args[1]);
        var peerPort = Integer.parseInt(args[2]);
        var entityCount = Integer.parseInt(args[3]);

        // Initialize network
        nodeId = UUID.randomUUID();
        peerNodeId = UUID.randomUUID();
        // Explicit plaintext opt-in for benchmark harness (Luciferase-7wzml.200).
        networkChannel = new GrpcBubbleNetworkChannel(true);
        networkChannel.initialize(nodeId, "localhost:" + serverPort);
        networkChannel.registerNode(peerNodeId, "localhost:" + peerPort);

        // Create bubble
        byte spatialLevel = 10;
        long targetFrameMs = 10;
        bubble = new EnhancedBubble(nodeId, spatialLevel, targetFrameMs);
        behavior = new PreyBehavior();

        // The node on the lower port holds x in [0, 50], the other [50, 100]
        half = new Half(bubble, peerNodeId, serverPort < peerPort);

        // Set up network listener
        networkChannel.setEntityDepartureListener((sourceNodeId, event) -> {
            half.arrive(event);
            migrationsIn.incrementAndGet();
        });

        // Spawn entities with controlled oscillating trajectories for sustained migration
        half.spawn(entityCount);

        // Start simulation
        var controller = new RealTimeController(nodeName);
        var entity = new SimulationEntity(nodeName);

        Kairos.setController(controller);
        controller.start();

        System.out.println("[" + nodeName + "] READY");

        // Start ticking
        entity.simulationTick();

        // Run until killed
        Thread.currentThread().join();
    }
}
