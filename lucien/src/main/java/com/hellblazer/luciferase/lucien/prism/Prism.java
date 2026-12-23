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
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.cull.CullGeometry;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.SubdivisionStrategy;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityManager;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.balancing.NoOpTreeBalancer;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.visitor.TreeVisitor;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.vecmath.Point3f;
import javax.vecmath.Tuple3i;
import javax.vecmath.Vector3f;

/**
 * Prism-based spatial index implementation combining 2D triangular subdivision
 * with 1D linear subdivision to create an anisotropic spatial data structure.
 * 
 * This implementation provides fine horizontal granularity and coarse vertical
 * granularity, making it ideal for applications where horizontal precision is
 * more important than vertical precision (e.g., terrain, urban planning).
 * 
 * @author hal.hildebrand
 * @param <ID> The type of entity identifiers
 * @param <Content> The type of content stored with entities
 */
public class Prism<ID extends com.hellblazer.luciferase.lucien.entity.EntityID, Content> extends AbstractSpatialIndex<PrismKey, ID, Content> {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Prism.class);

    /** Maximum subdivision level */
    public static final int MAX_LEVEL = 21;

    /**
     * The most prisms one bounded entity is filed in. A prism index always files a box in every prism it reaches, so
     * the spanning policy's limit alone (1000 by default) let a box a few cells wide take hundreds of entries. 16 is
     * two cells along each axis and two prisms to a square, so a box is never filed coarser than the finest level whose
     * cells are as wide as it, wherever it lies on the grid.
     */
    public static final int MOST_PRISMS_PER_BOX = 16;

    private final float worldSize;
    private final int maxLevel;
    private final PrismSubdivisionStrategy<ID, Content> subdivisionStrategy;
    
    /**
     * Create a new Prism spatial index with default parameters.
     * Uses balanced subdivision strategy.
     * 
     * @param idGenerator The ID generator for creating entity IDs
     */
    public Prism(com.hellblazer.luciferase.lucien.entity.EntityIDGenerator<ID> idGenerator) {
        this(idGenerator, 1.0f, MAX_LEVEL, PrismSubdivisionStrategy.balanced());
    }
    
    /**
     * Create a new Prism spatial index with specified parameters.
     * Uses balanced subdivision strategy.
     * 
     * @param idGenerator The ID generator for creating entity IDs
     * @param worldSize The size of the world cube (default 1.0)
     * @param maxLevel The maximum subdivision level (default 21)
     */
    public Prism(com.hellblazer.luciferase.lucien.entity.EntityIDGenerator<ID> idGenerator, float worldSize, int maxLevel) {
        this(idGenerator, worldSize, maxLevel, PrismSubdivisionStrategy.balanced());
    }
    
    /**
     * Create a new Prism spatial index with custom subdivision strategy.
     * 
     * @param idGenerator The ID generator for creating entity IDs
     * @param worldSize The size of the world cube
     * @param maxLevel The maximum subdivision level
     * @param strategy The subdivision strategy to use
     */
    public Prism(com.hellblazer.luciferase.lucien.entity.EntityIDGenerator<ID> idGenerator, 
                 float worldSize, int maxLevel, PrismSubdivisionStrategy<ID, Content> strategy) {
        super(idGenerator, 100, (byte)maxLevel, com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy.withSpanning());
        this.worldSize = worldSize;
        this.maxLevel = maxLevel;
        this.subdivisionStrategy = strategy;
    }
    
    /**
     * @return the size of the world cube this index covers
     */
    public float getWorldSize() {
        return worldSize;
    }

    @Override
    protected PrismKey calculateSpatialIndex(Point3f position, byte level) {
        float x = position.x;
        float y = position.y;
        float z = position.z;
        // Validate coordinates
        if (x < 0 || x >= worldSize || y < 0 || y >= worldSize || z < 0 || z >= worldSize) {
            throw new IllegalArgumentException(
                String.format("Coordinates (%.3f, %.3f, %.3f) outside world bounds [0, %.3f)", 
                            x, y, z, worldSize));
        }
        
        // Normalize coordinates to [0,1)
        float normX = x / worldSize;
        float normY = y / worldSize;
        float normZ = z / worldSize;
        
        // Full-cube two-prism cover (RDR-009 P3): y <= x routes to the S0 root, y > x to the S1
        // root. Triangle.fromWorldCoordinates handles the routing (reflecting S1 into the S0
        // frame), so every point in [0,worldSize)^3 maps to exactly one prism — no gaps, no
        // double-counting along the diagonal, and no silent relocation of the old per-cell model.
        var triangle = Triangle.fromWorldCoordinate(normX, normY, level);
        
        // Create Line from Z coordinate
        var line = Line.fromWorldCoordinate(normZ, level);
        
        // Return composite PrismKey
        return new PrismKey(triangle, line);
    }
    
    @Override
    protected float estimateNodeDistance(PrismKey prismKey, Point3f queryPoint) {
        float x = queryPoint.x;
        float y = queryPoint.y;
        float z = queryPoint.z;
        // Get prism centroid
        var centroid = PrismGeometry.computeCentroid(prismKey);
        
        // Denormalize centroid to world coordinates
        float centroidX = centroid[0] * worldSize;
        float centroidY = centroid[1] * worldSize;
        float centroidZ = centroid[2] * worldSize;
        
        // Compute Euclidean distance
        float dx = x - centroidX;
        float dy = y - centroidY;
        float dz = z - centroidZ;
        
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
    
    protected float[] getBounds(PrismKey prismKey) {
        // Get normalized bounds from geometry
        var normalizedBounds = PrismGeometry.computeBoundingBox(prismKey);
        
        // Denormalize to world coordinates
        return new float[] {
            normalizedBounds[0] * worldSize,  // minX
            normalizedBounds[1] * worldSize,  // minY
            normalizedBounds[2] * worldSize,  // minZ
            normalizedBounds[3] * worldSize,  // maxX
            normalizedBounds[4] * worldSize,  // maxY
            normalizedBounds[5] * worldSize   // maxZ
        };
    }
    
    @Override
    protected boolean doesRayIntersectNode(PrismKey prismKey, Ray3D ray) {
        return getRayNodeIntersectionDistance(prismKey, ray) < Float.MAX_VALUE;
    }

    @Override
    protected boolean doesFrustumIntersectNode(PrismKey prismKey, Frustum3D frustum) {
        // Get prism bounds
        var bounds = getBounds(prismKey);
        
        // Test AABB against frustum
        return frustum.intersectsAABB(
            bounds[0], bounds[1], bounds[2],
            bounds[3], bounds[4], bounds[5]
        );
    }
    
    @Override
    protected boolean doesPlaneIntersectNode(PrismKey prismKey, Plane3D plane) {
        // Get prism vertices
        var vertices = PrismGeometry.getVertices(prismKey);
        
        // Scale vertices to world coordinates
        for (var vertex : vertices) {
            vertex.scale(worldSize);
        }
        
        // Test if any vertex is on different side of plane
        boolean hasPositive = false;
        boolean hasNegative = false;
        
        for (var vertex : vertices) {
            float distance = plane.distanceToPoint(vertex);
            if (distance > 0) hasPositive = true;
            if (distance < 0) hasNegative = true;
            
            // Prism straddles plane
            if (hasPositive && hasNegative) {
                return true;
            }
        }
        
        // All vertices on same side
        return false;
    }
    
    @Override
    protected boolean doesNodeIntersectVolume(PrismKey prismKey, Spatial spatial) {
        // Get prism bounds
        var bounds = getBounds(prismKey);
        
        // Test AABB intersection using Spatial interface
        return spatial.intersects(
            bounds[0], bounds[1], bounds[2],
            bounds[3], bounds[4], bounds[5]
        );
    }
    
    @Override
    protected void addNeighboringNodes(PrismKey nodeIndex, Queue<PrismKey> toVisit, Set<PrismKey> visitedNodes) {
        // The 3x3 neighbor shell: every combination of {self, the 3 lateral neighbors} x
        // {self, below, above}, minus self. This matches the Octree (26-neighbor) and Tetree
        // (face+edge+grid-shell) collision/kNN neighbor contract; both single-hop collision passes
        // (checkNeighborNodesForCollisions, findAdjacentNodeCollisions) and the kNN BFS rely on
        // edge/vertex-adjacent (diagonal) cells being reachable directly, so a face-only set would
        // miss collisions between entities in edge/vertex-adjacent prisms.
        //
        // RDR-009 P6: the lateral neighbors come from Triangle.faceNeighbor (the t8 cross-diagonal
        // face-neighbor from P4), so a cell adjacent to the shared S0/S1 diagonal yields its
        // neighbor in the OTHER prism family — letting these queries traverse both halves of the
        // full cube. The legacy same-half triangle.neighbors() suppressed that crossing.
        var triangle = nodeIndex.getTriangle();
        var line = nodeIndex.getLine();

        var lateral = new ArrayList<Triangle>(4);
        lateral.add(triangle);
        for (var face = 0; face < 3; face++) {
            var t = triangle.faceNeighbor(face);
            if (t != null) {
                lateral.add(t);
            }
        }
        var levels = new ArrayList<Line>(3);
        levels.add(line);
        for (var l : line.neighbors()) {
            if (l != null) {
                levels.add(l);
            }
        }

        for (var t : lateral) {
            for (var l : levels) {
                if (t == triangle && l == line) {
                    continue; // skip self
                }
                var neighbor = new PrismKey(t, l);
                if (!visitedNodes.contains(neighbor) && spatialIndex.containsKey(neighbor)) {
                    toVisit.add(neighbor);
                }
            }
        }
    }
    
    
    /**
     * The distance at which the ray enters the cell's box, as {@link #getKnnCellBounds} gives it, grown by the
     * point-hit radius. The box, not the prism. Every ray asks this of every node, so no array is made for it.
     */
    @Override
    protected float getRayNodeIntersectionDistance(PrismKey nodeIndex, Ray3D ray) {
        var triangle = nodeIndex.getTriangle();
        var line = nodeIndex.getLine();
        var scale = 1.0f / (1 << triangle.getLevel());
        var x = triangle.getX() * scale;
        var y = triangle.getY() * scale;
        // the second root prism is the first with x and y exchanged
        var minX = triangle.getHalf() == 1 ? y : x;
        var minY = triangle.getHalf() == 1 ? x : y;
        var zScale = 1.0f / (1 << line.getLevel());
        var minZ = line.getZ() * zScale;
        var margin = 4 * Math.ulp(worldSize);
        return CullGeometry.rayEntry(ray, minX * worldSize - margin, minY * worldSize - margin,
                                     minZ * worldSize - margin, (minX + scale) * worldSize + margin,
                                     (minY + scale) * worldSize + margin, (minZ + zScale) * worldSize + margin);
    }
    
    protected PrismKey getParentIndex(PrismKey childKey) {
        if (childKey.getLevel() == 0) {
            return null; // Root has no parent
        }
        
        // Get parent triangle and line
        var parentTriangle = childKey.getTriangle().parent();
        var parentLine = childKey.getLine().parent();
        
        return new PrismKey(parentTriangle, parentLine);
    }

    // NOTE: child enumeration is PrismKey.child(i) — the canonical SFC-consistent ordering
    // (triangle-major: triangleChild = i % 4, lineChild = i / 4, matching consecutiveIndex). Earlier
    // dead getChildIndex/getAllChildren helpers here used an incompatible line-major order and were
    // removed (RDR-009 GATE-B) so P7 serialization cannot accidentally traverse in the wrong order.
    
    /**
     * Prism subdivision is calibrated for triangular/linear PrismKey geometry, not the cube-calibrated merge/split
     * of {@link com.hellblazer.luciferase.lucien.balancing.DefaultTreeBalancer}. Override the base factory so the
     * auto-balance path runs a NoOp balancer rather than silently reorganizing (and potentially corrupting) Prism
     * entities (Luciferase-qrxy4).
     */
    @Override
    protected TreeBalancer<PrismKey, ID> createTreeBalancer() {
        return new NoOpTreeBalancer<>();
    }
    
    @Override
    public SubdivisionStrategy<PrismKey, ID, Content> getSubdivisionStrategy() {
        return subdivisionStrategy;
    }
    
    /**
     * Helper method to estimate normal vector at intersection point on AABB.
     */
    private Vector3f estimateNormalAtPoint(float[] bounds, Point3f point) {
        float epsilon = 1e-5f;
        Vector3f normal = new Vector3f();
        
        // Check which face the point is on
        if (Math.abs(point.x - bounds[0]) < epsilon) {
            normal.set(-1, 0, 0); // Left face
        } else if (Math.abs(point.x - bounds[3]) < epsilon) {
            normal.set(1, 0, 0); // Right face
        } else if (Math.abs(point.y - bounds[1]) < epsilon) {
            normal.set(0, -1, 0); // Bottom face
        } else if (Math.abs(point.y - bounds[4]) < epsilon) {
            normal.set(0, 1, 0); // Top face
        } else if (Math.abs(point.z - bounds[2]) < epsilon) {
            normal.set(0, 0, -1); // Near face
        } else {
            normal.set(0, 0, 1); // Far face
        }
        
        return normal;
    }
    
    @Override
    protected boolean shouldContinueKNNSearch(PrismKey nodeIndex, Point3f queryPoint,
                                            java.util.PriorityQueue<com.hellblazer.luciferase.lucien.entity.EntityDistance<ID>> candidates) {
        // Standard kNN pruning: continue iff the closest possible point in this
        // node's bounds is no farther than the worst (head of max-heap) candidate
        // we already have. If the AABB's closest point is strictly farther, no
        // entity inside this node can improve the candidate set.
        if (candidates.isEmpty()) {
            return true;
        }
        var furthest = candidates.peek();
        if (furthest == null) {
            return true;
        }
        var bounds = getBounds(nodeIndex);
        var closestX = Math.max(bounds[0], Math.min(queryPoint.x, bounds[3]));
        var closestY = Math.max(bounds[1], Math.min(queryPoint.y, bounds[4]));
        var closestZ = Math.max(bounds[2], Math.min(queryPoint.z, bounds[5]));
        var dx = closestX - queryPoint.x;
        var dy = closestY - queryPoint.y;
        var dz = closestZ - queryPoint.z;
        var nodeDistance = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        return nodeDistance <= furthest.distance();
    }
    
    @Override
    protected SubdivisionStrategy<PrismKey, ID, Content> createDefaultSubdivisionStrategy() {
        return PrismSubdivisionStrategy.balanced();
    }
    
    /**
     * File a bounded entity in every prism its box reaches: at the level asked for, or the finest coarser one at which
     * the grid squares the box meets hold no more than {@link #MOST_PRISMS_PER_BOX} prisms, fewer if the spanning
     * policy lets one entity span fewer. A box wholly outside the world is filed at its position.
     */
    @Override
    protected void insertWithSpanning(ID entityId, EntityBounds bounds, byte level) {
        if (bounds == null || bounds.getMaxX() < 0 || bounds.getMaxY() < 0 || bounds.getMaxZ() < 0
        || bounds.getMinX() >= worldSize || bounds.getMinY() >= worldSize || bounds.getMinZ() >= worldSize) {
            super.insertWithSpanning(entityId, bounds, level);
            return;
        }
        var min = new float[] { bounds.getMinX(), bounds.getMinY(), bounds.getMinZ() };
        var max = new float[] { bounds.getMaxX(), bounds.getMaxY(), bounds.getMaxZ() };
        var low = new int[3];
        var high = new int[3];
        var cellLevel = level;
        var most = Math.min(spanningPolicy.getMaxSpanNodes(), MOST_PRISMS_PER_BOX);
        while (true) {
            var cells = 1 << cellLevel;
            for (var axis = 0; axis < 3; axis++) {
                low[axis] = Math.max(0, (int) Math.floor((double) min[axis] / worldSize * cells));
                high[axis] = (int) Math.min(cells - 1L, (long) Math.floor((double) max[axis] / worldSize * cells));
            }
            // two prisms to a square of the grid
            var count = 2.0 * (high[0] - low[0] + 1) * (high[1] - low[1] + 1) * (high[2] - low[2] + 1);
            if (count <= most || cellLevel == 0) {
                break;
            }
            cellLevel--;
        }

        var cells = 1 << cellLevel;
        var size = (double) worldSize / cells;
        for (var x = low[0]; x <= high[0]; x++) {
            // the box within this column, in widths of a cell from the column's low face
            var fromX = Math.max(0, min[0] / size - x);
            var toX = Math.min(1, max[0] / size - x);
            for (var y = low[1]; y <= high[1]; y++) {
                var fromY = Math.max(0, min[1] / size - y);
                var toY = Math.min(1, max[1] / size - y);
                // the square is halved by its diagonal from (x, y): one prism has x - y at or above the square's, the
                // other at or below it
                var below = toX >= fromY;
                var above = toY >= fromX;
                for (var z = low[2]; z <= high[2]; z++) {
                    if (below) {
                        fileIn(entityId, x + 2.0 / 3, y + 1.0 / 3, z + 0.5, size, cellLevel);
                    }
                    if (above) {
                        fileIn(entityId, x + 1.0 / 3, y + 2.0 / 3, z + 0.5, size, cellLevel);
                    }
                }
            }
        }
        if (cellLevel < level) {
            // A lookup at the level asked for names no cell of these: it looks at the box instead
            markCoarsened(entityId, level);
        }
    }

    /** List the entity in the prism holding the point, given in cell widths from the origin. */
    private void fileIn(ID entityId, double x, double y, double z, double size, byte level) {
        var key = calculateSpatialIndex(new Point3f((float) (x * size), (float) (y * size), (float) (z * size)),
                                        level);
        spatialIndex.computeIfAbsent(key, k -> createNode()).addEntity(entityId);
        entityManager.addEntityLocation(entityId, key);
    }

    @Override
    protected boolean isNodeContainedInVolume(PrismKey nodeIndex, Spatial volume) {
        // Every kind of volume is convex, so the six vertices of the prism decide
        for (var vertex : PrismGeometry.getVertices(nodeIndex)) {
            vertex.scale(worldSize);
            if (!Spatial.containsPoint(volume, vertex.x, vertex.y, vertex.z)) {
                return false;
            }
        }
        return true;
    }
    
    @Override
    protected Set<PrismKey> findNodesIntersectingBounds(com.hellblazer.luciferase.lucien.VolumeBounds bounds) {
        // Map-scan over both prism families (the index holds S0 and S1 keys), collecting every node
        // whose world AABB intersects the query bounds. Mirrors the entitiesInRegion / rayIntersectAll
        // scan philosophy and is consistent with Prism's O(n) k-NN scan.
        //
        // Luciferase-h65: previously a stub returning empty, which silently no-op'd its callers for
        // Prism: bounded/region search (findCollisionsInRegion, bounded-spanning insert). Scanning both
        // halves makes those find entities in either family.
        var result = new HashSet<PrismKey>();
        for (var key : spatialIndex.keySet()) {
            var b = getBounds(key); // [minX, minY, minZ, maxX, maxY, maxZ] world AABB
            var disjoint = b[3] < bounds.minX() || b[0] > bounds.maxX()
                        || b[4] < bounds.minY() || b[1] > bounds.maxY()
                        || b[5] < bounds.minZ() || b[2] > bounds.maxZ();
            if (!disjoint) {
                result.add(key);
            }
        }
        return result;
    }
    
    /** The world is {@code [0, worldSize)} on each axis. */
    @Override
    protected Point3f nearestPositionWithCell(Point3f position) {
        // NaN compares false with everything, so is outside
        if (!(position.x >= 0 && position.x < worldSize && position.y >= 0 && position.y < worldSize && position.z >= 0
              && position.z < worldSize)) {
            var last = Math.nextDown(worldSize);
            return new Point3f(Math.max(0, Math.min(last, position.x)), Math.max(0, Math.min(last, position.y)),
                               Math.max(0, Math.min(last, position.z)));
        }
        return position;
    }

    @Override
    protected float getCellSizeAtLevel(byte level) {
        // Normalized [0,1) world: the cell size is fractional (worldSize / 2^level). Returning the
        // true value (not an int truncation to 0) is required for level selection and spanning comparisons to
        // work in Prism's coordinate space (Luciferase-h65).
        return (float) (worldSize / Math.pow(2, level));
    }

    @Override
    protected boolean knnRequiresFullDomainSweep() {
        // Not consulted by k-NN, which scans every Prism node (PrismKey has no SFC ranges).
        return true;
    }

    /**
     * Get the cell size at a specific level as a float.
     *
     * @param level the level (0-21)
     * @return the cell size as a float
     * @deprecated {@link #getCellSizeAtLevel(byte)} now returns {@code float}; this delegates to it
     *             and is retained for source compatibility.
     */
    @Deprecated
    public float getCellSizeAtLevelFloat(byte level) {
        return getCellSizeAtLevel(level);
    }
    
    @Override
    protected Stream<PrismKey> getFrustumTraversalOrder(Frustum3D frustum, Point3f cameraPosition) {
        return reachedNearestFirst(frustum, cameraPosition).stream().map(Map.Entry::getKey);
    }

    @Override
    protected Stream<SpatialNodeImpl<ID>> getFrustumAdmittedNodes(Frustum3D frustum, Point3f cameraPosition) {
        return reachedNearestFirst(frustum, cameraPosition).stream().map(Map.Entry::getValue);
    }

    /**
     * The nodes the frustum can reach, nearest first (cell centroid to the camera, as the other index types order
     * theirs). The occlusion cull renders the occluders it meets into its Z-buffer as it walks, so an entity is tested
     * only against the occluders already walked: a walk in key order tests many entities before their occluders are in.
     * "Can reach" is the cull's node test, which looks at the boxes filed in the cell and not only at the cell: a prism
     * cell is far smaller than the boxes filed in it, so a cell test alone would drop entities that are in view.
     */
    private List<Map.Entry<PrismKey, SpatialNodeImpl<ID>>> reachedNearestFirst(Frustum3D frustum,
                                                                              Point3f cameraPosition) {
        if (spatialIndex.isEmpty()) {
            return List.of();
        }
        // The sort is on a primitive key (the distance's bits above the node's position in the walk; a distance is not
        // negative, so its bits order as its value does, and ties keep key order). Only the nodes the frustum can reach
        // are sorted: a narrow frustum leaves few.
        var reached = new ArrayList<Map.Entry<PrismKey, SpatialNodeImpl<ID>>>(Math.max(16, spatialIndex.size()));
        var order = new long[Math.max(16, spatialIndex.size())];
        for (var entry : spatialIndex.entrySet()) {
            var node = entry.getValue();
            if (node == null || node.isEmpty() || !culler.frustumAdmitsNode(entry.getKey(), node, frustum)) {
                continue;
            }
            int n = reached.size();
            if (n == order.length) {
                order = java.util.Arrays.copyOf(order, n * 2);
            }
            order[n] = ((long) Float.floatToIntBits(estimateNodeDistance(entry.getKey(), cameraPosition)) << 32) | n;
            reached.add(entry);
        }
        java.util.Arrays.sort(order, 0, reached.size());
        var walk = new ArrayList<Map.Entry<PrismKey, SpatialNodeImpl<ID>>>(reached.size());
        for (int i = 0; i < reached.size(); i++) {
            walk.add(reached.get((int) order[i])); // the low 32 bits, a position below 2^31
        }
        return walk;
    }

    /**
     * {@inheritDoc}
     * <p>
     * A prism key has no ranges, so every node is looked at: along the map, not by looking each key up again.
     */
    @Override
    protected Stream<Map.Entry<PrismKey, SpatialNodeImpl<ID>>> spatialRangeQuery(VolumeBounds bounds,
                                                                                 boolean includeIntersecting) {
        var volume = createSpatialFromBounds(bounds);
        return spatialIndex.entrySet()
                           .stream()
                           .filter(entry -> !entry.getValue().isEmpty())
                           .filter(entry -> includeIntersecting ? doesNodeIntersectVolume(entry.getKey(), volume)
                                                                : isNodeContainedInVolume(entry.getKey(), volume));
    }

    @Override
    protected Spatial getNodeBounds(PrismKey index) {
        var bounds = getBounds(index);
        return new Spatial.aabb(
            bounds[0], bounds[1], bounds[2],
            bounds[3], bounds[4], bounds[5]
        );
    }
    
    @Override
    protected Spatial getKnnCellBounds(PrismKey index) {
        var bounds = getCellBoundsWithMargin(index);
        return new Spatial.aabb(bounds[0], bounds[1], bounds[2], bounds[3], bounds[4], bounds[5]);
    }

    /**
     * The node bounds, widened by a few ulps of the world size: a position is put in a prism by {@code float}
     * arithmetic of its own, which can leave it that far outside the bounds computed here.
     */
    private float[] getCellBoundsWithMargin(PrismKey index) {
        var bounds = getBounds(index);
        var margin = 4 * Math.ulp(worldSize);
        return new float[] { bounds[0] - margin, bounds[1] - margin, bounds[2] - margin, bounds[3] + margin,
                             bounds[4] + margin, bounds[5] + margin };
    }

    /**
     * The occupied cells, those whose centroid is nearest the plane first. As in the other indexes every occupied cell
     * is in the order; {@link #doesPlaneIntersectNode} says which of them the plane cuts.
     */
    @Override
    protected Stream<PrismKey> getPlaneTraversalOrder(Plane3D plane) {
        record Near(PrismKey key, float distance) {
        }
        return spatialIndex.entrySet().stream().filter(entry -> !entry.getValue().isEmpty()).map(entry -> {
            var centroid = PrismGeometry.computeCentroid(entry.getKey());
            var point = new Point3f(centroid[0] * worldSize, centroid[1] * worldSize, centroid[2] * worldSize);
            return new Near(entry.getKey(), Math.abs(plane.distanceToPoint(point)));
        }).sorted((a, b) -> Float.compare(a.distance(), b.distance())).map(Near::key);
    }
    
    /**
     * The smallest occupied prism that holds the whole of the volume's bounding box, or {@code null} when no occupied
     * prism does. A box across the diagonal of the world cube is in neither root prism, so no prism holds it.
     */
    @Override
    public SpatialIndex.SpatialNode<PrismKey, ID> enclosing(Spatial volume) {
        var bounds = getVolumeBounds(volume);
        if (bounds == null || bounds.minX() < 0 || bounds.minY() < 0 || bounds.minZ() < 0 || bounds.maxX() > worldSize
        || bounds.maxY() > worldSize || bounds.maxZ() > worldSize) {
            return null;
        }
        // Only a prism holding the centre, or for a flat box a point just below it, can hold the box, at each level
        var below = Math.nextDown(worldSize);
        var centre = new Point3f(Math.min(below, (bounds.minX() + bounds.maxX()) / 2),
                                 Math.min(below, (bounds.minY() + bounds.maxY()) / 2),
                                 Math.min(below, (bounds.minZ() + bounds.maxZ()) / 2));
        var probes = holdingProbes(centre, bounds);
        for (int level = maxDepth; level >= 0; level--) {
            for (var probe : probes) {
                var key = calculateSpatialIndex(probe, (byte) level);
                var node = spatialIndex.get(key);
                if (node != null && !node.isEmpty() && holds(key, bounds)) {
                    return new SpatialIndex.SpatialNode<>(key, new HashSet<>(node.getEntityIds()));
                }
            }
        }
        return null;
    }

    /** Whether the prism, its faces included, holds the whole box. */
    private boolean holds(PrismKey key, com.hellblazer.luciferase.lucien.VolumeBounds box) {
        var vertices = PrismGeometry.getVertices(key);
        for (var vertex : vertices) {
            vertex.scale(worldSize);
        }
        var slack = 4 * (double) Math.ulp(worldSize);
        // the first three vertices are the triangle at the bottom, the last three at the top
        if (box.minZ() < vertices.get(0).z - slack || box.maxZ() > vertices.get(3).z + slack) {
            return false;
        }
        for (var edge = 0; edge < 3; edge++) {
            var from = vertices.get(edge);
            var to = vertices.get((edge + 1) % 3);
            var opposite = vertices.get((edge + 2) % 3);
            double ex = to.x - from.x;
            double ey = to.y - from.y;
            var inward = Math.signum(ex * (opposite.y - from.y) - ey * (opposite.x - from.x));
            var limit = -slack * Math.hypot(ex, ey);
            for (var x : new float[] { box.minX(), box.maxX() }) {
                for (var y : new float[] { box.minY(), box.maxY() }) {
                    if (inward * (ex * (y - from.y) - ey * (x - from.x)) < limit) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
    
    @Override
    public SpatialIndex.SpatialNode<PrismKey, ID> enclosing(Tuple3i point, byte level) {
        // Find the prism containing this point at the specified level
        var prismKey = calculateSpatialIndex(new Point3f(point.x, point.y, point.z), level);
        var node = spatialIndex.get(prismKey);
        if (node != null) {
            return new SpatialIndex.SpatialNode<>(prismKey, new HashSet<>(node.getEntityIds()));
        }
        return null;
    }
    
    /**
     * Find all entities within a triangular region in the XY plane.
     * This query is optimized for the prism's triangular subdivision.
     * 
     * @param triangle The triangle defining the search region in XY plane
     * @param minZ Minimum Z coordinate
     * @param maxZ Maximum Z coordinate
     * @return Set of entity IDs within the triangular region
     */
    public Set<ID> findInTriangularRegion(Triangle searchTriangle, float minZ, float maxZ) {
        Set<ID> results = new HashSet<>();
        
        // Normalize coordinates
        float normMinZ = minZ / worldSize;
        float normMaxZ = maxZ / worldSize;
        
        // Find all prism keys that might intersect this triangular region
        spatialIndex.forEach((key, node) -> {
            if (node != null && !node.getEntityIds().isEmpty()) {
                // Check if prism's triangle intersects search triangle
                var prismTriangle = key.getTriangle();
                if (trianglesIntersect(prismTriangle, searchTriangle)) {
                    // Check Z overlap
                    var prismLine = key.getLine();
                    float[] lineBounds = prismLine.getWorldBounds();
                    float prismMinZ = lineBounds[0];
                    float prismMaxZ = lineBounds[1];
                    
                    if (prismMinZ <= normMaxZ && prismMaxZ >= normMinZ) {
                        // This prism intersects the search region
                        results.addAll(node.getEntityIds());
                    }
                }
            }
        });
        
        return results;
    }
    
    /**
     * Find all entities within a specific vertical layer.
     * This is highly optimized for the prism structure which has coarse vertical granularity.
     * 
     * @param minZ Minimum Z coordinate of the layer
     * @param maxZ Maximum Z coordinate of the layer
     * @return Set of entity IDs within the vertical layer
     */
    public Set<ID> findInVerticalLayer(float minZ, float maxZ) {
        Set<ID> results = new HashSet<>();
        
        // Normalize Z coordinates
        float normMinZ = minZ / worldSize;
        float normMaxZ = maxZ / worldSize;
        
        // Efficiently find all prisms in this Z range
        spatialIndex.forEach((key, node) -> {
            if (node != null && !node.getEntityIds().isEmpty()) {
                var line = key.getLine();
                float[] lineBounds = line.getWorldBounds();
                float prismMinZ = lineBounds[0];
                float prismMaxZ = lineBounds[1];
                
                // Check if prism overlaps the layer
                if (prismMinZ <= normMaxZ && prismMaxZ >= normMinZ) {
                    results.addAll(node.getEntityIds());
                }
            }
        });
        
        return results;
    }
    
    /**
     * Find all entities within a specific vertical layer that also fall within
     * a triangular region in the XY plane. Combines the benefits of both query types.
     * 
     * @param triangle The triangle defining the search region in XY plane
     * @param minZ Minimum Z coordinate
     * @param maxZ Maximum Z coordinate
     * @return Set of entity IDs within the triangular prism volume
     */
    public Set<ID> findInTriangularPrism(Triangle searchTriangle, float minZ, float maxZ) {
        // This is equivalent to findInTriangularRegion but named more clearly
        return findInTriangularRegion(searchTriangle, minZ, maxZ);
    }
    
    /**
     * Check if two triangles intersect in 2D (XY plane).
     * Uses separating axis theorem for triangle-triangle intersection.
     */
    private boolean trianglesIntersect(Triangle t1, Triangle t2) {
        // Get vertices of both triangles
        float[][] v1 = t1.getVertices();
        float[][] v2 = t2.getVertices();
        
        // First check if any vertex of t1 is inside t2
        for (float[] vertex : v1) {
            if (t2.contains(vertex[0], vertex[1])) {
                return true;
            }
        }
        
        // Check if any vertex of t2 is inside t1
        for (float[] vertex : v2) {
            if (t1.contains(vertex[0], vertex[1])) {
                return true;
            }
        }
        
        // Check edge-edge intersections
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                if (edgesIntersect(
                    v1[i][0], v1[i][1], v1[(i + 1) % 3][0], v1[(i + 1) % 3][1],
                    v2[j][0], v2[j][1], v2[(j + 1) % 3][0], v2[(j + 1) % 3][1])) {
                    return true;
                }
            }
        }
        
        return false;
    }
    
    /**
     * Check if two line segments intersect.
     */
    private boolean edgesIntersect(float x1, float y1, float x2, float y2,
                                  float x3, float y3, float x4, float y4) {
        float denom = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4);
        if (Math.abs(denom) < 1e-10) {
            return false; // Lines are parallel
        }
        
        float t = ((x1 - x3) * (y3 - y4) - (y1 - y3) * (x3 - x4)) / denom;
        float u = -((x1 - x2) * (y1 - y3) - (y1 - y2) * (x1 - x3)) / denom;
        
        return t >= 0 && t <= 1 && u >= 0 && u <= 1;
    }
    
    
    
}
