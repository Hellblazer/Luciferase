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

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * Defines entity movement behavior within a bubble.
 * <p>
 * Behaviors compute velocity updates for entities based on their
 * current state and environment. The simulation loop applies these
 * velocities to update entity positions.
 * <p>
 * Entity AOI (Area of Interest) is distinct from bubble region:
 * - Entity AOI: Perception radius for behavior (10-100m typical)
 * - Bubble Region: Spatial ownership boundary (500-2000m typical)
 *
 * @author hal.hildebrand
 */
public interface EntityBehavior {

    /**
     * Compute the velocity for an entity based on its current state.
     * <p>
     * The behavior can query the bubble for nearby entities within
     * its AOI to implement flocking, avoidance, or other behaviors.
     * <p>
     * By default this adapts to {@link #computeVelocity(Perception, Vector3f, float)} with a perception over the
     * bubble's own entities ({@link Perception#ownBubble}), enforcing {@link #sensingRadius()}. That adapter has
     * no run seed and no tick, so a behaviour that draws random numbers overrides this method and passes its own
     * stream. A class that implements neither this method nor the perception overload fails with an
     * {@link UnsupportedOperationException} ("has no perception overload"); the two defaults never call each
     * other in a loop.
     *
     * @param entityId  The entity to compute velocity for
     * @param position  Current entity position
     * @param velocity  Current entity velocity (may be modified or replaced)
     * @param bubble    The bubble containing this entity (for neighbor queries)
     * @param deltaTime Time step in seconds
     * @return New velocity vector
     */
    default Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                     EnhancedBubble bubble, float deltaTime) {
        return computeVelocity(Perception.ownBubble(bubble, entityId, position, sensingRadius()), velocity, deltaTime);
    }

    /**
     * Compute the velocity for an entity from what it perceives (RDR-024 step 1c). The perception carries the
     * entity's id and position, enforces {@link #sensingRadius()}, returns neighbours in id order, and supplies
     * the tick and the entity's random stream; see {@link Perception}.
     * <p>
     * The default throws {@link UnsupportedOperationException} ("has no perception overload"): a
     * behaviour implements this method, the five-argument one, or both.
     *
     * @param perception what the entity senses this tick
     * @param velocity   Current entity velocity (may be modified or replaced)
     * @param deltaTime  Time step in seconds
     * @return New velocity vector
     */
    default Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
        throw new UnsupportedOperationException(
            getClass().getName() + " has no perception overload computeVelocity(Perception, Vector3f, float); a behaviour"
            + " implements that overload, the five-argument computeVelocity(String, Point3f, Vector3f, EnhancedBubble,"
            + " float), or both");
    }

    /**
     * Get the Area of Interest radius for this behavior.
     * <p>
     * Entities within this radius are considered for behavior calculations
     * (e.g., flocking neighbors, obstacles to avoid).
     *
     * @return AOI radius in world units
     */
    float getAoiRadius();

    /**
     * The largest distance at which another entity can change this behaviour's next move: the radius it queries
     * with. A behaviour that senses only the entities of its own bubble declares zero, which is the default and
     * what every behaviour did before the bubble grid shared entities across faces.
     * <p>
     * It is declared separately from {@link #getAoiRadius()} because the two can differ: prey query out to 1.2
     * times their area of interest. The declared value is what the entity record carries, and a {@link Perception}
     * built with it refuses a query wider than it (RDR-024 step 1c). Zero is the default and does not refuse: it
     * means this behaviour senses its own bubble only, at whatever radius it queries.
     *
     * @return sensing radius in world units, never negative
     */
    default float sensingRadius() {
        return 0f;
    }

    /**
     * Get the maximum speed this behavior allows.
     *
     * @return Maximum speed in units per second
     */
    float getMaxSpeed();
}
