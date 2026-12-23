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
package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.FineGrainedLockingStrategy;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndexCore;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.entity.EntityDistance;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.internal.ObjectPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The k-nearest-neighbors feature object for a spatial index (RDR-008 P3).
 *
 * <p>Owns the k-NN cluster: the public {@code kNearestNeighbors} query, the SFC-range scan, the nearest-cells-first
 * search, and the cache/path-selection performance counters. The shared storage and concurrency primitives
 * (the sorted node map, the {@link KNNCache}, the entity manager) arrive through {@link SpatialIndexCore}; the
 * subclass-overridden geometry hooks and the façade's input-validation and depth-constant helpers arrive through
 * {@link KnnGeometry}; the read-lock wrapper is supplied as a {@link Supplier} because the façade's
 * {@link FineGrainedLockingStrategy} is mutable via {@code configureFineGrainedLocking}.
 *
 * <h2>The answer</h2>
 *
 * <p>The entities no farther than {@code maxDistance} from the query point, nearest first, equal distances in
 * ascending entity id order ({@link EntityID#compareTo}), cut to {@code k}. Distances are between the query point and
 * the entity's position.
 *
 * <h2>When a cached answer is returned</h2>
 *
 * <p>Only for the same query point (its exact {@code float} values), {@code k} and {@code maxDistance}, and only while
 * the index is unchanged: the version is
 * {@link com.hellblazer.luciferase.lucien.entity.EntityManager#modificationCount()}, so every insert, move, removal,
 * batch operation, rebuild and clear makes older entries stale.
 * A query made by the thread that holds the write lock runs in the middle of a mutation, and neither reads nor writes
 * the cache.
 *
 * <p>The caller holds the index's global read lock across {@link #kNearestNeighbors} (the façade and
 * {@code GhostCoordinator} both do), so no other thread changes the index between the version read, the search and the
 * cache write.
 *
 * <p>The mutable fine-grained locking strategy ({@code configureFineGrainedLocking} replaces it at runtime) is
 * read through {@link SpatialIndexCore#lockingStrategy()} at each call; RDR-008 P6 discharged the prior P3
 * substantive-critic Significant#1 by relocating the field into the core, so this class no longer carries a
 * {@code Supplier<FineGrainedLockingStrategy>} ctor argument.
 *
 * <h2>SFC ranges via the SpatialKey interface</h2>
 *
 * <p>{@link #searchNodes} asks {@link SpatialKey#sfcRangesForKNN} on the index's first key for the SFC ranges to scan.
 * Those ranges must hold every node that holds an entity within {@code maxDistance} of the query point
 * ({@code MortonKey} and {@code TetreeKey} return such ranges for each storage level). Key types without ranges
 * ({@code PrismKey}, {@code PyramidKey}) return the default empty iterable, and the nodes are visited nearest cell
 * first until a cell is farther than the k-th candidate; so is every key type for a {@code maxDistance} that spans the
 * coordinate domain. An entity
 * whose position is in none of the cells that hold it
 * ({@link com.hellblazer.luciferase.lucien.entity.EntityManager#entitiesAwayFromNodes}) is measured directly.
 * RDR-008 P3 follow-up (bead Luciferase-vpl) replaced the prior {@code instanceof MortonKey / TetreeKey} dispatch
 * that coupled this class to the concrete key packages.
 *
 * @param <Key>     the spatial key type
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 * @author hal.hildebrand
 */
public final class KnnSearcher<Key extends SpatialKey<Key>, ID extends EntityID, Content>
implements KnnProvider<Key, ID> {

    /**
     * Performance metrics for the k-NN cluster, exposed via {@link #getKNNPerformanceMetrics}.
     * {@code sfcPruningUsed} counts the computed searches that scanned SFC ranges, and {@code sfcPruningRate} is their
     * share of the computed searches. {@code expandingSearchUsed} is always zero: there is no expanding-radius search.
     */
    public record KNNPerformanceMetrics(long cacheHits, long cacheMisses, long expandingSearchUsed, long sfcPruningUsed,
                                        double cacheHitRate, double sfcPruningRate) {}

    private static final Logger log = LoggerFactory.getLogger(KnnSearcher.class);

    private final SpatialIndexCore<Key, ID, Content> core;
    private final KnnGeometry<Key, ID>               geometry;

    // The order of the answer: by distance, then by entity id. Single instances, because the object pool reuses a
    // queue only for the same comparator.
    private static final Comparator<EntityDistance<?>> NEAREST_FIRST  = (a, b) -> {
        var byDistance = Float.compare(a.distance(), b.distance());
        return byDistance != 0 ? byDistance : a.entityId().compareTo(b.entityId());
    };
    private static final Comparator<EntityDistance<?>> FARTHEST_FIRST = NEAREST_FIRST.reversed();

    // Set by tests: a broken range computation otherwise passes them all, the scan of every node answering for it
    static volatile boolean propagateRangeFailures;

    // Performance counters (P3-main: moved from AbstractSpatialIndex; subclass-private — no external mutators).
    private final AtomicLong knnCacheHits      = new AtomicLong(0);
    private final AtomicLong knnCacheMisses    = new AtomicLong(0);
    private final AtomicLong knnSFCPruningUsed = new AtomicLong(0);

    /**
     * Construct the k-NN searcher. References are stored only — the constructor does not invoke any method on
     * {@code core} or {@code geometry}, so it is safe to construct from inside the façade ctor before the façade
     * is fully initialized (the this-escape invariant documented on {@code AbstractSpatialIndex}).
     */
    public KnnSearcher(SpatialIndexCore<Key, ID, Content> core, KnnGeometry<Key, ID> geometry) {
        this.core = core;
        this.geometry = geometry;
    }

    /**
     * k-NN performance metrics aggregated since construction. Returned as a snapshot record (no live binding).
     */
    public KNNPerformanceMetrics getKNNPerformanceMetrics() {
        var hits = knnCacheHits.get();
        var misses = knnCacheMisses.get();
        var sfc = knnSFCPruningUsed.get();

        var totalQueries = hits + misses;
        var cacheHitRate = totalQueries > 0 ? (double) hits / totalQueries : 0.0;

        var sfcPruningRate = misses > 0 ? (double) sfc / misses : 0.0;

        return new KNNPerformanceMetrics(hits, misses, 0, sfc, cacheHitRate, sfcPruningRate);
    }

    /**
     * Find k nearest neighbors to a query point using spatial locality optimization.
     *
     * @param queryPoint  the point to search from
     * @param k           the number of neighbors to find
     * @param maxDistance maximum search distance
     * @return list of entity IDs sorted by distance (closest first), equal distances by entity id
     */
    @Override
    public List<ID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance) {
        geometry.validateSpatialConstraints(queryPoint);

        if (k <= 0) {
            return Collections.emptyList();
        }

        var spatialIndex = core.spatialIndex();
        var knnCache = core.knnCache();
        log.debug("k-NN search: queryPoint={}, k={}, maxDistance={}", queryPoint, k, maxDistance);

        // The key carries the exact query point; the cache computes its cell if it is ever asked for it
        var queryKey = new KNNQueryKey<Key>(null, queryPoint, k, maxDistance);
        var cacheable = !(core.lock() instanceof ReentrantReadWriteLock rw && rw.isWriteLockedByCurrentThread());
        var currentVersion = core.entityManager().modificationCount();
        if (cacheable) {
            var cached = knnCache.get(queryKey, currentVersion);
            if (cached != null) {
                knnCacheHits.incrementAndGet();
                log.debug("k-NN cache hit: returning {} entities", cached.entityIds().size());
                return new ArrayList<>(cached.entityIds());
            }
        }

        knnCacheMisses.incrementAndGet();
        log.debug("k-NN cache miss: computing k-NN");

        // Cache miss: compute k-NN and store result
        // Use fine-grained locking for read operations — re-read the volatile strategy reference at each call so
        // a concurrent configureFineGrainedLocking is observed.
        return core.lockingStrategy().executeRead(0L, () -> {
            // Priority queue to keep track of k nearest entities (max heap)
            var candidates = ObjectPools.borrowPriorityQueue(KnnSearcher.<ID>farthestFirst());
            var addedToCandidates = ObjectPools.<ID>borrowHashSet();
            try {
                search(queryPoint, k, maxDistance, candidates, addedToCandidates);

                // Convert to sorted list (closest first) and extract distances.
                // Plain allocation (not pooled): this list is local to the lambda on the calling
                // thread, so the ObjectPools ThreadLocal pool offers no real benefit and pooling
                // would only add borrow/return bookkeeping. (The earlier content-equality
                // BORROW_OWNER aliasing hazard is itself fixed in ObjectPools via IdentityHashMap,
                // Luciferase-7wzml.129.)
                var sorted = new ArrayList<EntityDistance<ID>>(candidates.size());
                sorted.addAll(candidates);
                sorted.sort(KnnSearcher.<ID>nearestFirst());

                var entityIds = new ArrayList<ID>(sorted.size());
                for (var entry : sorted) {
                    entityIds.add(entry.entityId());
                }

                // Store in cache for future queries
                if (cacheable) {
                    knnCache.put(queryKey, entityIds, currentVersion);
                }

                return entityIds;
            } finally {
                ObjectPools.returnPriorityQueue(candidates);
                ObjectPools.returnHashSet(addedToCandidates);
            }
        });
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static <ID extends EntityID> Comparator<EntityDistance<ID>> nearestFirst() {
        return (Comparator) NEAREST_FIRST;
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static <ID extends EntityID> Comparator<EntityDistance<ID>> farthestFirst() {
        return (Comparator) FARTHEST_FIRST;
    }

    // ---- The search -----------------------------------------------------------------------------------------------

    /**
     * Put the k nearest entities within {@code maxDistance} into {@code candidates}: those found in the nodes, and
     * those no node around the query point leads to, because their position is in none of the cells that hold them.
     */
    private void search(Point3f queryPoint, int k, float maxDistance, PriorityQueue<EntityDistance<ID>> candidates,
                        Set<ID> addedToCandidates) {
        // Every entity in range is wanted, so there is nothing to prune, and a scan of every node reaches them all
        if (maxDistance >= Constants.MAX_COORD && k >= core.entityManager().getEntityCount()) {
            for (var node : core.spatialIndex().values()) {
                collectCandidates(node.getEntityIds(), queryPoint, k, maxDistance, candidates, addedToCandidates);
            }
            return;
        }
        searchNodes(queryPoint, k, maxDistance, candidates, addedToCandidates);
        collectCandidates(core.entityManager().entitiesAwayFromNodes(), queryPoint, k, maxDistance, candidates,
                          addedToCandidates);
    }

    /**
     * Search the nodes: those of the key type's SFC ranges when it has them, and every node otherwise. RDR-008 P3
     * follow-up (bead Luciferase-vpl) removed the per-key-type {@code instanceof MortonKey / TetreeKey} dispatch by
     * hoisting the per-key SFC ranges to {@link SpatialKey#sfcRangesForKNN}.
     */
    @SuppressWarnings("unchecked")
    private void searchNodes(Point3f queryPoint, int k, float maxDistance,
                             PriorityQueue<EntityDistance<ID>> candidates, Set<ID> addedToCandidates) {
        var spatialIndex = core.spatialIndex();
        if (spatialIndex.isEmpty()) {
            return;
        }

        // A radius that spans the coordinate domain leaves nothing to prune
        if (maxDistance >= Constants.MAX_COORD) {
            performNearestCellsKNN(queryPoint, k, maxDistance, candidates, addedToCandidates);
            return;
        }

        var rootKey = spatialIndex.firstKey();

        try {
            var sfcRanges = rootKey.sfcRangesForKNN(queryPoint, maxDistance, spatialIndex.navigableKeySet());
            var iterator = sfcRanges.iterator();
            if (!iterator.hasNext()) {
                performNearestCellsKNN(queryPoint, k, maxDistance, candidates, addedToCandidates);
                return;
            }

            knnSFCPruningUsed.incrementAndGet();
            do {
                var sfcRange = iterator.next();
                var rangeMap = spatialIndex.subMap((Key) sfcRange.lower(), (Key) sfcRange.upper());

                for (var entry : rangeMap.entrySet()) {
                    var node = entry.getValue();
                    if (node == null) {
                        continue;
                    }
                    collectCandidates(node.getEntityIds(), queryPoint, k, maxDistance, candidates, addedToCandidates);
                }
            } while (iterator.hasNext());
        } catch (RuntimeException e) {
            if (propagateRangeFailures) {
                throw e;
            }
            log.warn("SFC range scan failed, scanning every node", e);
            performNearestCellsKNN(queryPoint, k, maxDistance, candidates, addedToCandidates);
        }
    }

    /**
     * Visit the nodes nearest cell first and stop at the first cell farther than {@code maxDistance} or than the k-th
     * candidate: for a {@code maxDistance} that spans the domain, and for key types without SFC ranges.
     */
    private void performNearestCellsKNN(Point3f queryPoint, int k, float maxDistance,
                                        PriorityQueue<EntityDistance<ID>> candidates, Set<ID> addedToCandidates) {
        var cells = new ArrayList<Cell<ID>>();
        for (var entry : core.spatialIndex().entrySet()) {
            var node = entry.getValue();
            if (node == null || node.isEmpty()) {
                continue;
            }
            var distance = distanceToCell(geometry.getKnnCellBounds(entry.getKey()), queryPoint);
            if (distance <= maxDistance) {
                cells.add(new Cell<>(distance, node));
            }
        }
        var nearest = new PriorityQueue<>(cells);
        while (!nearest.isEmpty()) {
            var cell = nearest.poll();
            // strictly farther: at the k-th distance a cell may still hold an entity that wins on its id
            if (candidates.size() >= k && cell.distance() > candidates.peek().distance()) {
                break;
            }
            collectCandidates(cell.node().getEntityIds(), queryPoint, k, maxDistance, candidates, addedToCandidates);
        }
    }

    private record Cell<ID extends EntityID>(float distance, SpatialNodeImpl<ID> node) implements Comparable<Cell<ID>> {
        @Override
        public int compareTo(Cell<ID> other) {
            return Float.compare(distance, other.distance);
        }
    }

    /**
     * A lower bound on the distance from {@code point} to anything the cell holds: the distance to the nearest point of
     * its box. It is computed by the same {@code float} arithmetic as entity distances, {@link Point3f#distance}, whose
     * every step is monotonic in the coordinate differences, so it is never more than the distance computed for an
     * entity in the box, not even by a rounding. Zero for a cell without a box.
     */
    private static float distanceToCell(Spatial box, Point3f point) {
        if (box instanceof Spatial.Cube cube) {
            return distanceToBox(point, cube.originX(), cube.originY(), cube.originZ(), cube.originX() + cube.extent(),
                                 cube.originY() + cube.extent(), cube.originZ() + cube.extent());
        }
        if (box instanceof Spatial.aabb aabb) { // its "extent" components are the far corner
            return distanceToBox(point, aabb.originX(), aabb.originY(), aabb.originZ(), aabb.extentX(), aabb.extentY(),
                                 aabb.extentZ());
        }
        return 0;
    }

    private static float distanceToBox(Point3f point, float minX, float minY, float minZ, float maxX, float maxY,
                                       float maxZ) {
        return point.distance(new Point3f(Math.max(minX, Math.min(maxX, point.x)),
                                          Math.max(minY, Math.min(maxY, point.y)),
                                          Math.max(minZ, Math.min(maxZ, point.z))));
    }

    // ---- Shared candidate accumulation ----------------------------------------------------------------------------

    /** Accumulate the eligible entities into the candidate max-heap, keeping the heap size <= k. */
    private void collectCandidates(Iterable<ID> entityIds, Point3f queryPoint, int k, float maxDistance,
                                   PriorityQueue<EntityDistance<ID>> candidates, Set<ID> addedToCandidates) {
        for (var entityId : entityIds) {
            if (addedToCandidates.contains(entityId)) {
                continue;
            }
            // Read from the entity manager: a scan would churn the bounded entity cache for nothing
            var entityPos = core.entityManager().getEntityPosition(entityId);
            if (entityPos == null) {
                continue;
            }
            var distance = queryPoint.distance(entityPos);
            if (distance <= maxDistance && (candidates.size() < k || distance <= candidates.peek().distance())) {
                candidates.add(new EntityDistance<>(entityId, distance));
                addedToCandidates.add(entityId);

                // Maintain max heap of size k
                if (candidates.size() > k) {
                    var removed = candidates.poll();
                    addedToCandidates.remove(removed.entityId());
                }
            }
        }
    }
}
