/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostMergedSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Luciferase-ewa3t: {@link Perception} returns the same lists in the same order as when it sorted every result by id
 * with a string comparator, whatever the source: a bare source, a snapshot, or a snapshot merged with ghosts. Positions
 * on a lattice give many equal distances, so the id tie-break of {@code nearest} is exercised.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PerceptionIdOrderTest {

    private static final Comparator<EntityRecord> BY_ID = Comparator.comparing(EntityRecord::id);

    private static EntityRecord record(String id, float x, float y, float z) {
        return new EntityRecord(id, new Point3f(x, y, z), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 30f);
    }

    /** Ids of two shapes: a UUID string, and a long shared prefix that differs in the last characters. */
    private static String id(Random rng, int i) {
        return i % 3 == 0 ? "0123456789abcdef0123456789abcdef0123" + Integer.toString(rng.nextInt(1 << 20), 36) + i
                          : new UUID(rng.nextLong(), rng.nextLong()).toString();
    }

    /** Positions on a lattice of step 5, so many pairs are the same distance apart. */
    private static List<EntityRecord> lattice(Random rng, int n, int cells) {
        var records = new ArrayList<EntityRecord>();
        for (int i = 0; i < n; i++) {
            records.add(record(id(rng, i), 5f * rng.nextInt(cells), 5f * rng.nextInt(cells), 5f * rng.nextInt(cells)));
        }
        Collections.shuffle(records, rng);
        return records;
    }

    private static float d2(EntityRecord r, Point3f p) {
        float dx = r.position().x - p.x, dy = r.position().y - p.y, dz = r.position().z - p.z;
        return dx * dx + dy * dy + dz * dz;
    }

    /** What Perception.withinRadius answered before: gather within, sort by id. */
    private static List<EntityRecord> oldWithinRadius(List<EntityRecord> universe, Point3f p, float radius) {
        var found = new ArrayList<EntityRecord>();
        for (var r : universe) {
            if (d2(r, p) <= radius * radius) {
                found.add(r);
            }
        }
        found.sort(BY_ID);
        return found;
    }

    /** What Perception.nearest answered before: sort by distance then id, take k, sort by id. */
    private static List<EntityRecord> oldNearest(List<EntityRecord> universe, Point3f p, int k, float radius) {
        var found = new ArrayList<EntityRecord>();
        for (var r : universe) {
            if (d2(r, p) <= radius * radius) {
                found.add(r);
            }
        }
        found.sort(Comparator.<EntityRecord>comparingDouble(r -> d2(r, p)).thenComparing(EntityRecord::id));
        var kept = new ArrayList<>(found.subList(0, Math.min(k, found.size())));
        kept.sort(BY_ID);
        return kept;
    }

    private static void check(Perception.Source source, List<EntityRecord> universe, long seed) {
        var rng = new Random(seed);
        for (int q = 0; q < 60; q++) {
            var p = new Point3f(5f * rng.nextInt(8), 5f * rng.nextInt(8), 5f * rng.nextInt(8));
            float radius = 5f + 5f * rng.nextInt(5);
            int k = 1 + rng.nextInt(25);
            var perception = Perception.of(source, "self", p, 30f, 1L, 7L);

            var within = perception.withinRadius(radius);
            var expectedWithin = oldWithinRadius(universe, p, radius);
            assertEquals(expectedWithin.stream().map(EntityRecord::id).toList(), within.stream().map(EntityRecord::id).toList(),
                         "withinRadius query " + q);

            var nearest = perception.nearest(k, radius);
            var expectedNearest = oldNearest(universe, p, k, radius);
            assertEquals(expectedNearest.stream().map(EntityRecord::id).toList(), nearest.stream().map(EntityRecord::id).toList(),
                         "nearest query " + q + " k=" + k);
        }
    }

    @Test
    void aBareSourceInAnyOrderIsSortedById() {
        var universe = lattice(new Random(1L), 400, 8);
        var shuffled = new ArrayList<>(universe);
        Collections.shuffle(shuffled, new Random(2L));

        check((c, r) -> new ArrayList<>(shuffled), universe, 10L);
    }

    @Test
    void aSnapshotIsAnsweredInIdOrderWithoutASort() {
        var universe = lattice(new Random(3L), 500, 8);
        var snapshot = BubbleSnapshot.of(universe, 30f);

        check(snapshot, snapshot.records(), 11L);
        // The records a result holds are the snapshot's own.
        var result = Perception.of(snapshot, "self", new Point3f(20f, 20f, 20f), 30f, 1L, 7L).withinRadius(10f);
        for (var r : result) {
            assertSame(r, snapshot.atRank(rankOf(snapshot, r.id())));
        }
    }

    /** A behaviour cannot change the list it is given, whatever the source (Luciferase-rfxk9 removed the copy). */
    @Test
    void theResultOfAQueryCannotBeModified() {
        var universe = lattice(new Random(6L), 80, 4);
        var owned = BubbleSnapshot.of(universe.subList(0, 60), 30f);
        var ghosts = BubbleSnapshot.of(universe.subList(60, 80), 30f);
        var none = BubbleSnapshot.of(List.of(), 30f);
        Perception.Source[] sources = { (c, r) -> new ArrayList<>(universe), owned, new GhostMergedSource(owned, ghosts),
                                        new GhostMergedSource(owned, none), none };
        for (int i = 0; i < sources.length; i++) {
            var perception = Perception.of(sources[i], "self", new Point3f(5f, 5f, 5f), 30f, 1L, 7L);
            for (var result : List.of(perception.withinRadius(30f), perception.nearest(5, 30f))) {
                var extra = record("x", 0f, 0f, 0f);
                assertThrows(UnsupportedOperationException.class, () -> result.add(extra), "add, source " + i);
                assertThrows(UnsupportedOperationException.class, () -> result.removeIf(r -> true) , "removeIf, source " + i);
                assertThrows(UnsupportedOperationException.class, () -> result.sort(BY_ID), "sort, source " + i);
            }
        }
    }

    private static int rankOf(BubbleSnapshot snapshot, String id) {
        for (int rank = 0; rank < snapshot.size(); rank++) {
            if (snapshot.atRank(rank).id().equals(id)) {
                return rank;
            }
        }
        throw new AssertionError(id);
    }

    @Test
    void aSnapshotMergedWithGhostsIsAnsweredInIdOrder() {
        var rng = new Random(5L);
        var all = lattice(rng, 600, 8);
        var owned = new ArrayList<EntityRecord>();
        var ghosts = new ArrayList<EntityRecord>();
        for (int i = 0; i < all.size(); i++) {
            (i % 3 == 0 ? ghosts : owned).add(all.get(i));
        }
        // An id on both sides: the owned record is the one the union holds.
        var shadowed = ghosts.get(0);
        owned.add(record(shadowed.id(), 1f, 1f, 1f));
        var universe = new ArrayList<>(owned);
        for (var g : ghosts) {
            if (!g.id().equals(shadowed.id())) {
                universe.add(g);
            }
        }
        var source = new GhostMergedSource(BubbleSnapshot.ofOwned(new ArrayList<>(owned), 30f),
                                           BubbleSnapshot.ofOwned(new ArrayList<>(ghosts), 30f));

        check(source, universe, 12L);
    }
}
