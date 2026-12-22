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
package com.hellblazer.luciferase.esvo.gpu.beam;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Stream C Phase 1: Ray Coherence Detection
 *
 * Analyzes ray batches to determine how much of their traversal the rays have in common.
 * <p>
 * The score is {@code 1 - distinct places / visits}, taken over the rays that hit the tree. A visit is one ray
 * passing through one cell of the tree; a place is a cell, identified by where it is and its depth, so two rays
 * that walk identical subtrees in different parts of a deduplicated DAG share nothing. Rays that miss add no
 * visits. So {@code n} identical rays score {@code (n - 1) / n}, which approaches 1 and does not reach it, and
 * rays with no cell in common score 0. Two special cases: a batch of one ray that hits scores 1, and an empty
 * batch, or one in which no ray hits, scores 0.
 * <p>
 * High coherence (&gt;0.5) indicates potential for beam optimization.
 *
 * @author hal.hildebrand
 */
public class RayCoherenceAnalyzer {
    private static final Logger log = LoggerFactory.getLogger(RayCoherenceAnalyzer.class);

    /**
     * Nodes recorded per ray at most; a ray that backtracks this often is analysed on what it visited first. No
     * visit's level reaches it, since a cell is visited after all its ancestors.
     */
    protected static final int MAX_VISITS_PER_RAY = 32;

    // Recent coherence measurements for logging
    private final List<Double> recentCoherenceValues = new ArrayList<>();
    private final Map<String, CoherenceStats> sceneStats = new HashMap<>();

    /**
     * Analyze coherence of a ray batch against a DAG structure. See the class comment for what the score is.
     *
     * @param rays ray batch to analyze
     * @param dag DAG octree structure
     * @return coherence score [0.0, 1.0]
     * @throws NullPointerException if rays or dag is null
     */
    public double analyzeCoherence(ESVORay[] rays, DAGOctreeData dag) {
        Objects.requireNonNull(rays, "rays must not be null");
        Objects.requireNonNull(dag, "dag must not be null");

        // Empty batch: zero coherence
        if (rays.length == 0) {
            return 0.0;
        }

        // Single ray: coherent with itself, if it meets the tree at all
        if (rays.length == 1) {
            return traceRay(rays[0], dag).isEmpty() ? 0.0 : 1.0;
        }

        var places = new HashSet<Place>();
        var totalVisits = 0;
        for (var ray : rays) {
            var visits = traceRay(ray, dag);
            totalVisits += visits.size();
            for (var visit : visits) {
                places.add(visit.place());
            }
        }

        // No ray meets the tree: nothing is shared
        if (totalVisits == 0) {
            return 0.0;
        }

        // The share of visits made to a place some earlier visit had already been to
        var coherence = (totalVisits - places.size()) / (double) totalVisits;

        // Store for logging
        recentCoherenceValues.add(coherence);
        if (recentCoherenceValues.size() > 100) {
            recentCoherenceValues.remove(0);
        }

        return coherence;
    }

    /**
     * The nodes a ray visits on its way to the first voxel it hits: depth first, children nearest the origin first,
     * stopping at the first node without children, at most {@code MAX_VISITS_PER_RAY}. The tree lies in the [0,1] cube;
     * in a child slot, bit 0 is the upper half in x, bit 1 in y and bit 2 in z. A ray that misses the cube visits
     * nothing.
     *
     * @param ray the ray; its near-zero direction components are replaced, as for traversal
     * @param dag the tree
     * @return the visits, in the order made; the first is the root
     */
    protected List<Visit> traceRay(ESVORay ray, DAGOctreeData dag) {
        var visits = new ArrayList<Visit>();
        ray.prepareForTraversal();
        // Octant i ^ nearest, for i = 0..7, takes the children front to back
        var nearest = (ray.directionX < 0 ? 1 : 0) | (ray.directionY < 0 ? 2 : 0) | (ray.directionZ < 0 ? 4 : 0);

        var stack = new ArrayDeque<Cell>();
        if (meets(ray, 0.0f, 0.0f, 0.0f, 1.0f)) {
            stack.push(new Cell(0, 0, 0.0f, 0.0f, 0.0f, 1.0f));
        }

        while (!stack.isEmpty() && visits.size() < MAX_VISITS_PER_RAY) {
            var cell = stack.pop();
            var nodeIdx = cell.nodeIndex();
            if (nodeIdx < 0 || nodeIdx >= dag.nodeCount()) {
                continue;
            }

            var node = dag.getNode(nodeIdx);
            if (node == null || !node.isValid()) {
                continue;
            }
            visits.add(new Visit(nodeIdx, cell.level(), new Place(cell.x(), cell.y(), cell.z(), cell.level())));

            var childMask = node.getChildMask();
            if (childMask == 0) {
                break;
            }

            // Pushed far to near, so the nearest child is popped first
            var half = cell.size() / 2.0f;
            for (int i = 7; i >= 0; i--) {
                var octant = i ^ nearest;
                if ((childMask & (1 << octant)) == 0) {
                    continue;
                }
                var x = cell.x() + ((octant & 1) != 0 ? half : 0.0f);
                var y = cell.y() + ((octant & 2) != 0 ? half : 0.0f);
                var z = cell.z() + ((octant & 4) != 0 ? half : 0.0f);
                if (meets(ray, x, y, z, half)) {
                    stack.push(new Cell(dag.resolveChildIndex(nodeIdx, node, octant), cell.level() + 1, x, y, z, half));
                }
            }
        }

        return visits;
    }

