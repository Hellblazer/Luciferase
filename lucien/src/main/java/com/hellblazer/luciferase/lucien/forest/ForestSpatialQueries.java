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
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.*;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/**
 * Provides spatial query operations across multiple trees in a forest.
 * This class implements efficient multi-tree spatial queries with parallel processing
 * and query routing based on spatial bounds.
 *
 * <p>Key features:
 * <ul>
 *   <li>K-NN search across entire forest</li>
 *   <li>Range queries with distance filtering</li>
 *   <li>Ray intersection across trees</li>
 *   <li>Frustum culling for visibility determination</li>
 *   <li>Parallel processing for multi-tree queries</li>
 *   <li>Query routing based on spatial bounds</li>
 * </ul>
 *
 * <p>Thread Safety: This class is thread-safe and designed for concurrent queries.
 * The parallel processing uses a configurable thread pool for multi-tree operations.
 * Each tree is read under its index's read lock. A query follows entities that move between trees while it runs, as
 * {@link Forest} describes; the trees it reads again, it reads on the calling thread.
 *
 * @param <Key>     The spatial key type (e.g., MortonKey, TetreeKey)
 * @param <ID>      The entity ID type
 * @param <Content> The content type stored with entities
 * @author hal.hildebrand
 */
public class ForestSpatialQueries<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
    
    private static final Logger log = LoggerFactory.getLogger(ForestSpatialQueries.class);
    
    /** The forest to query */
    private final Forest<Key, ID, Content> forest;
    
    /** Thread pool for parallel query execution */
    private final ExecutorService queryExecutor;
    
    /** Configuration for parallel processing */
    private final QueryConfig config;
    
    /**
     * Create ForestSpatialQueries with default configuration.
     *
     * @param forest the forest to query
     */
    public ForestSpatialQueries(Forest<Key, ID, Content> forest) {
        this(forest, QueryConfig.defaultConfig());
    }
    
    /**
     * Create ForestSpatialQueries with custom configuration.
     *
     * @param forest the forest to query
     * @param config query configuration
     */
    public ForestSpatialQueries(Forest<Key, ID, Content> forest, QueryConfig config) {
        this.forest = Objects.requireNonNull(forest, "Forest cannot be null");
        this.config = Objects.requireNonNull(config, "Query config cannot be null");
        
        // Create thread pool based on configuration
        this.queryExecutor = new ForkJoinPool(
            config.getParallelism(),
            ForkJoinPool.defaultForkJoinWorkerThreadFactory,
            null,
            true
        );
        
        log.info("Created ForestSpatialQueries with parallelism: {}", config.getParallelism());
    }
    
    /**
     * Find the K nearest neighbors to a point across the entire forest. The search is position-based, as an index's
     * k-nearest-neighbour search is: an entity with bounds is measured to its position, not to its box, and
     * {@code maxDistance} limits that distance.
     *
     * @param queryPoint the query point
     * @param k the number of neighbors to find
     * @param maxDistance maximum distance to search (use Float.MAX_VALUE for unlimited)
     * @return list of K nearest entity IDs sorted by distance
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    public List<ID> findKNearestNeighbors(Point3f queryPoint, int k, float maxDistance) {
        return forest.betweenMoves(() -> findKNearestNeighborsBetweenMoves(queryPoint, k, maxDistance));
    }

    private List<ID> findKNearestNeighborsBetweenMoves(Point3f queryPoint, int k, float maxDistance) {
        if (k <= 0) {
            return Collections.emptyList();
        }

        var found = forest.<Forest.Neighbor<ID>>askTrees(forest::getAllTrees, treeId -> true, sofar -> {
            var bound = Forest.searchBound(sofar, k, maxDistance);
            return (tree, searched) -> Forest.neighborsIn(tree, queryPoint, k, bound, maxDistance, searched);
        }, Forest.Neighbor::entityId,
        // several trees and many neighbors are asked for at once
        trees -> trees > config.getMinTreesForParallel() && k > config.getMinKForParallel() ? queryExecutor : null);
        return Forest.nearest(found, k);
    }

    /**
     * Find all entities within a specified distance from a point. The distance is to an entity's position, as in an
     * index's k-nearest-neighbour search: an entity with bounds is not found by the nearness of its box.
     *
     * @param center the center point
     * @param radius the search radius
     * @return list of entities within the radius
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    public List<ID> findEntitiesWithinDistance(Point3f center, float radius) {
        return forest.betweenMoves(() -> findEntitiesWithinDistanceBetweenMoves(center, radius));
    }

    private List<ID> findEntitiesWithinDistanceBetweenMoves(Point3f center, float radius) {
        // A tree is left out only when its turn comes: one that was empty when the query began may hold an entity that
        // has moved into it since
        var reach = Forest.reach(center, radius);
        var found = forest.<ID>askTrees(forest::getAllTrees, treeId -> true,
                                        sofar -> (tree, searched) -> withinDistance(tree, center, radius, reach,
                                                                              searched),
                                        Function.identity(), this::pool);
        return new ArrayList<>(new HashSet<>(found));
    }
    
    /**
     * Find all entities intersected by a ray across the forest.
     *
     * @param ray the ray to test
     * @return list of ray intersections sorted by distance along the ray
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    public List<SpatialIndex.RayIntersection<ID, Content>> rayIntersectAll(Ray3D ray) {
        return forest.betweenMoves(() -> rayIntersectAllBetweenMoves(ray));
    }

    private List<SpatialIndex.RayIntersection<ID, Content>> rayIntersectAllBetweenMoves(Ray3D ray) {
        var found = forest.<SpatialIndex.RayIntersection<ID, Content>>askTrees(forest::getAllTrees, treeId -> true,
                                                                                sofar -> (tree, searched) -> {
                                                                                    var hits = tree.getSpatialIndex()
                                                                                                   .rayIntersectAll(ray);
                                                                                    searched.run();
                                                                                    return hits;
                                                                                },
                                                                                SpatialIndex.RayIntersection::entityId,
                                                                                this::pool);
        return firstHits(new ArrayList<>(found));
    }
    
    /**
     * Find the first entity intersected by a ray across the forest.
     *
     * @param ray the ray to test
     * @return the first intersection, or empty if no intersection
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    public Optional<SpatialIndex.RayIntersection<ID, Content>> rayIntersectFirst(Ray3D ray) {
        return forest.betweenMoves(() -> rayIntersectFirstBetweenMoves(ray));
    }

    private Optional<SpatialIndex.RayIntersection<ID, Content>> rayIntersectFirstBetweenMoves(Ray3D ray) {
        var found = forest.<SpatialIndex.RayIntersection<ID, Content>>askTrees(forest::getAllTrees, treeId -> true,
                                                                                sofar -> (tree, searched) -> {
                                                                                    var hit = tree.getSpatialIndex()
                                                                                                  .rayIntersectFirst(ray);
                                                                                    searched.run();
                                                                                    return hit.stream().toList();
                                                                                },
                                                                                SpatialIndex.RayIntersection::entityId,
                                                                                trees -> null);
        return found.stream()
                    .min(Comparator.comparingDouble(SpatialIndex.RayIntersection<ID, Content>::distance));
    }
    
    /**
     * Find all entities visible within a view frustum across the forest.
     *
     * @param frustum the view frustum
     * @return list of entity IDs that are potentially visible
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    public List<ID> frustumCullVisible(Frustum3D frustum) {
        return forest.betweenMoves(() -> frustumCullVisibleBetweenMoves(frustum));
    }

    private List<ID> frustumCullVisibleBetweenMoves(Frustum3D frustum) {
        var found = forest.<ID>askTrees(forest::getAllTrees, treeId -> true,
                                        sofar -> (tree, searched) -> {
                                            var visible = tree.getSpatialIndex().frustumCullVisible(frustum);
                                            searched.run();
                                            return visible;
                                        },
                                        Function.identity(), this::pool);
        return new ArrayList<>(new HashSet<>(found));
    }
    
    /**
     * Find all entities visible within a frustum, sorted by distance from camera.
     *
     * @param frustum the view frustum
     * @param cameraPosition the camera position for distance sorting
     * @return list of visible entities sorted by distance
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    public List<ID> frustumCullVisibleSorted(Frustum3D frustum, Point3f cameraPosition) {
        return forest.betweenMoves(() -> frustumCullVisibleSortedBetweenMoves(frustum, cameraPosition));
    }

    private List<ID> frustumCullVisibleSortedBetweenMoves(Frustum3D frustum, Point3f cameraPosition) {
        var found = forest.<Forest.Neighbor<ID>>askTrees(forest::getAllTrees, treeId -> true, sofar -> (tree, searched) -> {
            var spatialIndex = tree.getSpatialIndex();
            var visible = new ArrayList<Forest.Neighbor<ID>>();
            var culled = spatialIndex.frustumCullVisible(frustum);
            searched.run();
            for (var entityId : culled) {
                var position = spatialIndex.getEntityPosition(entityId);
                if (position != null) {
                    visible.add(new Forest.Neighbor<>(entityId, cameraPosition.distance(position)));
                }
            }
            return visible;
        }, Forest.Neighbor::entityId, this::pool);
        return Forest.nearest(found, Integer.MAX_VALUE);
    }
    
    /**
     * Find all entities in a spatial region across the forest.
     *
     * @param region the spatial region
     * @return list of entities in the region
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    public List<ID> findEntitiesInRegion(Spatial region) {
        return forest.findEntitiesInRegion(region);
    }
    
    /**
     * Shutdown the query executor.
     * Call this when done with queries to release resources.
     */
    public void shutdown() {
        queryExecutor.shutdown();
        try {
            if (!queryExecutor.awaitTermination(60, TimeUnit.SECONDS)) {
                queryExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            queryExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("ForestSpatialQueries shutdown complete");
    }
    
    // Private helper methods

    /** Where the first reads of a query of this many trees are made. */
    private Executor pool(int trees) {
        return trees >= config.getMinTreesForParallel() ? queryExecutor : null;
    }

    private List<ID> withinDistance(TreeNode<Key, ID, Content> tree, Point3f center, float radius, EntityBounds reach,
                                    Runnable searched) {
        if (!Forest.mayHoldIn(tree, reach)) {
            return List.of();
        }
        var spatialIndex = tree.getSpatialIndex();
        var results = new ArrayList<ID>();
        var nearby = spatialIndex.kNearestNeighbors(center, Integer.MAX_VALUE, radius);
        searched.run();
        for (var entityId : nearby) {
            var position = spatialIndex.getEntityPosition(entityId);
            if (position != null && center.distance(position) <= radius) {
                results.add(entityId);
            }
        }
        return results;
    }

    /** The intersections nearest first, the nearest one of each entity ({@link Forest}: an id names one entity). */
    private List<SpatialIndex.RayIntersection<ID, Content>> firstHits(
            List<SpatialIndex.RayIntersection<ID, Content>> intersections) {
        Collections.sort(intersections);
        var seen = new HashSet<ID>();
        intersections.removeIf(hit -> !seen.add(hit.entityId()));
        return intersections;
    }
    
    /**
     * Configuration for forest spatial queries.
     */
    public static class QueryConfig {
        private int parallelism = Runtime.getRuntime().availableProcessors();
        private int minTreesForParallel = 2;
        private int minKForParallel = 10;
        
        public static QueryConfig defaultConfig() {
            return new QueryConfig();
        }
        
        public QueryConfig withParallelism(int parallelism) {
            this.parallelism = parallelism;
            return this;
        }
        
        public QueryConfig withMinTreesForParallel(int minTrees) {
            this.minTreesForParallel = minTrees;
            return this;
        }
        
        public QueryConfig withMinKForParallel(int minK) {
            this.minKForParallel = minK;
            return this;
        }
        
        public int getParallelism() {
            return parallelism;
        }
        
        public int getMinTreesForParallel() {
            return minTreesForParallel;
        }
        
        public int getMinKForParallel() {
            return minKForParallel;
        }
    }
}