/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Luciferase-ewa3t: a result that mixes a bubble's own records with ghosts is in id order, with the owned record
 * winning an id both hold, and one ghost returned for an id several ghosts hold. The reference is what the merged
 * source answered before ranks: the owned answer plus the ghosts not owned, one per id, sorted by id.
 * Where several ghosts hold one id the reference takes the first given, which is not the old rule (first in grid order);
 * the random test compares ids only, and {@code severalGhostsOfOneIdReturnOne} covers which ghost is returned.
 */
@Timeout(60)
class GhostMergedSourceRankTest {

    private static final String LONG_PREFIX = "0123456789abcdef0123456789abcdef0123";

    private static EntityRecord record(String id, float x, float y, float z) {
        return new EntityRecord(id, new Point3f(x, y, z), EntityType.PREY, 0L, new Vector3f(), EntityType.PREY, 42f);
    }

    private static GhostMergedSource source(List<EntityRecord> owned, List<EntityRecord> ghosts) {
        return new GhostMergedSource(BubbleSnapshot.ofOwned(new ArrayList<>(owned), 20f),
                                     BubbleSnapshot.ofOwned(new ArrayList<>(ghosts), 20f));
    }

    private static List<EntityRecord> within(List<EntityRecord> records, Point3f c, float radius) {
        var found = new ArrayList<EntityRecord>();
        float limit = radius * radius;
        for (var r : records) {
            float dx = r.position().x - c.x, dy = r.position().y - c.y, dz = r.position().z - c.z;
            if (dx * dx + dy * dy + dz * dz <= limit) {
                found.add(r);
            }
        }
        return found;
    }

    /** The old merge: owned in range, plus each in-range ghost whose id is not owned, once; then sorted by id. */
    private static List<EntityRecord> reference(List<EntityRecord> owned, List<EntityRecord> ghosts, Point3f c,
                                                float radius) {
        var ownedIds = new HashSet<String>();
        owned.forEach(r -> ownedIds.add(r.id()));
        var found = new ArrayList<>(within(owned, c, radius));
        var seen = new HashSet<String>();
        for (var g : within(ghosts, c, radius)) {
            if (!ownedIds.contains(g.id()) && seen.add(g.id())) {
                found.add(g);
            }
        }
        found.sort(Comparator.comparing(EntityRecord::id));
        return found;
    }

    private static String id(Random rng, int i) {
        return i % 4 == 0 ? LONG_PREFIX + (char) ('a' + i % 26) + i : new UUID(rng.nextLong(), rng.nextLong()).toString();
    }

    @Test
    void aMergedResultIsInIdOrderWhenOwnedAndGhostIdsInterleave() {
        var owned = List.of(record("b", 0f, 0f, 0f), record("d", 1f, 0f, 0f), record("f", 2f, 0f, 0f));
        var ghosts = List.of(record("e", 3f, 0f, 0f), record("a", 4f, 0f, 0f), record("g", 5f, 0f, 0f),
                             record("c", 6f, 0f, 0f));

        var result = source(owned, ghosts).within(new Point3f(3f, 0f, 0f), 10f);

        assertEquals(List.of("a", "b", "c", "d", "e", "f", "g"), result.stream().map(EntityRecord::id).toList());
    }

    @Test
    void idsThatDifferOnlyLateInTheStringAreMergedInOrder() {
        var owned = List.of(record(LONG_PREFIX + "m", 0f, 0f, 0f), record(LONG_PREFIX + "p", 1f, 0f, 0f));
        var ghosts = List.of(record(LONG_PREFIX + "o", 2f, 0f, 0f), record(LONG_PREFIX + "n", 3f, 0f, 0f),
                             record(LONG_PREFIX + "q", 4f, 0f, 0f));

        var result = source(owned, ghosts).within(new Point3f(2f, 0f, 0f), 10f);

        assertEquals(List.of("m", "n", "o", "p", "q").stream().map(s -> LONG_PREFIX + s).toList(),
                     result.stream().map(EntityRecord::id).toList());
    }

