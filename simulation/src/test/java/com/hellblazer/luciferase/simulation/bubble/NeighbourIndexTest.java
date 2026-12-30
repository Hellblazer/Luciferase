/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link NeighbourIndex} must give, for every entity, the very records in the very order that {@link Perception} picks out
 * of everyone in range, since the demo's trajectory rests on it. Each test asks both and compares; the populations are the
 * ones that could tell them apart: dense, sparse, in one plane, on a lattice where distances tie, and far from the origin.
 */
@Timeout(60)
class NeighbourIndexTest {

    private static final int   K      = 7;
    private static final float REACH  = 84f;
    private static final float RADIUS = 105f;

    private static EntityRecord record(String id, Point3f at, EntityType type) {
        return new EntityRecord(id, at, type, 0L, new Vector3f(), type, RADIUS);
    }

    /** {@code n} entities, one in {@code hunterEvery} a hunter, in an order that is not that of their ids. */
    private static List<EntityRecord> population(long seed, int n, int hunterEvery, Function<Random, Point3f> place) {
        var random = new Random(seed);
        var records = new ArrayList<EntityRecord>();
        for (int i = 0; i < n; i++) {
            records.add(record(String.format("%016x", random.nextLong()), place.apply(random),
                               random.nextInt(hunterEvery) == 0 ? EntityType.PREDATOR : EntityType.PREY));
        }
        return records;
    }

    private static Function<Random, Point3f> cube(float low, float edge) {
        return r -> new Point3f(low + r.nextFloat() * edge, low + r.nextFloat() * edge, low + r.nextFloat() * edge);
    }

    private static List<EntityRecord> ask(Perception.Source source, String id, Point3f at, int k, float reach, float radius) {
        return Perception.of(source, id, at, radius, 1L, 1L).nearestAndOthers(EntityType.PREY, k, reach, radius);
    }

    /** Compares the two answers for every entity and for some points where there is none; returns how many prey were found. */
    private static int assertSameAnswers(List<EntityRecord> records, int k, float reach, float radius) {
        var snapshot = BubbleSnapshot.of(records, 45f);
        var index = new NeighbourIndex(snapshot, EntityType.PREY);
        int found = 0;
        for (var r : records) {
            var expected = ask(snapshot, r.id(), r.position(), k, reach, radius);
            assertEquals(expected, ask(index, r.id(), r.position(), k, reach, radius), () -> "around " + r);
            found += (int) expected.stream().filter(e -> e.content() == EntityType.PREY).count();
        }
        var random = new Random(3L);
        for (int i = 0; i < 200 && !records.isEmpty(); i++) {
            // In the box and well outside it, on every side
            var near = records.get(random.nextInt(records.size())).position();
            var at = new Point3f(near.x + (random.nextFloat() - 0.5f) * 4f * radius, near.y + (random.nextFloat() - 0.5f) * 4f * radius,
                                 near.z + (random.nextFloat() - 0.5f) * 4f * radius);
            assertEquals(ask(snapshot, "nobody", at, k, reach, radius), ask(index, "nobody", at, k, reach, radius), () -> "at " + at);
        }
        return found;
    }

    @Test
    void aSpreadPopulationGivesTheSameNeighbours() {
        assertTrue(assertSameAnswers(population(1L, 2000, 50, cube(0f, 1024f)), K, REACH, RADIUS) > 2000);
        assertTrue(assertSameAnswers(population(2L, 200, 5, cube(0f, 1024f)), K, REACH, RADIUS) > 0);
    }

    @Test
    void aDenseSchoolGivesTheSameNeighbours() {
        int found = assertSameAnswers(population(3L, 1500, 100, cube(500f, 90f)), K, REACH, RADIUS);
        assertTrue(found > 1400 * K, "nearly everyone has " + K + " neighbours: " + found);
        // Schools of very different density in one world: small in one corner, few elsewhere
        var mixed = population(4L, 1000, 60, cube(10f, 30f));
        mixed.addAll(population(5L, 300, 20, cube(0f, 1000f)));
        assertSameAnswers(mixed, K, REACH, RADIUS);
    }

    /** On a lattice most distances tie, so an answer that did not break ties by id would differ. */
    @Test
    void tiesGoToTheLowerId() {
        assertSameAnswers(population(6L, 1200, 30, r -> new Point3f(100f + 10f * r.nextInt(12), 100f + 10f * r.nextInt(12),
                                                                    100f + 10f * r.nextInt(12))), K, REACH, RADIUS);
    }

