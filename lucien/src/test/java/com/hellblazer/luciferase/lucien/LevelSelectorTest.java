/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for LevelSelector optimization logic
 *
 * @author hal.hildebrand
 */
public class LevelSelectorTest {

    @Test
    public void testGetAdaptiveSubdivisionThreshold() {
        int baseThreshold = 10;

        // Levels 0-10 should return base threshold
        for (byte level = 0; level <= 10; level++) {
            assertEquals(baseThreshold, LevelSelector.getAdaptiveSubdivisionThreshold(level, baseThreshold),
                         "Levels 0-10 should return base threshold");
        }

        // Level 11 should double
        assertEquals(20, LevelSelector.getAdaptiveSubdivisionThreshold((byte) 11, baseThreshold));

        // Level 12 should quadruple
        assertEquals(40, LevelSelector.getAdaptiveSubdivisionThreshold((byte) 12, baseThreshold));

        // Level 13 should be 8x
        assertEquals(80, LevelSelector.getAdaptiveSubdivisionThreshold((byte) 13, baseThreshold));

        // Should cap at MAX_ENTITIES_PER_NODE (1000)
        assertEquals(1000, LevelSelector.getAdaptiveSubdivisionThreshold((byte) 20, baseThreshold));
    }

    @Test
    public void testOptimalLevelConsistency() {
        // Test that similar distributions give similar levels
        List<Point3f> positions1 = new ArrayList<>();
        List<Point3f> positions2 = new ArrayList<>();
        Random rand1 = new Random(42);
        Random rand2 = new Random(42);

        for (int i = 0; i < 5000; i++) {
            positions1.add(new Point3f(rand1.nextFloat() * 500, rand1.nextFloat() * 500, rand1.nextFloat() * 500));
            positions2.add(new Point3f(rand2.nextFloat() * 500, rand2.nextFloat() * 500, rand2.nextFloat() * 500));
        }

        byte level1 = LevelSelector.selectOptimalLevel(positions1, 100);
        byte level2 = LevelSelector.selectOptimalLevel(positions2, 100);
        assertEquals(level1, level2, "Similar distributions should give same level");
    }

    @Test
    public void testSelectOptimalLevelAllSamePoint() {
        List<Point3f> positions = new ArrayList<>();
        Point3f samePoint = new Point3f(100, 100, 100);
        for (int i = 0; i < 1000; i++) {
            positions.add(samePoint);
        }
        byte level = LevelSelector.selectOptimalLevel(positions, 100);
        assertEquals(15, level, "All points at same location should return deep level");
    }

