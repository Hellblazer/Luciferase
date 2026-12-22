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
import java.util.ArrayList;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prey behavior combining flocking with predator avoidance.
 * <p>
 * Prey entities exhibit:
 * <ul>
 *   <li><b>Flocking</b>: Group cohesion with other prey (safety in numbers)</li>
 *   <li><b>Flee</b>: Strong avoidance response to nearby predators</li>
 *   <li><b>Panic</b>: Increased speed when predators are close</li>
 * </ul>
 * <p>
 * The flee response has higher priority than flocking, causing prey to
 * break formation when threatened. This creates emergent herding behaviors.
 *
 * @author hal.hildebrand
 */
public class PreyBehavior implements EntityBehavior {

    // Default parameters
    private static final float DEFAULT_AOI_RADIUS = 35.0f;
    private static final float DEFAULT_MAX_SPEED = 18.0f;      // Faster than predators
    private static final float DEFAULT_PANIC_SPEED = 25.0f;    // When threatened
    private static final float DEFAULT_MAX_FORCE = 0.6f;

    /**
     * Separation radius for prey flocking (fraction of AOI).
     */
    private static final float SEPARATION_RADIUS_FACTOR = 0.35f;

    /**
     * Predator detection radius (fraction of AOI).
     * Prey flee from predators within this range.
     */
    private static final float PREDATOR_DETECTION_FACTOR = 1.2f;

    /**
     * Panic threshold - distance at which prey enter panic mode.
     */
    private static final float PANIC_THRESHOLD_FACTOR = 0.5f;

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
    private final float predatorDetectionRadius;
    private final float panicThreshold;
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
     * @param maxForce         Maximum steering force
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
        this.predatorDetectionRadius = aoiRadius * PREDATOR_DETECTION_FACTOR;
        this.panicThreshold = aoiRadius * PANIC_THRESHOLD_FACTOR;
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

        // Neighbours within the extended predator detection range, in id order: every sum below runs in that order
        var neighbors = perception.withinRadius(predatorDetectionRadius);

        // Separate prey and predators in one pass, each list keeping the neighbours' id order. The entity itself is
        // left out of the prey only.
        var prey = new ArrayList<EnhancedBubble.EntityRecord>(neighbors.size());
        var predators = new ArrayList<EnhancedBubble.EntityRecord>();
        for (var n : neighbors) {
            var content = n.content();
            if (content == EntityType.PREY) {
                if (!n.id().equals(entityId)) {
                    prey.add(n);
                }
            } else if (content == EntityType.PREDATOR) {
                predators.add(n);
            }
        }

        // Compute flee force from predators (highest priority)
        var flee = computeFlee(position, predators);
        var isPanicking = !predators.isEmpty() && flee.length() > 0.01f;

        // Compute flocking forces with other prey
        var separation = computeSeparation(entityId, position, prey);
        var alignment = computeAlignment(entityId, prey, fromRecords);
        var cohesion = computeCohesion(entityId, position, prey);

        // Weight and combine forces
        flee.scale(fleeWeight);
        separation.scale(separationWeight);
        alignment.scale(alignmentWeight);
        cohesion.scale(cohesionWeight);

        // Apply forces
        var newVelocity = new Vector3f(velocity);
        newVelocity.add(flee);
        newVelocity.add(separation);
        newVelocity.add(alignment);
        newVelocity.add(cohesion);

        // Boundary avoidance
        applyBoundaryAvoidance(position, newVelocity);

        // Speed limits (panic mode if predators nearby)
        float speedLimit = isPanicking ? panicSpeed : maxSpeed;
        float speed = newVelocity.length();
        if (speed > speedLimit) {
            newVelocity.scale(speedLimit / speed);
        }

        // Minimum speed to keep moving
        float minSpeed = maxSpeed * 0.3f;
        if (speed < minSpeed) {
            if (speed > 0.001f) {
                newVelocity.scale(minSpeed / speed);
            } else {
                // Random direction if stopped
                var stream = perception.random();
                newVelocity.set(
                    (stream.nextFloat() - 0.5f) * maxSpeed,
                    (stream.nextFloat() - 0.5f) * maxSpeed,
                    (stream.nextFloat() - 0.5f) * maxSpeed
                );
            }
        }

