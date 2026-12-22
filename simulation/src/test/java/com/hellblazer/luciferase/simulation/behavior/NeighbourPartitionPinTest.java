/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Luciferase-rfxk9: the velocities the demo's two behaviours compute, to the bit, over seeded neighbourhoods that hold
 * the entity itself, prey, predators and contents that are neither. The expected digests were computed on the
 * behaviours that Luciferase-rfxk9's movement-quality change wrote (bounded steering, committed hunts); before it they
 * held the values of the earlier rules. Each digest is taken twice, over a source in any order and over a snapshot,
 * and pins:
 * <ul>
 *   <li><b>prey</b> (spread 90): which neighbour counts as prey and which as predator, the entity itself left out of
 *       the prey, and the order the flee, separation, alignment and cohesion sums run in, which is id order;</li>
 *   <li><b>pack</b> (spread 90): which neighbour counts as which. Few cases there hold three or more pack members,
 *       so it does <b>not</b> pin their order;</li>
 *   <li><b>pack, crowded</b> (spread 30): as above, and the order of the pack members, since most cases hold three or
 *       more and their cohesion and separation sums run in list order.</li>
 * </ul>
 * The order the pack behaviour meets prey in is not pinned and cannot be: it takes one of them, with ties broken on
 * the id. No case carries a {@link BehaviourMemory}: a hunter here chooses afresh.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class NeighbourPartitionPinTest {

    private static final WorldBounds WORLD = new WorldBounds(0f, 512f);
    private static final int         CASES = 3000;

    private static final long PREY_DIGEST = 6682525947719937896L;
    private static final long PACK_DIGEST = 8471694317646245058L;
    private static final long CROWDED_PACK_DIGEST = 913748909526241740L;

    /** One entity and its neighbourhood: the entity is in it, as it is in a snapshot query. */
    private record Case(List<EntityRecord> records, Point3f at, Vector3f velocity) {}

    private static Case neighbourhood(Random rng, int index, EntityType self, float spread) {
        // One case in ten is near a face of the world, so boundary avoidance is exercised.
        float centre = index % 10 == 0 ? 8f : 100f + rng.nextFloat() * 300f;
        var at = new Point3f(centre, 100f + rng.nextFloat() * 300f, 100f + rng.nextFloat() * 300f);
        var records = new ArrayList<EntityRecord>();
        records.add(new EntityRecord("self", new Point3f(at), self, 0L, new Vector3f(), self, 45f));
        int n = index % 17 == 0 ? 0 : rng.nextInt(60);
        for (int i = 0; i < n; i++) {
            var p = new Point3f(at.x + (rng.nextFloat() - 0.5f) * spread, at.y + (rng.nextFloat() - 0.5f) * spread,
                                at.z + (rng.nextFloat() - 0.5f) * spread);
            int kind = rng.nextInt(8);
            Object content = kind < 4 ? EntityType.PREY : kind < 6 ? EntityType.PREDATOR : kind == 6 ? "rock" : null;
            var type = content instanceof EntityType t ? t : null;
            var velocity = new Vector3f(rng.nextFloat() * 20f - 10f, rng.nextFloat() * 20f - 10f,
                                        rng.nextFloat() * 20f - 10f);
            records.add(new EntityRecord("n-" + rng.nextInt(1_000_000) + "-" + i, p, content, 0L, velocity, type, 45f));
        }
        Collections.shuffle(records, rng);
        // Some cases stand still, so steering from rest is exercised.
        var velocity = index % 17 == 0 ? new Vector3f()
                                       : new Vector3f(rng.nextFloat() * 30f - 15f, rng.nextFloat() * 30f - 15f,
                                                      rng.nextFloat() * 30f - 15f);
        return new Case(records, at, velocity);
    }

    private static long add(long digest, Vector3f v) {
        for (float f : new float[] { v.x, v.y, v.z }) {
            digest = (digest ^ Float.floatToIntBits(f)) * 0x100000001B3L;
        }
        return digest;
    }

    private static long digestOf(EntityBehavior behavior, EntityType self, float spread, boolean throughSnapshot) {
        var rng = new Random(41L);
        long digest = 0xCBF29CE484222325L;
        for (int i = 0; i < CASES; i++) {
            var c = neighbourhood(rng, i, self, spread);
            Perception.Source source = throughSnapshot ? BubbleSnapshot.of(c.records(), 45f)
                                                       : (centre, radius) -> new ArrayList<>(c.records());
            var perception = Perception.of(source, "self", c.at(), 45f, i, 7L);
            digest = add(digest, behavior.computeVelocity(perception, new Vector3f(c.velocity()), 0.05f));
        }
        return digest;
    }

    private static PreyBehavior prey() {
        return new PreyBehavior(35.0f, 18.0f, 25.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, WORLD, new Random(1L));
    }

    private static PackHuntingBehavior pack() {
        return new PackHuntingBehavior(45.0f, 13.0f, 18.0f, 0.8f, WORLD, new Random(2L));
    }

    @Test
    void preyVelocitiesAreUnchangedToTheBit() {
        assertEquals(PREY_DIGEST, digestOf(prey(), EntityType.PREY, 90f, false), "over a source in any order");
        assertEquals(PREY_DIGEST, digestOf(prey(), EntityType.PREY, 90f, true), "over a snapshot");
    }

    @Test
    void packHunterVelocitiesAreUnchangedToTheBit() {
        assertEquals(PACK_DIGEST, digestOf(pack(), EntityType.PREDATOR, 90f, false), "over a source in any order");
        assertEquals(PACK_DIGEST, digestOf(pack(), EntityType.PREDATOR, 90f, true), "over a snapshot");
    }

    /** As above with the neighbours packed close, so that a hunter has several pack members to sum over. */
    @Test
    void packMemberOrderIsUnchangedToTheBit() {
        assertEquals(CROWDED_PACK_DIGEST, digestOf(pack(), EntityType.PREDATOR, 30f, false), "over a source in any order");
        assertEquals(CROWDED_PACK_DIGEST, digestOf(pack(), EntityType.PREDATOR, 30f, true), "over a snapshot");
    }
}