    @Test
    void anyNumberOfNeighboursAndAnyReach() {
        var records = population(7L, 600, 40, cube(200f, 200f));
        for (int k : new int[] { 1, 2, 30, 1000 }) {
            assertSameAnswers(records, k, REACH, RADIUS);
        }
        for (float reach : new float[] { 0.5f, 12f, 105f }) {
            assertSameAnswers(records, K, reach, RADIUS);
        }
        assertSameAnswers(records, K, 900f, 900f);
    }

    @Test
    void flatAndTinyAndDistantPopulations() {
        assertSameAnswers(population(8L, 500, 20, r -> new Point3f(r.nextFloat() * 500f, 64f, r.nextFloat() * 500f)), K, REACH, RADIUS);
        assertSameAnswers(population(9L, 40, 4, r -> new Point3f(5f, 5f, 5f)), K, REACH, RADIUS);
        assertSameAnswers(population(10L, 1, 2, cube(0f, 10f)), K, REACH, RADIUS);
        // A step between floats here is a sixteenth
        assertSameAnswers(population(11L, 800, 30, cube(1_000_000f, 300f)), K, REACH, RADIUS);
    }

    @Test
    void onlyHuntersOrOnlyPreyOrNobody() {
        assertSameAnswers(population(12L, 100, 1, cube(0f, 200f)), K, REACH, RADIUS);
        assertSameAnswers(population(13L, 100, Integer.MAX_VALUE, cube(0f, 200f)), K, REACH, RADIUS);
        var index = new NeighbourIndex(BubbleSnapshot.of(List.of(), 45f), EntityType.PREY);
        assertEquals(List.of(), ask(index, "nobody", new Point3f(1f, 2f, 3f), K, REACH, RADIUS));
    }

    /** An id held by two bubbles, which only a bug can cause, is sensed twice by others and never by itself. */
    @Test
    void anIdHeldTwice() {
        var records = population(14L, 300, 30, cube(0f, 150f));
        var copies = new ArrayList<>(records);
        for (int i = 0; i < 60; i++) {
            var r = records.get(i);
            copies.add(record(r.id(), new Point3f(r.position().x + 3f, r.position().y, r.position().z), r.type()));
        }
        assertSameAnswers(copies, K, REACH, RADIUS);
    }

    @Test
    void theAnswerDoesNotDependOnTheOrderOfTheRecords() {
        var records = population(15L, 400, 20, cube(0f, 200f));
        var shuffled = new ArrayList<>(records);
        Collections.shuffle(shuffled, new Random(1L));
        var one = new NeighbourIndex(BubbleSnapshot.of(records, 45f), EntityType.PREY);
        var other = new NeighbourIndex(BubbleSnapshot.of(shuffled, 45f), EntityType.PREY);
        for (var r : records) {
            assertEquals(ask(one, r.id(), r.position(), K, REACH, RADIUS), ask(other, r.id(), r.position(), K, REACH, RADIUS));
        }
    }

    /** Asked for the nearest of a type it does not sort, a perception over the index gathers everyone in range instead. */
    @Test
    void theNearestOfAnotherTypeAndTheCountAreRightToo() {
        var records = population(16L, 500, 3, cube(0f, 300f));
        var snapshot = BubbleSnapshot.of(records, 45f);
        var index = new NeighbourIndex(snapshot, EntityType.PREY);
        for (var r : records) {
            var plain = Perception.of(snapshot, r.id(), r.position(), RADIUS, 1L, 1L);
            var indexed = Perception.of(index, r.id(), r.position(), RADIUS, 1L, 1L);
            assertEquals(plain.nearestAndOthers(EntityType.PREDATOR, 3, REACH, RADIUS),
                         indexed.nearestAndOthers(EntityType.PREDATOR, 3, REACH, RADIUS));
            long counted = records.stream().filter(o -> o.content() == EntityType.PREY && !o.id().equals(r.id())
                                                        && o.position().distanceSquared(r.position()) < REACH * REACH).count();
            assertEquals(counted, indexed.countCloserThan(EntityType.PREY, REACH));
        }
    }

    @Test
    void aPerceptionRefusesWhatItsEntityCannotSense() {
        var perception = Perception.of(BubbleSnapshot.of(List.of(), 45f), "e", new Point3f(), RADIUS, 1L, 1L);
        assertThrows(IllegalArgumentException.class, () -> perception.nearestAndOthers(EntityType.PREY, 0, REACH, RADIUS));
        assertThrows(IllegalArgumentException.class, () -> perception.nearestAndOthers(EntityType.PREY, K, REACH, RADIUS + 1f));
        assertThrows(IllegalArgumentException.class, () -> perception.nearestAndOthers(EntityType.PREY, K, REACH, REACH - 1f));
        assertThrows(IllegalArgumentException.class, () -> perception.countCloserThan(EntityType.PREY, RADIUS + 1f));
    }
}