        return newVelocity;
    }

    /**
     * Flee from nearby predators with urgency based on distance.
     */
    private Vector3f computeFlee(Point3f position, java.util.List<EnhancedBubble.EntityRecord> predators) {
        var fleeForce = new Vector3f();

        for (var predator : predators) {
            float dx = position.x - predator.position().x;
            float dy = position.y - predator.position().y;
            float dz = position.z - predator.position().z;
            float distSq = dx * dx + dy * dy + dz * dz;

            if (distSq > 0 && distSq < predatorDetectionRadius * predatorDetectionRadius) {
                float dist = (float) Math.sqrt(distSq);
                var diff = new Vector3f(dx, dy, dz);
                diff.normalize();

                // Urgency inversely proportional to distance
                // Closer predators produce stronger flee response
                float urgency = 1.0f - (dist / predatorDetectionRadius);
                diff.scale(urgency * urgency); // Square for more dramatic falloff

                fleeForce.add(diff);
            }
        }

        if (fleeForce.length() > 0) {
            fleeForce.normalize();
            fleeForce.scale(maxSpeed);
            limitForce(fleeForce);
        }

        return fleeForce;
    }

    /**
     * Separation from other prey to avoid crowding.
     */
    private Vector3f computeSeparation(String entityId, Point3f position,
                                       java.util.List<EnhancedBubble.EntityRecord> prey) {
        var steer = new Vector3f();
        int count = 0;

        for (var other : prey) {
            float dx = position.x - other.position().x;
            float dy = position.y - other.position().y;
            float dz = position.z - other.position().z;
            float distSq = dx * dx + dy * dy + dz * dz;

            if (distSq > 0 && distSq < separationRadius * separationRadius) {
                float dist = (float) Math.sqrt(distSq);
                var diff = new Vector3f(dx, dy, dz);
                diff.normalize();
                diff.scale(1.0f / dist);
                steer.add(diff);
                count++;
            }
        }

        if (count > 0) {
            steer.scale(1.0f / count);
            if (steer.length() > 0) {
                steer.normalize();
                steer.scale(maxSpeed);
                limitForce(steer);
            }
        }

        return steer;
    }

    /**
     * Alignment with other prey.
     */
    private Vector3f computeAlignment(String entityId, java.util.List<EnhancedBubble.EntityRecord> prey,
                                     boolean fromRecords) {
        var avgVelocity = new Vector3f();
        int count = 0;

        for (var other : prey) {
            // From a snapshot: the velocity the neighbour had when the tick began. Otherwise the one cached last tick.
            var neighborVel = fromRecords ? other.velocity() : buffers.previous().get(other.id());
            if (neighborVel != null) {
                avgVelocity.add(neighborVel);
                count++;
            }
        }

        if (count > 0) {
            avgVelocity.scale(1.0f / count);
            if (avgVelocity.length() > 0) {
                avgVelocity.normalize();
                avgVelocity.scale(maxSpeed);
                limitForce(avgVelocity);
            }
        }

        return avgVelocity;
    }

    /**
     * Cohesion towards center of prey group.
     */
    private Vector3f computeCohesion(String entityId, Point3f position,
                                     java.util.List<EnhancedBubble.EntityRecord> prey) {
        var centerOfMass = new Vector3f();
        int count = 0;

        for (var other : prey) {
            centerOfMass.x += other.position().x;
            centerOfMass.y += other.position().y;
            centerOfMass.z += other.position().z;
            count++;
        }

        if (count > 0) {
            centerOfMass.scale(1.0f / count);

            var desired = new Vector3f(
                centerOfMass.x - position.x,
                centerOfMass.y - position.y,
                centerOfMass.z - position.z
            );

            if (desired.length() > 0) {
                desired.normalize();
                desired.scale(maxSpeed);
                limitForce(desired);
            }

            return desired;
        }

        return new Vector3f();
    }

    /**
     * Boundary avoidance near world edges.
     */
    private void applyBoundaryAvoidance(Point3f position, Vector3f velocity) {
        float boundaryMargin = aoiRadius * 0.67f;
        float turnForce = maxForce * 2;

        if (position.x < worldBounds.min() + boundaryMargin) velocity.x += turnForce;
        if (position.x > worldBounds.max() - boundaryMargin) velocity.x -= turnForce;
        if (position.y < worldBounds.min() + boundaryMargin) velocity.y += turnForce;
        if (position.y > worldBounds.max() - boundaryMargin) velocity.y -= turnForce;
        if (position.z < worldBounds.min() + boundaryMargin) velocity.z += turnForce;
        if (position.z > worldBounds.max() - boundaryMargin) velocity.z -= turnForce;
    }

    /**
     * Limit force to max magnitude.
     */
    private void limitForce(Vector3f force) {
        if (force.length() > maxForce) {
            force.normalize();
            force.scale(maxForce);
        }
    }

    @Override
    public float getAoiRadius() {
        return aoiRadius;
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
