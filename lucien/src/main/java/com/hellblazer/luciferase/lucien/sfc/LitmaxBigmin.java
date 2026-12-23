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
package com.hellblazer.luciferase.lucien.sfc;

import com.hellblazer.luciferase.geometry.MortonCurve;

import java.util.ArrayList;
import java.util.List;

/**
 * LITMAX/BIGMIN algorithm for efficient range queries on Morton-encoded spatial data.
 *
 * This class provides the core algorithm for computing optimal Morton code intervals
 * that cover an axis-aligned query box. The LITMAX/BIGMIN algorithm exploits the
 * Z-order curve structure to skip large portions of the Morton code space that
 * fall outside the query region.
 *
 * <h2>Algorithm Overview</h2>
 * For a 3D query box [minX, maxX] × [minY, maxY] × [minZ, maxZ]:
 * <ol>
 *   <li>Start at the minimum Morton code in the query region</li>
 *   <li>Use BIGMIN to jump over codes outside the query box</li>
 *   <li>Extend contiguous intervals as far as possible</li>
 *   <li>Repeat until the entire query region is covered</li>
 * </ol>
 *
 * <h2>Key Properties</h2>
 * <ul>
 *   <li>An aligned power-of-two cube yields 1 interval. Any other box yields
 *       one interval per maximal run of consecutive Morton codes among its
 *       cells; the count has no small constant bound (13 for a 3×3×3 box at the
 *       origin, 104 for 6×6×6 at (1,1,1), 194 for 8×8×8 at (1,1,1))</li>
 *   <li>Intervals are non-overlapping and together provide complete coverage</li>
 *   <li>Significantly faster than naive enumeration for large query boxes</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Compute intervals for a query box
 * List<SFCInterval> intervals = LitmaxBigmin.computeIntervals(
 *     minX, minY, minZ, maxX, maxY, maxZ);
 *
 * // Use intervals for efficient range queries
 * for (SFCInterval interval : intervals) {
 *     // Query data structure with [interval.start(), interval.end()]
 * }
 * }</pre>
 *
 * @author hal.hildebrand
 * @see SFCInterval
 */
public final class LitmaxBigmin {

    private LitmaxBigmin() {
        // Utility class - no instantiation
    }

    /**
     * Compute the SFC intervals that cover a query region using LITMAX/BIGMIN.
     *
     * This is the main entry point for range query optimization. It produces
     * a minimal set of contiguous Morton code intervals that together cover
     * exactly the cells in the specified 3D query box.
     *
     * @param minX minimum X coordinate (grid cell index)
     * @param minY minimum Y coordinate (grid cell index)
     * @param minZ minimum Z coordinate (grid cell index)
     * @param maxX maximum X coordinate (grid cell index)
     * @param maxY maximum Y coordinate (grid cell index)
     * @param maxZ maximum Z coordinate (grid cell index)
     * @return list of non-overlapping SFCIntervals covering the query box
     */
    public static List<SFCInterval> computeIntervals(int minX, int minY, int minZ,
                                                      int maxX, int maxY, int maxZ) {
        var intervals = new ArrayList<SFCInterval>();

        // Ensure valid bounds
        minX = Math.max(0, minX);
        minY = Math.max(0, minY);
        minZ = Math.max(0, minZ);
        maxX = Math.max(minX, maxX);
        maxY = Math.max(minY, maxY);
        maxZ = Math.max(minZ, maxZ);

        // Compute Morton code bounds by checking ALL 8 corners of the AABB
        // Morton codes don't preserve AABB ordering, so we must find actual min/max
        long minMorton = Long.MAX_VALUE;
        long maxMorton = Long.MIN_VALUE;

        int[] xs = {minX, maxX};
        int[] ys = {minY, maxY};
        int[] zs = {minZ, maxZ};

        for (int x : xs) {
            for (int y : ys) {
                for (int z : zs) {
                    long morton = MortonCurve.encode(x, y, z);
                    minMorton = Math.min(minMorton, morton);
                    maxMorton = Math.max(maxMorton, morton);
                }
            }
        }

        // Iterate through the Morton range, finding intervals using LITMAX/BIGMIN
        var current = minMorton;
        while (current <= maxMorton) {
            // Find the start of the next interval (first code in query >= current)
            var intervalStart = findNextInRange(current, minX, minY, minZ, maxX, maxY, maxZ, maxMorton);
            if (intervalStart < 0) {
                break; // No more codes in query
            }

            // Find the end of this interval (last contiguous code in query)
            var intervalEnd = findIntervalEnd(intervalStart, minX, minY, minZ, maxX, maxY, maxZ, maxMorton);

            intervals.add(new SFCInterval(intervalStart, intervalEnd));

            // Move past this interval. The far corner of the domain has the largest code there is, and one past it
            // wraps to the smallest, which would start the walk over without end.
            if (intervalEnd >= maxMorton) {
                break;
            }
            current = intervalEnd + 1;
        }

        return intervals;
    }

