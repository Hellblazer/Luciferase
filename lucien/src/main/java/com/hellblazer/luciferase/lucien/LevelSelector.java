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

import javax.vecmath.Point3f;
import java.util.List;

/**
 * Utility class for selecting optimal starting levels for bulk operations. Analyzes data distribution and suggests
 * appropriate level to minimize unnecessary subdivisions.
 *
 * @author hal.hildebrand
 */
public class LevelSelector {

    // Target entities per node for efficient operations
    private static final int TARGET_ENTITIES_PER_NODE = 100;
    private static final int MIN_ENTITIES_PER_NODE    = 10;
    private static final int MAX_ENTITIES_PER_NODE    = 1000;

    // The deepest level selectOptimalLevel returns
    private static final int MAX_LEVEL = 15;

    // A batch whose largest extent is under this fraction of a deepest-level cell is treated as one location. The
    // fraction is a chosen cut-off, not a float resolution, and no measurement ties it to the batches this method
    // sees. At the default Octree domain it is about 3.8e-6 units.
    private static final double SAME_LOCATION_FRACTION = 0x1p-24;

    /**
     * Calculate adaptive subdivision threshold based on level
     */
    public static int getAdaptiveSubdivisionThreshold(byte level, int baseThreshold) {
        // Increase threshold exponentially for deeper levels
        // This prevents wasteful subdivision when cells are very small
        if (level <= 10) {
            return baseThreshold;
        }

        // Double threshold for each level beyond 10
        int multiplier = 1 << (level - 10);
        return Math.min(baseThreshold * multiplier, MAX_ENTITIES_PER_NODE);
    }

    /**
     * Select optimal level for bulk insertion based on data characteristics, for an index whose root cell is the
     * Octree and Tetree root cell ({@code Constants.lengthAtLevel(0)}). Use the three-argument form for any other
     * domain size.
     *
     * @deprecated assumes the Octree and Tetree root cell, which is wrong for any other index (a Prism's world size
     *             differs). Use {@link #selectOptimalLevel(List, int, double)}.
     */
    @Deprecated
    public static byte selectOptimalLevel(List<Point3f> positions, int maxEntitiesPerNode) {
        return selectOptimalLevel(positions, maxEntitiesPerNode, Constants.lengthAtLevel((byte) 0));
    }

    /**
     * Select optimal level for bulk insertion based on data characteristics.
     *
     * <p>{@code rootDomainSize} is the edge of the level-0 cell. It sets the size of a cell at the deepest level this
     * method returns, {@code rootDomainSize / 2^15}. A batch whose largest extent is below 2^-24 of that cell is
     * treated as one location, however its coordinates differ in the last bits, and gets the deepest level, as an
     * exactly coincident batch does. The 2^-24 is a chosen cut-off, not a measured float resolution; it is far below
     * the size of any cell the index can split into. Without the domain size such a cluster was sized from its count
     * alone and landed at the coarsest level, where all of it sits in one cell that cannot be split.
     *
     * @param rootDomainSize the edge length of the level-0 cell of the index the batch goes into
     */
    public static byte selectOptimalLevel(List<Point3f> positions, int maxEntitiesPerNode, double rootDomainSize) {
        if (positions.isEmpty()) {
            return 10; // Default middle level
        }

        // Calculate spatial extent
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;

        for (Point3f p : positions) {
            minX = Math.min(minX, p.x);
            minY = Math.min(minY, p.y);
            minZ = Math.min(minZ, p.z);
            maxX = Math.max(maxX, p.x);
            maxY = Math.max(maxY, p.y);
            maxZ = Math.max(maxZ, p.z);
        }

        // A zero extent does not mean "same location": it means a flat batch (sheet or line), which is
        // sized over the remaining dimensions.
        double[] extents = { (double) maxX - minX, (double) maxY - minY, (double) maxZ - minZ };
        java.util.Arrays.sort(extents); // ascending
        int first = 0; // extents[first..2] are the dimensions that count
        while (first < 3 && !(extents[first] > 0)) {
            first++;
        }
        if (first == 3) {
            return (byte) MAX_LEVEL; // All points at same location
        }
        var deepestCell = rootDomainSize / (double) (1L << MAX_LEVEL);
        if (extents[2] < deepestCell * SAME_LOCATION_FRACTION) {
            return (byte) MAX_LEVEL; // Not the same floats, but the same location at a deepest cell's scale
        }

        // Estimate number of cells needed
        int targetCells = positions.size() / TARGET_ENTITIES_PER_NODE;
        targetCells = Math.max(1, Math.min(targetCells, positions.size() / MIN_ENTITIES_PER_NODE));

        // Calculate level based on cell count. At each level there are 2^(dimensions*level) cells over
        // the counted dimensions (8^level for a volume). No extent product is formed, so tiny extents
        // cannot underflow.
        //
        // A dimension thinner than one cell at the level it would be sized to is a sheet or a line at
        // that resolution, so it is dropped and the level recomputed. That makes a 1e-6 slab size like
        // the exact sheet instead of jumping when the thickness reaches zero.
        double largest = extents[2];
        int level;
        while (true) {
            int dimensions = 3 - first;
            level = (int) Math.ceil(Math.log(targetCells) / Math.log(1 << dimensions));
            int effective = Math.max(5, Math.min(15, level));
            if (dimensions > 1 && extents[first] < Math.scalb(largest, -effective)) {
                first++;
            } else {
                break;
            }
        }

        // Adjust based on spatial distribution, over the dimensions that count
        double sum = 0;
        for (int i = first; i < 3; i++) {
            sum += extents[i];
        }
        double avgDimension = sum / (3 - first);
        if (avgDimension > 10000) {
            level = Math.max(5, level - 2); // Coarser for very spread data
        } else if (avgDimension > 1000) {
            level = Math.max(6, level - 1); // Slightly coarser for spread data
        }

        // Clamp to reasonable range
        return (byte) Math.max(5, Math.min(15, level));
    }

    /**
     * Analyze if data would benefit from Morton sorting at given level
     */
    public static boolean shouldUseMortonSort(List<Point3f> positions, byte level) {
        if (positions.size() < 1000) {
            return false; // Not worth the overhead for small datasets
        }

        // Morton sorting is most beneficial when:
        // 1. Data is spatially clustered
        // 2. Level is not too deep (cells are not too small)
        // 3. Dataset is large enough to benefit from cache locality

        if (level > 12) {
            return false; // Cells too small, sorting won't help
        }

        // Simple clustering check - sample positions
        int sampleSize = Math.min(100, positions.size());
        float avgDistance = 0;
        for (int i = 0; i < sampleSize; i++) {
            int idx1 = (int) (Math.random() * positions.size());
            int idx2 = (int) (Math.random() * positions.size());
            if (idx1 != idx2) {
                Point3f p1 = positions.get(idx1);
                Point3f p2 = positions.get(idx2);
                float dist = (float) Math.sqrt(
                (p1.x - p2.x) * (p1.x - p2.x) + (p1.y - p2.y) * (p1.y - p2.y) + (p1.z - p2.z) * (p1.z - p2.z));
                avgDistance += dist;
            }
        }
        avgDistance /= sampleSize;

        // If average distance is small relative to space, data is clustered
        return avgDistance < 1000; // Threshold based on typical data
    }
}
