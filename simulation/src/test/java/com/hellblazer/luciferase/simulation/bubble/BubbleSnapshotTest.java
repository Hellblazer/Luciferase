/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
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

    /** The copy {@code of} takes is of the whole record: what an entity remembers goes with it. */
    @Test
    void theCopyKeepsWhatAnEntityRemembers() {
        var memory = new BehaviourMemory("quarry", 3, 2, 1);
        var records = List.of(new EntityRecord("a", new Point3f(), EntityType.PREDATOR, 0L, new Vector3f(1, 2, 3),
                                               EntityType.PREDATOR, 42f, memory));
        var copy = BubbleSnapshot.of(records, 10f).records().get(0);
        assertEquals(memory, copy.memory());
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

    /**
     * The rule is that a record's point is not changed after the snapshot is built (Luciferase-rfxk9). This is what
     * happens to a caller that breaks it, so that a change in that behaviour is a visible decision: queries answer from
     * the positions copied when the snapshot was built, the record handed out is the one that was changed, and
     * {@code Perception.nearest}, which reads the record, ranks by the new position.
     */
    @Test
    void aRecordMovedAfterTheSnapshotIsStillQueriedWhereItWas() {
        var snapshot = BubbleSnapshot.of(List.of(record("a", 1f, 0f, 0f), record("b", 5f, 0f, 0f),
                                                 record("c", 100f, 0f, 0f), record("d", 6f, 0f, 0f)), 10f);
        // Ranks follow the ids, so 0 is a.
        snapshot.atRank(0).position().set(9f, 0f, 0f);
        snapshot.atRank(1).position().set(2f, 0f, 0f);
        snapshot.atRank(2).position().set(3f, 0f, 0f);    // moved into range: not found
        snapshot.atRank(3).position().set(500f, 0f, 0f);  // moved out of range: still found

        var origin = new Point3f(0f, 0f, 0f);
        var found = snapshot.within(origin, 10f);
        assertEquals(List.of("a", "b", "d"), found.stream().map(EntityRecord::id).toList());
        assertEquals(500f, found.get(2).position().x, "the record handed out is the one that was changed");

        var perception = Perception.of(snapshot, "self", origin, 10f, 1L, 7L);
        assertEquals(List.of("a", "b", "d"), perception.withinRadius(10f).stream().map(EntityRecord::id).toList(),
                     "the perception takes the snapshot's answer without testing it again");
        assertEquals(List.of("b"), perception.nearest(1, 10f).stream().map(EntityRecord::id).toList(),
                     "nearest ranks by the position the record holds now");
    }

    @Test
    void anEmptySnapshotAnswersNothing() {
        var snapshot = BubbleSnapshot.of(List.of(), 45f);
        assertEquals(0, snapshot.size());
        assertTrue(snapshot.within(new Point3f(1, 2, 3), 100f).isEmpty());
        assertEquals(0, snapshot.within(new Point3f(1, 2, 3), 100f, new ArrayList<>()));
        assertTrue(snapshot.records().isEmpty());
    }


    // ---- The slack on the cube range (float rounding across a cube face) ---------------------------------------------

    /**
     * The substantive critic's case. The query is at y = 6.9999995; p is at y = 21, on the face between cubes 2 and 3
     * of side 7, and 21 - 6.9999995 rounds to exactly 14 in single precision, so p passes the distance test although
     * it is 14.0000005 away. Without slack on the range the cubes visited end below p's. The 80 fillers keep the
     * number of cubes touched below the number occupied, so the scan-all fallback cannot hide a miss.
     */
    @Test
    void aRecordWhoseRoundedDistanceEqualsTheRadiusAcrossACubeFaceIsFound() {
        var records = new ArrayList<EntityRecord>();
        records.add(record("o", 0f, 0f, 0f));
        records.add(record("p", 175f, 21f, 28f));
        for (int k = 1; k <= 80; k++) {
            records.add(record("f" + k, 7f * k + 3f, 1f, 1f));
        }
        var c = new Point3f(175f, 6.9999995f, 28f);
        float dy = 21f - c.y;
        assertEquals(14f, dy, "21 - 6.9999995 rounds to exactly 14 in single precision");
        var expected = bruteForce(records, c, 14f);
        assertTrue(expected.contains("p"), "the distance test accepts p: " + expected);
        assertEquals(expected, ids(BubbleSnapshot.of(records, 7f).within(c, 14f)));
    }

    /** The code reviewer's probe: the same rounding on a face of side 1, with the query below the origin. */
    @Test
    void aRecordOnACubeFaceThatRoundsIntoTheRadiusIsFoundWithSideOne() {
        var records = List.of(record("a", 0f, 0f, 0f), record("b", 2f, 0f, 0f));
        var c = new Point3f(-0.5705339f, 0f, 0f);
        float r = 2.5705338f;
        float dx = 2f - c.x;
        assertTrue(dx * dx <= r * r, "the float test accepts b");
        assertTrue((double) c.x + r < 2.0, "yet c + r lies below the face x = 2");
        assertEquals(Set.of("a", "b"), ids(BubbleSnapshot.of(records, 1f).within(c, r)));
    }

    /** The reviewer's lattice: records on cube faces, centres near faces, radii that are whole cube sides; 20,000 cases. */
    @Test
    void aLatticeOfRecordsOnCubeFacesAgreesWithTheScan() {
        var rnd = new Random(99);
        int cases = 0;
        for (int t = 0; t < 20000; t++) {
            float side = 45f;
            float org = rnd.nextFloat() * 200f - 100f;
            var records = new ArrayList<EntityRecord>();
            for (int i = 0; i < 40; i++) {
                records.add(record("e" + i, org + side * rnd.nextInt(8), org + side * rnd.nextInt(8), org + side * rnd.nextInt(8)));
            }
            var c = new Point3f(org + side * (rnd.nextInt(10) - 1), org + side * (rnd.nextInt(10) - 1),
                                org + side * (rnd.nextInt(10) - 1));
            c.x += (rnd.nextFloat() - 0.5f) * 0.01f;
            float r = side * (1 + rnd.nextInt(4));
            assertEquals(bruteForce(records, c, r), ids(BubbleSnapshot.of(records, side).within(c, r)), "case " + t);
            cases++;
        }
        assertEquals(20000, cases);
    }

    /**
     * A seeded fuzz over records snapped to cube faces, with the radius at the exact float distance to a record and at
     * the float either side of it, and centres a few ulps off the faces. Every population occupies at least 50 cubes,
     * so the index (not the scan-all fallback) answers.
     */
    @Test
    void recordsOnFacesWithRadiiAtAndAroundTheExactDistanceAgreeWithTheScan() {
        var rnd = new Random(2024);
        int cases = 0;
        int fewestOccupied = Integer.MAX_VALUE;
        for (int t = 0; t < 400; t++) {
            float side = new float[] { 1f, 7f, 10f, 45f }[rnd.nextInt(4)];
            float org = (rnd.nextInt(41) - 20) * side * 0.5f + (rnd.nextBoolean() ? 0f : rnd.nextFloat());
            var records = new ArrayList<EntityRecord>();
            var occupied = new java.util.HashSet<String>();
            for (int i = 0; i < 160; i++) {
                int ix = rnd.nextInt(7), iy = rnd.nextInt(7), iz = rnd.nextInt(7);
                // On a face, or one ulp either side of it.
                float x = nudge(org + side * ix, rnd), y = nudge(org + side * iy, rnd), z = nudge(org + side * iz, rnd);
                records.add(record("e" + i, x, y, z));
            }
            float lowX = Float.MAX_VALUE, lowY = Float.MAX_VALUE, lowZ = Float.MAX_VALUE;
            for (var r : records) {
                lowX = Math.min(lowX, r.position().x);
                lowY = Math.min(lowY, r.position().y);
                lowZ = Math.min(lowZ, r.position().z);
            }
            for (var r : records) {
                occupied.add((int) Math.floor((r.position().x - lowX) / side) + "," + (int) Math.floor((r.position().y - lowY) / side)
                             + "," + (int) Math.floor((r.position().z - lowZ) / side));
            }
            fewestOccupied = Math.min(fewestOccupied, occupied.size());
            var snapshot = BubbleSnapshot.of(records, side);
            for (int q = 0; q < 12; q++) {
                var c = new Point3f(nudge(org + side * (rnd.nextInt(9) - 1), rnd), nudge(org + side * (rnd.nextInt(9) - 1), rnd),
                                    nudge(org + side * (rnd.nextInt(9) - 1), rnd));
                var target = records.get(rnd.nextInt(records.size())).position();
                float dx = target.x - c.x, dy = target.y - c.y, dz = target.z - c.z;
                float exact = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (!(exact > 0f)) {
                    continue;
                }
                for (float r : new float[] { Math.nextDown(exact), exact, Math.nextUp(exact), side, 2 * side }) {
                    assertEquals(bruteForce(records, c, r), ids(snapshot.within(c, r)),
                                 "case " + t + " query " + q + " side " + side + " radius " + r + " at " + c);
                    cases++;
                }
            }
        }
        assertTrue(fewestOccupied >= 50, "every population occupies at least 50 cubes, fewest " + fewestOccupied);
        assertTrue(cases > 15000, "cases " + cases);
    }

    /** {@code v}, or the float one step either side of it. */
    private static float nudge(float v, Random rnd) {
        return switch (rnd.nextInt(3)) {
            case 0 -> Math.nextDown(v);
            case 1 -> Math.nextUp(v);
            default -> v;
        };
    }

    // ---- Positions must be finite ----------------------------------------------------------------------------------

    @Test
    void aRecordWithANonFinitePositionIsRefusedNamingTheEntity() {
        for (float bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
            var bx = List.of(record("fine", 1f, 1f, 1f), record("bad-x", bad, 1f, 1f));
            var by = List.of(record("fine", 1f, 1f, 1f), record("bad-y", 1f, bad, 1f));
            var bz = List.of(record("bad-z", 1f, 1f, bad));
            for (var records : List.of(bx, by, bz)) {
                var badId = records.get(records.size() - 1).id();
                var viaOf = assertThrows(IllegalArgumentException.class, () -> BubbleSnapshot.of(records, 45f));
                assertTrue(viaOf.getMessage().contains(badId), viaOf.getMessage());
                var viaOwned = assertThrows(IllegalArgumentException.class, () -> BubbleSnapshot.ofOwned(new ArrayList<>(records), 45f));
                assertTrue(viaOwned.getMessage().contains(badId), viaOwned.getMessage());
            }
        }
    }

    @Test
    void aRecordWithANonFiniteVelocityIsRefusedNamingTheEntity() {
        for (float bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
            for (int axis = 0; axis < 3; axis++) {
                var velocity = new Vector3f(1f, 2f, 3f);
                switch (axis) {
                    case 0 -> velocity.x = bad;
                    case 1 -> velocity.y = bad;
                    default -> velocity.z = bad;
                }
                var broken = new EntityRecord("bad-velocity", new Point3f(1f, 1f, 1f), EntityType.PREY, 0L, velocity,
                                              EntityType.PREY, 42f);
                var records = List.of(record("fine", 1f, 1f, 1f), broken);
                var viaOf = assertThrows(IllegalArgumentException.class, () -> BubbleSnapshot.of(records, 45f));
                assertTrue(viaOf.getMessage().contains("bad-velocity") && viaOf.getMessage().contains("velocity"),
                           viaOf.getMessage());
                var viaOwned = assertThrows(IllegalArgumentException.class,
                                            () -> BubbleSnapshot.ofOwned(new ArrayList<>(records), 45f));
                assertTrue(viaOwned.getMessage().contains("bad-velocity"), viaOwned.getMessage());
            }
        }
    }

    // ---- Entity box ------------------------------------------------------------------------------------------------

    @Test
    void theEntityBoxIsTheTightBoxOfThePositions() {
        for (long seed = 1; seed <= 5; seed++) {
            var records = population(seed, 50 + (int) seed * 40, 300f);
            var box = BubbleSnapshot.of(records, 45f).entityBox();
            float minX = Float.POSITIVE_INFINITY, minY = minX, minZ = minX, maxX = Float.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
            for (var r : records) {
                minX = Math.min(minX, r.position().x);
                minY = Math.min(minY, r.position().y);
                minZ = Math.min(minZ, r.position().z);
                maxX = Math.max(maxX, r.position().x);
                maxY = Math.max(maxY, r.position().y);
                maxZ = Math.max(maxZ, r.position().z);
            }
            assertFalse(box.empty(), "seed " + seed);
            assertEquals(new Point3f(minX, minY, minZ), box.min(), "seed " + seed);
            assertEquals(new Point3f(maxX, maxY, maxZ), box.max(), "seed " + seed);
            for (var r : records) {
                var p = r.position();
                assertTrue(box.contains(p.x, p.y, p.z), "inside, seed " + seed + " " + r.id());
            }
        }
    }

    /** Zero of both signs on one axis: the box is the degenerate range at zero whichever record comes first, and holds both. */
    @Test
    void positiveAndNegativeZeroOnOneAxisGiveABoxThatHoldsBoth() {
        for (boolean negativeFirst : new boolean[] { true, false }) {
            var negative = record("negative-zero", -0.0f, 5f, 5f);
            var positive = record("positive-zero", 0.0f, 5f, 5f);
            var records = negativeFirst ? List.of(negative, positive) : List.of(positive, negative);
            var box = BubbleSnapshot.of(records, 45f).entityBox();
            assertFalse(box.empty(), "negativeFirst " + negativeFirst);
            assertTrue(box.min().x == 0f, "min x is zero of either sign, negativeFirst " + negativeFirst);
            assertTrue(box.max().x == 0f, "max x is zero of either sign, negativeFirst " + negativeFirst);
            assertTrue(box.contains(-0.0f, 5f, 5f), "holds -0.0, negativeFirst " + negativeFirst);
            assertTrue(box.contains(0.0f, 5f, 5f), "holds 0.0, negativeFirst " + negativeFirst);
            assertEquals(0.0, box.distance(0.0f, 5f, 5f), "negativeFirst " + negativeFirst);
        }
    }

    @Test
    void theEntityBoxOfOneRecordIsThatPointAndOfNoRecordsIsEmpty() {
        var one = BubbleSnapshot.of(List.of(record("only", 3f, -4f, 5f)), 45f).entityBox();
        assertFalse(one.empty());
        assertEquals(new Point3f(3f, -4f, 5f), one.min());
        assertEquals(new Point3f(3f, -4f, 5f), one.max());

        var none = BubbleSnapshot.of(List.of(), 45f).entityBox();
        assertTrue(none.empty());
        assertSame(EntityBox.EMPTY, none, "the one empty value, never null");
    }

    /**
     * The bubble refuses a NaN position when the record comes in (Luciferase-bh09s); a snapshot built from records that
     * did not come through a bubble still refuses it.
     */
    @Test
    void theBubbleStoreRefusesNonFinitePositionsOnEntryAndTheSnapshotStillCatchesThem() {
        try (var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L)) {
            assertThrows(IllegalArgumentException.class, () -> bubble.putRecord(record("nan", Float.NaN, 1f, 1f)));
            assertEquals(0, bubble.getAllEntityRecords().size(), "a refused record is not stored");
        }
        var e = assertThrows(IllegalArgumentException.class,
                             () -> BubbleSnapshot.ofOwned(List.of(record("nan", Float.NaN, 1f, 1f)), 45f));
        assertTrue(e.getMessage().contains("nan"), "the snapshot is where a bare record is caught: " + e.getMessage());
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
            var snapshot = BubbleSnapshot.of(bubble.getAllEntityRecords(), 45f);

            bubble.updateEntityPosition("a", new Point3f(300f, 300f, 300f), new Vector3f(7, 7, 7));
            bubble.takeRecord("b");

            assertEquals(2, snapshot.size());
            var c = new Point3f(10f, 10f, 10f);
            assertEquals(Set.of("a", "b"), ids(snapshot.within(c, 20f)));
            for (var r : snapshot.records()) {
                assertEquals(new Vector3f(1, 2, 3), r.velocity(), "velocity as it was at the snapshot");
                assertEquals(42f, r.sensingRadius());
            }
            assertEquals(Set.of("a"), ids(BubbleSnapshot.of(bubble.getAllEntityRecords(), 45f).records()), "a new snapshot sees the new state (a moved, b left)");
        }
    }
}
