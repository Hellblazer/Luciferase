/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 * 
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 * 
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.neighbor;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeConnectivity;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.Constants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.*;

/**
 * Neighbor detector implementation for tetrahedral trees.
 * 
 * This class provides neighbor detection using the t8code connectivity
 * tables and algorithms to find face, edge, and vertex neighbors in
 * a tetrahedral subdivision.
 * 
 * @author Hal Hildebrand
 */
public class TetreeNeighborDetector implements NeighborDetector<TetreeKey<? extends TetreeKey<?>>> {
    
    private static final Logger log = LoggerFactory.getLogger(TetreeNeighborDetector.class);
    
    private final Tetree<?, ?> tetree;
    
    // Canonical edge/face connectivity now lives in TetreeConnectivity (RDR-014 AC2); consume it
    // directly so both neighbor classes share one authoritative source.
    private static final int[][] EDGE_VERTICES = TetreeConnectivity.EDGE_VERTICES;

    // Which edges touch each vertex
    private static final int[][] VERTEX_EDGES = {
        {0, 1, 2},    // Vertex 0: edges 0, 1, 2
        {0, 3, 4},    // Vertex 1: edges 0, 3, 4
        {1, 3, 5},    // Vertex 2: edges 1, 3, 5
        {2, 4, 5}     // Vertex 3: edges 2, 4, 5
    };

    // Which faces share each edge (canonical: TetreeConnectivity.EDGE_FACES)
    private static final int[][] EDGE_FACES = TetreeConnectivity.EDGE_FACES;

    // Which faces contain each vertex
    private static final int[][] VERTEX_FACES = {
        {1, 2, 3},    // Vertex 0: in faces 1, 2, 3 (opposite face 0)
        {0, 2, 3},    // Vertex 1: in faces 0, 2, 3 (opposite face 1)
        {0, 1, 3},    // Vertex 2: in faces 0, 1, 3 (opposite face 2)
        {0, 1, 2}     // Vertex 3: in faces 0, 1, 2 (opposite face 3)
    };
    
    public TetreeNeighborDetector(Tetree<?, ?> tetree) {
        this.tetree = Objects.requireNonNull(tetree, "Tetree cannot be null");
    }
    
    @Override
    public List<TetreeKey<?>> findFaceNeighbors(TetreeKey<?> element) {
        var neighbors = new ArrayList<TetreeKey<?>>();
        var tet = keyToTet(element);
        
        // A tetrahedron has 4 faces
        for (int face = 0; face < 4; face++) {
            var neighbor = findFaceNeighbor(tet, face);
            if (neighbor != null && !neighbor.equals(element)) {
                neighbors.add(neighbor);
            }
        }
        
        return neighbors;
    }
    
    @Override
    public List<TetreeKey<?>> findEdgeNeighbors(TetreeKey<?> element) {
        var neighbors = new HashSet<TetreeKey<?>>();
        var tet = keyToTet(element);
        
        // First add all face neighbors
        neighbors.addAll(findFaceNeighbors(element));
        
        // Find neighbors sharing edges
        for (int edge = 0; edge < TetreeConnectivity.EDGES_PER_TET; edge++) {
            var edgeNeighbors = findNeighborsSharingEdge(tet, edge);
            neighbors.addAll(edgeNeighbors);
        }
        
        neighbors.remove(element); // Remove self
        return new ArrayList<>(neighbors);
    }
    
    @Override
    public List<TetreeKey<?>> findVertexNeighbors(TetreeKey<?> element) {
        var neighbors = new HashSet<TetreeKey<?>>();
        var tet = keyToTet(element);
        
        // First add all edge neighbors (which includes face neighbors)
        neighbors.addAll(findEdgeNeighbors(element));
        
        // Find neighbors sharing vertices
        for (int vertex = 0; vertex < TetreeConnectivity.VERTICES_PER_TET; vertex++) {
            var vertexNeighbors = findNeighborsSharingVertex(tet, vertex);
            neighbors.addAll(vertexNeighbors);
        }
        
        neighbors.remove(element); // Remove self
        return new ArrayList<>(neighbors);
    }
    
