/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.config.WorldBounds;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * How an animal gets from the velocity it has to the velocity it wants: it turns no faster than its turn rate,
 * changes speed no faster than its thrust, and turns away from a wall before it gets there (Luciferase-rfxk9).
 * <p>
 * A behaviour adds up a wanted heading and a wanted speed, and {@link #steer} returns what one step can reach. The
 * arithmetic is square roots and {@link StrictMath}, so it gives the same bits on every run.
 */
final class Steering {

    /**
     * The fraction of the remaining heading error a 50 ms step takes out, below the turn limit. A fraction below one
     * approaches the wanted heading without crossing it, so a heading does not swing left and right of its goal.
     */
    static final float TURN_GAIN = 0.25f;

    /** The fraction a step of {@code deltaTime} seconds takes out, so that a second takes out as much at any step. */
    static float turnGain(float deltaTime) {
        return (float) (1.0 - StrictMath.pow(1.0f - TURN_GAIN, deltaTime / PreyBehavior.NOMINAL_TICK));
    }

    /**
     * The widest angle, in radians, one step may turn however long it is. A step's limit is turn rate times time, and
     * the tangent of an angle past a right angle is negative, which would turn the animal away from where it wants to
     * go. A behaviour can be stepped with any positive time step.
     */
    static final float MAX_TURN_PER_STEP = 1.5f;

    /** Seconds of travel a wall is looked for ahead of the animal. */
    static final float WALL_LOOK_AHEAD = 0.75f;

    /** A wall margin is at most this fraction of the world's width, so a narrow world keeps a middle. */
    static final float MARGIN_WORLD_FRACTION = 0.2f;

    /** The wanted-heading weight of a wall at zero distance; it outweighs every social urge and the flight from a predator. */
    private static final float WALL_WEIGHT = 8.0f;

    private Steering() {
    }

    /**
     * Bends {@code want}, a wanted heading, away from the walls of {@code world} within {@code margin} of {@code position}
     * or of the point the animal will reach. The part of the heading that points at the wall fades out as the wall nears
     * and an inward push grows with the square of the closeness, so the turn starts early and gently.
     */
    static void avoidWalls(Vector3f want, Point3f position, Vector3f velocity, WorldBounds world, float margin) {
        float m = Math.min(margin, (world.max() - world.min()) * MARGIN_WORLD_FRACTION);
        want.x = axis(want.x, position.x, velocity.x, world, m);
        want.y = axis(want.y, position.y, velocity.y, world, m);
        want.z = axis(want.z, position.z, velocity.z, world, m);
    }

    private static float axis(float want, float p, float v, WorldBounds world, float margin) {
        float ahead = p + v * WALL_LOOK_AHEAD;
        float low = closeness(Math.min(p, ahead) - world.min(), margin);
        if (low > 0f) {
            if (want < 0f) {
                want *= 1f - low;
            }
            want += WALL_WEIGHT * low * low;
        }
        float high = closeness(world.max() - Math.max(p, ahead), margin);
        if (high > 0f) {
            if (want > 0f) {
                want *= 1f - high;
            }
            want -= WALL_WEIGHT * high * high;
        }
        return want;
    }

    /**
     * How far an animal at {@code position} can swim as it is heading before it meets a wall; very large when it is at
     * rest.
     */
    static float roomAhead(Point3f position, Vector3f velocity, WorldBounds world) {
        float speed = velocity.length();
        if (speed <= 1e-4f) {
            return Float.MAX_VALUE;
        }
        float room = Math.min(room(position.x, velocity.x / speed, world), room(position.y, velocity.y / speed, world));
        return Math.min(room, room(position.z, velocity.z / speed, world));
    }

    private static float room(float p, float direction, WorldBounds world) {
        if (Math.abs(direction) < 1e-4f) {
            return Float.MAX_VALUE;
        }
        return Math.max(0f, ((direction > 0 ? world.max() : world.min()) - p) / direction);
    }

    private static float closeness(float distance, float margin) {
        if (distance >= margin) {
            return 0f;
        }
        return distance <= 0f ? 1f : 1f - distance / margin;
    }

    /**
     * The velocity one step on from {@code velocity} toward the heading {@code want} at {@code wantSpeed}.
     *
     * @param velocity  the velocity at the start of the step; not modified
     * @param want      the wanted heading, any length; zero keeps the current heading
     * @param wantSpeed the wanted speed, at most {@code maxSpeed}
     * @param maxTurn   the largest angle, in radians, the heading may turn in this step (turn rate times time);
     *                  no step turns more than {@link #MAX_TURN_PER_STEP}
     * @param gain      the fraction of the remaining heading error this step takes out ({@link #turnGain})
     * @param thrust    the largest change of speed in this step
     * @param maxSpeed  the fastest the animal can go; a faster {@code velocity} is cut to it
     * @return a new vector
     */
    static Vector3f steer(Vector3f velocity, Vector3f want, float wantSpeed, float maxTurn, float gain, float thrust,
                          float maxSpeed) {
        float tanTurn = (float) StrictMath.tan(Math.min(maxTurn, MAX_TURN_PER_STEP));
        float speed = velocity.length();
        float wanted = want.length();
        float ux, uy, uz;
        if (speed > 1e-4f) {
            ux = velocity.x / speed;
            uy = velocity.y / speed;
            uz = velocity.z / speed;
        } else if (wanted > 1e-6f) {
            ux = want.x / wanted;
            uy = want.y / wanted;
            uz = want.z / wanted;
        } else {
            return new Vector3f(velocity);
        }

        if (wanted > 1e-6f) {
            float dx = want.x / wanted, dy = want.y / wanted, dz = want.z / wanted;
            float cos = dx * ux + dy * uy + dz * uz;
            // The part of the wanted heading across the current one: its length is the sine of the error.
            float px = dx - cos * ux, py = dy - cos * uy, pz = dz - cos * uz;
            float sin = (float) Math.sqrt(px * px + py * py + pz * pz);
            float tan;
            if (cos <= 0f) {
                tan = tanTurn;
                if (sin < 1e-4f) {
                    // Dead astern: no side is nearer. Turn about the vertical, or about x for a vertical heading.
                    if (Math.abs(uy) < 0.99f) {
                        px = -uz;
                        py = 0f;
                        pz = ux;
                    } else {
                        px = 0f;
                        py = uz;
                        pz = -uy;
                    }
                    sin = (float) Math.sqrt(px * px + py * py + pz * pz);
                }
            } else {
                tan = Math.min(tanTurn, gain * sin / Math.max(cos, 0.2f));
            }
            if (sin > 1e-6f) {
                float k = tan / sin;
                ux += px * k;
                uy += py * k;
                uz += pz * k;
                float n = (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
                ux /= n;
                uy /= n;
                uz /= n;
            }
        }

        float next = speed + Math.max(-thrust, Math.min(thrust, wantSpeed - speed));
        next = Math.max(0f, Math.min(maxSpeed, next));
        return new Vector3f(ux * next, uy * next, uz * next);
    }
}
