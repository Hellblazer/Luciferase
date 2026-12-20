/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.von;

import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import javax.vecmath.Point3d;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Spatial index for VON neighbor discovery. Every query is a linear scan of an internal
 * {@link ConcurrentHashMap}, which reads each {@link Node}'s position and bounds as they are now.
 * <p>
 * <b>Why the flat map and no Tetree (RDR-003 Phase 0 evolution + cold-cache benchmark).</b> Phase 0 Step 3
 * validation (sc4) measured the original "all queries on Tetree" design and found per-candidate {@code getEntity}
 * cost dominated {@link #findWithinRadius} for VoN's typical radii. A dual-store dispatcher then routed range
 * queries through a flat-map scan and kept k-NN on the Tetree for its k-NN cache (0.5 μs lookup latency for
 * cycled-query workloads). The cold-cache benchmark
 * ({@code simulation/src/test/java/.../TetreeKNearestColdCacheBenchmark.java}) then measured the cost when cache
 * misses dominate: 326 μs at N=1K, 11 ms at N=10K, 688 ms at N=100K, against the 2 ms operational and 5 ms stress
 * thresholds. Production cache-miss rate is unmeasured but non-trivial: each Tetree write can bump
 * {@code spatialVersion} and invalidate cache entries, and a workload in which every bubble moves every tick could
 * see most queries cold.
 * <p>
 * Per-cell summary:
 *
 * <table>
 * <tr><th>N</th><th>Linear scan</th><th>Tetree cache-hit</th><th>Tetree cold-cache</th></tr>
 * <tr><td>1K</td>   <td>0.10 ms</td>  <td>0.5 μs</td>  <td>0.33 ms</td></tr>
 * <tr><td>10K</td>  <td>1.6 ms</td>   <td>0.5 μs</td>  <td>11 ms</td></tr>
 * <tr><td>100K</td> <td>22 ms</td>    <td>0.5 μs</td>  <td>688 ms</td></tr>
 * </table>
 *
 * Linear scan is 3-32x faster than the cold Tetree at every measured N, with predictable latency under cache
 * pressure. It gives up the cache-hit fast path, and the N=100K linear-scan cost (22 ms) exceeds the 5 ms stress
 * threshold from Phase 0 Step 4. That trade was accepted in Phase 0 Step 5.
 * <p>
 * <b>No Tetree mirror (Luciferase-ilong).</b> The index used to keep a Tetree that {@code insert}, {@code remove}
 * and {@code updatePosition} wrote and no query read. Every move paid a Tetree update for it, and the Tetree's
 * non-negative-coordinate check made {@code MoveProtocol.move} throw {@link IllegalArgumentException} before the
 * neighbours were notified, so a structure no query read imposed a precondition on VON positions. The mirror, the
 * {@code updatePosition} call that fed it (a {@link Node} reads its position dynamically, so the call changed
 * nothing a query sees) and the constructor that took the mirror's refinement level are gone. A node may have any
 * finite position, negative coordinates included. A future Tetree-backed read path would have to bring its own index
 * and show, with a benchmark at the node counts VON uses, that it beats the scan.
 * <p>
 * <b>Public API.</b> The two-argument constructor is the only one.
 * <p>
 * Thread-safe: {@link ConcurrentHashMap} for the flat store.
 *
 * @author hal.hildebrand
 */
public class SpatialNeighborIndex {

    private final ConcurrentHashMap<UUID, Node> nodes;
    private final float                         aoiRadius;
    private final float                         boundaryBuffer;

    /**
     * Create a spatial neighbor index.
     *
     * @param aoiRadius      Area of Interest radius
     * @param boundaryBuffer Additional buffer for boundary detection
     */
    public SpatialNeighborIndex(float aoiRadius, float boundaryBuffer) {
        this.aoiRadius      = aoiRadius;
        this.boundaryBuffer = boundaryBuffer;
        this.nodes          = new ConcurrentHashMap<>();
    }

    /**
     * The Area of Interest radius this index was built with: bubbles whose centroids lie within it of a bubble are
     * its neighbours ({@link JoinProtocol}, {@link MoveProtocol}).
     *
     * @return the AOI radius
     */
    public float aoiRadius() {
        return aoiRadius;
    }

    /**
     * Insert a node into the index.
     *
     * @param node VON node to insert
     */
    public void insert(Node node) {
        nodes.put(node.id(), node);
    }

    /**
     * Remove a node from the index.
     *
     * @param nodeId Node UUID to remove
     */
    public void remove(UUID nodeId) {
        nodes.remove(nodeId);
    }

    /**
     * Get a node by ID: a direct {@code O(1)} map lookup.
     *
     * @param nodeId Node UUID
     * @return Node or null if not found
     */
    public Node get(UUID nodeId) {
        return nodes.get(nodeId);
    }

    /**
     * Find closest node to a position. Linear scan of the flat map.
     * <p>
     * Previously routed through the Tetree's k-NN cache for cycled-query
     * workloads. The cold-cache benchmark
     * ({@code TetreeKNearestColdCacheBenchmark}) showed Tetree cold-cache cost
     * is 11 ms at N=10K and 688 ms at N=100K — catastrophic for any tick
     * budget when cache misses dominate. Linear scan is consistent across all
     * N (sub-millisecond at N=10K, ~22 ms at N=100K) and avoids the
     * cliff. Single-pass min algorithm; O(N) with no allocations.
     *
     * @param position Query position
     * @return Closest Node or null if index is empty
     */
    public Node findClosestTo(Point3d position) {
        if (nodes.isEmpty()) {
            return null;
        }
        var cx = position.getX();
        var cy = position.getY();
        var cz = position.getZ();
        Node   best   = null;
        double bestD2 = Double.POSITIVE_INFINITY;
        for (var n : nodes.values()) {
            var pos = n.position();
            var dx = pos.getX() - cx;
            var dy = pos.getY() - cy;
            var dz = pos.getZ() - cz;
            var d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < bestD2) {
                bestD2 = d2;
                best   = n;
            }
        }
        return best;
    }

    /**
     * Find k nearest nodes to a position. Linear scan of the flat map with a
     * bounded max-heap of size k.
     * <p>
     * See the class JavaDoc for the cold-cache rationale. Algorithm is
     * O(N log k) — efficient for the small k typical in VoN
     * ({@code k = 10}). Returns at most k nodes sorted closest-first.
     *
     * @param position Query position
     * @param k        Number of neighbors (must be {@code > 0})
     * @return List of up to k nearest nodes, sorted by ascending distance
     */
    public List<Node> findKNearest(Point3d position, int k) {
        if (k <= 0 || nodes.isEmpty()) {
            return List.of();
        }
        var cx = position.getX();
        var cy = position.getY();
        var cz = position.getZ();
        // Max-heap on distance² so the top is the farthest current member of
        // the top-k. A candidate enters only if it beats the top.
        var heap = new java.util.PriorityQueue<Scored>(k, (a, b) -> Double.compare(b.d2, a.d2));
        for (var n : nodes.values()) {
            var pos = n.position();
            var dx = pos.getX() - cx;
            var dy = pos.getY() - cy;
            var dz = pos.getZ() - cz;
            var d2 = dx * dx + dy * dy + dz * dz;
            if (heap.size() < k) {
                heap.add(new Scored(d2, n));
            } else if (d2 < heap.peek().d2) {
                heap.poll();
                heap.add(new Scored(d2, n));
            }
        }
        // Heap polls farthest first; reverse to closest-first.
        var result = new ArrayList<Node>(heap.size());
        while (!heap.isEmpty()) {
            result.add(heap.poll().node);
        }
        java.util.Collections.reverse(result);
        return result;
    }

    private record Scored(double d2, Node node) {
    }

    /**
     * Find nodes whose bounds overlap with the given bounds. Linear scan of the
     * flat map — Tetree centroid indexing cannot accelerate bounds-based queries
     * because a node's bounds can extend past its centroid into the query
     * region. Observed regression-class in
     * {@code IntegrationTest.testConcurrentJoinsHandled} when a centroid-based
     * broad-phase was attempted (neighbor consistency dropped from
     * {@code &ge; 0.5} to {@code 0.43}).
     *
     * @param queryBounds Bounds to test against
     * @return Set of nodes whose bounds overlap {@code queryBounds}
     */
    public Set<Node> findOverlapping(BubbleBounds queryBounds) {
        if (queryBounds == null) {
            return Set.of();
        }
        return nodes.values().stream()
            .filter(n -> n.bounds() != null && n.bounds().overlaps(queryBounds))
            .collect(Collectors.toSet());
    }

    /**
     * Find nodes within a radius of a position. Linear scan of the flat map.
     * <p>
     * See class JavaDoc for the measurement-driven rationale: the Tetree's
     * spatial pruning at VoN's typical {@code r} (covering ~6% of world volume)
     * is not competitive with linear scan because the per-candidate Tetree
     * {@code getEntity} cost dominates. Measured Tetree-backed path at N=100K
     * r=50 was 7.66 ms; flat-map linear scan was 1.57 ms.
     *
     * @param center Query position
     * @param radius Search radius (non-negative)
     * @return List of nodes whose centroid lies within {@code radius} of {@code center}
     */
    public List<Node> findWithinRadius(Point3d center, float radius) {
        var radiusSq = (double) radius * radius;
        var cx = center.getX();
        var cy = center.getY();
        var cz = center.getZ();
        var result = new ArrayList<Node>();
        for (var n : nodes.values()) {
            var pos = n.position();
            var dx = pos.getX() - cx;
            var dy = pos.getY() - cy;
            var dz = pos.getZ() - cz;
            if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                result.add(n);
            }
        }
        return result;
    }

    /**
     * Check if target is a boundary neighbor of source.
     * <p>
     * Boundary neighbors are at distance &gt; {@code aoiRadius} and
     * &le; {@code aoiRadius + boundaryBuffer}.
     */
    public boolean isBoundaryNeighbor(Node source, Node target) {
        double dist = source.position().distance(target.position());
        return dist > aoiRadius && dist <= (aoiRadius + boundaryBuffer);
    }

    /**
     * Check if target is an enclosing neighbor of source (bounds overlap).
     */
    public boolean isEnclosingNeighbor(Node source, Node target) {
        return source.bounds() != null && target.bounds() != null
            && source.bounds().overlaps(target.bounds());
    }

    /**
     * Get all nodes currently in the index. Returns a snapshot collection
     * (subsequent inserts/removes do not affect the returned view).
     */
    public Collection<Node> getAllNodes() {
        return new ArrayList<>(nodes.values());
    }

    /**
     * Get the number of nodes in the index.
     */
    public int size() {
        return nodes.size();
    }

    /**
     * Check if the index is empty.
     */
    public boolean isEmpty() {
        return nodes.isEmpty();
    }

    @Override
    public String toString() {
        return String.format("SpatialNeighborIndex{nodes=%d, aoiRadius=%.2f, boundaryBuffer=%.2f}",
                             size(), aoiRadius, boundaryBuffer);
    }

}