    /**
     * Whether the ray, from its origin on, meets the closed cube with this minimum corner and edge. A direction
     * component no larger than {@link ESVORay#EPSILON} counts as zero: the ray runs parallel to those two faces, and
     * meets the cube only if its origin lies between them or on one.
     */
    private static boolean meets(ESVORay ray, float x, float y, float z, float size) {
        var span = new float[] { 0.0f, Float.POSITIVE_INFINITY };
        return clip(span, ray.originX, ray.directionX, x, size) && clip(span, ray.originY, ray.directionY, y, size)
               && clip(span, ray.originZ, ray.directionZ, z, size);
    }

    /** Narrow the span of ray parameters to those between the planes {@code min} and {@code min + size}. */
    private static boolean clip(float[] span, float origin, float direction, float min, float size) {
        if (Math.abs(direction) <= ESVORay.EPSILON) {
            return origin >= min && origin <= min + size;
        }
        var t1 = (min - origin) / direction;
        var t2 = (min + size - origin) / direction;
        span[0] = Math.max(span[0], Math.min(t1, t2));
        span[1] = Math.min(span[1], Math.max(t1, t2));
        return span[0] <= span[1];
    }

    private record Cell(int nodeIndex, int level, float x, float y, float z, float size) {
    }

    /** A node a ray passes through, its depth below the root, and the cell it stands for there. */
    protected record Visit(int nodeIndex, int level, Place place) {
    }

    /** A cell of the tree: the minimum corner of its cube in the [0,1] cube, and its depth below the root. */
    protected record Place(float x, float y, float z, int level) {
    }

    /**
     * Log coherence metrics for profiling.
     *
     * @param sceneName name of the scene for logging context
     */
    public void logCoherenceMetrics(String sceneName) {
        if (recentCoherenceValues.isEmpty()) {
            log.info("No coherence data for scene: {}", sceneName);
            return;
        }

        // Compute statistics
        var avg = recentCoherenceValues.stream()
                                        .mapToDouble(Double::doubleValue)
                                        .average()
                                        .orElse(0.0);

        var min = recentCoherenceValues.stream()
                                        .mapToDouble(Double::doubleValue)
                                        .min()
                                        .orElse(0.0);

        var max = recentCoherenceValues.stream()
                                        .mapToDouble(Double::doubleValue)
                                        .max()
                                        .orElse(0.0);

        // Store stats
        sceneStats.put(sceneName, new CoherenceStats(avg, min, max, recentCoherenceValues.size()));

        log.info("Coherence metrics for {}: avg={}, min={}, max={}, samples={}",
                 sceneName, String.format("%.3f", avg), String.format("%.3f", min),
                 String.format("%.3f", max), recentCoherenceValues.size());
    }

    /**
     * Get recent coherence statistics for a scene.
     *
     * @param sceneName scene name
     * @return statistics or null if not available
     */
    public CoherenceStats getStats(String sceneName) {
        return sceneStats.get(sceneName);
    }

    /**
     * Clear all stored statistics.
     */
    public void clearStats() {
        recentCoherenceValues.clear();
        sceneStats.clear();
    }

    /**
     * Statistics for coherence analysis.
     */
    public record CoherenceStats(double average, double min, double max, int sampleCount) {
    }
}
