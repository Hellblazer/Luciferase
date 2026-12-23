/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Thread-safe LRU cache for k-nearest neighbor search results.
 * 
 * Implements the caching strategy from "Space-Filling Trees for Motion Planning":
 * - Cache k-NN results using composite query key (query point + k + maxDistance)
 * - Version tracking for invalidation; storing under a new version drops the entries of the old one
 * - LRU eviction for memory management: at most {@code maxEntries} results holding at most {@value #MAX_IDS_HELD}
 *   entity ids between them; a result of more than {@value #MAX_IDS_PER_RESULT} ids is not kept
 *
 * A hit needs the same query to be repeated with no write in between.
 *
 * @author hal.hildebrand
 * @param <Key> Spatial key type (MortonKey or TetreeKey)
 * @param <ID> Entity ID type
 */
public class KNNCache<Key extends SpatialKey<Key>, ID extends EntityID> {

    /**
     * Cached k-NN search result with versioning
     */
    public record CachedResult<ID>(
        List<ID> entityIds,
        List<Float> distances,
        long version
    ) {
        public CachedResult {
            entityIds = List.copyOf(entityIds);
            distances = List.copyOf(distances);
        }
    }

    private static final int DEFAULT_MAX_ENTRIES = 10000;
    /** The most ids one cached result holds: copying a larger one costs more memory than the search it saves. */
    private static final int MAX_IDS_PER_RESULT  = 1_000;
    /** The most ids all cached results hold between them. */
    private static final int MAX_IDS_HELD        = 100_000;
    private static final float LOAD_FACTOR = 0.75f;

    // Cache is a LinkedHashMap with access-order semantics — get() mutates
    // the access-order list, so every public op (including reads) must
    // exclude all other accessors. The prior implementation paired a
    // ReadWriteLock (allowing concurrent get() under read mode) with
    // Collections.synchronizedMap. Despite the layered look, the
    // synchronizedMap wrapper actually held its internal monitor across the
    // full LinkedHashMap.get() call (including the access-order mutation),
    // so the two-lock scheme was correct but redundant — every effective
    // serialization happened on the synchronizedMap monitor. A single
    // ReentrantLock provides the same semantics with one obvious primitive
    // and removes the locked-inside-a-lock confusion the prior pattern
    // invited.
    private final Map<KNNQueryKey<Key>, CachedResult<ID>> cache;
    private final ReentrantLock lock = new ReentrantLock();
    private final int maxEntries;
    // The version of the entries held, and how many ids they hold; guarded by lock
    private long      storedVersion;
    private int       idsHeld;
    // Gives the cell of a key that was made without one
    private final Function<Point3f, Key> cellOf;

    // Statistics — incremented under the cache lock. Counters are read under
    // the cache lock via getStats() for a consistent (hits, misses, invalidations, size)
    // snapshot; they are no longer a lock-free approximate read. AtomicLong is retained
    // for the increment-without-result pattern (no return value needed at write sites).
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong invalidations = new AtomicLong();

    /**
     * Create k-NN cache with default capacity (10,000 entries)
     */
    public KNNCache() {
        this(DEFAULT_MAX_ENTRIES);
    }

    /**
     * Create k-NN cache with specified capacity
     * 
     * @param maxEntries Maximum number of cached entries (LRU eviction when exceeded)
     */
    public KNNCache(int maxEntries) {
        this(maxEntries, null);
    }

    /**
     * Create a k-NN cache of the default capacity whose keys may be made without a cell.
     *
     * @param cellOf the cell of a query point, for {@link #invalidatePosition}
     */
    public KNNCache(Function<Point3f, Key> cellOf) {
        this(DEFAULT_MAX_ENTRIES, Objects.requireNonNull(cellOf, "cellOf cannot be null"));
    }

    private KNNCache(int maxEntries, Function<Point3f, Key> cellOf) {
        this.maxEntries = maxEntries;
        this.cellOf = cellOf;
        // LinkedHashMap with access-order for LRU eviction, growing as it fills: clearing it costs its size. No
        // synchronizedMap wrapper — all access is serialized by the outer ReentrantLock.
        this.cache = new LinkedHashMap<>(16, LOAD_FACTOR, true);
    }

    /**
     * Get cached k-NN result if valid
     * 
     * @param queryKey Composite query key (position + k + maxDistance)
     * @param currentVersion Current version number for validation
     * @return Cached result if valid, null if miss or stale
     */
    public CachedResult<ID> get(KNNQueryKey<Key> queryKey, long currentVersion) {
        lock.lock();
        try {
            var cached = cache.get(queryKey);
            if (cached == null) {
                misses.incrementAndGet();
                return null;
            }

            // Version check: cache valid if versions match
            if (cached.version != currentVersion) {
                misses.incrementAndGet();
                return null;
            }

            hits.incrementAndGet();
            return cached;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Cache k-NN search result
     *
     * @param queryKey Composite query key (position + k + maxDistance)
     * @param entityIds List of entity IDs in order of increasing distance
     * @param distances Corresponding distances
     * @param version Current version number
     */
    public void put(KNNQueryKey<Key> queryKey, List<ID> entityIds, List<Float> distances, long version) {
        if (entityIds.size() != distances.size()) {
            throw new IllegalArgumentException(
                "Entity IDs and distances must have same size: " +
                entityIds.size() + " vs " + distances.size()
            );
        }
        store(queryKey, entityIds, distances, version);
    }

    /** Cache a result without its distances: {@link CachedResult#distances()} is empty. */
    public void put(KNNQueryKey<Key> queryKey, List<ID> entityIds, long version) {
        store(queryKey, entityIds, List.of(), version);
    }

    private void store(KNNQueryKey<Key> queryKey, List<ID> entityIds, List<Float> distances, long version) {
        lock.lock();
        try {
            if (version != storedVersion) {
                // Entries of another version can never be returned for this one
                invalidations.addAndGet(cache.size());
                clearEntries();
                storedVersion = version;
            }
            if (entityIds.size() > MAX_IDS_PER_RESULT) {
                forget(queryKey);
                return;
            }
            var previous = cache.put(queryKey, new CachedResult<>(entityIds, distances, version));
            idsHeld += entityIds.size() - (previous == null ? 0 : previous.entityIds().size());
            var eldest = cache.values().iterator();
            while (cache.size() > maxEntries || idsHeld > MAX_IDS_HELD) {
                idsHeld -= eldest.next().entityIds().size();
                eldest.remove();
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean forget(KNNQueryKey<Key> queryKey) {
        var removed = cache.remove(queryKey);
        if (removed == null) {
            return false;
        }
        idsHeld -= removed.entityIds().size();
        return true;
    }

    private void clearEntries() {
        cache.clear();
        idsHeld = 0;
    }

    /**
     * Invalidate cache entry for a specific query
     *
     * @param queryKey Query key to invalidate
     */
    public void invalidate(KNNQueryKey<Key> queryKey) {
        lock.lock();
        try {
            if (forget(queryKey)) {
                invalidations.incrementAndGet();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Invalidate all cache entries for a specific spatial position
     * (all queries at that position, regardless of k or maxDistance).
     * The index does not call it, a write empties the whole cache there; it is for callers with a cache of their own.
     *
     * @param spatialKey Spatial key to invalidate
     */
    public void invalidatePosition(Key spatialKey) {
        lock.lock();
        try {
            var keysToRemove = cache.keySet().stream()
                .filter(qk -> spatialKey.equals(cellOf(qk)))
                .toList();
            for (var key : keysToRemove) {
                forget(key);
                invalidations.incrementAndGet();
            }
        } finally {
            lock.unlock();
        }
    }

    private Key cellOf(KNNQueryKey<Key> queryKey) {
        if (queryKey.spatialKey() != null || cellOf == null) {
            return queryKey.spatialKey();
        }
        return cellOf.apply(new Point3f(Float.intBitsToFloat(queryKey.xBits()),
                                        Float.intBitsToFloat(queryKey.yBits()),
                                        Float.intBitsToFloat(queryKey.zBits())));
    }

    /**
     * Invalidate all cache entries
     */
    public void invalidateAll() {
        lock.lock();
        try {
            int count = cache.size();
            clearEntries();
            invalidations.addAndGet(count);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get current cache size
     */
    public int size() {
        lock.lock();
        try {
            return cache.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get cache hit rate (0.0 to 1.0). Takes the cache lock to produce a snapshot
     * consistent with {@link #getStats()} — the two methods now agree on the hit rate
     * for the same moment in time (Luciferase-7wzml.149).
     */
    public double getHitRate() {
        return getStats().hitRate();
    }

    /**
     * Get cache statistics
     *
     * @return Statistics summary
     */
    public CacheStats getStats() {
        lock.lock();
        try {
            return new CacheStats(hits.get(), misses.get(), invalidations.get(), cache.size(), maxEntries);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reset statistics counters
     */
    public void resetStats() {
        lock.lock();
        try {
            hits.set(0);
            misses.set(0);
            invalidations.set(0);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Cache statistics snapshot
     */
    public record CacheStats(
        long hits,
        long misses,
        long invalidations,
        int currentSize,
        int maxSize
    ) {
        public double hitRate() {
            long total = hits + misses;
            return total == 0 ? 0.0 : (double) hits / total;
        }

        @Override
        public String toString() {
            return String.format(
                "KNNCache[hits=%d, misses=%d, hitRate=%.1f%%, invalidations=%d, size=%d/%d]",
                hits, misses, hitRate() * 100, invalidations, currentSize, maxSize
            );
        }
    }
}