    /**
     * Find the next Morton code >= start that is inside the query box.
     *
     * Uses BIGMIN to efficiently skip codes that are outside the query region.
     *
     * @param start    the starting Morton code
     * @param minX     minimum X coordinate
     * @param minY     minimum Y coordinate
     * @param minZ     minimum Z coordinate
     * @param maxX     maximum X coordinate
     * @param maxY     maximum Y coordinate
     * @param maxZ     maximum Z coordinate
     * @param maxMorton maximum Morton code to consider
     * @return the next valid Morton code, or -1 if none found
     */
    public static long findNextInRange(long start, int minX, int minY, int minZ,
                                        int maxX, int maxY, int maxZ, long maxMorton) {
        var current = start;
        while (current <= maxMorton) {
            var coords = MortonCurve.decode(current);
            if (coords[0] >= minX && coords[0] <= maxX &&
                coords[1] >= minY && coords[1] <= maxY &&
                coords[2] >= minZ && coords[2] <= maxZ) {
                return current;
            }

            // Use BIGMIN to jump to the next potentially valid Morton code
            current = bigmin(current, minX, minY, minZ, maxX, maxY, maxZ);
        }
        return -1;
    }

    /**
     * Find the end of the contiguous interval starting at intervalStart.
     *
     * Extends the interval as far as possible while all codes remain inside
     * the query box.
     *
     * <p>Uses an O(bits²) aligned-block walk instead of a O(range) linear scan.
     * At each step the highest power-of-2-aligned block starting at {@code end+1}
     * that is entirely within the box is consumed in a single jump, giving
     * O(log range) outer iterations and O(bits) inner checks per iteration —
     * bounded in total by O(bits²) ≈ 4 000 operations regardless of range size.
     *
     * <p>A Morton-aligned block [base, base+2ᵏ-1] where {@code base} has its
     * lower k bits all zero has analytically-computable per-dimension coordinate
     * ranges: dimension d spans
     * {@code [baseCoord_d, baseCoord_d | freeMask_d]} where
     * {@code freeMask_d = (1 << ceil((k-d)/3)) - 1}.  The block is entirely
     * in the query box iff every dimension's range fits within [minD, maxD].
     *
     * @param intervalStart the start of the interval (must be inside the query box)
     * @param minX          minimum X coordinate
     * @param minY          minimum Y coordinate
     * @param minZ          minimum Z coordinate
     * @param maxX          maximum X coordinate
     * @param maxY          maximum Y coordinate
     * @param maxZ          maximum Z coordinate
     * @param maxMorton     maximum Morton code to consider
     * @return the last Morton code in the contiguous interval
     */
    public static long findIntervalEnd(long intervalStart, int minX, int minY, int minZ,
                                        int maxX, int maxY, int maxZ, long maxMorton) {
        long end = intervalStart;

        while (end < maxMorton) {
            long next = end + 1;

            // Largest power-of-2 alignment of `next`: next is 2^k-aligned.
            // numberOfTrailingZeros(next) is safe here: next >= 1 always (end >= 0),
            // and we have end < maxMorton <= Long.MAX_VALUE, so next <= Long.MAX_VALUE.
            int k = Long.numberOfTrailingZeros(next);

            // Clamp so the block fits within maxMorton.
            // (1L << k) - 1 can overflow for k=63, but ntz(next) <= 62 for next >= 2,
            // and for next = 1 (end=0) ntz = 0 so k=0 and no clamping needed.
            while (k > 0 && next + (1L << k) - 1 > maxMorton) {
                k--;
            }

            // Try the largest aligned block first; shrink until one fits in the box or
            // even a single code (k=0) is outside — in which case the run ends.
            boolean extended = false;
            while (k >= 0) {
                if (isAlignedBlockInBox(next, k, minX, minY, minZ, maxX, maxY, maxZ)) {
                    end = next + (1L << k) - 1;
                    extended = true;
                    break;
                }
                k--;
            }
            if (!extended) {
                break;
            }
        }

        return end;
    }

