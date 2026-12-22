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
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;

/**
 * Beam optimization for ESVT ray traversal.
 *
 * <p>Implements a two-pass rendering algorithm that exploits ray coherence
 * to reduce traversal overhead:
 *
 * <ol>
 *   <li><b>Coarse pass:</b> Render at reduced resolution (1/4 by default),
 *       storing minimum t-values (first hit distances)</li>
 *   <li><b>Fine pass:</b> For each fine ray, read the coarse pixels that bracket it
 *       and start the ray a little before their nearest hit</li>
 * </ol>
 *
 * <p>Coarse pixel k holds the ray through the middle of the block of fine pixels k*B .. k*B + B - 1, so a fine pixel
 * x is bracketed by the coarse pixels floor((x - B/2) / B) and that plus one.
 *
 * <p>This is an approximation, not a bound (Luciferase-r8jrw). A surface thinner than the gap between two coarse rays can
 * lie between them, and then the fine ray starts behind it and hits what is farther, or nothing. The start is moved
 * back by the depth spread of the window and the gap, and the ray starts at 0 where a coarse ray in the window missed
 * or the depths in the window differ by more than twice the gap (a step or a steep surface).
 *
 * <p><b>Reference:</b> Adapted from ESVO (Efficient Sparse Voxel Octrees)
 * beam optimization technique.
 *
 * @author hal.hildebrand
 */
public final class ESVTBeamOptimization {

    /** Default coarse size (renders at 1/coarseSize resolution) */
    public static final int DEFAULT_COARSE_SIZE = 4;

    /** Missing t-value marker */
    private static final float NO_HIT = Float.MAX_VALUE;

    private final int coarseSize;
    private final int coarseWidth;
    private final int coarseHeight;
    private final float[] coarseBuffer;

    private final ESVTTraversal traversal;

    /**
     * Create beam optimization for given frame dimensions.
     *
     * @param frameWidth Full resolution width
     * @param frameHeight Full resolution height
     * @param coarseSize Resolution divisor (default 4 = 1/4 resolution)
     */
    public ESVTBeamOptimization(int frameWidth, int frameHeight, int coarseSize) {
        this.coarseSize = coarseSize;
        // Add 1 to ensure coverage at boundaries
        this.coarseWidth = (frameWidth + coarseSize - 1) / coarseSize + 1;
        this.coarseHeight = (frameHeight + coarseSize - 1) / coarseSize + 1;
        this.coarseBuffer = new float[coarseWidth * coarseHeight];
        this.traversal = ESVTTraversal.create();
        clearCoarseBuffer();
    }

    /**
     * Create beam optimization with default coarse size (4).
     */
    public ESVTBeamOptimization(int frameWidth, int frameHeight) {
        this(frameWidth, frameHeight, DEFAULT_COARSE_SIZE);
    }

    /**
     * Clear the coarse buffer (reset to no-hit state).
     */
    public void clearCoarseBuffer() {
        for (int i = 0; i < coarseBuffer.length; i++) {
            coarseBuffer[i] = NO_HIT;
        }
    }

    /**
     * Execute coarse pass for a set of rays.
     *
     * <p>Casts rays at coarse resolution and stores t-min values.
     *
     * @param rays Array of rays covering the coarse grid
     * @param nodes ESVT nodes
     * @param rootIdx Root node index
     */
    public void executeCoarsePass(ESVTRay[] rays, ESVTNodeUnified[] nodes, int rootIdx) {
        clearCoarseBuffer();

        for (int cy = 0; cy < coarseHeight; cy++) {
            for (int cx = 0; cx < coarseWidth; cx++) {
                int coarseIdx = cy * coarseWidth + cx;
                if (coarseIdx < rays.length) {
                    var result = traversal.castRay(rays[coarseIdx], nodes, rootIdx);
                    coarseBuffer[coarseIdx] = result.hit ? result.t : NO_HIT;
                }
            }
        }
    }

