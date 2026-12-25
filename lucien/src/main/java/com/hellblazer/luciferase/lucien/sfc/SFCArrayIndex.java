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
package com.hellblazer.luciferase.lucien.sfc;

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.cull.CullGeometry;
import com.hellblazer.luciferase.lucien.*;
import com.hellblazer.luciferase.lucien.balancing.NoOpTreeBalancer;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.entity.*;
import com.hellblazer.luciferase.lucien.octree.MortonKey;

import javax.vecmath.Point3f;
import javax.vecmath.Tuple3i;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Space-Filling Curve Array Index - A flat sorted array implementation of SpatialIndex.
 *
 * This is a simplified fork of Octree that removes hierarchical tree operations in favor
 * of a flat array structure sorted by Morton codes. The key optimization is the cells(Q)
 * algorithm for range queries, which computes contiguous SFC intervals for query regions.
 *
 * <h2>Key Differences from Octree</h2>
 * <ul>
 *   <li>No tree subdivision - flat array structure</li>
 *   <li>No balancing operations - not needed for flat structure</li>
 *   <li>Uses cells(Q) algorithm for efficient range queries (interval count is the number of Morton runs in the
 *       box: 1 for an aligned power-of-two cube, otherwise unbounded by a small constant; see {@link #cellsQ})</li>
 *   <li>Simpler insertion - direct SFC mapping without subdivision</li>
 * </ul>
 *
 * <h2>Performance Hypothesis</h2>
 * By removing tree overhead, we expect:
 * <ul>
 *   <li>Faster insertions (no subdivision/balancing)</li>
 *   <li>Comparable query performance via cells(Q)</li>
 *   <li>Lower memory footprint (no tree metadata)</li>
 * </ul>
 *
 * Based on de Berg et al. 2025 "Simpler is Faster: Practical Distance Reporting
 * by Sorting Along a Space-Filling Curve".
 *
 * @param <ID>      The type of EntityID used
 * @param <Content> The type of content stored
 * @author hal.hildebrand
 */
public class SFCArrayIndex<ID extends EntityID, Content> extends AbstractSpatialIndex<MortonKey, ID, Content> {

    private static final int DEFAULT_MAX_ENTITIES_PER_NODE = 10;
    private static final int NEIGHBOR_SEARCH_RADIUS        = 1;

    /**
     * Create an SFCArrayIndex with default configuration
     */
    public SFCArrayIndex(EntityIDGenerator<ID> idGenerator) {
        this(idGenerator, DEFAULT_MAX_ENTITIES_PER_NODE, Constants.getMaxRefinementLevel());
    }

    /**
     * Create an SFCArrayIndex with custom configuration
     */
    public SFCArrayIndex(EntityIDGenerator<ID> idGenerator, int maxEntitiesPerNode, byte maxDepth) {
        this(idGenerator, maxEntitiesPerNode, maxDepth, new EntitySpanningPolicy());
    }

    /**
     * Create an SFCArrayIndex with custom configuration and spanning policy
     */
    public SFCArrayIndex(EntityIDGenerator<ID> idGenerator, int maxEntitiesPerNode, byte maxDepth,
                         EntitySpanningPolicy spanningPolicy) {
        super(idGenerator, maxEntitiesPerNode, maxDepth, spanningPolicy);
    }

    // ===== Abstract Method Implementations =====

    @Override
    public MortonKey calculateSpatialIndex(Point3f position, byte level) {
        return calculateMortonCode(position, level);
    }

    @Override
    public SpatialIndex.SpatialNode<MortonKey, ID> enclosing(Tuple3i point, byte level) {
        var position = new Point3f(point.x, point.y, point.z);
        var mortonIndex = new MortonKey(Constants.calculateMortonIndex(position, level), level);
        var node = spatialIndex.get(mortonIndex);
        if (node != null && !node.isEmpty()) {
            return new SpatialIndex.SpatialNode<>(mortonIndex, new HashSet<>(node.getEntityIds()));
        }
        return null;
    }

    @Override
    public SpatialIndex.SpatialNode<MortonKey, ID> enclosing(Spatial volume) {
        var bounds = getVolumeBounds(volume);
        if (bounds == null) {
            return null;
        }
        return finestOccupiedHolding(bounds, (key, box) -> cubeHolds((Spatial.Cube) getNodeBounds(key), box));
    }

    // ===== cells(Q) Algorithm - Core Innovation =====

    /**
     * Compute the SFC intervals that cover a query region Q.
     *
     * The interval count is the number of maximal runs of consecutive Morton
     * codes among the box's cells. It is 1 for a power-of-two aligned cube (an
     * axis-aligned hypercube of that kind maps to one contiguous interval). For
     * any other box it depends on the box's position and size, and there is no
     * small constant bound: a 3x3x3 box at the origin gives 13 intervals, 4x4x4
     * at cell (1,1,1) gives 42, 6x6x6 at (1,1,1) gives 104, 8x8x8 at (1,1,1)
     * gives 194. For the cubes of side 4, 6 and 8 at (1,1,1) the count was about
     * 0.44, 0.48 and 0.51 times 6d&sup2; (d = side, 6d&sup2; = surface area in cells);
     * that is measured on those three cubes, not proven.
     *
     * This method delegates to the unified {@link LitmaxBigmin} algorithm
     * for optimal interval computation.
     *
     * @param queryBounds the query region bounds
     * @param level       the refinement level for the query
     * @return list of MortonKey intervals (start, end pairs)
     */
    public List<MortonKeyInterval> cellsQ(VolumeBounds queryBounds, byte level) {
        var cellSize = Constants.lengthAtLevel(level);
        // Maximum valid cell index at this level: (2^level) - 1
        var maxCell = (1 << level) - 1;

        // Compute raw (unclamped) min cell indices to detect out-of-domain queries.
        // If any raw minX/Y/Z exceeds maxCell the query is entirely outside the domain
        // on that axis; return empty immediately rather than producing bogus intervals.
        var rawMinX = (int) Math.floor(queryBounds.minX() / cellSize);
        var rawMinY = (int) Math.floor(queryBounds.minY() / cellSize);
        var rawMinZ = (int) Math.floor(queryBounds.minZ() / cellSize);
        if (rawMinX > maxCell || rawMinY > maxCell || rawMinZ > maxCell) {
            return Collections.emptyList();
        }

        // Compute integer bounds (grid cell coordinates), clamped to [0, maxCell].
        var minX = Math.max(0, rawMinX);
        var minY = Math.max(0, rawMinY);
        var minZ = Math.max(0, rawMinZ);
        var maxX = Math.min(maxCell, Math.max(0, (int) Math.floor(queryBounds.maxX() / cellSize)));
        var maxY = Math.min(maxCell, Math.max(0, (int) Math.floor(queryBounds.maxY() / cellSize)));
        var maxZ = Math.min(maxCell, Math.max(0, (int) Math.floor(queryBounds.maxZ() / cellSize)));

        // Use unified LITMAX/BIGMIN algorithm
        var sfcIntervals = LitmaxBigmin.computeIntervals(minX, minY, minZ, maxX, maxY, maxZ);

        // Convert to MortonKeyInterval for backward compatibility
        var intervals = new ArrayList<MortonKeyInterval>(sfcIntervals.size());
        for (var interval : sfcIntervals) {
            intervals.add(new MortonKeyInterval(
                new MortonKey(interval.start(), level),
                new MortonKey(interval.end(), level)
            ));
        }

        return intervals;
    }

    /**
     * Original simple cells(Q) implementation - enumerates all cells.
     * Kept for comparison and fallback for small queries.
     */
    public List<MortonKeyInterval> cellsQSimple(VolumeBounds queryBounds, byte level) {
        var intervals = new ArrayList<MortonKeyInterval>();
        var cellSize = Constants.lengthAtLevel(level);

        // Calculate the grid cell range that covers the query bounds
        var minCellX = (int) Math.floor(queryBounds.minX() / cellSize);
        var minCellY = (int) Math.floor(queryBounds.minY() / cellSize);
        var minCellZ = (int) Math.floor(queryBounds.minZ() / cellSize);

        var maxCellX = (int) Math.floor(queryBounds.maxX() / cellSize);
        var maxCellY = (int) Math.floor(queryBounds.maxY() / cellSize);
        var maxCellZ = (int) Math.floor(queryBounds.maxZ() / cellSize);

        // Collect all Morton codes in the query region
        var mortonCodes = new TreeSet<Long>();
        for (var x = minCellX; x <= maxCellX; x++) {
            for (var y = minCellY; y <= maxCellY; y++) {
                for (var z = minCellZ; z <= maxCellZ; z++) {
                    // Clamp to valid coordinate range
                    var clampedX = Math.max(0, Math.min(x * cellSize, Constants.MAX_COORD));
                    var clampedY = Math.max(0, Math.min(y * cellSize, Constants.MAX_COORD));
                    var clampedZ = Math.max(0, Math.min(z * cellSize, Constants.MAX_COORD));
                    mortonCodes.add(MortonCurve.encode(clampedX, clampedY, clampedZ));
                }
            }
        }

        // Convert sorted Morton codes to contiguous intervals
        if (!mortonCodes.isEmpty()) {
            var iterator = mortonCodes.iterator();
            var intervalStart = iterator.next();
            var intervalEnd = intervalStart;

            while (iterator.hasNext()) {
                var current = iterator.next();
                if (current == intervalEnd + 1) {
                    // Extend current interval
                    intervalEnd = current;
                } else {
                    // Close current interval and start new one
                    intervals.add(new MortonKeyInterval(
                        new MortonKey(intervalStart, level),
                        new MortonKey(intervalEnd, level)
                    ));
                    intervalStart = current;
                    intervalEnd = current;
                }
            }
            // Add final interval
            intervals.add(new MortonKeyInterval(
                new MortonKey(intervalStart, level),
                new MortonKey(intervalEnd, level)
            ));
        }

        return intervals;
    }

    /**
     * Represents a contiguous interval of Morton codes.
     */
    public record MortonKeyInterval(MortonKey start, MortonKey end) {
        public boolean contains(MortonKey key) {
            return key.compareTo(start) >= 0 && key.compareTo(end) <= 0;
        }
    }

    private static MortonKey storedKey(MortonKey cell) {
        return new MortonKey(Constants.mortonIndexOfCell(cell.getMortonCode(), cell.getLevel()), cell.getLevel());
    }

    // ===== Simplified Range Query Using cells(Q) =====

    /**
     * Find all entities in a region using the cells(Q) algorithm.
     * This is the primary range query method for SFCArrayIndex. The intervals are cells of {@code level}; an entity
     * filed at another level, coarser or finer, is returned too.
     *
     * @param level the level whose cells the region is walked in
     */
    public List<ID> entitiesInRegionSFC(VolumeBounds bounds, byte level) {
        var intervals = cellsQ(bounds, level);
        var result = new ArrayList<ID>();
        var seen = new HashSet<ID>();
        // Filter false positives: entity must actually intersect bounds
        Consumer<SpatialNodeImpl<ID>> collect = node -> {
            for (var entityId : node.getEntityIds()) {
                if (seen.add(entityId) && reachesInto(entityId, bounds)) {
                    result.add(entityId);
                }
            }
        };

        lock.readLock().lock();
        try {
            // An entity a direct write moved is not in the nodes around its position: test it on its own
            for (var entityId : entityManager.entitiesAwayFromNodes()) {
                if (seen.add(entityId) && reachesInto(entityId, bounds)) {
                    result.add(entityId);
                }
            }
            // and a box may reach the region from a node outside the intervals
            forEachNodeReaching(box -> box.getMinX() <= bounds.maxX() && box.getMaxX() >= bounds.minX()
            && box.getMinY() <= bounds.maxY() && box.getMaxY() >= bounds.minY() && box.getMinZ() <= bounds.maxZ()
            && box.getMaxZ() >= bounds.minZ(), (key, node) -> collect.accept(node));

            for (var interval : intervals) {
                // Use the sorted spatial index for efficient range query
                var subMap = spatialIndex.subMap(storedKey(interval.start()), true, storedKey(interval.end()), true);
                for (var node : subMap.values()) {
                    collect.accept(node);
                }
            }

            // Keys order by level first, and the intervals reach the nodes of one level: the cells of the others are
            // looked up as the collision queries look them up
            if (!spatialIndex.isEmpty()
            && (spatialIndex.firstKey().getLevel() != level || spatialIndex.lastKey().getLevel() != level)) {
                for (var key : nodesMeeting(bounds)) {
                    var node = spatialIndex.get(key);
                    if (node != null && key.getLevel() != level) {
                        collect.accept(node);
                    }
                }
            }
        } finally {
            lock.readLock().unlock();
        }

        return result;
    }

    // ===== Neighbor Finding (Simplified) =====

    @Override
    protected void addNeighboringNodes(MortonKey nodeCode, Queue<MortonKey> toVisit, Set<MortonKey> visitedNodes) {
        var coords = MortonCurve.decode(nodeCode.getMortonCode());
        var level = nodeCode.getLevel();
        var cellSize = Constants.lengthAtLevel(level);

        // Check all 26 neighbors (3x3x3 cube minus center)
        for (var dx = -NEIGHBOR_SEARCH_RADIUS; dx <= NEIGHBOR_SEARCH_RADIUS; dx++) {
            for (var dy = -NEIGHBOR_SEARCH_RADIUS; dy <= NEIGHBOR_SEARCH_RADIUS; dy++) {
                for (var dz = -NEIGHBOR_SEARCH_RADIUS; dz <= NEIGHBOR_SEARCH_RADIUS; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }

                    var nx = coords[0] + dx * cellSize;
                    var ny = coords[1] + dy * cellSize;
                    var nz = coords[2] + dz * cellSize;

                    if (nx >= 0 && ny >= 0 && nz >= 0 && nx <= Constants.MAX_COORD && ny <= Constants.MAX_COORD
                    && nz <= Constants.MAX_COORD) {
                        var neighborPos = new Point3f(nx + cellSize / 2.0f, ny + cellSize / 2.0f, nz + cellSize / 2.0f);
                        var neighborCode = new MortonKey(Constants.calculateMortonIndex(neighborPos, level), level);
                        if (!visitedNodes.contains(neighborCode)) {
                            toVisit.add(neighborCode);
                        }
                    }
                }
            }
        }
    }

    // ===== Tree Operations - Simplified/Not Applicable =====

    @Override
    protected SubdivisionStrategy<MortonKey, ID, Content> createDefaultSubdivisionStrategy() {
        // NoOp rather than null (Luciferase-5oruk): getSubdivisionStrategy() must never return null, so callers that
        // invoke a method on it don't NPE. A flat SFC array never subdivides. Mirrors the NoOpTreeBalancer fix.
        return new com.hellblazer.luciferase.lucien.NoOpSubdivisionStrategy<>();
    }

    @Override
    protected TreeBalancer<MortonKey, ID> createTreeBalancer() {
        // Flat Morton-sorted array has no tree to balance. Return the null-object balancer rather than null so the
        // base treeBalancer field stays non-null and rebalanceTree()/checkAutoBalance() are safe no-ops without
        // per-site null guards (Luciferase-7sv7).
        return new NoOpTreeBalancer<>();
    }

    @Override
    protected void handleNodeSubdivision(MortonKey parentMorton, byte parentLevel, SpatialNodeImpl<ID> parentNode) {
        // No subdivision in flat array structure - entities stay where inserted
    }

    @Override
    public boolean hasChildren(MortonKey spatialIndex) {
        // Flat structure has no children concept
        return false;
    }

    @Override
    protected List<MortonKey> getChildNodes(MortonKey nodeIndex) {
        // Flat structure has no children
        return Collections.emptyList();
    }

    // ===== Frustum/Volume Operations =====

    @Override
    protected boolean doesFrustumIntersectNode(MortonKey nodeIndex, Frustum3D frustum) {
        var nodeCube = getCubeFromIndex(nodeIndex);
        return frustum.intersectsCube(nodeCube);
    }

    @Override
    protected boolean doesNodeIntersectVolume(MortonKey mortonIndex, Spatial volume) {
        var nodeBounds = getNodeBounds(mortonIndex);
        if (nodeBounds instanceof Spatial.Cube cube) {
            return doesCubeIntersectVolume(cube, volume);
        }
        return false;
    }

    /**
     * The cells that meet or touch the box. The range query over-includes, which the collision queries built on it rely
     * on, so the cut to the box is made here and not in it. It is asked to reach a step below the box, since a cell that
     * only touches the box from below is outside the range of the box's own corners.
     */
    @Override
    protected Stream<Map.Entry<MortonKey, SpatialNodeImpl<ID>>> boundingCandidates(VolumeBounds box) {
        var reach = new VolumeBounds(Math.nextDown(box.minX()), Math.nextDown(box.minY()), Math.nextDown(box.minZ()),
                                     box.maxX(), box.maxY(), box.maxZ());
        return spatialRangeQuery(reach, true).filter(
        entry -> isCubeMeeting((Spatial.Cube) getNodeBounds(entry.getKey()), box));
    }

    @Override
    protected boolean doesPlaneIntersectNode(MortonKey nodeIndex, Plane3D plane) {
        var cube = getCubeFromIndex(nodeIndex);
        return plane.intersectsCube(cube);
    }

    @Override
    protected boolean doesRayIntersectNode(MortonKey nodeIndex, Ray3D ray) {
        return getRayNodeIntersectionDistance(nodeIndex, ray) < Float.MAX_VALUE;
    }

    @Override
    protected float estimateNodeDistance(MortonKey nodeIndex, Point3f queryPoint) {
        var nodeBounds = getNodeBounds(nodeIndex);
        return SpatialDistanceCalculator.distanceToCenter(nodeBounds, queryPoint);
    }

    @Override
    protected Set<MortonKey> findNodesIntersectingBounds(VolumeBounds bounds) {
        // Use cells(Q) for efficient interval-based search
        var intersectingNodes = new HashSet<MortonKey>();
        var intervals = cellsQ(bounds, maxDepth);

        for (var interval : intervals) {
            var subMap = spatialIndex.subMap(storedKey(interval.start()), true, storedKey(interval.end()), true);
            for (var nodeKey : subMap.keySet()) {
                if (spatialIndex.containsKey(nodeKey)) {
                    intersectingNodes.add(nodeKey);
                }
            }
        }

        return intersectingNodes;
    }

    @Override
    protected float getCellSizeAtLevel(byte level) {
        return Constants.lengthAtLevel(level);
    }

    @Override
    protected Stream<MortonKey> getFrustumTraversalOrder(Frustum3D frustum, Point3f cameraPosition) {
        return spatialIndex.keySet().stream().filter(nodeIndex -> {
            var node = spatialIndex.get(nodeIndex);
            return node != null && !node.isEmpty();
        }).sorted((n1, n2) -> {
            var dist1 = estimateNodeDistance(n1, cameraPosition);
            var dist2 = estimateNodeDistance(n2, cameraPosition);
            return Float.compare(dist1, dist2);
        });
    }

    @Override
    public Spatial getNodeBounds(MortonKey mortonIndex) {
        var coords = MortonCurve.decode(mortonIndex.getMortonCode());
        var level = mortonIndex.getLevel();
        var cellSize = Constants.lengthAtLevel(level);
        return new Spatial.Cube(coords[0], coords[1], coords[2], cellSize);
    }

    @Override
    protected Stream<MortonKey> getPlaneTraversalOrder(Plane3D plane) {
        return spatialIndex.keySet().stream().filter(nodeIndex -> {
            var node = spatialIndex.get(nodeIndex);
            return node != null && !node.isEmpty();
        }).sorted((n1, n2) -> {
            var dist1 = getPlaneNodeDistance(n1, plane);
            var dist2 = getPlaneNodeDistance(n2, plane);
            return Float.compare(Math.abs(dist1), Math.abs(dist2));
        });
    }

    @Override
    protected float getRayNodeIntersectionDistance(MortonKey nodeIndex, Ray3D ray) {
        var coords = MortonCurve.decode(nodeIndex.getMortonCode());
        var cellSize = Constants.lengthAtLevel(nodeIndex.getLevel());
        return CullGeometry.rayEntry(ray, coords[0], coords[1], coords[2], coords[0] + cellSize, coords[1] + cellSize,
                                     coords[2] + cellSize);
    }

    @Override
    protected java.util.Collection<MortonKey> nodesMeeting(VolumeBounds box) {
        return cellsMeeting(box);
    }

    @Override
    protected NavigableSet<MortonKey> getSpatialIndexRange(VolumeBounds bounds) {
        return getMortonCodeRange(bounds);
    }

    @Override
    protected Point3f nearestPositionWithCell(Point3f position) {
        return Constants.nearestPositionWithCell(position);
    }

    @Override
    protected void insertWithSpanning(ID entityId, EntityBounds bounds, byte level) {
        if (exceedsSpanningCap(bounds, level, 1)) {
            insertUnspanned(entityId, bounds, level);
            return;
        }

        // at a coarser level if the box would span too many cells
        var cellLevel = spanningLevel(bounds, level, 1);
        var intersectingNodes = findIntersectingNodesForEntity(bounds, cellLevel);
        if (intersectingNodes.isEmpty()) {
            // A box with no cell at all, one wholly below zero: the entity is filed where its position is
            super.insertWithSpanning(entityId, bounds, level);
            return;
        }

        for (var mortonCode : intersectingNodes) {
            var node = spatialIndex.computeIfAbsent(mortonCode, k -> nodePool.acquire());
            node.addEntity(entityId);
            entityManager.addEntityLocation(entityId, mortonCode);
        }
        if (cellLevel < level) {
            // A lookup at the level asked for names no cell of these: it looks at the box instead
            markFoundByBounds(entityId, level);
        }
    }

    /** A query cube takes the cells it overlaps, and those it only touches that hold something in it. */
    @Override
    protected boolean isInBounding(MortonKey key, SpatialNodeImpl<ID> node, Spatial volume, VolumeBounds box) {
        return super.isInBounding(key, node, volume, box)
        || volume instanceof Spatial.Cube && isCubeMeeting((Spatial.Cube) getNodeBounds(key), box) && holdsAnyIn(node, box);
    }

    @Override
    protected boolean isNodeContainedInVolume(MortonKey mortonIndex, Spatial volume) {
        var nodeBounds = getNodeBounds(mortonIndex);
        if (nodeBounds instanceof Spatial.Cube cube) {
            return isCubeContainedIn(cube, volume);
        }
        return false;
    }

    @Override
    protected boolean shouldContinueKNNSearch(MortonKey nodeIndex, Point3f queryPoint,
                                              PriorityQueue<EntityDistance<ID>> candidates) {
        if (candidates.isEmpty()) {
            return true;
        }

        var furthest = candidates.peek();
        if (furthest == null) {
            return true;
        }

        var coords = MortonCurve.decode(nodeIndex.getMortonCode());
        var level = nodeIndex.getLevel();
        var cellSize = Constants.lengthAtLevel(level);

        var nodeMinX = coords[0];
        var nodeMinY = coords[1];
        var nodeMinZ = coords[2];
        var nodeMaxX = nodeMinX + cellSize;
        var nodeMaxY = nodeMinY + cellSize;
        var nodeMaxZ = nodeMinZ + cellSize;

        var closestX = Math.max(nodeMinX, Math.min(queryPoint.x, nodeMaxX));
        var closestY = Math.max(nodeMinY, Math.min(queryPoint.y, nodeMaxY));
        var closestZ = Math.max(nodeMinZ, Math.min(queryPoint.z, nodeMaxZ));

        var nodeDistance = new Point3f(closestX, closestY, closestZ).distance(queryPoint);

        return nodeDistance <= furthest.distance();
    }

    @Override
    protected Map<MortonKey, SpatialNodeImpl<ID>> getSpatialIndex() {
        return spatialIndex;
    }

    @Override
    protected NavigableSet<MortonKey> getSortedSpatialIndices() {
        return (NavigableSet<MortonKey>) spatialIndex.navigableKeySet();
    }

    // ===== Private Helper Methods =====

    private MortonKey calculateMortonCode(Point3f position, byte level) {
        return new MortonKey(Constants.calculateMortonIndex(position, level), level);
    }

    private Spatial.Cube getCubeFromIndex(MortonKey nodeIndex) {
        var coords = MortonCurve.decode(nodeIndex.getMortonCode());
        var level = nodeIndex.getLevel();
        var cellSize = Constants.lengthAtLevel(level);
        return new Spatial.Cube(coords[0], coords[1], coords[2], cellSize);
    }

    private float getPlaneNodeDistance(MortonKey nodeIndex, Plane3D plane) {
        var nodeBounds = getNodeBounds(nodeIndex);
        return SpatialDistanceCalculator.distanceToPlane(nodeBounds, plane);
    }

    private NavigableSet<MortonKey> getMortonCodeRange(VolumeBounds bounds) {
        // With level-aware compareTo, subSet() bounds must be at the same level as stored keys.
        // Collect the set of distinct levels present in the index and issue one subSet query
        // per level, then union the results.
        var storageLevels = new LinkedHashSet<Byte>();
        for (var key : spatialIndex.keySet()) {
            storageLevels.add(key.getLevel());
        }

        if (storageLevels.isEmpty()) {
            return new TreeSet<>();
        }

        var extendedCodes = new TreeSet<MortonKey>();

        for (byte level : storageLevels) {
            var minMorton = calculateMortonCode(
            Constants.nearestInDomain(bounds.minX(), bounds.minY(), bounds.minZ()), level);
            var maxMorton = calculateMortonCode(
            Constants.nearestInDomain(bounds.maxX(), bounds.maxY(), bounds.maxZ()), level);

            if (minMorton.compareTo(maxMorton) > 0) {
                var temp = minMorton;
                minMorton = maxMorton;
                maxMorton = temp;
            }

            NavigableSet<MortonKey> candidateCodes;
            if (minMorton.getMortonCode() == maxMorton.getMortonCode()) {
                candidateCodes = new TreeSet<>();
                if (spatialIndex.containsKey(minMorton)) {
                    candidateCodes.add(minMorton);
                }
            } else {
                candidateCodes = spatialIndex.navigableKeySet().subSet(minMorton, true, maxMorton, true);
            }

            extendedCodes.addAll(candidateCodes);

            var lower = spatialIndex.lowerKey(minMorton);
            if (lower != null && lower.getLevel() == level) {
                extendedCodes.add(lower);
            }
            var higher = spatialIndex.higherKey(maxMorton);
            if (higher != null && higher.getLevel() == level) {
                extendedCodes.add(higher);
            }
        }

        return extendedCodes;
    }

    private Set<MortonKey> findIntersectingNodesForEntity(EntityBounds bounds, byte level) {
        var result = new HashSet<MortonKey>();
        var cellSize = Constants.lengthAtLevel(level);

        // Only cells of the domain exist: a box that reaches past it is filed in the cells of it that do
        var minX = Constants.firstCell(bounds.getMinX(), cellSize);
        var minY = Constants.firstCell(bounds.getMinY(), cellSize);
        var minZ = Constants.firstCell(bounds.getMinZ(), cellSize);

        var maxX = Constants.lastCell(bounds.getMaxX(), cellSize);
        var maxY = Constants.lastCell(bounds.getMaxY(), cellSize);
        var maxZ = Constants.lastCell(bounds.getMaxZ(), cellSize);

        if (maxX < minX || maxY < minY || maxZ < minZ) {
            return result;
        }

        for (var x = minX; x <= maxX; x++) {
            for (var y = minY; y <= maxY; y++) {
                for (var z = minZ; z <= maxZ; z++) {
                    var cellOriginX = x * cellSize;
                    var cellOriginY = y * cellSize;
                    var cellOriginZ = z * cellSize;

                    if (bounds.intersectsCube(cellOriginX, cellOriginY, cellOriginZ, cellSize)) {
                        var cellCenter = new Point3f(cellOriginX + cellSize / 2.0f, cellOriginY + cellSize / 2.0f,
                                                     cellOriginZ + cellSize / 2.0f);
                        var mortonCode = new MortonKey(Constants.calculateMortonIndex(cellCenter, level), level);
                        result.add(mortonCode);
                    }
                }
            }
        }

        return result;
    }

    private boolean doesCubeIntersectVolume(Spatial.Cube cube, Spatial volume) {
        return switch (volume) {
            case Spatial.Cube other ->
            cube.originX() < other.originX() + other.extent() && cube.originX() + cube.extent() > other.originX()
            && cube.originY() < other.originY() + other.extent() && cube.originY() + cube.extent() > other.originY()
            && cube.originZ() < other.originZ() + other.extent() && cube.originZ() + cube.extent() > other.originZ();

            case Spatial.Sphere sphere -> {
                var closestX = Math.max(cube.originX(), Math.min(sphere.centerX(), cube.originX() + cube.extent()));
                var closestY = Math.max(cube.originY(), Math.min(sphere.centerY(), cube.originY() + cube.extent()));
                var closestZ = Math.max(cube.originZ(), Math.min(sphere.centerZ(), cube.originZ() + cube.extent()));

                var dx = closestX - sphere.centerX();
                var dy = closestY - sphere.centerY();
                var dz = closestZ - sphere.centerZ();
                yield (dx * dx + dy * dy + dz * dz) <= (sphere.radius() * sphere.radius());
            }

            default -> true;
        };
    }

}