    @Test
    void anOwnedIdWinsAndTheGhostOfItIsDroppedWhateverItsPosition() {
        var owned = List.of(record("b", 0f, 0f, 0f), record("c", 1f, 0f, 0f));
        var ghosts = List.of(record("b", 2f, 0f, 0f), record("a", 3f, 0f, 0f), record("c", 4f, 0f, 0f));
        var source = source(owned, ghosts);

        var result = source.within(new Point3f(2f, 0f, 0f), 10f);

        assertEquals(List.of("a", "b", "c"), result.stream().map(EntityRecord::id).toList());
        assertEquals(0f, result.get(1).position().x);
        assertEquals(1f, result.get(2).position().x);
        // The owned "b" and "c" are out of range of this query; the ghost of "c" is in range and is still dropped.
        var far = source.within(new Point3f(3.5f, 0f, 0f), 0.6f);
        assertEquals(List.of("a"), far.stream().map(EntityRecord::id).toList());
    }

    @Test
    void severalGhostsOfOneIdReturnOne() {
        var owned = List.of(record("a", 0f, 0f, 0f), record("z", 1f, 0f, 0f));
        var ghosts = List.of(record("m", 2f, 0f, 0f), record("m", 3f, 0f, 0f), record("m", 4f, 0f, 0f));

        var result = source(owned, ghosts).within(new Point3f(3f, 0f, 0f), 10f);

        assertEquals(List.of("a", "m", "z"), result.stream().map(EntityRecord::id).toList());
        // Only the later ghost of "m" is in range here: it is the one returned.
        var narrow = source(owned, ghosts).within(new Point3f(4f, 0f, 0f), 0.5f);
        assertEquals(1, narrow.size());
        assertEquals(4f, narrow.get(0).position().x);
    }

    @Test
    void withNoGhostsTheResultIsTheOwnedResult() {
        var owned = List.of(record("c", 0f, 0f, 0f), record("a", 1f, 0f, 0f), record("b", 2f, 0f, 0f));

        var result = source(owned, List.of()).within(new Point3f(1f, 0f, 0f), 10f);

        assertEquals(List.of("a", "b", "c"), result.stream().map(EntityRecord::id).toList());
    }

    @Test
    void withNoOwnedRecordsTheResultIsTheGhosts() {
        var ghosts = List.of(record("c", 0f, 0f, 0f), record("a", 1f, 0f, 0f), record("b", 2f, 0f, 0f));

        var result = source(List.of(), ghosts).within(new Point3f(1f, 0f, 0f), 10f);

        assertEquals(List.of("a", "b", "c"), result.stream().map(EntityRecord::id).toList());
    }

    @Test
    void randomOwnedAndGhostPopulationsMergeAsTheOldMergeThenSortDid() {
        var rng = new Random(20261220L);
        float[] radii = { 4f, 12f, 25f, 300f };
        for (int round = 0; round < 12; round++) {
            var owned = new ArrayList<EntityRecord>();
            var ghosts = new ArrayList<EntityRecord>();
            var pool = new ArrayList<String>();
            for (int i = 0; i < 300; i++) {
                pool.add(id(rng, i));
            }
            for (var id : pool) {
                float x = rng.nextFloat() * 50f, y = rng.nextFloat() * 50f, z = rng.nextFloat() * 50f;
                switch (rng.nextInt(5)) {
                    case 0, 1 -> owned.add(record(id, x, y, z));
                    case 2 -> ghosts.add(record(id, x + 50f, y, z));
                    case 3 -> { // an id held on both sides
                        owned.add(record(id, x, y, z));
                        ghosts.add(record(id, rng.nextFloat() * 100f, y, z));
                    }
                    default -> { // several ghosts of one id
                        ghosts.add(record(id, x + 20f, y, z));
                        ghosts.add(record(id, x + 40f, y, z));
                    }
                }
            }
            Collections.shuffle(owned, rng);
            Collections.shuffle(ghosts, rng);
            var source = source(owned, ghosts);
            for (int q = 0; q < 40; q++) {
                var c = new Point3f(rng.nextFloat() * 100f, rng.nextFloat() * 50f, rng.nextFloat() * 50f);
                float radius = radii[q % radii.length];
                var actual = source.within(c, radius);
                var expected = reference(owned, ghosts, c, radius);

                assertEquals(expected.stream().map(EntityRecord::id).toList(), actual.stream().map(EntityRecord::id).toList(),
                             "round " + round + " query " + q);
                // The ids are unique, so the record of an id is the owned one when the id is owned. Compare positions for the ghost duplicates.
                for (int i = 0; i < expected.size(); i++) {
                    var e = expected.get(i);
                    var a = actual.get(i);
                    if (owned.stream().anyMatch(o -> o.id().equals(e.id()))) {
                        assertEquals(e.position(), a.position(), "the owned record is returned for " + e.id());
                    }
                }
                assertEquals(actual, source.withinInIdOrder(c, radius));
            }
        }
    }
}