    /**
     * Test whether a 2ᵏ-aligned Morton block is entirely inside the query box.
     *
     * <p>{@code base} must satisfy {@code (base & ((1L<<k)-1)) == 0}, i.e. its
     * lower {@code k} Morton bits are zero.  Under that condition the decoded
     * coordinate for dimension {@code d} spans
     * {@code [baseCoord_d,  baseCoord_d | freeMask_d]} where
     * {@code freeMask_d = (1 << ceil((k-d)/3)) - 1} for {@code k > d}, else 0.
     *
     * @param base  first Morton code of the block (2ᵏ-aligned)
     * @param k     log₂ of the block size; k=0 means a single code
     * @param minX  query box minimum X
     * @param minY  query box minimum Y
     * @param minZ  query box minimum Z
     * @param maxX  query box maximum X
     * @param maxY  query box maximum Y
     * @param maxZ  query box maximum Z
     * @return true iff every Morton code in [base, base+2ᵏ-1] decodes to a
     *         coordinate inside the query box
     */
    static boolean isAlignedBlockInBox(long base, int k,
                                        int minX, int minY, int minZ,
                                        int maxX, int maxY, int maxZ) {
        int[] baseCoords = MortonCurve.decode(base);
        int[] lo = { minX, minY, minZ };
        int[] hi = { maxX, maxY, maxZ };

        for (int d = 0; d < 3; d++) {
            // Number of free bits for dimension d in a 2^k block:
            //   free bits are Morton positions p < k with p%3 == d,
            //   i.e. levels {0, 1, ..., ceil((k-d)/3)-1} — count = ceil((k-d)/3).
            // Integer formula: (k - d + 2) / 3  (matches ceil((k-d)/3) for k > d).
            int freeLen = (k > d) ? ((k - d + 2) / 3) : 0;
            int freeMask = (1 << freeLen) - 1;  // freeLen <= 21 (MAX_REFINEMENT_LEVEL), no overflow

            int minCoord = baseCoords[d];           // lower free bits are 0 in aligned base
            int maxCoord = baseCoords[d] | freeMask;

            if (minCoord < lo[d] || maxCoord > hi[d]) {
                return false;
            }
        }
        return true;
    }

