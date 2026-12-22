/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for Luciferase-6gnb: {@link TetreeKey#sfcRangesForKNN} must emit one SFC range per occupied
 * storage level, not a single range at one estimated level.
 *
 * <p>{@code TetreeKey.compareTo} is level-first (Luciferase-tkvb), so a {@code subMap} bounded at level L only
 * returns level-L keys. The previous single-range implementation silently dropped entities stored at any other
 * level within the radius. These tests pin the per-level coverage directly (deterministic, fails against the old
 * single-range code) and check end-to-end k-NN equivalence with a brute-force full scan.
 *
 * @author hal.hildebrand
 */
class TetreeKnnSfcRangeTest {

    /**
     * Direct, deterministic guard: with index keys present at several distinct levels, the ranges returned must
     * cover EVERY occupied level, and no other level. The old single-range implementation returned exactly one range
     * (at the radius-estimated level), so this assertion fails against it.
     */
    @Test
    void sfcRangesCoverEveryOccupiedLevel() {
        // Build a key set at distinct levels spanning the compact (<=10) and extended (>10) ranges.
        byte[] occupiedLevels = { 3, 6, 9, 12, 15 };
        var indexKeys = new TreeSet<TetreeKey<? extends TetreeKey<?>>>();
        for (byte level : occupiedLevels) {
            int cellSize = Constants.lengthAtLevel(level);
            // A handful of distinct cells per level so each level is genuinely represented.
            for (int c = 0; c < 3; c++) {
                int coord = (c + 1) * cellSize;
                var tet = Tet.locatePointBeyRefinementFromRoot(coord, coord, coord, level);
                if (tet != null) {
                    indexKeys.add(tet.tmIndex());
                }
            }
        }

        var center = new Point3f(50_000, 50_000, 50_000);
        float radius = 4_000f;

        var ranges = TetreeKey.getRoot().sfcRangesForKNN(center, radius, indexKeys);

        // Collect the levels of the lower bounds actually produced.
        var coveredLevels = new HashSet<Byte>();
        for (var range : ranges) {
            coveredLevels.add(range.lower().getLevel());
        }

        var expected = new HashSet<Byte>();
        for (byte level : occupiedLevels) {
            expected.add(level);
        }
        assertEquals(expected, coveredLevels,
                     "sfcRangesForKNN must emit a range for every occupied storage level (Luciferase-6gnb)");
    }

    /**
     * An empty index yields no ranges (signals {@code KnnSearcher} to fall back to breadth-first search), matching
     * {@code MortonKey.sfcRangesForKNN}.
     */
    @Test
    void emptyIndexYieldsNoRanges() {
        var empty = new TreeSet<TetreeKey<? extends TetreeKey<?>>>();
        var ranges = TetreeKey.getRoot().sfcRangesForKNN(new Point3f(1000, 1000, 1000), 500f, empty);
        assertTrue(!ranges.iterator().hasNext(), "empty index must yield no SFC ranges");
    }

    /**
     * The ranges prune: a small box in a large domain takes at most 48 ranges per occupied level (six tetrahedra in
     * each of at most eight cubes) while the levels hold few keys, and no range reaches a key far from the box.
     */
    @Test
    void sfcRangesLeaveFarKeysOut() {
        byte[] occupiedLevels = { 6, 10, 15 };
        var indexKeys = new TreeSet<TetreeKey<? extends TetreeKey<?>>>();
        var far = new java.util.ArrayList<TetreeKey<? extends TetreeKey<?>>>();
        for (byte level : occupiedLevels) {
            var near = Tet.locatePointBeyRefinementFromRoot(50_100, 50_100, 50_100, level);
            var distant = Tet.locatePointBeyRefinementFromRoot(1_500_000, 1_200_000, 1_800_000, level);
            indexKeys.add(near.tmIndex());
            indexKeys.add(distant.tmIndex());
            far.add(distant.tmIndex());
        }

        var perLevel = new java.util.HashMap<Byte, Integer>();
        for (var range : TetreeKey.getRoot().sfcRangesForKNN(new Point3f(50_000, 50_000, 50_000), 500f, indexKeys)) {
            perLevel.merge(range.lower().getLevel(), 1, Integer::sum);
            for (var key : far) {
                assertTrue(key.compareTo(range.lower()) < 0 || key.compareTo(range.upper()) >= 0,
                           "the range " + range + " reaches the far key " + key);
            }
        }
        assertEquals(occupiedLevels.length, perLevel.size(), "levels covered");
        perLevel.forEach((level, count) -> assertTrue(count <= 48, count + " ranges at level " + level));
    }

    /**
     * Where a range holds many keys the cover is refined and the parts outside the search sphere are dropped. It
     * still holds every key whose cube cell comes within the radius.
     */
    @Test
    void theRefinedCoverHoldsEveryCellWithinTheRadius() {
        var rnd = new Random(0x2EF1AEL);
        var indexKeys = new TreeSet<TetreeKey<? extends TetreeKey<?>>>();
        var cells = new java.util.ArrayList<Tet>();
        for (int i = 0; i < 20_000; i++) {
            byte level = (byte) (i % 2 == 0 ? 10 : 14);
            var tet = Tet.locatePointBeyRefinementFromRoot(rnd.nextInt(100_000), rnd.nextInt(100_000),
                                                           rnd.nextInt(100_000), level);
            if (indexKeys.add(tet.tmIndex())) {
                cells.add(tet);
            }
        }

        int refined = 0;
        for (int query = 0; query < 200; query++) {
            var center = new Point3f(rnd.nextInt(110_000), rnd.nextInt(110_000), rnd.nextInt(110_000));
            float radius = 500 + rnd.nextInt(60_000);
            var ranges = new java.util.ArrayList<com.hellblazer.luciferase.lucien.SpatialKey.SFCRange<TetreeKey<? extends TetreeKey<?>>>>();
            TetreeKey.getRoot().sfcRangesForKNN(center, radius, indexKeys).forEach(ranges::add);
            if (ranges.size() > 2 * 48) {
                refined++;
            }
            var covered = new HashSet<TetreeKey<? extends TetreeKey<?>>>();
            for (var range : ranges) {
                covered.addAll(indexKeys.subSet(range.lower(), true, range.upper(), false));
            }
            for (var tet : cells) {
                var nearest = new Point3f(Math.max(tet.x(), Math.min(center.x, tet.x() + tet.length())),
                                          Math.max(tet.y(), Math.min(center.y, tet.y() + tet.length())),
                                          Math.max(tet.z(), Math.min(center.z, tet.z() + tet.length())));
                if (nearest.distance(center) <= radius) {
                    assertTrue(covered.contains(tet.tmIndex()),
                               "cell " + tet + " is within " + radius + " of " + center + " and in no range");
                }
            }
        }
        assertTrue(refined > 20, "only " + refined + " queries had a refined cover");
    }

    /**
     * End-to-end: a k-NN query against a Tetree holding entities at many distinct levels must actually scan more
     * than one level (proving the per-level ranges reach the whole index), and every returned entity must be a
     * genuine in-range result (precision). Deterministic via a seeded RNG.
     *
     * <p>Pruned k-NN equals a brute-force scan: {@code KnnCacheCorrectnessTest} checks that over random inputs. What
     * this test pins is that no occupied level is silently excluded from the scan.
     */
    @Test
    void prunedKnnScansMultipleLevelsAndStaysPrecise() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var rnd = new Random(0x6_9B_4Dl);

        // Cluster entities tightly around a center so one radius covers them all, but insert them at a spread of
        // levels (5..14) so a single-level range would have missed most of them. Track each id's inserted level.
        var center = new Point3f(100_000, 100_000, 100_000);
        var insertedLevel = new java.util.HashMap<LongEntityID, Byte>();
        int span = 2_000;
        int n = 120;
        for (int i = 0; i < n; i++) {
            float x = center.x + rnd.nextInt(2 * span + 1) - span;
            float y = center.y + rnd.nextInt(2 * span + 1) - span;
            float z = center.z + rnd.nextInt(2 * span + 1) - span;
            byte level = (byte) (5 + rnd.nextInt(10)); // levels 5..14
            var id = tetree.insert(new Point3f(x, y, z), level, "E" + i);
            insertedLevel.put(id, level);
        }

        int k = 12;
        // < MAX_COORD so the SFC-pruning path is taken (KnnSearcher routes maxDistance >= MAX_COORD to a full scan).
        float maxDistance = 8_000f;

        var pruned = tetree.kNearestNeighbors(center, k, maxDistance);
        var positions = tetree.getEntitiesWithPositions();

        assertTrue(!pruned.isEmpty(), "k-NN over a populated cluster must return results");
        assertTrue(pruned.size() <= k, "k-NN must not return more than k results");

        // Precision: every returned entity is genuinely within the search radius (no out-of-range false positives).
        for (var id : pruned) {
            assertTrue(distance(center, positions.get(id)) <= maxDistance + 1e-3,
                       "k-NN returned an out-of-range entity: " + id);
        }

        // Multi-level reach: the returned entities span at least two distinct inserted levels. The direct guard is
        // sfcRangesCoverEveryOccupiedLevel above, which asserts coverage per level on sfcRangesForKNN.
        var returnedLevels = new HashSet<Byte>();
        for (var id : pruned) {
            returnedLevels.add(insertedLevel.get(id));
        }
        assertTrue(returnedLevels.size() >= 2,
                   "SFC-pruned k-NN must reach entities across multiple storage levels (Luciferase-6gnb); "
                   + "got levels " + returnedLevels);
    }

    private static double distance(Point3f a, Point3f b) {
        double dx = a.x - b.x, dy = a.y - b.y, dz = a.z - b.z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
