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
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;

import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Neighbor finding algorithms for tetrahedral trees. Implements t8code's face neighbor finding using connectivity
 * tables.
 *
 * @author hal.hildebrand
 */
public class TetreeNeighborFinder {

    /**
     * Check if two tetrahedra are face neighbors.
     *
     * @param tet1 First tetrahedron
     * @param tet2 Second tetrahedron
     * @return true if they share a face
     */
    public boolean areNeighbors(Tet tet1, Tet tet2) {
        // Check if tet2 is a neighbor of any face of tet1
        for (var face = 0; face < TetreeConnectivity.FACES_PER_TET; face++) {
            var neighbor = findFaceNeighbor(tet1, face);
            if (neighbor != null && neighbor.equals(tet2)) {
                return true;
            }
        }

        // Also check the reverse (in case of level differences)
        for (var face = 0; face < TetreeConnectivity.FACES_PER_TET; face++) {
            var neighbor = findFaceNeighbor(tet2, face);
            if (neighbor != null && neighbor.equals(tet1)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Find all face-adjacent neighbors of a tetrahedron.
     *
     * @param tet The tetrahedron to find neighbors of
     * @return List of neighboring tetrahedra (may be less than 4 at boundaries)
     */
    public List<Tet> findAllNeighbors(Tet tet) {
        var neighbors = new ArrayList<Tet>();

        // Check all 4 faces
        for (var face = 0; face < TetreeConnectivity.FACES_PER_TET; face++) {
            var neighbor = findFaceNeighbor(tet, face);
            if (neighbor != null) {
                neighbors.add(neighbor);
            }
        }

        return neighbors;
    }

    /**
     * Find all neighbors that share a specific edge with the given tetrahedron. Each tetrahedron has 6 edges
     * (connecting pairs of its 4 vertices, numbered by {@link TetreeConnectivity#EDGE_VERTICES}).
     *
     * <p>Contract (RDR-014; Luciferase-bhofo):
     * <ul>
     *   <li><b>Same level: complete.</b> Every level-L tet other than {@code tetIndex} that carries both endpoints
     *       of the edge, i.e. the whole edge fan ({@link TetLatticeStar#edgeStar}, the enumeration the
     *       {@code TetreeNeighborDetector} uses). Empty at level 0.</li>
     *   <li><b>Level L+1: complete.</b> The children of every same-level fan member that lie along the edge (at
     *       least two of their vertices on the edge segment). {@code tetIndex}'s own children are not reported: a
     *       container is not an adjacency neighbor (RDR-014 contract A).</li>
     *   <li><b>Level L-1: complete.</b> The exact inverse: every level-(L-1) tet other than the parent that has an
     *       edge containing the whole queried edge.</li>
     *   <li>Levels beyond +/-1 are not reported.</li>
     * </ul>
     * The list has no duplicates and never contains {@code tetIndex}. The coarser slice is empty at level 1 (the
     * only level-0 tet is the parent) and the finer slice is empty at the maximum refinement level.
     *
     * @param tetIndex  The SFC index of the tetrahedron
     * @param edgeIndex The edge index (0-5)
     * @return List of neighbor tetrahedron indices sharing the specified edge
     */
    public List<TetreeKey<?>> findEdgeNeighbors(TetreeKey<? extends TetreeKey<?>> tetIndex, int edgeIndex) {
        if (edgeIndex < 0 || edgeIndex > 5) {
            throw new IllegalArgumentException("Edge index must be between 0 and 5, got: " + edgeIndex);
        }

        var tet = Tet.tetrahedron(tetIndex);
        var edgeNeighbors = new ArrayList<TetreeKey<?>>();

        // Same level: the complete edge fan, shared with TetreeNeighborDetector (Luciferase-bhofo). The previous
        // code took only the face neighbors across the edge's two bounding faces, about one in four of the fan.
        var uniqueNeighbors = new HashSet<TetreeKey<?>>();
        var fan = TetLatticeStar.edgeStar(tet, edgeIndex);
        for (var sharer : fan) {
            uniqueNeighbors.add(sharer.tmIndex());
        }

        // Also need to check for neighbors at different levels that share the edge
        var level = tet.l();

        // Coarser level (L-1): every tet m other than the parent with an edge that contains the whole queried
        // segment [pa,pb]. The parent contains the segment too. Two tets of one conforming level intersect in a
        // common face (which may be a vertex, an edge or empty), so m and the parent meet in a face that holds
        // the segment, hence a sub-segment of positive length of m's edge, and tets that share a sub-segment of
        // positive length share the whole edge: the parent has that edge as well. So m is a member of the fan of
        // a parent edge that contains [pa,pb] (the fan excludes the parent itself), and those parent edges are
        // the only ones to look at. Reciprocal with the finer ring by construction: tet is a child of the
        // parent, which is in m's fan, and lies along m's edge.
        if (level > 0) {
            var parent = tet.parent();
            var verts = tet.coordinates();
            var pa = verts[TetreeConnectivity.EDGE_VERTICES[edgeIndex][0]];
            var pb = verts[TetreeConnectivity.EDGE_VERTICES[edgeIndex][1]];
            var parentVerts = parent.coordinates();
            for (var ep = 0; ep < TetreeConnectivity.EDGES_PER_TET; ep++) {
                var ma = parentVerts[TetreeConnectivity.EDGE_VERTICES[ep][0]];
                var mb = parentVerts[TetreeConnectivity.EDGE_VERTICES[ep][1]];
                if (!onSegment(pa, ma, mb) || !onSegment(pb, ma, mb)) {
                    continue; // the queried edge does not lie on this parent edge
                }
                for (var m : TetLatticeStar.edgeStar(parent, ep)) {
                    uniqueNeighbors.add(m.tmIndex());
                }
            }
        }

        // Check finer level
        if (level < Constants.getMaxRefinementLevel()) {
            var childEdgeNeighbors = findEdgeNeighborsAtLevel(tet, edgeIndex, fan, (byte) (level + 1));
            uniqueNeighbors.addAll(childEdgeNeighbors);
        }

        edgeNeighbors.addAll(uniqueNeighbors);
        return edgeNeighbors;
    }

    /**
     * Find the neighbor across a specific face of a tetrahedron.
     *
     * @param tet       The tetrahedron to find the neighbor of
     * @param faceIndex The face index (0-3)
     * @return The neighbor tetrahedron, or null if at boundary
     */
    public Tet findFaceNeighbor(Tet tet, int faceIndex) {
        if (faceIndex < 0 || faceIndex >= TetreeConnectivity.FACES_PER_TET) {
            throw new IllegalArgumentException("Face index must be 0-3: " + faceIndex);
        }

        // Use t8code's face neighbor algorithm
        var neighbor = tet.faceNeighbor(faceIndex);

        // Check if neighbor exists (null when at boundary of positive octant)
        if (neighbor == null) {
            return null; // At boundary
        }

        // Check if neighbor is within domain bounds
        if (isWithinDomain(neighbor.tet())) {
            return neighbor.tet();
        }

        return null; // At boundary
    }

    /**
     * Find neighbors at a different refinement level. This handles the case where neighbors may be coarser or finer.
     *
     * @param tet         The tetrahedron to find neighbors of
     * @param targetLevel The desired neighbor level
     * @return List of neighbors at the target level
     */
    public List<Tet> findNeighborsAtLevel(Tet tet, byte targetLevel) {
        if (targetLevel < 0 || targetLevel > Constants.getMaxRefinementLevel()) {
            throw new IllegalArgumentException("Invalid target level: " + targetLevel);
        }

        var neighbors = new ArrayList<Tet>();

        // For each face, find neighbor at appropriate level
        for (var face = 0; face < TetreeConnectivity.FACES_PER_TET; face++) {
            var immediateNeighbor = findFaceNeighbor(tet, face);
            if (immediateNeighbor == null) {
                continue; // Boundary face
            }

            // Adjust neighbor to target level
            if (immediateNeighbor.l() == targetLevel) {
                // Already at target level
                neighbors.add(immediateNeighbor);
            } else if (immediateNeighbor.l() < targetLevel) {
                // Neighbor is coarser, find descendants at target level
                var descendants = findDescendantsAtLevel(immediateNeighbor, targetLevel, face);
                neighbors.addAll(descendants);
            } else {
                // Neighbor is finer, find ancestor at target level
                var ancestor = findAncestorAtLevel(immediateNeighbor, targetLevel);
                if (ancestor != null && !neighbors.contains(ancestor)) {
                    neighbors.add(ancestor);
                }
            }
        }

        return neighbors;
    }

    /**
     * Find all neighbors within a certain distance (in terms of face crossings).
     *
     * @param tet      The starting tetrahedron
     * @param distance The maximum distance in face crossings
     * @return List of tetrahedra within the distance
     */
    public List<Tet> findNeighborsWithinDistance(Tet tet, int distance) {
        if (distance < 0) {
            throw new IllegalArgumentException("Distance must be non-negative: " + distance);
        }

        var result = new ArrayList<Tet>();
        var currentLayer = new ArrayList<Tet>();
        var nextLayer = new ArrayList<Tet>();

        // Start with the given tetrahedron
        currentLayer.add(tet);
        result.add(tet);

        // Expand layer by layer
        for (var d = 0; d < distance; d++) {
            for (var current : currentLayer) {
                var neighbors = findAllNeighbors(current);
                for (var neighbor : neighbors) {
                    if (!result.contains(neighbor)) {
                        nextLayer.add(neighbor);
                        result.add(neighbor);
                    }
                }
            }

            // Swap layers
            currentLayer = nextLayer;
            nextLayer = new ArrayList<>();
        }

        return result;
    }

    /**
     * Find the shared face between two neighboring tetrahedra.
     *
     * @param tet1 First tetrahedron
     * @param tet2 Second tetrahedron
     * @return The face index on tet1 that is shared with tet2, or -1 if not neighbors
     */
    public int findSharedFace(Tet tet1, Tet tet2) {
        for (var face = 0; face < TetreeConnectivity.FACES_PER_TET; face++) {
            var neighbor = findFaceNeighbor(tet1, face);
            if (neighbor != null && neighbor.equals(tet2)) {
                return face;
            }
        }
        return -1;
    }

    /**
     * Find all neighbors that share a specific vertex with the given tetrahedron. Each tetrahedron has 4 vertices,
     * numbered as in {@link Tet#coordinates()}.
     *
     * <p>Contract (RDR-014; Luciferase-bhofo): the complete star at the tet's own level and at levels L+1 and L-1,
     * and nothing at other levels (RDR-014 "vertex cross-level scope is +/-1"). Each slice is every tet of that
     * level that carries the vertex point, except {@code tetIndex} itself, its own descendants at L+1 and its
     * own ancestor at L-1 (a container is not an adjacency neighbor). The L-1 slice holds tets that carry the point as
     * one of their four vertices, not tets that touch it only at an edge midpoint. The same-level slice comes from
     * {@link TetLatticeStar#vertexStar}, shared with {@code TetreeNeighborDetector}; empty at level 0. The list
     * has no duplicates.
     *
     * @param tetIndex    The SFC index of the tetrahedron
     * @param vertexIndex The vertex index (0-3)
     * @return List of neighbor tetrahedron indices sharing the specified vertex
     */
    public List<TetreeKey<?>> findVertexNeighbors(TetreeKey<? extends TetreeKey<?>> tetIndex, int vertexIndex) {
        if (vertexIndex < 0 || vertexIndex > 3) {
            throw new IllegalArgumentException("Vertex index must be between 0 and 3, got: " + vertexIndex);
        }

        var tet = Tet.tetrahedron(tetIndex);
        var vertexNeighbors = new HashSet<TetreeKey<?>>();

        // Same level: the complete vertex star. The previous code took the face neighbors and the edge fans
        // through the vertex, which reached about one in sixteen of the star.
        for (var sharer : TetLatticeStar.vertexStar(tet, vertexIndex)) {
            vertexNeighbors.add(sharer.tmIndex());
        }

        // Check different levels for vertex neighbors
        var level = tet.l();

        // Check the coarser level. ±1 live reach only (RDR-014 F1), symmetric to the finer star so the
        // cross-level relation is reciprocal (AC3). Pass the ORIGINAL tet (not its ancestor) so the helper
        // resolves the shared vertex POINT from tet.coordinates()[vertexIndex]; re-deriving it from an
        // ancestor's same index would pick a different geometric vertex (the anchor/index correspondence is not
        // preserved up the parent chain).
        if (level > 0) {
            vertexNeighbors.addAll(findVertexNeighborsAtLevel(tet, vertexIndex, (byte) (level - 1)));
        }

        // Check finer levels
        if (level < Constants.getMaxRefinementLevel()) {
            var finerNeighbors = findVertexNeighborsAtFinerLevels(tet, vertexIndex, (byte) (level + 1));
            vertexNeighbors.addAll(finerNeighbors);
        }

        // Remove self
        vertexNeighbors.remove(tetIndex);

        return new ArrayList<>(vertexNeighbors);
    }

    // Find ancestor at a specific level
    private Tet findAncestorAtLevel(Tet descendant, byte targetLevel) {
        if (descendant.l() <= targetLevel) {
            return descendant;
        }

        var current = descendant;
        while (current.l() > targetLevel && current.l() > 0) {
            current = current.parent();
        }

        return current.l() == targetLevel ? current : null;
    }

    // Find descendants at a specific level touching a given face
    private List<Tet> findDescendantsAtLevel(Tet ancestor, byte targetLevel, int ancestorFace) {
        var descendants = new ArrayList<Tet>();

        if (ancestor.l() >= targetLevel) {
            return descendants; // No descendants at this level
        }

        // Get children that touch the ancestor face
        var childrenAtFace = TetreeConnectivity.getChildrenAtFace(ancestor.type(), ancestorFace);

        for (var childIndex : childrenAtFace) {
            try {
                var child = ancestor.child(childIndex);

                if (child.l() == targetLevel) {
                    descendants.add(child);
                } else if (child.l() < targetLevel) {
                    // Recursively find descendants
                    // Determine which face of the child corresponds to ancestor's face
                    var childFace = TetreeConnectivity.getChildFace(ancestor.type(), childIndex, ancestorFace);
                    if (childFace != -1) {
                        descendants.addAll(findDescendantsAtLevel(child, targetLevel, childFace));
                    }
                }
            } catch (IllegalStateException e) {
                // Max level reached
            }
        }

        return descendants;
    }

    /**
     * Finer (level L+1) EDGE ring: the children of every member of {@code tet}'s same-level edge fan
     * ({@code fan}, from {@link TetLatticeStar#edgeStar}) that lie along the edge, meaning at least two of their
     * vertices are on the edge segment. {@code tet}'s own children are not in it: {@code tet} is not a member of
     * its own fan, and a parent is not an adjacency neighbor of its child (RDR-014 contract A). Every level-(L+1)
     * tet along the edge that is not a child of {@code tet} is a child of a fan member: two tets of one conforming
     * level intersect in a common face (a vertex, an edge or empty), and tets that share a sub-segment of positive
     * length share the whole edge.
     */
    private List<TetreeKey<?>> findEdgeNeighborsAtLevel(Tet tet, int edgeIndex, Set<Tet> fan, byte finerLevel) {
        var neighbors = new ArrayList<TetreeKey<?>>();
        if (finerLevel != tet.l() + 1 || finerLevel > Constants.getMaxRefinementLevel()) {
            return neighbors;
        }
        var verts = tet.coordinates();
        var pa = verts[TetreeConnectivity.EDGE_VERTICES[edgeIndex][0]];
        var pb = verts[TetreeConnectivity.EDGE_VERTICES[edgeIndex][1]];
        for (var member : fan) {
            for (var c = 0; c < TetreeConnectivity.CHILDREN_PER_TET; c++) {
                Tet child;
                try {
                    child = member.child(c);
                } catch (IllegalArgumentException | IllegalStateException e) {
                    continue; // invalid / max-level child
                }
                if (child.l() == finerLevel && sharesEdgeSegment(child, pa, pb)) {
                    neighbors.add(child.tmIndex());
                }
            }
        }
        return neighbors;
    }

    /**
     * Cross-level (finer) VERTEX star under CONTRACT (A) ADJACENCY (RDR-014). Returns every level-{@code
     * startLevel} tet that carries {@code tet}'s vertex {@code vertexIndex}, EXCLUDING {@code tet}'s own nested
     * children (a parent is not an adjacency neighbor of its child). Enumerated geometrically — independent of
     * the BEY-indexed {@code CHILD_VERTEX_PARENT_VERTEX} table (which a naive Morton-index inversion would
     * mis-read, RDR-014 Phase 3 hazard) — so it matches the table-independent oracle
     * {@code CrossLevelNeighborOracle.finerVertexStarPlus1}. Vertex neighbors are a read-only, test-scope query
     * (RDR-014 F1).
     */
    private List<TetreeKey<?>> findVertexNeighborsAtFinerLevels(Tet tet, int vertexIndex, byte startLevel) {
        var neighbors = new ArrayList<TetreeKey<?>>();
        if (startLevel < 0 || startLevel > Constants.getMaxRefinementLevel()) {
            return neighbors;
        }
        // ±1 live reach only (RDR-014 F1; matches the oracle finerVertexStarPlus1). The public caller invokes
        // this with startLevel == level+1, so this enumerates exactly the level-(L+1) star. Full-depth descent
        // is intentionally NOT done: it is unbounded work (to maxRefinementLevel=21) for no tested benefit and
        // would make the finer/coarser depths asymmetric unless the coarser loop also ran full-depth.
        collectVertexStarAtLevel(tet, tet.coordinates()[vertexIndex], startLevel, neighbors);
        return neighbors;
    }

    /**
     * Cross-level (coarser) VERTEX star under CONTRACT (A) ADJACENCY (RDR-014). Returns every level-{@code
     * targetLevel} tet (coarser than {@code tet}) that carries {@code tet}'s vertex {@code vertexIndex},
     * EXCLUDING {@code tet}'s own ancestor at that level (the container, not an adjacency neighbor). Symmetric
     * to {@link #findVertexNeighborsAtFinerLevels}: whenever {@code tet} lists a finer neighbor {@code n},
     * {@code n} lists {@code tet} here, satisfying AC3 reciprocity.
     */
    private List<TetreeKey<?>> findVertexNeighborsAtLevel(Tet tet, int vertexIndex, byte targetLevel) {
        var neighbors = new ArrayList<TetreeKey<?>>();
        if (targetLevel < 0 || targetLevel >= tet.l()) {
            return neighbors;
        }
        collectVertexStarAtLevel(tet, tet.coordinates()[vertexIndex], targetLevel, neighbors);
        return neighbors;
    }

    /**
     * Enumerate all level-{@code targetLevel} tets carrying point {@code p}, excluding {@code self}'s own
     * relative at that level (its child when {@code targetLevel} is finer, its ancestor when coarser). A
     * level-{@code targetLevel} tet with anchor {@code a} spans {@code [a, a+h]} per axis, so to carry {@code p}
     * its anchor must lie in {@code [p-h, p]} — a 2×2×2 anchor box, all 6 types. Pure {@code Tet.coordinates()}
     * geometry; no connectivity-table dependence.
     */
    private void collectVertexStarAtLevel(Tet self, Point3i p, byte targetLevel, List<TetreeKey<?>> out) {
        int h = Constants.lengthAtLevel(targetLevel);
        for (var ax = anchorFloor(p.x - h, h); ax <= p.x; ax += h) {
            for (var ay = anchorFloor(p.y - h, h); ay <= p.y; ay += h) {
                for (var az = anchorFloor(p.z - h, h); az <= p.z; az += h) {
                    if (ax < 0 || ay < 0 || az < 0) {
                        continue;
                    }
                    for (byte type = 0; type < TetreeConnectivity.TET_TYPES; type++) {
                        Tet cand;
                        try {
                            cand = new Tet(ax, ay, az, targetLevel, type);
                            if (!cand.isValid()) {
                                continue;
                            }
                        } catch (RuntimeException e) {
                            continue;
                        }
                        if (!hasVertex(cand, p)) {
                            continue;
                        }
                        // Exclude self's own containment line (CONTRACT A: a container is not an adjacency
                        // neighbor of what it contains). Finer: skip cand if it is a descendant of self (self is
                        // its ancestor). Coarser: skip cand if it is self's ancestor. Both reduce to the same
                        // ancestor test on the deeper of the two, making finer/coarser exclusions symmetric so
                        // the cross-level relation is reciprocal (RDR-014 AC3).
                        if (targetLevel > self.l()) {
                            if (self.equals(findAncestorAtLevel(cand, self.l()))) {
                                continue; // finer: skip self's own descendant
                            }
                        } else {
                            if (cand.equals(findAncestorAtLevel(self, targetLevel))) {
                                continue; // coarser: skip self's own ancestor
                            }
                        }
                        out.add(cand.tmIndex());
                    }
                }
            }
        }
    }

    /** True iff at least two vertices of {@code cand} lie on the inclusive segment [pa, pb]. */
    private static boolean sharesEdgeSegment(Tet cand, Point3i pa, Point3i pb) {
        var onSeg = 0;
        for (var v : cand.coordinates()) {
            if (onSegment(v, pa, pb)) {
                onSeg++;
            }
        }
        return onSeg >= 2;
    }

    /** True iff {@code cand} has a vertex coincident with {@code p}. */
    private static boolean hasVertex(Tet cand, Point3i p) {
        for (var v : cand.coordinates()) {
            if (v.equals(p)) {
                return true;
            }
        }
        return false;
    }

    /** Exact integer test: {@code v} is collinear with [pa,pb] and lies within the inclusive segment. */
    private static boolean onSegment(Point3i v, Point3i pa, Point3i pb) {
        long dx = pb.x - pa.x, dy = pb.y - pa.y, dz = pb.z - pa.z;
        long wx = v.x - pa.x, wy = v.y - pa.y, wz = v.z - pa.z;
        long cx = dy * wz - dz * wy;
        long cy = dz * wx - dx * wz;
        long cz = dx * wy - dy * wx;
        if (cx != 0 || cy != 0 || cz != 0) {
            return false; // not collinear
        }
        long dot = wx * dx + wy * dy + wz * dz;
        long len2 = dx * dx + dy * dy + dz * dz;
        return dot >= 0 && dot <= len2;
    }

    /** Floor {@code v} to the nearest multiple of {@code h} toward -inf (v may be slightly negative). */
    private static int anchorFloor(int v, int h) {
        var a = (v / h) * h;
        return a > v ? a - h : a;
    }

    // Helper method to check if tetrahedron is within domain bounds
    private boolean isWithinDomain(Tet tet) {
        var maxCoord = Constants.lengthAtLevel((byte) 0);
        return tet.x() >= 0 && tet.x() < maxCoord && tet.y() >= 0 && tet.y() < maxCoord && tet.z() >= 0
        && tet.z() < maxCoord;
    }
}
