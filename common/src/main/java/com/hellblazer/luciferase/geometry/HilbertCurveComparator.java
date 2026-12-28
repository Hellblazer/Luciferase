/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * 
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 * 
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 * 
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.geometry;

import javax.vecmath.Vector3f;
import java.util.Comparator;

/**
 * A comparator that orders 3D points according to their position along a 3D Hilbert curve.
 * 
 * The Hilbert curve is a space-filling curve that preserves spatial locality - points that
 * are close in 3D space tend to be close along the curve. This makes it useful for spatial
 * indexing, cache-efficient traversal, and spatial clustering.
 * 
 * This implementation uses a fixed-precision integer approach where floating-point coordinates
 * are quantized to a configurable number of bits (default 21 bits per dimension for 63-bit total).
 * 
 * @author <a href="mailto:hal.hildebrand@gmail.com">Hal Hildebrand</a>
 */
public class HilbertCurveComparator implements Comparator<Vector3f> {
    
    /**
     * Default number of bits per dimension (21 bits * 3 = 63 bits total)
     */
    public static final int DEFAULT_BITS_PER_DIM = 21;
    
    private final int bitsPerDim;
    private final long maxCoord;
    private final float minX, minY, minZ;
    private final float rangeX, rangeY, rangeZ;
    
    /**
     * Create a Hilbert curve comparator for the unit cube [0,1]³ with default precision.
     */
    public HilbertCurveComparator() {
        this(0, 0, 0, 1, 1, 1, DEFAULT_BITS_PER_DIM);
    }
    
    /**
     * Create a Hilbert curve comparator for a specific bounding box with default precision.
     * 
     * @param minX minimum X coordinate
     * @param minY minimum Y coordinate
     * @param minZ minimum Z coordinate
     * @param maxX maximum X coordinate
     * @param maxY maximum Y coordinate
     * @param maxZ maximum Z coordinate
     */
    public HilbertCurveComparator(float minX, float minY, float minZ,
                                  float maxX, float maxY, float maxZ) {
        this(minX, minY, minZ, maxX, maxY, maxZ, DEFAULT_BITS_PER_DIM);
    }
    
    /**
     * Create a Hilbert curve comparator for a specific bounding box and precision.
     * 
     * @param minX minimum X coordinate
     * @param minY minimum Y coordinate
     * @param minZ minimum Z coordinate
     * @param maxX maximum X coordinate
     * @param maxY maximum Y coordinate
     * @param maxZ maximum Z coordinate
     * @param bitsPerDim number of bits per dimension (max 21 for 63-bit total)
     */
    public HilbertCurveComparator(float minX, float minY, float minZ,
                                  float maxX, float maxY, float maxZ,
                                  int bitsPerDim) {
        if (bitsPerDim < 1 || bitsPerDim > 21) {
            throw new IllegalArgumentException("Bits per dimension must be between 1 and 21");
        }
        if (maxX <= minX || maxY <= minY || maxZ <= minZ) {
            throw new IllegalArgumentException("Invalid bounding box");
        }
        
        this.bitsPerDim = bitsPerDim;
        this.maxCoord = (1L << bitsPerDim) - 1;
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.rangeX = maxX - minX;
        this.rangeY = maxY - minY;
        this.rangeZ = maxZ - minZ;
    }
    
    @Override
    public int compare(Vector3f v1, Vector3f v2) {
        long hilbert1 = computeHilbertIndex(v1);
        long hilbert2 = computeHilbertIndex(v2);
        return Long.compare(hilbert1, hilbert2);
    }
    
    /**
     * Compute the Hilbert curve index for a 3D point.
     * 
     * @param point the 3D point
     * @return the Hilbert curve index
     */
    public long computeHilbertIndex(Vector3f point) {
        // Quantize floating-point coordinates to integers
        long x = quantize(point.x, minX, rangeX);
        long y = quantize(point.y, minY, rangeY);
        long z = quantize(point.z, minZ, rangeZ);
        
        // Compute Hilbert index using bit manipulation
        return coordinatesToHilbert(x, y, z);
    }
    
    /**
     * Quantize a floating-point coordinate to an integer in the range [0, maxCoord].
     */
    private long quantize(float value, float min, float range) {
        float normalized = (value - min) / range;
        // Clamp to [0, 1]
        normalized = Math.max(0.0f, Math.min(1.0f, normalized));
        return (long)(normalized * maxCoord);
    }
    
    /**
     * Convert 3D coordinates to Hilbert curve index: the transpose form of J. Skilling, "Programming the Hilbert
     * curve" (AIP Conference Proceedings 707, 2004), with its bits interleaved, x first.
     */
    private long coordinatesToHilbert(long x, long y, long z) {
        long[] axes = { x, y, z };
        long top = 1L << (bitsPerDim - 1);

        // Undo, from the coarsest level down, the reflections and exchanges of the sub-cubes
        for (long q = top; q > 1; q >>= 1) {
            long low = q - 1;
            for (int i = 0; i < 3; i++) {
                if ((axes[i] & q) != 0) {
                    axes[0] ^= low;
                } else {
                    long swap = (axes[0] ^ axes[i]) & low;
                    axes[0] ^= swap;
                    axes[i] ^= swap;
                }
            }
        }

        // Gray encode
        axes[1] ^= axes[0];
        axes[2] ^= axes[1];
        long flip = 0;
        for (long q = top; q > 1; q >>= 1) {
            if ((axes[2] & q) != 0) {
                flip ^= q - 1;
            }
        }

        long hilbert = 0;
        for (int bit = bitsPerDim - 1; bit >= 0; bit--) {
            for (int i = 0; i < 3; i++) {
                hilbert = (hilbert << 1) | (((axes[i] ^ flip) >>> bit) & 1);
            }
        }
        return hilbert;
    }

    /**
     * Create a comparator for points in a cube centered at origin.
     * 
     * @param halfSize half the size of the cube
     * @return a Hilbert curve comparator for the cube
     */
    public static HilbertCurveComparator forCube(float halfSize) {
        return new HilbertCurveComparator(-halfSize, -halfSize, -halfSize,
                                          halfSize, halfSize, halfSize);
    }
    
    /**
     * Create a comparator for points in a box.
     * 
     * @param width box width (X dimension)
     * @param height box height (Y dimension)
     * @param depth box depth (Z dimension)
     * @return a Hilbert curve comparator for the box centered at origin
     */
    public static HilbertCurveComparator forBox(float width, float height, float depth) {
        float halfW = width / 2;
        float halfH = height / 2;
        float halfD = depth / 2;
        return new HilbertCurveComparator(-halfW, -halfH, -halfD,
                                          halfW, halfH, halfD);
    }
    
    /**
     * Calculate the Euclidean distance between two 3D points.
     * 
     * @param v1 first point
     * @param v2 second point
     * @return the distance between the points
     */
    public static float distance(Vector3f v1, Vector3f v2) {
        float dx = v2.x - v1.x;
        float dy = v2.y - v1.y;
        float dz = v2.z - v1.z;
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
    
    /**
     * Calculate the squared Euclidean distance between two 3D points.
     * More efficient when you only need to compare distances.
     * 
     * @param v1 first point
     * @param v2 second point
     * @return the squared distance between the points
     */
    public static float distanceSquared(Vector3f v1, Vector3f v2) {
        float dx = v2.x - v1.x;
        float dy = v2.y - v1.y;
        float dz = v2.z - v1.z;
        return dx * dx + dy * dy + dz * dz;
    }
}