    @Override
    public boolean isBoundaryElement(TetreeKey<?> element, Direction direction) {
        var tet = keyToTet(element);
        
        // Get the tetrahedron's bounding box
        var coords = tet.coordinates();
        
        // Find min and max coordinates across all vertices
        float minX = Float.MAX_VALUE, maxX = Float.NEGATIVE_INFINITY;
        float minY = Float.MAX_VALUE, maxY = Float.NEGATIVE_INFINITY;
        float minZ = Float.MAX_VALUE, maxZ = Float.NEGATIVE_INFINITY;
        
        for (var vertex : coords) {
            minX = Math.min(minX, vertex.x);
            maxX = Math.max(maxX, vertex.x);
            minY = Math.min(minY, vertex.y);
            maxY = Math.max(maxY, vertex.y);
            minZ = Math.min(minZ, vertex.z);
            maxZ = Math.max(maxZ, vertex.z);
        }
        
        // Maximum coordinate value (2^21 - 1)
        long maxCoord = (1L << Constants.getMaxRefinementLevel()) - 1;
        
        return switch (direction) {
            case POSITIVE_X -> Math.round(maxX) >= maxCoord;
            case NEGATIVE_X -> Math.round(minX) <= 0;
            case POSITIVE_Y -> Math.round(maxY) >= maxCoord;
            case NEGATIVE_Y -> Math.round(minY) <= 0;
            case POSITIVE_Z -> Math.round(maxZ) >= maxCoord;
            case NEGATIVE_Z -> Math.round(minZ) <= 0;
        };
    }
    
    @Override
    public Set<Direction> getBoundaryDirections(TetreeKey<?> element) {
        var directions = EnumSet.noneOf(Direction.class);
        for (var dir : Direction.values()) {
            if (isBoundaryElement(element, dir)) {
                directions.add(dir);
            }
        }
        return directions;
    }
    
    @Override
    public List<NeighborInfo<TetreeKey<?>>> findNeighborsWithOwners(TetreeKey<?> element, GhostType type) {
        // No partition/ownership resolver is wired into this detector.
        // Returning isLocal=true with rank=0 for every neighbor would silently
        // degrade the ghost layer in distributed configurations.
        // Fail loud until a real owner-resolver is injected via the constructor.
        throw new UnsupportedOperationException(
            "findNeighborsWithOwners requires a partition ownership resolver that has not been wired into TetreeNeighborDetector. "
            + "Either inject an owner-resolver through the constructor or use the local-only neighbor methods "
            + "(findFaceNeighbors/findEdgeNeighbors/findVertexNeighbors) for single-node use. "
            + "Remediation tracked in bead Luciferase-8neqb.");
    }
    
    /**
     * Find the face neighbor of a tetrahedron across a specific face.
     */
    private TetreeKey<?> findFaceNeighbor(Tet tet, int face) {
        if (tet.l == 0) {
            return null; // Root has no neighbors
        }

        // Delegate to the verified t8code face-neighbor algorithm (Tet.faceNeighbor, oracle-gated by
        // T8codeDtetFaceNeighborOracleTest / Luciferase-4bmd). The prior implementation passed a neighbor
        // TYPE (0-5, from getFaceNeighborType) into parentTet.child() as a Morton index, which silently
        // returned child[type] instead of the geometric face neighbor — corrupting every ghost face zone.
        // This mirrors the correct sibling impl in TetreeNeighborFinder.findFaceNeighbor.
        var neighbor = tet.faceNeighbor(face);
        if (neighbor == null) {
            return null; // Boundary of the positive octant
        }
        var neighborTet = neighbor.tet();
        if (!isWithinDomain(neighborTet)) {
            return null; // Outside domain bounds
        }
        return tetToKey(neighborTet);
    }

