/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4): on the perception path prey read a neighbour's velocity from the
 * neighbour's record, which is the snapshot's, and write no shared state; the five-argument path still aligns with
 * the previous tick's velocities kept in the behaviour's double buffer.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PreySnapshotVelocityTest {

    private static final WorldBounds WORLD = new WorldBounds(0f, 512f);
    private static final Point3f AT = new Point3f(250f, 250f, 250f);
    /** Further off than prey push each other apart, and near enough that their headings are matched. */
    private static final Point3f NEIGHBOUR_AT = new Point3f(270f, 250f, 250f);
    /** Fast enough that neither the minimum speed nor the speed limit rescales the result. */
    private static final Vector3f CRUISING = new Vector3f(10f, 0f, 0f);

    private static PreyBehavior prey() {
        return new PreyBehavior(35.0f, 18.0f, 25.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, WORLD, new Random(1));
    }

    private static EntityRecord neighbour(Vector3f velocity) {
        return new EntityRecord("n", NEIGHBOUR_AT, EntityType.PREY, 0L, velocity, EntityType.PREY, 42f);
    }

    private static Perception senses(EntityRecord... others) {
        List<EntityRecord> list = List.of(others);
        return Perception.of((c, r) -> list, "self", AT, 42f, 1L, 1L);
    }

    @Test
    void thePerceptionPathReadsRecordVelocitiesAndTheFiveArgumentPathDoesNot() {
        assertTrue(senses().sensesRecordVelocities());
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16);
        assertTrue(Perception.of(bubble, "self", AT, 42f, 1L, 1L).sensesRecordVelocities());
        assertFalse(Perception.ownBubble(bubble, "self", AT, 42f).sensesRecordVelocities());
        assertFalse(Perception.ownBubble(bubble, "self", AT, 42f, new Random(1)).sensesRecordVelocities());
    }

    @Test
    void alignmentOnThePerceptionPathFollowsTheNeighbourRecordsVelocity() {
        var towardsPlusZ  = prey().computeVelocity(senses(neighbour(new Vector3f(0f, 0f, 5f))), new Vector3f(CRUISING), 0.05f);
        var towardsMinusZ = prey().computeVelocity(senses(neighbour(new Vector3f(0f, 0f, -5f))), new Vector3f(CRUISING), 0.05f);
        // Alignment adds a force of at most maxForce (0.6) along the neighbour's heading; the rest of the result is the same.
        assertTrue(towardsPlusZ.z - towardsMinusZ.z > 1.0f,
                   "z " + towardsPlusZ.z + " against " + towardsMinusZ.z + ": the neighbour's record velocity steers the result");
    }

    @Test
    void thePerceptionPathNeitherReadsNorWritesTheBuffersASwapCarries() {
        // Behaviour A: the perception path runs for the neighbour, buffers are swapped, then self is computed.
        var a = prey();
        a.computeVelocity(Perception.of((c, r) -> List.of(), "n", NEIGHBOUR_AT, 42f, 1L, 1L), new Vector3f(0f, 0f, 5f), 0.05f);
        a.swapVelocityBuffers();
        var withNeighbourComputed = a.computeVelocity(senses(neighbour(new Vector3f())), new Vector3f(CRUISING), 0.05f);

        // Behaviour B: nothing ran for the neighbour.
        var b = prey();
        b.swapVelocityBuffers();
        var withoutNeighbourComputed = b.computeVelocity(senses(neighbour(new Vector3f())), new Vector3f(CRUISING), 0.05f);

        assertEquals(withoutNeighbourComputed, withNeighbourComputed,
                     "the perception path wrote the velocity buffer: a neighbour's earlier call changed this result");
    }

    @Test
    void theFiveArgumentPathStillAlignsWithThePreviousTicksBufferedVelocity() {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16);
        bubble.addEntity("n", NEIGHBOUR_AT, EntityType.PREY);
        bubble.addEntity("self", AT, EntityType.PREY);

        var a = prey();
        a.computeVelocity("n", NEIGHBOUR_AT, new Vector3f(0f, 0f, 5f), bubble, 0.05f);
        a.swapVelocityBuffers();
        var aligned = a.computeVelocity("self", AT, new Vector3f(CRUISING), bubble, 0.05f);

        var b = prey();
        b.swapVelocityBuffers();
        var unaligned = b.computeVelocity("self", AT, new Vector3f(CRUISING), bubble, 0.05f);

        assertNotEquals(unaligned, aligned, "the buffered velocity of the neighbour steers the five-argument path");
        assertTrue(aligned.z > unaligned.z + 0.5f, "z " + aligned.z + " against " + unaligned.z);
    }
}
