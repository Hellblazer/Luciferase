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
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 1c (Luciferase-rfxk9.3): the perception enforces the declared sensing radius, anchors queries at
 * the entity, returns results in id order with id tie-breaks, and supplies a stream that depends only on
 * (seed, id, tick).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PerceptionTest {

    private static final Point3f ORIGIN = new Point3f(500f, 500f, 500f);

    private static EnhancedBubble bubble() {
        return new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16);
    }

    private static List<String> ids(List<EntityRecord> records) {
        return records.stream().map(EntityRecord::id).toList();
    }

    // ---- Scenario 4: a query wider than the declared radius is refused, with both numbers ----------------

    @Test
    void aQueryWiderThanTheDeclaredRadiusIsRefusedAndNamesBothNumbers() {
        var perception = Perception.of(bubble(), "e", ORIGIN, 42f, 5L, 7L);

        var withinRadius = assertThrows(IllegalArgumentException.class, () -> perception.withinRadius(50f));
        assertTrue(withinRadius.getMessage().contains("50.0"), withinRadius.getMessage());
        assertTrue(withinRadius.getMessage().contains("42.0"), withinRadius.getMessage());

        var nearest = assertThrows(IllegalArgumentException.class, () -> perception.nearest(20, 45f));
        assertTrue(nearest.getMessage().contains("45.0") && nearest.getMessage().contains("42.0"), nearest.getMessage());

        assertDoesNotThrow(() -> perception.withinRadius(42f), "a query exactly as wide as the declared radius is allowed");
        assertDoesNotThrow(() -> perception.nearest(3, 10f));
    }

    @Test
    void aRadiusThatIsNotPositiveIsRefused() {
        var perception = Perception.of(bubble(), "e", ORIGIN, 42f, 0L, 0L);
        assertThrows(IllegalArgumentException.class, () -> perception.withinRadius(0f));
        assertThrows(IllegalArgumentException.class, () -> perception.withinRadius(-1f));
        assertThrows(IllegalArgumentException.class, () -> perception.withinRadius(Float.NaN));
        assertThrows(IllegalArgumentException.class, () -> perception.nearest(0, 10f));
        assertThrows(IllegalArgumentException.class, () -> perception.nearest(5, 0f));
    }

    // ---- S-A: queries are anchored at the entity ----------------------------------------------------------

    /** There is no point parameter: a query is measured from the entity's own position, so reach is at most r(e). */
    @Test
    void queriesAreMeasuredFromTheEntitysOwnPosition() {
        var bubble = bubble();
        bubble.addEntity("near", new Point3f(510f, 500f, 500f), EntityType.PREY);   // 10 from the entity
        bubble.addEntity("edge", new Point3f(500f, 500f, 520f), EntityType.PREY);   // 20 from the entity
        bubble.addEntity("far", new Point3f(500f, 560f, 500f), EntityType.PREY);    // 60 from the entity

        var perception = Perception.of(bubble, "e", ORIGIN, 25f, 0L, 0L);

        assertEquals(List.of("edge", "near"), ids(perception.withinRadius(25f)));
        assertEquals(List.of("near"), ids(perception.withinRadius(15f)));
        // The one place a point could have been taken from is the perception's own position.
        assertEquals(ORIGIN, perception.position());
        assertNotSame(perception.position(), perception.position(), "position() returns a copy");
        assertEquals(List.of("edge", "near"), ids(perception.nearest(10, 25f)));
    }

    // ---- Zero radius: its own bubble, any radius, no ghosts -------------------------------------------------

    @Test
    void aZeroRadiusPerceptionAnswersAQueryOfAnyRadiusFromItsOwnBubble() {
        var bubble = bubble();
        bubble.addEntity("a", new Point3f(520f, 500f, 500f), EntityType.PREY);
        bubble.addEntity("b", new Point3f(500f, 700f, 500f), EntityType.PREY);

        var perception = Perception.of(bubble, "e", ORIGIN, 0f, 0L, 0L);

        assertEquals(List.of("a"), ids(perception.withinRadius(30f)));
        assertEquals(List.of("a", "b"), ids(perception.withinRadius(500f)), "no refusal at zero: it is a bubble-only perception");
        assertEquals(List.of("a", "b"), ids(perception.nearest(5, 500f)));
    }

    /**
     * A zero-radius perception hands the radius it was asked for to its source, from the entity's own position:
     * it neither refuses nor clamps. (A wider source, such as step 3's ghosts, is not added for radius zero.)
     */
    @Test
    void aZeroRadiusPerceptionPassesTheRequestedRadiusAndTheAnchorToItsSource() {
        var asked = new ArrayList<Object[]>();
        var perception = Perception.of((center, radius) -> {
            asked.add(new Object[] { new Point3f(center), radius });
            return List.of();
        }, "e", ORIGIN, 0f, 0L, 0L);

        perception.withinRadius(500f);
        perception.nearest(3, 700f);

        assertEquals(2, asked.size());
        assertEquals(ORIGIN, asked.get(0)[0]);
        assertEquals(500f, asked.get(0)[1]);
        assertEquals(ORIGIN, asked.get(1)[0]);
        assertEquals(700f, asked.get(1)[1]);
    }

    /** The bound is the perception's own: a source that returns an entity beyond the radius does not get it through. */
    @Test
    void aSourceThatReturnsEntitiesBeyondTheRadiusDoesNotGetThemThrough() {
        var tooFar = List.of(record("near", 10f), record("edge", 25f), record("far", 26f), record("farther", 200f));
        var perception = Perception.of((center, radius) -> tooFar, "e", ORIGIN, 25f, 0L, 0L);

        assertEquals(List.of("edge", "near"), ids(perception.withinRadius(25f)));
        assertEquals(List.of("near"), ids(perception.withinRadius(20f)));
        assertEquals(List.of("edge", "near"), ids(perception.nearest(10, 25f)));
        assertEquals(List.of("near"), ids(perception.nearest(10, 20f)));

        var zero = Perception.of((center, radius) -> tooFar, "e", ORIGIN, 0f, 0L, 0L);
        assertEquals(List.of("edge", "near"), ids(zero.withinRadius(25f)), "also at radius zero: the query radius bounds it");
    }

    // ---- Ordering -----------------------------------------------------------------------------------------

    @Test
    void resultsComeBackInIdOrderWhateverOrderTheStoreHoldsThem() {
        var rng = new Random(11);
        var points = new ArrayList<EntityRecord>();
        for (int i = 0; i < 40; i++) {
            points.add(new EntityRecord("id-" + String.format("%02d", i),
                                        new Point3f(500f + rng.nextFloat() * 30f, 500f + rng.nextFloat() * 30f, 500f), EntityType.PREY, 0L));
        }
        var expected = points.stream().map(EntityRecord::id).sorted().toList();
        for (int shuffle = 0; shuffle < 5; shuffle++) {
            var order = new ArrayList<>(points);
            Collections.shuffle(order, new Random(shuffle));
            var perception = Perception.of((c, r) -> order, "e", ORIGIN, 100f, 0L, 0L);
            assertEquals(expected, ids(perception.withinRadius(100f)));
            assertEquals(expected.subList(0, 40), ids(perception.nearest(40, 100f)));
        }
    }

    /** Two entities at the same distance: the k that is kept is the lower ids, and the same whichever order the store lists them. */
    @Test
    void distanceTiesAreBrokenOnTheId() {
        var tied = List.of(record("c", 10f), record("a", 10f), record("d", 10f), record("b", 10f), record("far", 30f));
        var reversed = new ArrayList<>(tied);
        Collections.reverse(reversed);

        for (var order : List.of(tied, reversed)) {
            var perception = Perception.of((c, r) -> order, "e", ORIGIN, 100f, 0L, 0L);
            assertEquals(List.of("a", "b"), ids(perception.nearest(2, 100f)), "two of four tied at 10: the lower ids");
            assertEquals(List.of("a", "b", "c", "d"), ids(perception.nearest(4, 100f)));
            assertEquals(List.of("a", "b", "c", "d", "far"), ids(perception.nearest(5, 100f)));
        }
    }

    /** Inserting the same entities in two different orders gives equal results, from the bubble itself. */
    @Test
    void insertingTheSameEntitiesInTwoOrdersGivesEqualResults() {
        var entities = new ArrayList<EntityRecord>();
        var rng = new Random(3);
        for (int i = 0; i < 60; i++) {
            entities.add(new EntityRecord("e-" + i, new Point3f(480f + rng.nextFloat() * 40f, 480f + rng.nextFloat() * 40f,
                                                                480f + rng.nextFloat() * 40f), EntityType.PREY, 0L));
        }
        var forward = bubble();
        var backward = bubble();
        for (var e : entities) {
            forward.addEntity(e.id(), e.position(), e.content());
        }
        for (var e : entities.reversed()) {
            backward.addEntity(e.id(), e.position(), e.content());
        }

        var a = Perception.of(forward, "self", ORIGIN, 42f, 1L, 1L);
        var b = Perception.of(backward, "self", ORIGIN, 42f, 1L, 1L);
        assertEquals(ids(a.withinRadius(42f)), ids(b.withinRadius(42f)));
        assertEquals(ids(a.nearest(20, 42f)), ids(b.nearest(20, 42f)));
        assertFalse(a.withinRadius(42f).isEmpty());
    }

    /** The k nearest are chosen from everything in range before they are cut: the result is not the first k found. */
    @Test
    void nearestChoosesTheKNearestOfEverythingInRange() {
        var bubble = bubble();
        for (int i = 0; i < 30; i++) {
            bubble.addEntity("n" + String.format("%02d", i), new Point3f(500f + i + 1, 500f, 500f), EntityType.PREY);
        }
        var perception = Perception.of(bubble, "e", ORIGIN, 100f, 0L, 0L);

        assertEquals(List.of("n00", "n01", "n02"), ids(perception.nearest(3, 100f)));
        assertEquals(List.of("n00", "n01", "n02", "n03", "n04"), ids(perception.nearest(5, 6.5f)),
                     "within 6.5 only 6 candidates exist; five nearest of them");
        assertEquals(6, perception.nearest(50, 6.5f).size(), "fewer than k in range returns what there is");
    }

    // ---- Pack hunters: the capped 20-nearest equals the old filtered result ---------------------------------

    /**
     * The old query was kNearestNeighbors(position, 20) with no radius, with everything beyond the radius
     * dropped afterwards. Capping at the radius first gives the same set: the twenty nearest overall, filtered,
     * are the twenty nearest within the radius.
     */
    @Test
    void theCapped20NearestEqualsTheOldFilteredResultOnASeededPopulation() {
        for (long seed = 1; seed <= 5; seed++) {
            var bubble = bubble();
            var rng = new Random(seed);
            for (int i = 0; i < 400; i++) {
                bubble.addEntity("p" + i, new Point3f(300f + rng.nextFloat() * 400f, 300f + rng.nextFloat() * 400f,
                                                      300f + rng.nextFloat() * 400f), i % 5 == 0 ? EntityType.PREDATOR : EntityType.PREY);
            }
            var at = new Point3f(500f, 500f, 500f);
            bubble.addEntity("hunter", at, EntityType.PREDATOR);
            float radius = 45f;

            var old = new ArrayList<EntityRecord>();
            for (var n : bubble.kNearestNeighbors(at, 20)) {
                float dx = n.position().x - at.x, dy = n.position().y - at.y, dz = n.position().z - at.z;
                if (dx * dx + dy * dy + dz * dz <= radius * radius) {
                    old.add(n);
                }
            }
            old.sort(java.util.Comparator.comparing(EntityRecord::id));

            var capped = Perception.of(bubble, "hunter", at, radius, 0L, 0L).nearest(20, radius);
            assertEquals(ids(old), ids(capped), "seed " + seed);
            assertTrue(capped.stream().anyMatch(r -> r.id().equals("hunter")), "the entity itself counts among the 20, as before");
        }
    }

    // ---- Streams -----------------------------------------------------------------------------------------

    @Test
    void theStreamDependsOnlyOnSeedIdAndTick() {
        // The same entity in two different bubbles, with different neighbours, draws the same values.
        var busy = bubble();
        busy.addEntity("x", new Point3f(505f, 500f, 500f), EntityType.PREY);
        var empty = bubble();

        var a = Perception.of(busy, "entity-1", ORIGIN, 42f, 9L, 77L);
        var b = Perception.of(empty, "entity-1", new Point3f(10f, 10f, 10f), 0f, 9L, 77L);
        assertEquals(draws(a, 8), draws(b, 8));
        assertSame(a.random(), a.random(), "successive calls share one stream");

        // Changing any one of the three changes the stream.
        var base = draws(Perception.of(empty, "entity-1", ORIGIN, 0f, 9L, 77L), 4);
        assertNotEquals(base, draws(Perception.of(empty, "entity-2", ORIGIN, 0f, 9L, 77L), 4));
        assertNotEquals(base, draws(Perception.of(empty, "entity-1", ORIGIN, 0f, 10L, 77L), 4));
        assertNotEquals(base, draws(Perception.of(empty, "entity-1", ORIGIN, 0f, 9L, 78L), 4));
        assertEquals(9L, a.tick());
    }

    @Test
    void theStreamSeedDoesNotDependOnTheJvm() {
        // A fixed input has a fixed seed: a hash that used identityHashCode or a salted hash would not pass this.
        assertEquals(Perception.streamSeed(42L, "abc", 3L), Perception.streamSeed(42L, "abc", 3L));
        assertEquals(8212955128326859619L, Perception.streamSeed(42L, "abc", 3L),
                     "pinned: if this moves, every seeded trajectory moves");
    }

    // ---- The five-argument adapter -------------------------------------------------------------------------------

    @Test
    void theOwnBubbleAdapterHasNoStreamUnlessGivenOne() {
        var plain = Perception.ownBubble(bubble(), "e", ORIGIN, 0f);
        assertThrows(UnsupportedOperationException.class, plain::random);
        assertEquals(0L, plain.tick());

        var shared = new Random(5);
        var withStream = Perception.ownBubble(bubble(), "e", ORIGIN, 0f, shared);
        assertSame(shared, withStream.random(), "the legacy path draws from the behaviour's own Random, as it always did");
    }

    private static EntityRecord record(String id, float x) {
        return new EntityRecord(id, new Point3f(500f + x, 500f, 500f), EntityType.PREY, 0L);
    }

    private static List<Float> draws(Perception p, int n) {
        var out = new ArrayList<Float>();
        for (int i = 0; i < n; i++) {
            out.add(p.random().nextFloat());
        }
        return out;
    }
}