    /**
     * Domain-bounds check for a candidate neighbor: anchor in [0, rootLength). Mirrors
     * TetreeNeighborFinder.isWithinDomain.
     */
    private boolean isWithinDomain(Tet tet) {
        var maxCoord = Constants.lengthAtLevel((byte) 0);
        return tet.x() >= 0 && tet.x() < maxCoord && tet.y() >= 0 && tet.y() < maxCoord && tet.z() >= 0
        && tet.z() < maxCoord;
    }
    
    /**
     * Find all same-level neighbors (siblings AND cross-parent non-siblings) sharing a specific edge with
     * the given tetrahedron. The canonical-descent search in {@link #findNonSiblingNeighborsSharing} is
     * authoritative over the whole edge fan, so no separate sibling pass is needed — siblings touching the
     * edge are enumerated like any other fan member.
     */
    List<TetreeKey<?>> findNeighborsSharingEdge(Tet tet, int edge) {
        var neighbors = new ArrayList<TetreeKey<?>>();
        if (tet.l == 0) {
            return neighbors; // Root has no neighbors
        }
        findNonSiblingNeighborsSharing(tet, neighbors, edge, true);
        return neighbors;
    }

    /**
     * Find all same-level neighbors (siblings AND cross-parent non-siblings) sharing a specific vertex with
     * the given tetrahedron. See {@link #findNeighborsSharingEdge} — the descent covers the whole vertex star.
     */
    List<TetreeKey<?>> findNeighborsSharingVertex(Tet tet, int vertex) {
        var neighbors = new ArrayList<TetreeKey<?>>();
        if (tet.l == 0) {
            return neighbors; // Root has no neighbors
        }
        findNonSiblingNeighborsSharing(tet, neighbors, vertex, false);
        return neighbors;
    }

    /**
     * Find neighbors (siblings AND cross-parent non-siblings) that share a given edge or vertex with
     * {@code tet}, at the same refinement level.
     *
     * <p>Implementation (Luciferase-v9vm, completed by Luciferase-nasdz): a same-level tetrahedron is a
     * neighbor across the element iff its vertex set contains all of the element's grid points (both
     * endpoints for an edge, the single point for a vertex). {@link #sharersOfPoint} enumerates those tets
     * directly: every cube whose closed extent holds the point, all six Kuhn types in each. For an edge we
     * intersect the sharer sets of its two endpoints.
     *
     * <p>The enumeration is exact and independent of the level (at most 48 candidate tets per point). It is
     * deliberately NOT a {@link Tet#faceNeighbor(int)} flood: the Bey-SFC face neighbor is non-conforming (it
     * returns geometrically-adjacent tets of types that are not the tiling's type at that cell), so a face
     * flood wanders off the tiling and reports phantom neighbors.
     *
     * <p>Scope: the sharers are built with {@code minTetLevel == NO_TET_ANCESTOR}, and the self-exclusion
     * {@code sharers.remove(tet)} relies on {@code Tet.equals}, which does not include {@code minTetLevel}.
     * This is a pure-Tetree detector; a hybrid/pyramid caller is outside its contract.
     *
     * @param elementIndex edge index (0-5) when {@code isEdge}, else vertex index (0-3)
     */
    private void findNonSiblingNeighborsSharing(Tet tet, List<TetreeKey<?>> neighbors,
                                               int elementIndex, boolean isEdge) {
        if (tet.l == 0) {
            return; // Root has no neighbors
        }

        // Grid points of the shared element: 2 endpoints for an edge, 1 for a vertex.
        var coords = tet.coordinates();
        int[] vertexIndices = isEdge ? EDGE_VERTICES[elementIndex] : new int[] { elementIndex };

        // Sharers of the first point; for an edge, intersect with sharers of the second endpoint so only
        // tets carrying the whole edge survive.
        var sharers = sharersOfPoint(coords[vertexIndices[0]], tet.l);
        for (int i = 1; i < vertexIndices.length; i++) {
            sharers.retainAll(sharersOfPoint(coords[vertexIndices[i]], tet.l));
        }
        sharers.remove(tet); // exclude self

        for (var sharer : sharers) {
            neighbors.add(tetToKey(sharer));
        }
    }

