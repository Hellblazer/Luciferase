/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.SpatialKey;

import javax.vecmath.Point3f;
import java.util.Objects;

/**
 * Composite cache key for k-NN queries that includes all query parameters.
 *
 * <p>Two queries share a key only when they ask the same thing: the same query point (its exact {@code float} values),
 * the same {@code k} and the same {@code maxDistance}. A key holding only a spatial cell does not identify a query
 * point, and {@code KnnSearcher} does not make one.
 *
 * @author hal.hildebrand
 * @param <Key> Spatial key type (MortonKey or TetreeKey)
 * @param spatialKey  the cell of the query point, or {@code null} where it was not computed: the point determines it,
 *                    and {@link KNNCache#invalidatePosition} computes it when it needs it
 * @param k           the number of neighbors
 * @param maxDistance the maximum search distance; 0 asks for the entities at the point
 * @param xBits       {@link Float#floatToIntBits} of the query point's x, or -1 for a key without a point
 * @param yBits       the same for y
 * @param zBits       the same for z
 */
public record KNNQueryKey<Key extends SpatialKey<Key>>(
    Key spatialKey,
    int k,
    float maxDistance,
    int xBits,
    int yBits,
    int zBits
) {
    // floatToIntBits never returns -1: it collapses every NaN to 0x7fc00000
    private static final int NO_POINT = -1;

    public KNNQueryKey {
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive: " + k);
        }
        if (maxDistance < 0) {
            throw new IllegalArgumentException("maxDistance must not be negative: " + maxDistance);
        }
    }

    /**
     * A key without a query point, naming a cell only: it equals no key of a query from a point. The index makes none;
     * it is for callers with a cache of their own.
     */
    public KNNQueryKey(Key spatialKey, int k, float maxDistance) {
        this(spatialKey, k, maxDistance, NO_POINT, NO_POINT, NO_POINT);
    }

    /** The key of the query from {@code point}, which lies in the cell {@code spatialKey}. */
    public KNNQueryKey(Key spatialKey, Point3f point, int k, float maxDistance) {
        this(spatialKey, k, maxDistance, Float.floatToIntBits(point.x), Float.floatToIntBits(point.y),
             Float.floatToIntBits(point.z));
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof KNNQueryKey<?> other)) return false;

        return this.k == other.k &&
               this.xBits == other.xBits && this.yBits == other.yBits && this.zBits == other.zBits &&
               Float.compare(this.maxDistance, other.maxDistance) == 0 &&
               Objects.equals(this.spatialKey, other.spatialKey);
    }

    @Override
    public int hashCode() {
        int result = Objects.hashCode(spatialKey);
        result = 31 * result + Integer.hashCode(k);
        result = 31 * result + Float.hashCode(maxDistance);
        result = 31 * result + xBits;
        result = 31 * result + yBits;
        result = 31 * result + zBits;
        return result;
    }

    @Override
    public String toString() {
        return "KNNQueryKey[key=" + spatialKey + ", point=(" + Float.intBitsToFloat(xBits) + ", "
               + Float.intBitsToFloat(yBits) + ", " + Float.intBitsToFloat(zBits) + "), k=" + k + ", maxDist="
               + maxDistance + "]";
    }
}