    /**
     * BIGMIN: Find the smallest Morton code > current that could be in the query box.
     *
     * This is the core of the LITMAX/BIGMIN algorithm. It examines the current
     * position relative to the query box and determines the next candidate:
     * <ul>
     *   <li>If current is before the query in any dimension, jump to the query corner</li>
     *   <li>If current is past the query in any dimension, increment to continue searching</li>
     *   <li>Otherwise, return current + 1 (simple increment)</li>
     * </ul>
     *
     * Note: Due to Morton curve structure, valid codes can appear after codes that are
     * outside the query box, so we never fully stop searching until we exceed maxMorton.
     *
     * @param current the current Morton code
     * @param minX    minimum X coordinate
     * @param minY    minimum Y coordinate
     * @param minZ    minimum Z coordinate
     * @param maxX    maximum X coordinate
     * @param maxY    maximum Y coordinate
     * @param maxZ    maximum Z coordinate
     * @return the next candidate Morton code (always > current)
     */
    public static long bigmin(long current, int minX, int minY, int minZ,
                               int maxX, int maxY, int maxZ) {
        // Canonical Tropf-Herzog BIGMIN by bit manipulation (Luciferase-lield): walk the interleaved Morton bits
        // MSB->LSB, refining a per-dimension [min,max] window, and compute the smallest in-box Morton code strictly
        // greater than `current`. This replaces the old fallthrough that, for the above-query case (coord > max),
        // returned current+1 and linearly scanned through potentially millions of out-of-box codes — O(morton-range)
        // instead of O(interval-count). Returns Long.MAX_VALUE when no in-box code exists above `current` (callers
        // bound the search by maxMorton, so this terminates findNextInRange).
        //
        // Dimension/level mapping matches MortonCurve's interleave (encodeLUT: x is the low bit, then y, then z):
        // Morton bit position p -> dimension p%3 (0=x,1=y,2=z), level p/3.
        final int[] min = { minX, minY, minZ };
        final int[] max = { maxX, maxY, maxZ };

        long bigmin = Long.MAX_VALUE;
        final int highestBit = 3 * MortonCurve.MAX_REFINEMENT_LEVEL - 1; // 62 for 21 levels

        for (int pos = highestBit; pos >= 0; pos--) {
            int d = pos % 3;
            int level = pos / 3;

            int curBit = (int) ((current >>> pos) & 1L);
            int minBit = (min[d] >>> level) & 1;
            int maxBit = (max[d] >>> level) & 1;

            if (curBit == 0 && minBit == 0 && maxBit == 0) {
                // both ends below; nothing to do
            } else if (curBit == 0 && minBit == 0 && maxBit == 1) {
                // candidate: min[d] loaded to "max" at this bit (set bit, clear lower), then continue with max lowered
                int[] cand = min.clone();
                cand[d] = loadMax(cand[d], level);
                bigmin = MortonCurve.encode(cand[0], cand[1], cand[2]);
                max[d] = loadMin(max[d], level);
            } else if (curBit == 0 && minBit == 1 && maxBit == 1) {
                // current is below the whole window in this prefix: the min corner is the answer
                bigmin = MortonCurve.encode(min[0], min[1], min[2]);
                break;
            } else if (curBit == 1 && minBit == 0 && maxBit == 0) {
                // current is above the whole window in this prefix: best candidate so far stands
                break;
            } else if (curBit == 1 && minBit == 0 && maxBit == 1) {
                min[d] = loadMax(min[d], level);
            } else {
                // (curBit == 1 && minBit == 1 && maxBit == 1): in-window, descend.
                // (minBit == 1 && maxBit == 0) is impossible since min <= max.
            }
        }

        // Guarantee forward progress for the search loop even in degenerate cases.
        return bigmin > current ? bigmin : Long.MAX_VALUE;
    }

    /** Set bit {@code level} to 1 and all lower bits to 0 (Tropf-Herzog "load max"). */
    private static int loadMax(int value, int level) {
        int below = (1 << (level + 1)) - 1; // bits level..0
        return (value & ~below) | (1 << level);
    }

    /** Set bit {@code level} to 0 and all lower bits to 1 (Tropf-Herzog "load min"). */
    private static int loadMin(int value, int level) {
        int below = (1 << (level + 1)) - 1; // bits level..0
        return (value & ~below) | ((1 << level) - 1);
    }
}