    /**
     * The distance at which the fine ray of pixel (fineX, fineY) may start, from the three-by-three coarse pixels around
     * the nearer of the two that bracket it on each axis.
     *
     * <p>Returns 0 (skip nothing) when a bracketing pixel is outside the buffer, when any coarse pixel of the window
     * missed, or when the window's depths differ by more than {@code 2 * gap}. Otherwise returns the nearest depth in the
     * window less its spread and less {@code gap}.
     *
     * @param fineX Fine pixel X coordinate
     * @param fineY Fine pixel Y coordinate
     * @param gap   The distance between neighbouring coarse rays at the depth of the hit, in the scene's units
     * @return The start distance, 0 for none
     */
    public float getBeamStart(int fineX, int fineY, float gap) {
        int half = coarseSize / 2;
        int kx = Math.floorDiv(fineX - half, coarseSize);
        int ky = Math.floorDiv(fineY - half, coarseSize);
        if (kx < 0 || ky < 0 || kx + 1 >= coarseWidth || ky + 1 >= coarseHeight) {
            return 0.0f;
        }
        int centreX = kx + (((fineX - half) - kx * coarseSize) * 2 >= coarseSize ? 1 : 0);
        int centreY = ky + (((fineY - half) - ky * coarseSize) * 2 >= coarseSize ? 1 : 0);

        float nearest = Float.MAX_VALUE;
        float farthest = 0.0f;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                int cx = Math.min(Math.max(centreX + dx, 0), coarseWidth - 1);
                int cy = Math.min(Math.max(centreY + dy, 0), coarseHeight - 1);
                float t = coarseBuffer[cy * coarseWidth + cx];
                if (!(t > 0.0f) || t >= NO_HIT) {
                    return 0.0f;
                }
                nearest = Math.min(nearest, t);
                farthest = Math.max(farthest, t);
            }
        }
        float spread = farthest - nearest;
        if (spread > 2.0f * gap) {
            return 0.0f;
        }
        return Math.max(0.0f, nearest - spread - gap);
    }

    /**
     * Apply beam optimization to a ray before traversal.
     *
     * @param ray The ray to optimize
     * @param fineX Fine pixel X coordinate
     * @param fineY Fine pixel Y coordinate
     * @param gap   The distance between neighbouring coarse rays at the depth of the hit
     */
    public void applyToRay(ESVTRay ray, int fineX, int fineY, float gap) {
        float start = getBeamStart(fineX, fineY, gap);
        if (start > ray.tMin) {
            ray.tMin = start;
        }
    }

    /**
     * Execute fine pass with beam optimization.
     *
     * <p>Casts rays using coarse data to skip empty space.
     *
     * @param rays Array of fine rays
     * @param pixelCoords Array of [x,y] pixel coordinates for each ray
     * @param gap   The distance between neighbouring coarse rays at the depth of the hit
     * @param nodes ESVT nodes
     * @param rootIdx Root node index
     * @return Array of traversal results
     */
    public ESVTResult[] executeFinePass(ESVTRay[] rays, int[][] pixelCoords, float gap,
                                        ESVTNodeUnified[] nodes, int rootIdx) {
        var results = new ESVTResult[rays.length];

        for (int i = 0; i < rays.length; i++) {
            var ray = rays[i];
            if (pixelCoords != null && i < pixelCoords.length) {
                applyToRay(ray, pixelCoords[i][0], pixelCoords[i][1], gap);
            }
            results[i] = traversal.castRay(ray, nodes, rootIdx);
        }

        return results;
    }

    /**
     * Execute full two-pass beam-optimized rendering.
     *
     * @param coarseRays Rays for coarse pass
     * @param fineRays Rays for fine pass
     * @param finePixelCoords Pixel coordinates for fine rays
     * @param gap The distance between neighbouring coarse rays at the depth of the hit
     * @param nodes ESVT nodes
     * @param rootIdx Root node index
     * @return Fine pass results
     */
    public ESVTResult[] executeBeamOptimizedRender(
            ESVTRay[] coarseRays, ESVTRay[] fineRays, int[][] finePixelCoords, float gap,
            ESVTNodeUnified[] nodes, int rootIdx) {

        // Coarse pass
        executeCoarsePass(coarseRays, nodes, rootIdx);

        // Fine pass with beam optimization
        return executeFinePass(fineRays, finePixelCoords, gap, nodes, rootIdx);
    }

    /**
     * Get statistics about beam optimization effectiveness.
     */
    public BeamStats getStats() {
        int coarseHits = 0;
        float totalT = 0;

        for (float t : coarseBuffer) {
            if (t < NO_HIT) {
                coarseHits++;
                totalT += t;
            }
        }

        return new BeamStats(
            coarseWidth * coarseHeight,
            coarseHits,
            coarseHits > 0 ? totalT / coarseHits : 0
        );
    }

    // Accessors
    public int getCoarseWidth() { return coarseWidth; }
    public int getCoarseHeight() { return coarseHeight; }
    public int getCoarseSize() { return coarseSize; }
    public float[] getCoarseBuffer() { return coarseBuffer; }

    /**
     * Statistics about beam optimization effectiveness.
     */
    public record BeamStats(int coarsePixels, int coarseHits, float avgTmin) {
        public float hitRate() {
            return coarsePixels > 0 ? (float) coarseHits / coarsePixels : 0;
        }

        @Override
        public String toString() {
            return String.format("BeamStats[pixels=%d, hits=%d (%.1f%%), avgTmin=%.3f]",
                coarsePixels, coarseHits, hitRate() * 100, avgTmin);
        }
    }
}
