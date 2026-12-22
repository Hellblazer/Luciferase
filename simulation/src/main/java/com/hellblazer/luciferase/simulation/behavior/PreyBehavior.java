/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prey behavior: boids-style schooling with flight from predators (Luciferase-rfxk9).
 * <p>
 * Every tick a prey adds up a wanted heading from what it senses, and {@link Steering} bends its velocity toward it:
 * no faster than {@link #TURN_RATE} and no faster a change of speed than its thrust, so a heading never snaps.
 * <ul>
 *   <li><b>Separation</b> from prey closer than {@link #getSeparationRadius()}, stronger the closer.</li>
 *   <li><b>Alignment</b> with the headings and speed of prey within three quarters of the area of interest.</li>
 *   <li><b>Cohesion</b> toward the centre of the prey it senses, stronger the further off the centre is.</li>
 *   <li><b>Flight</b> from predators within the detection radius. It outweighs the school.</li>
 *   <li><b>Startle burst</b>: a predator closer than {@link #getStartleRadius()} sets off a sprint of
 *       {@link #BURST_TICKS} ticks, after which the prey tires for {@link #BURST_RECOVERY_TICKS} ticks and flees at
 *       a sustained speed between cruise and sprint. The burst is the only thing a prey remembers
 *       ({@link BehaviourMemory}).</li>
 *   <li><b>Walls</b> turn it away before it reaches them.</li>
 * </ul>
 * Each neighbour's weight falls smoothly to nothing at its rule's radius, so a neighbour that enters or leaves a
 * radius does not jolt the heading.
 *
 * @author hal.hildebrand
 */
public class PreyBehavior implements EntityBehavior {

    // Default parameters
    private static final float DEFAULT_AOI_RADIUS = 35.0f;
    private static final float DEFAULT_MAX_SPEED = 16.0f;      // Cruising
    private static final float DEFAULT_PANIC_SPEED = 30.0f;    // Startle burst
    private static final float DEFAULT_MAX_FORCE = 0.6f;

    /** The tick the maximum force is given for: a force of 0.6 is a change of 0.6 units per second every 50 ms. */
    static final float NOMINAL_TICK = 0.05f;

    /** The fastest a prey turns, in radians per second. */
    public static final float TURN_RATE = 4.0f;

    /** Thrust of a startle burst, as a multiple of the cruising thrust. */
    public static final float BURST_THRUST = 4.0f;

    /** Ticks a startle burst lasts. */
    public static final int BURST_TICKS = 20;

    /** Ticks after a burst before a prey can burst again. */
    public static final int BURST_RECOVERY_TICKS = 100;

    /** Separation radius for prey flocking (fraction of AOI). */
    private static final float SEPARATION_RADIUS_FACTOR = 0.32f;

    /** Alignment radius (fraction of AOI). */
    private static final float ALIGNMENT_RADIUS_FACTOR = 0.75f;

    /**
     * Predator detection radius (fraction of AOI).
     * Prey flee from predators within this range.
     */
    private static final float PREDATOR_DETECTION_FACTOR = 1.2f;

    /** A predator closer than this (fraction of AOI) sets off a startle burst. */
    private static final float STARTLE_RADIUS_FACTOR = 0.4f;

    /** How far up from cruise to sprint a prey flees once its burst is spent. */
    private static final float SUSTAINED_FLEE_FRACTION = 0.2f;

    /** The slowest a prey swims, as a fraction of its cruising speed. */
    private static final float MIN_SPEED_FRACTION = 0.4f;

    /** Ticks over which a prey's idle meander changes. */
    private static final int DRIFT_PERIOD_TICKS = 40;

    /** Seconds ahead a predator is looked for when fleeing from it. */
    private static final float PREDATOR_LEAD_SECONDS = 0.3f;

    /** Distance from a wall at which a prey starts to turn away. */
    private static final float WALL_MARGIN = 60.0f;

    // Weights of the wanted heading that the constructor does not set
    private static final float HEADING_WEIGHT = 1.0f;
    private static final float DRIFT_WEIGHT = 0.35f;
    private static final float ALIGNMENT_GAIN = 1.5f;
    private static final float COHESION_GAIN = 1.2f;

    // Behavior weights
    private final float separationWeight;
    private final float alignmentWeight;
    private final float cohesionWeight;
    private final float fleeWeight;

    private final float aoiRadius;
    private final float maxSpeed;
    private final float panicSpeed;
    private final float maxForce;
    private final float separationRadius;
    private final float alignmentRadius;
    private final float predatorDetectionRadius;
    private final float startleRadius;
    private final WorldBounds worldBounds;
    private final Random random;

    // Double-buffered velocity cache for alignment. Both maps live behind a single volatile
    // reference so the tick-boundary swap is one atomic write — no aliasing window where
    // previous and current transiently point at the same map (Luciferase-0frcy.2).
    private record VelocityBuffers(Map<String, Vector3f> previous, Map<String, Vector3f> current) {}

    private volatile VelocityBuffers buffers =
        new VelocityBuffers(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());

    /**
     * Create prey behavior with default parameters.
     *
     * @deprecated Uses an unseeded {@link Random}; simulation results are not reproducible
     *             across runs. Use the constructor that accepts an explicit {@code Random}
     *             with a seed for deterministic / replayable behavior.
     */
    @Deprecated(since = "0.0.5")
    public PreyBehavior() {
        this(DEFAULT_AOI_RADIUS, DEFAULT_MAX_SPEED, DEFAULT_PANIC_SPEED, DEFAULT_MAX_FORCE,
             1.5f, 1.0f, 1.0f, 3.0f, WorldBounds.DEFAULT, new Random());
    }

    /**
     * Create prey behavior with custom parameters.
     *
     * @param aoiRadius        Area of interest radius
     * @param maxSpeed         Maximum cruising speed
     * @param panicSpeed       Maximum speed when fleeing
     * @param maxForce         Largest change of speed per 50 ms tick while cruising
     * @param separationWeight Weight for separation from other prey
     * @param alignmentWeight  Weight for alignment with other prey
     * @param cohesionWeight   Weight for cohesion with other prey
     * @param fleeWeight       Weight for fleeing from predators (should be highest)
     * @param worldBounds      World boundary configuration
     * @param random           Random number generator
     */
    public PreyBehavior(float aoiRadius, float maxSpeed, float panicSpeed, float maxForce,
                        float separationWeight, float alignmentWeight, float cohesionWeight,
                        float fleeWeight, WorldBounds worldBounds, Random random) {
        if (aoiRadius <= 0) throw new IllegalArgumentException("AOI radius must be positive");
        if (maxSpeed <= 0) throw new IllegalArgumentException("Max speed must be positive");
        if (panicSpeed < maxSpeed) throw new IllegalArgumentException("Panic speed must be >= max speed");
        if (maxForce <= 0) throw new IllegalArgumentException("Max force must be positive");
        if (worldBounds == null) throw new IllegalArgumentException("World bounds cannot be null");
        if (random == null) throw new IllegalArgumentException("Random cannot be null");

        this.aoiRadius = aoiRadius;
        this.maxSpeed = maxSpeed;
        this.panicSpeed = panicSpeed;
        this.maxForce = maxForce;
        this.separationWeight = separationWeight;
        this.alignmentWeight = alignmentWeight;
        this.cohesionWeight = cohesionWeight;
        this.fleeWeight = fleeWeight;
        this.separationRadius = aoiRadius * SEPARATION_RADIUS_FACTOR;
        this.alignmentRadius = aoiRadius * ALIGNMENT_RADIUS_FACTOR;
        this.predatorDetectionRadius = aoiRadius * PREDATOR_DETECTION_FACTOR;
        this.startleRadius = aoiRadius * STARTLE_RADIUS_FACTOR;
        this.worldBounds = worldBounds;
        this.random = random;
    }

    /**
     * Swap velocity buffers at tick start. Only the five-argument path uses them: a perception over a snapshot
     * ({@link Perception#sensesRecordVelocities()}) reads neighbour velocities from the snapshot's records and
     * writes no cache, so the demo, which does that, does not call this.
     */
    public void swapVelocityBuffers() {
        var completed = buffers.current();
        buffers = new VelocityBuffers(completed, new ConcurrentHashMap<>());
    }

    /**
     * The five-argument path: the bubble's own entities, drawing from this behaviour's own {@link Random}, as it
     * always did. The demo calls the perception overload instead.
     */
    @Override
    public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                    EnhancedBubble bubble, float deltaTime) {
        return computeVelocity(Perception.ownBubble(bubble, entityId, position, sensingRadius(), random), velocity,
                               deltaTime);
    }

    @Override
    public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
        var entityId = perception.entityId();
        var position = perception.position();

        // The five-argument path keeps its own velocity cache for the next tick's alignment. A perception over a
        // snapshot carries every neighbour's velocity in its record, so that path writes nothing and reads no cache.
        boolean fromRecords = perception.sensesRecordVelocities();
        if (!fromRecords) {
            buffers.current().put(entityId, new Vector3f(velocity));
        }

        // Neighbours within the predator detection range, in id order: every sum below runs in that order. One pass,
        // and nothing is allocated for a neighbour.
        var neighbors = perception.withinRadius(predatorDetectionRadius);

        float separationSq = separationRadius * separationRadius;
        float alignmentSq = alignmentRadius * alignmentRadius;
        float sensingSq = predatorDetectionRadius * predatorDetectionRadius;

        float sepX = 0, sepY = 0, sepZ = 0;
        float aliX = 0, aliY = 0, aliZ = 0, aliSpeed = 0, aliWeight = 0;
        float cohX = 0, cohY = 0, cohZ = 0, cohWeight = 0;
        float fleeX = 0, fleeY = 0, fleeZ = 0, danger = 0;
        float nearestPredatorSq = Float.MAX_VALUE;

        for (int i = 0, n = neighbors.size(); i < n; i++) {
            var other = neighbors.get(i);
            var content = other.content();
            var at = other.position();
            float dx = position.x - at.x;
            float dy = position.y - at.y;
            float dz = position.z - at.z;
            float distSq = dx * dx + dy * dy + dz * dz;
            if (content == EntityType.PREY) {
                if (distSq >= sensingSq || other.id().equals(entityId)) {
                    continue;
                }
                float weight = 1.0f - distSq / sensingSq;
                cohX -= dx * weight;
                cohY -= dy * weight;
                cohZ -= dz * weight;
                cohWeight += weight;
                if (distSq < alignmentSq) {
                    // From a snapshot: the velocity the neighbour had when the tick began. Otherwise the one cached last tick.
                    var theirs = fromRecords ? other.velocity() : buffers.previous().get(other.id());
                    if (theirs != null) {
                        float speed = theirs.length();
                        if (speed > 1e-3f) {
                            float near = 1.0f - distSq / alignmentSq;
                            aliX += theirs.x / speed * near;
                            aliY += theirs.y / speed * near;
                            aliZ += theirs.z / speed * near;
                            aliSpeed += speed * near;
                            aliWeight += near;
                        }
                    }
                }
                if (distSq < separationSq && distSq > 0) {
                    float dist = (float) Math.sqrt(distSq);
                    float push = (separationRadius - dist) / (separationRadius * dist);
                    sepX += dx * push;
                    sepY += dy * push;
                    sepZ += dz * push;
                }
            } else if (content == EntityType.PREDATOR && distSq < sensingSq) {
                nearestPredatorSq = Math.min(nearestPredatorSq, distSq);
                // Away from where the predator is about to be, more urgently the closer it is now.
                var theirs = other.velocity();
                float ax = dx - theirs.x * PREDATOR_LEAD_SECONDS;
                float ay = dy - theirs.y * PREDATOR_LEAD_SECONDS;
                float az = dz - theirs.z * PREDATOR_LEAD_SECONDS;
                float away = (float) Math.sqrt(ax * ax + ay * ay + az * az);
                if (away > 1e-4f) {
                    float urgency = 1.0f - (float) Math.sqrt(distSq) / predatorDetectionRadius;
                    float weight = urgency * (0.2f + urgency) / away;
                    fleeX += ax * weight;
                    fleeY += ay * weight;
                    fleeZ += az * weight;
                    danger = Math.max(danger, urgency);
                }
            }
        }

        float speed = velocity.length();
        float headingX = 0, headingY = 0, headingZ = 0;
        if (speed > 1e-4f) {
            headingX = velocity.x / speed;
            headingY = velocity.y / speed;
            headingZ = velocity.z / speed;
        }

        var want = perception.drift(DRIFT_PERIOD_TICKS);
        want.scale(DRIFT_WEIGHT);
        want.x += headingX * HEADING_WEIGHT;
        want.y += headingY * HEADING_WEIGHT;
        want.z += headingZ * HEADING_WEIGHT;

        float wantSpeed = maxSpeed;
        if (aliWeight > 0) {
            // The mean of the unit headings: long when the neighbours agree, short when they do not.
            float k = alignmentWeight * ALIGNMENT_GAIN / Math.max(1.0f, aliWeight);
            want.x += aliX * k;
            want.y += aliY * k;
            want.z += aliZ * k;
            wantSpeed = 0.5f * maxSpeed + 0.5f * aliSpeed / aliWeight;
        }

        float separationLength = (float) Math.sqrt(sepX * sepX + sepY * sepY + sepZ * sepZ);
        if (separationLength > 0) {
            float k = separationWeight * Math.min(2.0f, separationLength) / separationLength;
            want.x += sepX * k;
            want.y += sepY * k;
            want.z += sepZ * k;
        }

        boolean fleeing = danger > 0;
        if (cohWeight > 0) {
            float k = cohesionWeight * COHESION_GAIN * (fleeing ? 0.3f : 1.0f) / (cohWeight * predatorDetectionRadius);
            want.x += cohX * k;
            want.y += cohY * k;
            want.z += cohZ * k;
            // A straggler puts on speed to catch the school up, a fish out in front eases off.
            wantSpeed += maxSpeed * 0.4f * (cohX * headingX + cohY * headingY + cohZ * headingZ)
                         / (cohWeight * predatorDetectionRadius);
        }

        var memory = perception.memory();
        int burst = memory.effort();
        int recovery = memory.recovery();
        if (burst == 0 && recovery == 0 && nearestPredatorSq < startleRadius * startleRadius) {
            burst = BURST_TICKS;
        }

        float thrust = maxForce * (deltaTime / NOMINAL_TICK);
        if (fleeing) {
            float length = (float) Math.sqrt(fleeX * fleeX + fleeY * fleeY + fleeZ * fleeZ);
            if (length > 0) {
                float k = fleeWeight * (0.4f + 1.2f * danger) / length;
                want.x += fleeX * k;
                want.y += fleeY * k;
                want.z += fleeZ * k;
            }
            wantSpeed = maxSpeed + SUSTAINED_FLEE_FRACTION * (panicSpeed - maxSpeed);
        }
        if (burst > 0) {
            wantSpeed = panicSpeed;
            thrust *= BURST_THRUST;
            burst--;
            if (burst == 0) {
                recovery = BURST_RECOVERY_TICKS;
            }
        } else if (recovery > 0) {
            recovery--;
        }
        perception.remember(BehaviourMemory.of(null, 0, burst, recovery));

        Steering.avoidWalls(want, position, velocity, worldBounds, WALL_MARGIN);

        wantSpeed = Math.max(maxSpeed * MIN_SPEED_FRACTION, Math.min(panicSpeed, wantSpeed));
        if (speed <= 1e-4f && want.lengthSquared() < 1e-12f) {
            // At rest with nothing to go by: any direction.
            var stream = perception.random();
            want.set(stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f);
        }

        return Steering.steer(velocity, want, wantSpeed, (float) StrictMath.tan(TURN_RATE * deltaTime), thrust,
                              panicSpeed);
    }

    @Override
    public float getAoiRadius() {
        return aoiRadius;
    }

    /** Prey closer than this push each other apart. */
    public float getSeparationRadius() {
        return separationRadius;
    }

    /** A predator closer than this sets off a startle burst. */
    public float getStartleRadius() {
        return startleRadius;
    }

    /** The radius prey query with: {@code 1.2 x aoi} (42 for an area of interest of 35), not the area of interest. */
    @Override
    public float sensingRadius() {
        return predatorDetectionRadius;
    }

    @Override
    public float getMaxSpeed() {
        return maxSpeed;
    }

    /**
     * Get panic speed (used when fleeing).
     */
    public float getPanicSpeed() {
        return panicSpeed;
    }

    /**
     * Clear velocity caches.
     */
    public void clearCache() {
        var snapshot = buffers;
        snapshot.previous().clear();
        snapshot.current().clear();
    }
}
