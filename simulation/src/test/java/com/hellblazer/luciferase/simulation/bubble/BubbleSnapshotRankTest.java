/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-ewa3t: a snapshot orders its records by id once and gives each an int rank, so a query result is in id
 * order without comparing ids. The reference throughout is the order Perception used to produce: gather, then a stable
 * sort with {@code Comparator.comparing(EntityRecord::id)}.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BubbleSnapshotRankTest {

    private static final String LONG_PREFIX = "0123456789abcdef0123456789abcdef0123";

    private static EntityRecord record(String id, float x, float y, float z) {
        return new EntityRecord(id, new Point3f(x, y, z), EntityType.PREY, 0L, new Vector3f(1, 2, 3), EntityType.PREY, 42f);
    }

    /** UUID-string ids and ids that share a 36-character prefix and differ only in the last characters, shuffled. */
    private static List<EntityRecord> population(long seed, int n, float edge) {
        var rng = new Random(seed);
        var records = new ArrayList<EntityRecord>();
        for (int i = 0; i < n; i++) {
            var id = i % 3 == 0 ? LONG_PREFIX + Integer.toString(1000 + rng.nextInt(9000), 36) + i
                                : new UUID(rng.nextLong(), rng.nextLong()).toString();
            records.add(record(id, rng.nextFloat() * edge, rng.nextFloat() * edge, rng.nextFloat() * edge));
        }
        Collections.shuffle(records, rng);
        return records;
    }

    private static List<EntityRecord> reference(List<EntityRecord> records, Point3f c, float radius) {
        var found = new ArrayList<EntityRecord>();
        float limit = radius * radius;
        for (var r : records) {
            float dx = r.position().x - c.x, dy = r.position().y - c.y, dz = r.position().z - c.z;
            if (dx * dx + dy * dy + dz * dz <= limit) {
                found.add(r);
            }
        }
        found.sort(Comparator.comparing(EntityRecord::id));
        return found;
    }

    @Test
    void ranksAreThePlacesInIdOrder() {
        var records = population(7L, 600, 100f);
        var snapshot = BubbleSnapshot.of(records, 20f);

        assertEquals(records.size(), snapshot.size());
        var seen = new HashSet<String>();
        for (int rank = 0; rank < snapshot.size(); rank++) {
            var id = snapshot.atRank(rank).id();
            assertTrue(seen.add(id));
            if (rank > 0) {
                assertTrue(snapshot.atRank(rank - 1).id().compareTo(id) < 0,
                           "rank " + rank + " is not after rank " + (rank - 1));
            }
        }
        var sortedIds = records.stream().map(EntityRecord::id).sorted().toList();
        var rankedIds = new ArrayList<String>();
        for (int rank = 0; rank < snapshot.size(); rank++) {
            rankedIds.add(snapshot.atRank(rank).id());
        }
        assertEquals(sortedIds, rankedIds);
    }

    @Test
    void idsThatDifferOnlyInTheLastCharacterAreRankedByThatCharacter() {
        var records = new ArrayList<EntityRecord>();
        for (char c : "zyxwvutsrqponmlkjihgfedcba".toCharArray()) {
            records.add(record(LONG_PREFIX + c, c, 0f, 0f));
        }
        var snapshot = BubbleSnapshot.of(records, 5f);

        for (int rank = 0; rank < 26; rank++) {
            assertEquals(LONG_PREFIX + (char) ('a' + rank), snapshot.atRank(rank).id());
        }
        var result = snapshot.within(new Point3f(110f, 0f, 0f), 5f);
        var expected = new ArrayList<String>();
        for (char c = 'i'; c <= 's'; c++) {
            expected.add(LONG_PREFIX + c);
        }
        assertEquals(expected, result.stream().map(EntityRecord::id).toList());
    }

    @Test
    void aQueryReturnsTheSameRecordsInTheSameOrderAsGatherThenSortById() {
        var records = population(11L, 800, 120f);
        var snapshot = BubbleSnapshot.of(records, 15f);
        var rng = new Random(99L);
        // Small radii use the cubes; the largest touches more cubes than are occupied and tests every record.
        float[] radii = { 3f, 15f, 30f, 60f, 400f };
        for (int q = 0; q < 250; q++) {
            var c = new Point3f(rng.nextFloat() * 120f, rng.nextFloat() * 120f, rng.nextFloat() * 120f);
            float radius = radii[q % radii.length];
            var expected = reference(snapshot.records(), c, radius);
            var actual = snapshot.within(c, radius);

            assertEquals(expected.size(), actual.size(), "query " + q);
            for (int i = 0; i < expected.size(); i++) {
                assertSame(expected.get(i), actual.get(i), "query " + q + " position " + i);
            }
            assertEquals(actual, snapshot.withinInIdOrder(c, radius));
        }
    }

    @Test
    void withinRanksAreAscendingAndNameTheRecordsWithinReturns() {
        var snapshot = BubbleSnapshot.of(population(5L, 500, 80f), 10f);
        var rng = new Random(3L);
        for (int q = 0; q < 100; q++) {
            var c = new Point3f(rng.nextFloat() * 80f, rng.nextFloat() * 80f, rng.nextFloat() * 80f);
            float radius = 5f + rng.nextFloat() * 40f;
            var ranks = snapshot.withinRanks(c, radius);
            var records = snapshot.within(c, radius);

            assertEquals(records.size(), ranks.length);
            for (int i = 0; i < ranks.length; i++) {
                assertSame(records.get(i), snapshot.atRank(ranks[i]));
                if (i > 0) {
                    assertTrue(ranks[i - 1] < ranks[i]);
                }
            }
        }
    }

    @Test
    void recordsWithEqualIdsKeepTheOrderTheyWereGiven() {
        var first = record("same", 1f, 0f, 0f);
        var second = record("same", 2f, 0f, 0f);
        var third = record("same", 3f, 0f, 0f);
        var other = record("a", 50f, 0f, 0f);
        var snapshot = BubbleSnapshot.of(List.of(second, other, first, third), 10f);

        assertEquals("a", snapshot.atRank(0).id());
        // of(...) copies the records, so compare positions: the three "same" records are in the order given.
        assertEquals(2f, snapshot.atRank(1).position().x);
        assertEquals(1f, snapshot.atRank(2).position().x);
        assertEquals(3f, snapshot.atRank(3).position().x);
    }

    /**
     * Luciferase-rfxk9: a query's hits are put into rank order by sweeping a set of 64-bit words, so the sizes around a
     * word's end are where a rank could be lost: every one is returned, in id order, whether the cubes or the records
     * are walked.
     */
    @Test
    void everyRankIsReturnedInOrderAtTheSizesAroundAWordBoundary() {
        for (int n : new int[] { 1, 63, 64, 65, 127, 128, 129, 192, 700 }) {
            var records = population(n, n, 100f);
            var centre = new Point3f(50f, 50f, 50f);
            // A side of 100 gives at most 8 cubes, so the cubes are walked; a side of 1 gives more cubes than records.
            for (float side : new float[] { 100f, 1f }) {
                var snapshot = BubbleSnapshot.of(records, side);
                var expected = reference(snapshot.records(), centre, 200f);
                assertEquals(n, expected.size(), "the radius covers every record");
                var found = new ArrayList<EntityRecord>();
                int tested = snapshot.within(centre, 200f, found);
                assertEquals(n, tested, "every record is tested once, n " + n + " side " + side);
                assertEquals(expected, found, "n " + n + " side " + side);
                var ranks = snapshot.withinRanks(centre, 200f);
                assertEquals(n, ranks.length);
                for (int i = 0; i < n; i++) {
                    assertEquals(i, ranks[i], "n " + n + " side " + side);
                }
            }
        }
    }

    /**
     * Luciferase-rfxk9: the count of records a query tests, and the records it returns, over seeded queries that walk
     * the cubes and queries that walk every record. The expected figures were computed on the code that gathered ranks
     * in cube order and sorted them.
     */
    @Test
    void theRecordsTestedAndReturnedAreUnchanged() {
        var snapshot = BubbleSnapshot.of(population(23L, 900, 200f), 12f);
        var rng = new Random(8L);
        long tested = 0;
        long digest = 0xCBF29CE484222325L;
        for (int q = 0; q < 2000; q++) {
            var c = new Point3f(rng.nextFloat() * 260f - 30f, rng.nextFloat() * 260f - 30f, rng.nextFloat() * 260f - 30f);
            float radius = q % 5 == 0 ? 500f : rng.nextFloat() * 40f;
            var found = new ArrayList<EntityRecord>();
            int visited = snapshot.within(c, radius, found);
            tested += visited;
            digest = (digest ^ visited) * 0x100000001B3L;
            for (int rank : snapshot.withinRanks(c, radius)) {
                digest = (digest ^ rank) * 0x100000001B3L;
            }
            digest = (digest ^ found.size()) * 0x100000001B3L;
        }
        assertEquals(377756L, tested, "records tested over all queries");
        assertEquals(-4776903155731596882L, digest, "tested counts and ranks, query by query");
    }

    @Test
    void recordsKeepsTheOrderGivenAndAnEmptySnapshotAnswersNothing() {
        var records = population(2L, 50, 20f);
        var snapshot = BubbleSnapshot.ofOwned(new ArrayList<>(records), 5f);
        for (int i = 0; i < records.size(); i++) {
            assertSame(records.get(i), snapshot.records().get(i));
        }

        var empty = BubbleSnapshot.of(List.of(), 5f);
        assertEquals(0, empty.size());
        assertArrayEquals(new int[0], empty.withinRanks(new Point3f(), 10f));
        assertTrue(empty.within(new Point3f(), 10f).isEmpty());
    }
}