    @Test
    public void testSelectOptimalLevelAllAtOrigin() {
        // Every entity at (0,0,0): extent is exactly zero, so the same-location branch applies.
        List<Point3f> positions = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            positions.add(new Point3f(0, 0, 0));
        }
        assertEquals(15, LevelSelector.selectOptimalLevel(positions, 100),
                     "All points at the origin should return the same-location level");
    }

    @Test
    public void testSelectOptimalLevelSheetAtZeroMatchesSheetAtOne() {
        // A zero-thickness sheet is sized by entity count over its two extended dimensions. The
        // plane's position must not matter: x == 0 and x == 1 give the same level, and it is the
        // count-derived level, not the same-location level 15.
        for (int count : new int[] { 5000, 200_000 }) {
            List<Point3f> atZero = new ArrayList<>();
            List<Point3f> atOne = new ArrayList<>();
            Random rand = new Random(42);
            for (int i = 0; i < count; i++) {
                float y = rand.nextFloat() * 100;
                float z = rand.nextFloat() * 100;
                atZero.add(new Point3f(0, y, z));
                atOne.add(new Point3f(1, y, z));
            }
            byte levelAtZero = LevelSelector.selectOptimalLevel(atZero, 100);
            byte levelAtOne = LevelSelector.selectOptimalLevel(atOne, 100);
            assertEquals(levelAtOne, levelAtZero, "Sheet position must not change the level, n=" + count);
            // 5000: ceil(log4(50)) = 3, clamped to 5.  200000: ceil(log4(2000)) = 6.
            assertEquals(count == 5000 ? 5 : 6, levelAtZero, "Sheet level must be count-derived, n=" + count);
        }
    }

    @Test
    public void testSelectOptimalLevelSheetAtZ0AndZ1AreEqual() {
        List<Point3f> atZ0 = new ArrayList<>();
        List<Point3f> atZ1 = new ArrayList<>();
        Random rand = new Random(7);
        for (int i = 0; i < 200_000; i++) {
            float x = rand.nextFloat() * 100;
            float y = rand.nextFloat() * 100;
            atZ0.add(new Point3f(x, y, 0));
            atZ1.add(new Point3f(x, y, 1));
        }
        assertEquals(6, LevelSelector.selectOptimalLevel(atZ0, 100));
        assertEquals(6, LevelSelector.selectOptimalLevel(atZ1, 100));
    }

    @Test
    public void testSelectOptimalLevelLineIsSizedByCountAlongOneDimension() {
        // 100,000 points on a line: target cells 1000, ceil(log2(1000)) = 10 along one axis.
        List<Point3f> onAxis = new ArrayList<>();
        List<Point3f> offAxis = new ArrayList<>();
        Random rand = new Random(11);
        for (int i = 0; i < 100_000; i++) {
            float x = rand.nextFloat() * 100;
            onAxis.add(new Point3f(x, 0, 0));
            offAxis.add(new Point3f(x, 1, 1));
        }
        assertEquals(10, LevelSelector.selectOptimalLevel(onAxis, 100));
        assertEquals(10, LevelSelector.selectOptimalLevel(offAxis, 100));
    }

    @Test
    public void testSelectOptimalLevelTinyNonZeroExtentsAreNotSameLocation() {
        // Extents of 1e-20 are non-zero; their float product underflows to 0, so they must not be mistaken for an
        // empty extent. They are far smaller than a deepest-level cell (64 wide in the default 2^21 domain), so the
        // batch is one location at that scale and gets the deepest level, as an exactly coincident batch does. It
        // was 5, the coarsest level, which put the whole cluster in one cell that cannot be split.
        List<Point3f> cluster = tinyCluster(1e-20f);
        assertEquals(15, LevelSelector.selectOptimalLevel(cluster, 100));
        assertEquals(15, LevelSelector.selectOptimalLevel(cluster, 100, Constants.lengthAtLevel((byte) 0)));
    }

    @Test
    public void testSelectOptimalLevelCoincidentClusterGetsTheDeepestLevel() {
        List<Point3f> cluster = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            cluster.add(new Point3f(300f, 400f, 500f));
        }
        assertEquals(15, LevelSelector.selectOptimalLevel(cluster, 100));
        assertEquals(15, LevelSelector.selectOptimalLevel(cluster, 100, 1000.0));
    }

    @Test
    public void testSelectOptimalLevelRootDomainSizeSetsWhatCountsAsOneLocation() {
        // The same 1e-3 cluster is one location in a huge domain, where a deepest cell is 2^21 wide, and a volume
        // in the default one, where it is 64 wide: 2^-24 of 2^21 is 0.125, of 64 is 3.8e-6.
        List<Point3f> cluster = tinyCluster(1e-3f);
        assertEquals(5, LevelSelector.selectOptimalLevel(cluster, 100));
        assertEquals(5, LevelSelector.selectOptimalLevel(cluster, 100, Constants.lengthAtLevel((byte) 0)));
        assertEquals(15, LevelSelector.selectOptimalLevel(cluster, 100, Constants.lengthAtLevel((byte) 0) * 32768.0));
    }

    private static List<Point3f> tinyCluster(float extent) {
        List<Point3f> cluster = new ArrayList<>();
        Random rand = new Random(5);
        for (int i = 0; i < 5000; i++) {
            cluster.add(new Point3f(rand.nextFloat() * extent, rand.nextFloat() * extent, rand.nextFloat() * extent));
        }
        return cluster;
    }

    @Test
    public void testSelectOptimalLevelThinSlabIsSizedAsVolume() {
        List<Point3f> slab = new ArrayList<>();
        Random rand = new Random(9);
        for (int i = 0; i < 5000; i++) {
            slab.add(new Point3f(rand.nextFloat() * 100, rand.nextFloat() * 100, rand.nextFloat() * 1e-6f));
        }
        assertEquals(5, LevelSelector.selectOptimalLevel(slab, 100));
    }

    @Test
    public void testSelectOptimalLevelNearlyFlatSlabMatchesExactSheet() {
        // 200,000 entities over 100 x 100: the exact sheet sizes to level 6. A slab of 1e-6 is far
        // thinner than any cell at that level, so it must give the same level, not jump to the 3D value.
        byte sheet = slabLevel(200_000, 0f, 21L);
        assertEquals(6, sheet);
        for (float thickness : new float[] { 1e-6f, 1e-4f, 1e-2f }) {
            assertEquals(sheet, slabLevel(200_000, thickness, 21L), "thickness " + thickness);
        }
        // A slab as thick as the cells is a volume, and sizes as one.
        assertEquals(5, slabLevel(200_000, 50f, 21L));
    }

    private static byte slabLevel(int count, float thickness, long seed) {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(seed);
        for (int i = 0; i < count; i++) {
            positions.add(new Point3f(rand.nextFloat() * 100, rand.nextFloat() * 100, rand.nextFloat() * thickness));
        }
        return LevelSelector.selectOptimalLevel(positions, 100);
    }

    @Test
    public void testSelectOptimalLevelSpreadAdjustmentUsesOnlyTheExtendedDimensions() {
        // A line of 100,000 points sizes to level 10. The spread adjustment must read the line's own
        // length: 1500 is "spread" (level - 1), 15000 is "very spread" (level - 2). Averaging over all
        // three axes (500 and 5000) missed both thresholds.
        assertEquals(9, lineLevel(1500f));
        assertEquals(8, lineLevel(15000f));
        assertEquals(10, lineLevel(500f));
    }

    private static byte lineLevel(float length) {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(31L);
        for (int i = 0; i < 100_000; i++) {
            positions.add(new Point3f(rand.nextFloat() * length, 0, 0));
        }
        return LevelSelector.selectOptimalLevel(positions, 100);
    }

    @Test
    public void testSelectOptimalLevelRegularVolumePinned() {
        // Levels the 3D path produced before the degenerate-extent rule changed; must not move.
        assertEquals(5, levelForCube(1000, 500f, 1));
        assertEquals(5, levelForCube(5000, 500f, 2));
        assertEquals(6, levelForCube(5000, 5000f, 3));   // avg extent > 1000: max(6, level - 1)
        assertEquals(5, levelForCube(5000, 50000f, 4));  // avg extent > 10000: max(5, level - 2)
        assertEquals(5, levelForCube(200_000, 500f, 5));
    }

    private static byte levelForCube(int count, float extent, long seed) {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(seed);
        for (int i = 0; i < count; i++) {
            positions.add(new Point3f(rand.nextFloat() * extent, rand.nextFloat() * extent, rand.nextFloat() * extent));
        }
        return LevelSelector.selectOptimalLevel(positions, 100);
    }

    @Test
    public void testSelectOptimalLevelEmptyList() {
        List<Point3f> positions = new ArrayList<>();
        byte level = LevelSelector.selectOptimalLevel(positions, 100);
        assertEquals(10, level, "Empty list should return default middle level");
    }

    @Test
    public void testSelectOptimalLevelMediumDistribution() {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(42);
        // Medium distribution across 1000x1000x1000 space
        for (int i = 0; i < 5000; i++) {
            positions.add(new Point3f(rand.nextFloat() * 1000, rand.nextFloat() * 1000, rand.nextFloat() * 1000));
        }
        byte level = LevelSelector.selectOptimalLevel(positions, 100);
        assertTrue(level >= 5 && level <= 15, "Level should be in valid range");
        // For 5000 entities with target 100 per node, we need ~50 cells
        // log8(50) ≈ 1.9, so level should be around 2-3, adjusted by spatial spread to 6-7
        assertTrue(level >= 5 && level <= 8, "Medium distribution should suggest level 5-8");
    }

    @Test
    public void testSelectOptimalLevelSinglePoint() {
        List<Point3f> positions = List.of(new Point3f(0, 0, 0));
        byte level = LevelSelector.selectOptimalLevel(positions, 100);
        assertEquals(15, level, "Single point should return deep level");
    }

    @Test
    public void testSelectOptimalLevelSmallCluster() {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(42);
        // Small cluster within 10x10x10 cube
        for (int i = 0; i < 100; i++) {
            positions.add(new Point3f(rand.nextFloat() * 10, rand.nextFloat() * 10, rand.nextFloat() * 10));
        }
        byte level = LevelSelector.selectOptimalLevel(positions, 100);
        assertTrue(level >= 5 && level <= 15, "Level should be in valid range");
        // For 100 entities with target 100 per node, we need only 1 cell, so level should be low
        assertTrue(level <= 10, "Small dataset should suggest lower level for efficiency");
    }

    @Test
    public void testSelectOptimalLevelWideDistribution() {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(42);
        // Wide distribution across 100000x100000x100000 space
        for (int i = 0; i < 10000; i++) {
            positions.add(new Point3f(rand.nextFloat() * 100000, rand.nextFloat() * 100000, rand.nextFloat() * 100000));
        }
        byte level = LevelSelector.selectOptimalLevel(positions, 100);
        assertTrue(level >= 5 && level <= 15, "Level should be in valid range");
        assertTrue(level <= 10, "Wide distribution should suggest coarser level");
    }

    @Test
    public void testShouldUseMortonSortClusteredData() {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(42);
        // Create clustered data - multiple tight clusters
        for (int cluster = 0; cluster < 10; cluster++) {
            float centerX = cluster * 100;
            float centerY = cluster * 100;
            float centerZ = cluster * 100;
            for (int i = 0; i < 200; i++) {
                positions.add(new Point3f(centerX + rand.nextFloat() * 10, centerY + rand.nextFloat() * 10,
                                          centerZ + rand.nextFloat() * 10));
            }
        }
        assertTrue(LevelSelector.shouldUseMortonSort(positions, (byte) 8),
                   "Clustered data at reasonable level should use Morton sorting");
    }

    @Test
    public void testShouldUseMortonSortDeepLevel() {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(42);
        for (int i = 0; i < 10000; i++) {
            positions.add(new Point3f(rand.nextFloat() * 100, rand.nextFloat() * 100, rand.nextFloat() * 100));
        }
        assertFalse(LevelSelector.shouldUseMortonSort(positions, (byte) 15),
                    "Deep levels should not use Morton sorting");
    }

    @Test
    public void testShouldUseMortonSortSmallDataset() {
        List<Point3f> positions = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            positions.add(new Point3f(i, i, i));
        }
        assertFalse(LevelSelector.shouldUseMortonSort(positions, (byte) 10),
                    "Small datasets should not use Morton sorting");
    }

    @Test
    public void testShouldUseMortonSortSparseData() {
        List<Point3f> positions = new ArrayList<>();
        Random rand = new Random(42);
        // Create very sparse data
        for (int i = 0; i < 2000; i++) {
            positions.add(new Point3f(rand.nextFloat() * 10000, rand.nextFloat() * 10000, rand.nextFloat() * 10000));
        }
        assertFalse(LevelSelector.shouldUseMortonSort(positions, (byte) 8),
                    "Sparse data should not benefit from Morton sorting");
    }
}