    /**
     * All in-domain tets at {@code level} that carry {@code p} as one of their four vertices.
     *
     * <p>At one level the six Kuhn tets of every lattice cube tile space (types 0-5, all of them in every
     * cube). The star of a grid point therefore lives in the (at most eight) cubes whose closed extent holds
     * the point, and within each cube any of the six types may carry it. We enumerate those cubes and types
     * directly and keep the tets that have {@code p} as a vertex: at most 48 candidates, independent of the
     * level.
     *
     * <p>Luciferase-nasdz: this replaces a descent from the single level-0 root {@code Tet(0,0,0,0,0)}. That
     * root is one type-0 tet; its descendants at a level are one of the six tets per cube, so the descent saw
     * only a sixth of every vertex star (4 of 24 at an interior lattice point) and the edge and vertex
     * neighbour sets built from it were incomplete and asymmetric. Face neighbours come from
     * {@link Tet#faceNeighbor(int)} and were never affected.
     */
    private Set<Tet> sharersOfPoint(Point3i p, byte level) {
        var result = new HashSet<Tet>();
        int h = Constants.lengthAtLevel(level);
        int[] xs = cubeAnchorsHolding(p.x, h);
        int[] ys = cubeAnchorsHolding(p.y, h);
        int[] zs = cubeAnchorsHolding(p.z, h);
        for (int cx : xs) {
            for (int cy : ys) {
                for (int cz : zs) {
                    for (byte type = 0; type < TetreeConnectivity.TET_TYPES; type++) {
                        var t = new Tet(cx, cy, cz, level, type);
                        if (isWithinDomain(t) && hasVertex(t, p)) {
                            result.add(t);
                        }
                    }
                }
            }
        }
        return result;
    }

    /**
     * Anchors (multiples of {@code h}, non-negative) of the lattice cubes along one axis whose closed
     * interval {@code [a, a+h]} holds coordinate {@code c}: one cube strictly inside a cell, two when
     * {@code c} lies on a cell boundary. Cubes anchored outside {@code [0, rootLength)} are left out.
     */
    private static int[] cubeAnchorsHolding(int c, int h) {
        int lower = Math.floorDiv(c, h) * h;
        int rootLen = Constants.lengthAtLevel((byte) 0);
        boolean upperInDomain = lower < rootLen; // the cube at the far wall of the domain does not exist
        if (c == lower && lower >= h) {
            return upperInDomain ? new int[] { lower - h, lower } : new int[] { lower - h };
        }
        return upperInDomain ? new int[] { lower } : new int[0];
    }

    /** True iff {@code p} is one of {@code t}'s four vertices (exact integer match). */
    private boolean hasVertex(Tet t, Point3i p) {
        for (var c : t.coordinates()) {
            if (c.x == p.x && c.y == p.y && c.z == p.z) {
                return true;
            }
        }
        return false;
    }

    /**
     * Convert a TetreeKey to a Tet object via the canonical TM-index decoder.
     * Delegates to {@link TetreeKey#toTet()} (which walks all path bits from
     * root to the key's level). The prior local implementation only read the
     * current level's 3-bit cell and silently dropped every higher-level bit,
     * producing tets positioned as if they were direct children of the root.
     */
    public Tet keyToTet(TetreeKey<?> key) {
        return key.toTet();
    }
    
    /**
     * Convert a Tet object to a TetreeKey.
     */
    private TetreeKey<?> tetToKey(Tet tet) {
        return tet.tmIndex();
    }
    
}
