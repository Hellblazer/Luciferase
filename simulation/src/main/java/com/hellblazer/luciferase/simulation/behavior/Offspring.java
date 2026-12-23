/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;
import java.util.UUID;

/**
 * What a young animal is born with (Luciferase-rfxk9): a function of the run seed, the tick, and its parent's id,
 * position and velocity, and of nothing else, so it is the same whichever bubble owns the parent and whatever order the
 * births of a tick are made in.
 *
 * @param id       made from the seed, the parent's id and the tick
 * @param position within {@link #SPREAD} of the parent on each axis, inside the world and turned away from a wall
 * @param velocity the parent's speed, turned a little aside
 * @param memory   nothing but the energy it starts with
 */
public record Offspring(String id, Point3f position, Vector3f velocity, BehaviourMemory memory) {

    /** How far from its parent a young one appears. */
    static final float SPREAD = 0.5f * DemoScale.BL;

    /** How far aside, as a part of the parent's speed, its heading is turned. */
    private static final float TURN = 0.4f;

    /** How far inside the world's faces a young one is kept. */
    private static final float WALL = 0.01f;

    /**
     * The young one of {@code parentId} born on {@code tick}, with {@code energy}
     * ({@link BehaviourMemory#UNSET_ENERGY} for a prey), in the world {@code [worldMin, worldMax]} on each axis.
     */
    public static Offspring of(long seed, long tick, String parentId, Point3f parentPosition, Vector3f parentVelocity,
                               int energy, float worldMin, float worldMax) {
        var parent = UUID.fromString(parentId);
        var id = new UUID(mix(mix(seed ^ parent.getMostSignificantBits()) + tick),
                          mix(mix(seed ^ parent.getLeastSignificantBits()) + tick * 0x9E3779B97F4A7C15L));
        var random = new Random(mix(id.getMostSignificantBits() ^ id.getLeastSignificantBits()));

        var aside = unit(random);
        var position = new Point3f(beside(parentPosition.x, SPREAD * aside.x, worldMin, worldMax),
                                   beside(parentPosition.y, SPREAD * aside.y, worldMin, worldMax),
                                   beside(parentPosition.z, SPREAD * aside.z, worldMin, worldMax));

        var velocity = new Vector3f(parentVelocity);
        float speed = velocity.length();
        if (speed > 1e-4f) {
            var turn = unit(random);
            velocity.scaleAdd(TURN * speed, turn, velocity);
            float turned = velocity.length();
            if (turned > 1e-4f) {
                velocity.scale(speed / turned);
            }
        }
        return new Offspring(id.toString(), position, velocity, BehaviourMemory.NONE.withEnergy(energy));
    }

    /**
     * {@code parent + offset}, or {@code parent - offset} where the first would be nearer a wall than {@link #SPREAD}:
     * a young one does not start life against the wall.
     */
    private static float beside(float parent, float offset, float min, float max) {
        float at = parent + offset;
        if (at < min + SPREAD || at > max - SPREAD) {
            at = parent - offset;
        }
        return Math.max(min + WALL, Math.min(Math.min(max - WALL, Math.nextDown(max)), at));
    }

    private static Vector3f unit(Random random) {
        float z = 2 * random.nextFloat() - 1;
        double around = 2 * Math.PI * random.nextFloat();
        float across = (float) Math.sqrt(1 - z * z);
        return new Vector3f(across * (float) Math.cos(around), across * (float) Math.sin(around), z);
    }

    /** The SplitMix64 finaliser. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
