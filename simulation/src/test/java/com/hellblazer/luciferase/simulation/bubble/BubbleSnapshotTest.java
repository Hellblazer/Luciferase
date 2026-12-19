/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4): the snapshot's grid index answers a range query exactly as a scan of every
 * record does, visits only the cubes near the query, and does not change when its source does.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BubbleSnapshotTest {

    private static EntityRecord record(String id, float x, float y, float z) {
        return new EntityRecord(id, new Point3f(x, y, z), EntityType.PREY, 0L, new Vector3f(1, 2, 3), EntityType.PREY, 42f);
    }

    private static List<EntityRecord> population(long seed, int n, float edge) {
        var rng = new Random(seed);
        var records = new ArrayList<EntityRecord>();
        for (int i = 0; i < n; i++) {
            records.add(record("e" + i, rng.nextFloat() * edge, rng.nextFloat() * edge, rng.nextFloat() * edge));
        }
        return records;
    }

    /** Every record whose squared distance, in single precision as Perception computes it, is at most radius squared. */
    private static Set<String> bruteForce(List<EntityRecord> records, Point3f c, float radius) {
        var ids = new TreeSet<String>();
        float limit = radius * radius;
        for (var r : records) {
            float dx = r.position().x - c.x;
            float dy = r.position().y - c.y;
            float dz = r.position().z - c.z;
            if (dx * dx + dy * dy + dz * dz <= limit) {
                ids.add(r.id());
            }
        }
        return ids;
    }

    private static Set<String> ids(List<EntityRecord> records) {
        var ids = new TreeSet<String>();
        for (var r : records) {
            assertTrue(ids.add(r.id()), "a record is returned once: " + r.id());
        }
        return ids;
    }

    // ---- Index equals a scan ------------------------------------------------------------------------------------

    @Test
    void theIndexEqualsABruteForceScanForSeededPopulationsRadiiAndCellSides() {
        int queries = 0;
        for (long seed = 1; seed <= 4; seed++) {
            for (int n : new int[] { 1, 40, 700 }) {
                var records = population(seed, n, 300f);
                var rng = new Random(seed * 31 + n);
                for (float side : new float[] { 0f, 0.5f, 7f, 42f, 45f, 300f }) {
                    var snapshot = BubbleSnapshot.of(records, side);
                    for (float radius : new float[] { 0.001f, 3f, 42f, 45f, 150f, 1000f }) {
                        for (int q = 0; q < 6; q++) {
                            // Half the query points are entities' own positions, half are anywhere, some outside the records.
                            var c = q % 2 == 0 ? new Point3f(records.get(rng.nextInt(n)).position())
                                               : new Point3f(rng.nextFloat() * 400f - 50f, rng.nextFloat() * 400f - 50f,
                                                             rng.nextFloat() * 400f - 50f);
                            assertEquals(bruteForce(records, c, radius), ids(snapshot.within(c, radius)),
                                         "seed " + seed + " n " + n + " side " + side + " radius " + radius + " at " + c);
                            queries++;
                        }
                    }
                }
            }
        }
        assertEquals(4 * 3 * 6 * 6 * 6, queries, "every combination was queried");
    }

    /**
     * A sphere whose face lies exactly on a cube face: the entity at distance exactly the radius, along an axis, on
     * the boundary between two cubes, is in the answer; the next float beyond it is not.
     */
    @Test
    void aRadiusEndingExactlyOnACubeBoundaryIncludesTheRecordOnIt() {
        // Cubes of side 10 anchored at the lowest record (0,0,0). The query is at x=5; radius 5 ends at x=10, a cube face.
        var records = List.of(record("origin", 0f, 0f, 0f),
                              record("on-face-high", 10f, 0f, 0f),
                              record("just-beyond", Math.nextUp(10f), 0f, 0f),
                              record("on-face-low", 0f, 0f, 0f),
                              record("far", 95f, 95f, 95f));
        var snapshot = BubbleSnapshot.of(records, 10f);
        var c = new Point3f(5f, 0f, 0f);
        var found = ids(snapshot.within(c, 5f));
        assertEquals(bruteForce(records, c, 5f), found);
        assertTrue(found.contains("on-face-high"), "the record exactly at the radius, on a cube face: " + found);
        assertTrue(!found.contains("just-beyond"), "the next float beyond the radius: " + found);

        // The same with the query on a face and the radius equal to the side, along every axis and sign.
        var grid = new ArrayList<EntityRecord>();
        for (int i = -3; i <= 3; i++) {
            grid.add(record("x" + i, 20f + 10f * i, 20f, 20f));
            grid.add(record("y" + i, 20f, 20f + 10f * i, 20f));
            grid.add(record("z" + i, 20f, 20f, 20f + 10f * i));
        }
        var all = BubbleSnapshot.of(grid, 10f);
        for (float radius : new float[] { 10f, 20f, 30f }) {
            var centre = new Point3f(20f, 20f, 20f);
            assertEquals(bruteForce(grid, centre, radius), ids(all.within(centre, radius)), "radius " + radius);
        }
    }

    /** Far from the origin a float has a coarse grain; the index still agrees with the scan there. */
    @Test
    void theIndexAgreesWithTheScanAtLargeCoordinates() {
        var rng = new Random(5);
        var records = new ArrayList<EntityRecord>();
        float base = 1_000_000f;
        for (int i = 0; i < 400; i++) {
            records.add(record("e" + i, base + rng.nextFloat() * 200f, base + rng.nextFloat() * 200f, base + rng.nextFloat() * 200f));
        }
        var snapshot = BubbleSnapshot.of(records, 45f);
        for (int q = 0; q < 200; q++) {
            var c = new Point3f(records.get(q).position());
            assertEquals(bruteForce(records, c, 45f), ids(snapshot.within(c, 45f)), "query " + q);
            // A radius that ends exactly on a record, at this coarse grain.
            var other = records.get((q * 7 + 1) % records.size()).position();
            float exact = (float) Math.sqrt((double) ((other.x - c.x) * (other.x - c.x) + (other.y - c.y) * (other.y - c.y)
                                                      + (other.z - c.z) * (other.z - c.z)));
            if (exact > 0f) {
                assertEquals(bruteForce(records, c, exact), ids(snapshot.within(c, exact)), "exact radius " + exact + ", query " + q);
            }
        }
    }

    // ---- R_max = 0 -----------------------------------------------------------------------------------------------

    @Test
    void aZeroRequestedCellSideBecomesTheMinimumAndQueriesStillAnswer() {
        var records = population(3, 500, 200f);
        var snapshot = BubbleSnapshot.of(records, 0f);
        assertEquals(BubbleSnapshot.MIN_CELL_SIDE, snapshot.cellSide(), "R_max 0 gives a positive cell side");
        assertTrue(BubbleSnapshot.MIN_CELL_SIDE > 0f);
        for (float radius : new float[] { 0.25f, 5f, 42f, 500f }) {
            var c = new Point3f(100f, 100f, 100f);
            assertEquals(bruteForce(records, c, radius), ids(snapshot.within(c, radius)), "radius " + radius);
        }
        // A requested side above the minimum is kept as asked.
        assertEquals(45f, BubbleSnapshot.of(records, 45f).cellSide());
    }

    @Test
    void aCellSideThatIsNotAFinitePositiveNumberIsRefused() {
        var records = population(1, 3, 10f);
        assertThrows(IllegalArgumentException.class, () -> BubbleSnapshot.of(records, -1f));
        assertThrows(IllegalArgumentException.class, () -> BubbleSnapshot.of(records, Float.NaN));
        assertThrows(IllegalArgumentException.class, () -> BubbleSnapshot.of(records, Float.POSITIVE_INFINITY));
    }

    @Test
    void recordsFarApartRaiseTheCellSideSoTheyStillFit() {
        // 4e6 apart at the minimum side would need more than 2^21 cubes along x.
        var records = List.of(record("a", 0f, 0f, 0f), record("b", 4_000_000f, 1f, 1f));
        var snapshot = BubbleSnapshot.of(records, 0f);
        assertTrue(snapshot.cellSide() > BubbleSnapshot.MIN_CELL_SIDE, "side " + snapshot.cellSide());
        assertEquals(Set.of("a"), ids(snapshot.within(new Point3f(0f, 0f, 0f), 10f)));
        assertEquals(Set.of("a", "b"), ids(snapshot.within(new Point3f(0f, 0f, 0f), 5_000_000f)));
    }

    // ---- What a query visits -------------------------------------------------------------------------------------

    @Test
    void aQueryVisitsOnlyTheCubesNearThePointNotTheWholePopulation() {
        var records = population(11, 3000, 512f);
        float side = 45f;
        var snapshot = BubbleSnapshot.of(records, side);
        var rng = new Random(2);
        long tested = 0;
        for (int q = 0; q < 200; q++) {
            var c = records.get(rng.nextInt(records.size())).position();
            var found = new ArrayList<EntityRecord>();
            int visited = snapshot.within(c, side, found);
            tested += visited;
            assertTrue(visited >= found.size(), "every answer was tested");
            // Within one cube of the query's own box, the most the 27 cubes can hold.
            int inReach = 0;
            for (var r : records) {
                var p = r.position();
                if (Math.abs(p.x - c.x) <= 2 * side && Math.abs(p.y - c.y) <= 2 * side && Math.abs(p.z - c.z) <= 2 * side) {
                    inReach++;
                }
            }
            assertTrue(visited <= inReach, "visited " + visited + " but only " + inReach + " records lie within two cubes of " + c);
        }
        // 27 cubes of 12^3 hold about 1.6% of a uniform population; allow generous slack and still be far below a scan.
        assertTrue(tested / 200 < records.size() / 8, "mean records tested per query " + tested / 200 + " of " + records.size());
    }

    @Test
    void aQueryWiderThanTheOccupiedCubesTestsTheRecordsDirectly() {
        var records = population(4, 100, 50f);
        var snapshot = BubbleSnapshot.of(records, 1f);
        var found = new ArrayList<EntityRecord>();
        int visited = snapshot.within(new Point3f(25f, 25f, 25f), 1000f, found);
        assertEquals(100, visited, "tests each record once, not 2000^3 cubes");
        assertEquals(100, found.size());
    }

    @Test
    void anEmptySnapshotAnswersNothing() {
        var snapshot = BubbleSnapshot.of(List.of(), 45f);
        assertEquals(0, snapshot.size());
        assertTrue(snapshot.within(new Point3f(1, 2, 3), 100f).isEmpty());
        assertEquals(0, snapshot.within(new Point3f(1, 2, 3), 100f, new ArrayList<>()));
        assertTrue(snapshot.records().isEmpty());
    }

    // ---- Frozen --------------------------------------------------------------------------------------------------

    @Test
    void aSnapshotDoesNotChangeWhenItsSourceRecordsOrBubbleDo() {
        var points = new ArrayList<EntityRecord>();
        points.add(record("a", 10f, 10f, 10f));
        points.add(record("b", 12f, 10f, 10f));
        var snapshot = BubbleSnapshot.of(points, 45f);

        // The caller's records and their vectors are changed afterwards.
        points.get(0).position().set(500f, 500f, 500f);
        points.get(1).velocity().set(9f, 9f, 9f);
        points.add(record("c", 11f, 10f, 10f));

        assertEquals(2, snapshot.size());
        var c = new Point3f(10f, 10f, 10f);
        assertEquals(Set.of("a", "b"), ids(snapshot.within(c, 5f)));
        var a = snapshot.records().get(0);
        assertEquals(new Point3f(10f, 10f, 10f), a.position());
        assertEquals(new Vector3f(1, 2, 3), snapshot.records().get(1).velocity());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.records().add(record("z", 0, 0, 0)));
    }

    @Test
    void aBubblesSnapshotIsUnaffectedByMovesAndOwnerChangesAfterIt() {
        try (var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L)) {
            bubble.putRecord(record("a", 10f, 10f, 10f));
            bubble.putRecord(record("b", 20f, 10f, 10f));
            var snapshot = bubble.snapshot(45f);

            bubble.updateEntityPosition("a", new Point3f(300f, 300f, 300f), new Vector3f(7, 7, 7));
            bubble.takeRecord("b");

            assertEquals(2, snapshot.size());
            var c = new Point3f(10f, 10f, 10f);
            assertEquals(Set.of("a", "b"), ids(snapshot.within(c, 20f)));
            for (var r : snapshot.records()) {
                assertEquals(new Vector3f(1, 2, 3), r.velocity(), "velocity as it was at the snapshot");
                assertEquals(42f, r.sensingRadius());
            }
            assertEquals(Set.of("a"), ids(bubble.snapshot(45f).records()), "a new snapshot sees the new state (a moved, b left)");
        }
    }
}
