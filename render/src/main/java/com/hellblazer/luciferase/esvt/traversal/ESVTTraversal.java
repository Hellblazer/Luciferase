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
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.core.ESVTContour;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import java.util.List;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * Stack-based ray traversal for ESVT (Efficient Sparse Voxel Tetrahedra).
 *
 * <p>This implementation follows the ESVO traversal pattern adapted for
 * tetrahedral subdivision:
 * <ul>
 *   <li>Scale-indexed stack for efficient parent restoration</li>
 *   <li>Möller-Trumbore ray-tetrahedron intersection</li>
 *   <li>Entry-face-based child ordering for front-to-back traversal</li>
 *   <li>Support for 21 refinement levels</li>
 * </ul>
 *
 * <p><b>Coordinate Space:</b> [0,1] normalized, unit tetrahedra
 *
 * <p><b>Algorithm:</b>
 * <ol>
 *   <li>Test ray against the unit cube; node 0 is the cube root, whose six child slots are the type 0-5 root
 *       tetrahedra that tile the cube (an older single-root tree has one root tetrahedron, one sixth of the cube)</li>
 *   <li>If hit, identify entry face</li>
 *   <li>Get children at entry face in front-to-back order</li>
 *   <li>For each child that exists and ray intersects:</li>
 *   <li>If leaf → return hit</li>
 *   <li>Else push current state, descend into child</li>
 *   <li>On miss, pop and continue with siblings</li>
 * </ol>
 *
 * @author hal.hildebrand
 */
public final class ESVTTraversal {

    /** Maximum traversal depth (21 levels + root) */
    public static final int MAX_DEPTH = 22;

    /** Maximum iterations to prevent infinite loops */
    private static final int MAX_ITERATIONS = 10000;

    // Reusable intersection tester (thread-local pattern)
    private final MollerTrumboreIntersection intersector;
    private final MollerTrumboreIntersection.TetrahedronResult tetResult;
    private final MollerTrumboreIntersection.AABBResult aabbResult;
    private final ESVTStack stack;

    // Scratch space for vertex calculations
    private final Point3f[] scratchVerts = new Point3f[4];

    // Child vertices as computed by ESVTChildGeometry, before they are copied into scratchVerts
    private final float[] childScratch = new float[12];

    // Current tetrahedron vertices (tracked during traversal)
    private final float[] currentVerts = new float[12]; // 4 vertices * 3 coords

    // Scratch space for contour refinement
    private final Vector3f contourRayOrigin = new Vector3f();

    // Outputs of refineWithContour: the refined hit distance and, when the contour plane refined it, the
    // plane normal facing the ray (null when the hit stays at the tetrahedron entry)
    private float contourT;
    private Vector3f contourNormalHit;

    /**
     * The distance from the unit cube (along the ray, for a unit direction) beyond which a ray is moved to start near
     * the cube. With it the origin of the traversal is within 2 + the cube's diagonal (1.73) of every leaf's anchor,
     * under the 4 that {@code ESVTContourProducer.FLOAT_PLANE_ERROR} assumes, whatever the camera distance. The same
     * value is in the kernel and the shader.
     */
    static final float REORIGIN_DISTANCE = 2f;

    /** How far before the cube a moved ray starts, in distance along the ray. The same value is in the kernel and the shader. */
    static final float REORIGIN_MARGIN = 0.25f;

    /**
     * Whether a leaf's contour slab clips the ray (the default; the shader and the kernel always clip). With false the
     * reader behaves as before the clip of 2026-12-22: the hit moves to the slab's centre plane when the plane lies
     * inside the leaf, and no leaf is dropped. The switch exists to measure what the clip changes.
     */
    private boolean slabClip = true;

    // Receives the node and far-pointer reads when set (layout measurement); null in normal use
    private ESVTAccessTrace trace;

    // Receives every decision of later casts when set (explained raycast); null in normal use
    private ESVTTraversalSink sink;

    /**
     * Create a new traversal instance.
     * Each instance has its own scratch space for thread safety.
     */
    public ESVTTraversal() {
        this.intersector = MollerTrumboreIntersection.create();
        this.tetResult = new MollerTrumboreIntersection.TetrahedronResult();
        this.aabbResult = new MollerTrumboreIntersection.AABBResult();
        this.stack = new ESVTStack();
        for (int i = 0; i < 4; i++) {
            scratchVerts[i] = new Point3f();
        }
    }

    /**
     * Level of detail, off by default and in the kernel: the footprint of a pixel at distance d from the ray origin is
     * {@code pixelOrigin + d * pixelPerDistance}, and a node smaller than the footprint where the ray meets it is drawn
     * as a leaf (no contour, no clip) instead of being descended into. The shader's stop is the same
     * (FLAG_LOD_STOP in raycast_esvt.comp). Both zero, the default, is no stop.
     */
    private float pixelOrigin;
    private float pixelPerDistance;

    /** Turn the level-of-detail stop on with a pixel's footprint at the ray origin and its growth per unit distance; both 0 turns it off. */
    public void setPixelFootprint(float atOrigin, float perDistance) {
        if (atOrigin < 0 || perDistance < 0) {
            throw new IllegalArgumentException("a footprint is not negative");
        }
        this.pixelOrigin = atOrigin;
        this.pixelPerDistance = perDistance;
    }

    /** True when the stop is on and the tetrahedron's edge (its extent along x) is under a pixel's footprint at the distance. */
    private boolean smallerThanAPixel(Point3f[] verts, float distance) {
        if (pixelOrigin == 0f && pixelPerDistance == 0f) {
            return false;
        }
        float lo = Math.min(Math.min(verts[0].x, verts[1].x), Math.min(verts[2].x, verts[3].x));
        float hi = Math.max(Math.max(verts[0].x, verts[1].x), Math.max(verts[2].x, verts[3].x));
        return distance * pixelPerDistance + pixelOrigin >= hi - lo;
    }

    /** @see #slabClip */
    public void setSlabClip(boolean clip) {
        this.slabClip = clip;
    }

    /**
     * Report every node and far-pointer read of later casts to {@code trace}; null stops it.
     */
    public void setAccessTrace(ESVTAccessTrace trace) {
        this.trace = trace;
    }

    /**
     * Report every decision of later casts to {@code sink}; null stops it. The sink only observes: a cast returns the
     * same result with or without one.
     */
    public void setTraversalSink(ESVTTraversalSink sink) {
        this.sink = sink;
    }

    private static int level(int scale) {
        return MAX_DEPTH - 1 - scale;
    }

    /** A step about the ray or the tree as a whole, or about one node. Call only with a sink set. */
    private void emit(ESVTTraversalSink.Event event, int nodeIdx, ESVTNodeUnified node, int scale) {
        sink.step(new ESVTTraversalSink.Step(event, nodeIdx, level(scale), node == null ? 0 : node.getChildMask(),
                                             node == null ? 0 : node.getLeafMask(), -1, -1,
                                             node == null ? -1 : node.getTetType(), null, null,
                                             node == null ? null : cellMin(scale), node == null ? null : cellSize(scale)));
    }

    /**
     * The minimum corner of the cube the current node's tetrahedron spans. At the root level that is the unit cube,
     * whatever the root's type; below it {@link #currentVerts} holds the node's vertices.
     */
    private List<Float> cellMin(int scale) {
        if (level(scale) == 0) {
            return List.of(0f, 0f, 0f);
        }
        var low = new Float[3];
        for (int axis = 0; axis < 3; axis++) {
            low[axis] = Math.min(Math.min(currentVerts[axis], currentVerts[3 + axis]),
                                 Math.min(currentVerts[6 + axis], currentVerts[9 + axis]));
        }
        return List.of(low);
    }

    private float cellSize(int scale) {
        if (level(scale) == 0) {
            return 1f;
        }
        float high = Math.max(Math.max(currentVerts[0], currentVerts[3]), Math.max(currentVerts[6], currentVerts[9]));
        return high - cellMin(scale).getFirst();
    }

    /**
     * A step about one child slot of a node. Call only with a sink set. Reads no more than the traversal may: the child's
     * index is resolved only for a child that exists and whose far pointer is in the table, and is -1 otherwise.
     */
    private void emitChild(ESVTTraversalSink.Event event, int nodeIdx, ESVTNodeUnified node, int scale, int slot,
                           ESVTNodeUnified[] nodes, int[] farPointers, Float tEntry, Float tExit) {
        int childNodeIdx = -1;
        if (node.hasChild(slot)
            && (!node.isFar() || (farPointers != null && node.getChildPtr() < farPointers.length))) {
            childNodeIdx = node.getChildIndex(slot, nodeIdx, farPointers);
        }
        int childType = childNodeIdx >= 0 && childNodeIdx < nodes.length ? nodes[childNodeIdx].getTetType() : -1;
        sink.step(new ESVTTraversalSink.Step(event, nodeIdx, level(scale), node.getChildMask(), node.getLeafMask(), slot,
                                             childNodeIdx, childType, tEntry, tExit, cellMin(scale), cellSize(scale)));
    }

    private ESVTNodeUnified read(ESVTNodeUnified[] nodes, int index) {
        if (trace != null) {
            trace.nodeRead(index);
        }
        return nodes[index];
    }

    private int childIndex(ESVTNodeUnified node, int slot, int nodeIdx, int[] farPointers) {
        if (trace != null && node.isFar()) {
            trace.farPointerRead(node.getChildPtr());
        }
        return node.getChildIndex(slot, nodeIdx, farPointers);
    }

    /**
     * Cast a ray through the ESVT structure.
     *
     * @param ray The ray to cast (origin, direction)
     * @param nodes Array of ESVT nodes
     * @param rootIdx Index of root node (usually 0)
     * @return Traversal result with hit information
     */
    public ESVTResult castRay(ESVTRay ray, ESVTNodeUnified[] nodes, int rootIdx) {
        return castRay(ray, nodes, null, null, rootIdx);
    }

    /**
     * Cast a ray through the ESVT structure with contour refinement.
     *
     * @param ray The ray to cast (origin, direction)
     * @param nodes Array of ESVT nodes
     * @param contours Array of contour data (may be null for no refinement)
     * @param rootIdx Index of root node (usually 0)
     * @return Traversal result with hit information
     */
    public ESVTResult castRay(ESVTRay ray, ESVTNodeUnified[] nodes, int[] contours, int rootIdx) {
        return castRay(ray, nodes, contours, null, rootIdx);
    }

    /**
     * Cast a ray through the ESVT structure with contour refinement and far pointer support.
     *
     * @param ray The ray to cast (origin, direction)
     * @param nodes Array of ESVT nodes
     * @param contours Array of contour data (may be null for no refinement)
     * @param farPointers Array of far pointers for large trees (may be null)
     * @param rootIdx Index of root node (usually 0)
     * @return Traversal result with hit information
     */
    public ESVTResult castRay(ESVTRay ray, ESVTNodeUnified[] nodes, int[] contours, int[] farPointers, int rootIdx) {
        var result = new ESVTResult();
        // the direction as given: the clamp of a zero component below tilts the ray by up to 2^-21, which a far camera
        // would turn into a lateral shift of that much times its distance (4.8e-4 at 1000); the move to the cube moves
        // along the direction as given and the tilt is about the point it moves to
        var givenDir = ray.getDirection();
        ray.prepareForTraversal();
        stack.reset();

        if (nodes == null || nodes.length == 0 || rootIdx < 0 || rootIdx >= nodes.length) {
            if (sink != null) {
                emit(ESVTTraversalSink.Event.TREE_EMPTY, -1, null, MAX_DEPTH - 1);
            }
            return result;
        }

        var rayOrigin = ray.getOrigin();
        var rayDir = ray.getDirection();

        // Get root node and type
        var rootNode = read(nodes, rootIdx);
        if (!rootNode.isValid()) {
            if (sink != null) {
                emit(ESVTTraversalSink.Event.ROOT_INVALID, rootIdx, rootNode, MAX_DEPTH - 1);
            }
            return result;
        }
        byte rootType = rootNode.getTetType();

        // Root geometry. A cube root (type 6) has six child slots, one per tetrahedron type, and the children's
        // vertices come from ESVTChildGeometry.cubeRootChildVertices; its own vertices are never read. An older
        // single-root tree starts from the standard simplex of its root type, and only Bey descendants of that
        // simplex (one sixth of the cube) are ever drawn.
        if (rootType == ESVTChildGeometry.CUBE_ROOT) {
            java.util.Arrays.fill(currentVerts, 0.0f);
        } else {
            ESVTChildGeometry.rootVertices(rootType, currentVerts);
        }

        // =========================================================================
        // ROOT INTERSECTION: the unit cube [0,1]^3
        // =========================================================================
        // The test admits any ray that crosses the unit cube. A cube root covers all of it with its six
        // children; a single-root tree draws only the part inside its root simplex.
        if (!intersector.intersectUnitCube(rayOrigin, rayDir, aabbResult)) {
            if (sink != null) {
                emit(ESVTTraversalSink.Event.RAY_MISSED_CUBE, rootIdx, rootNode, MAX_DEPTH - 1);
            }
            return result;
        }

        // Re-origin: a camera far from the cube makes every position and distance in the tree as big as the camera
        // distance, and a float carries that many digits less (6e-6 of absolute error at 100, 6e-5 at 1000), which
        // is more than a deep leaf, a barycentric tolerance or a thin slab. So once the ray's entry into the cube is
        // more than REORIGIN_DISTANCE away, the ray starts REORIGIN_MARGIN before the entry, at a point computed with
        // one rounding (fma: origin + tShift * dir, tShift a float), and the traversal works in distances from there;
        // tShift is added back to the distance reported. The kernel and the shader do the same.
        float tShift = 0f;
        float dirLength = (float) Math.sqrt(givenDir.x * givenDir.x + givenDir.y * givenDir.y + givenDir.z * givenDir.z);
        if (aabbResult.tEntry * dirLength > REORIGIN_DISTANCE) {
            tShift = aabbResult.tEntry - REORIGIN_MARGIN / dirLength;
            rayOrigin = new Point3f(Math.fma(tShift, givenDir.x, rayOrigin.x), Math.fma(tShift, givenDir.y, rayOrigin.y),
                                    Math.fma(tShift, givenDir.z, rayOrigin.z));
            // the cube's entry and exit again, from the new origin: the first pair carries the float error of the
            // camera distance (6e-5 at 1000)
            if (sink != null) {
                sink.step(new ESVTTraversalSink.Step(ESVTTraversalSink.Event.RAY_REORIGINED, rootIdx, 0,
                                                     rootNode.getChildMask(), rootNode.getLeafMask(), -1, -1, rootType,
                                                     tShift, null, List.of(0f, 0f, 0f), 1f));
            }
            if (!intersector.intersectUnitCube(rayOrigin, rayDir, aabbResult)) {
                if (sink != null) {
                    emit(ESVTTraversalSink.Event.RAY_MISSED_CUBE, rootIdx, rootNode, MAX_DEPTH - 1);
                }
                return result;
            }
        }

        // Ray hits cube - start traversal
        int parentIdx = rootIdx;
        byte parentType = rootType;
        // entryFace is kept for child-descent context but no longer drives child selection:
        // the all-8 scan below iterates all Morton children regardless of entry face.
        int entryFace = 0;
        float tMax = aabbResult.tExit;
        int scale = MAX_DEPTH - 1;
        int iterations = 0;

        // Global best hit — preserved across the entire DFS including pop/resume.
        // Only updated when a leaf's refined t is strictly less than bestT.
        // Returned after stack exhaustion (mirrors .cl bestT semantics).
        var bestResult = new ESVTResult();
        float bestT = Float.MAX_VALUE;

        // front-to-back: sorted position (index into sorted order per level)
        int sortedPos = 0;

        // Scratch arrays for front-to-back child collection and insertion sort (max 8 children).
        // Sorted in tandem: after the sort, slot i holds the i-th nearest child's (tEntry, childIdx).
        final float[] candidateTEntry = new float[8];
        final int[] candidateIdx = new int[8];

        while (scale < MAX_DEPTH && iterations < MAX_ITERATIONS) {
            iterations++;

            // -----------------------------------------------------------------------
            // Front-to-back: collect intersecting children, insertion-sort by tEntry,
            // visit in sorted order, prune when next tEntry >= bestT.
            //
            // On first entry to this node: sortedPos == 0, collect all candidates.
            // On resume (after pop): sortedPos > 0, re-derive the next child in order.
            // -----------------------------------------------------------------------
            var currentNode = read(nodes, parentIdx);
            if (!currentNode.isValid()) {
                // Invalid node — pop
                if (sink != null) {
                    emit(ESVTTraversalSink.Event.NODE_SKIPPED_NO_CHILDREN, parentIdx, currentNode, scale);
                }
                if (scale >= MAX_DEPTH - 1) break;
                scale++;
                if (!stack.hasEntry(scale)) break;
                parentIdx = stack.readNode(scale);
                parentType = stack.readType(scale);
                entryFace = stack.readEntryFace(scale);
                tMax = stack.readTmax(scale);
                sortedPos = stack.readSiblingPos(scale);
                float[] restoredVerts = stack.readVerts(scale);
                if (restoredVerts != null) {
                    System.arraycopy(restoredVerts, 0, currentVerts, 0, 12);
                }
                continue;
            }

            boolean descended = false;
            if (sink != null) {
                emit(sortedPos == 0 ? ESVTTraversalSink.Event.NODE_ENTERED : ESVTTraversalSink.Event.NODE_RESUMED,
                     parentIdx, currentNode, scale);
            }

            // Determine the packed sorted order for this level.
            // If sortedPos == 0 we are entering this node fresh: collect + sort.
            // If sortedPos > 0 we are resuming: use the stored packed order.
            int packedOrder;
            int childCount;

            if (sortedPos == 0) {
                // ----- COLLECT: scan all 8 Morton children, compute intersections -----
                int nCandidates = 0;
                for (int childIdx = 0; childIdx < 8; childIdx++) {
                    if (!currentNode.hasChild(childIdx)) {
                        if (sink != null) {
                            emitChild(ESVTTraversalSink.Event.CHILD_SKIPPED_EMPTY, parentIdx, currentNode, scale,
                                      childIdx, nodes, farPointers, null, null);
                        }
                        continue;
                    }
                    // getChildVerticesFromParent: Morton→Bey internally (INDEX_TO_BEY_NUMBER)
                    getChildVerticesFromParent(currentVerts, childIdx, parentType, scratchVerts);
                    if (!intersector.intersectTetrahedron(rayOrigin, rayDir,
                            scratchVerts[0], scratchVerts[1], scratchVerts[2], scratchVerts[3],
                            tetResult)) {
                        if (sink != null) {
                            emitChild(ESVTTraversalSink.Event.CHILD_SKIPPED_TETRAHEDRON_MISS, parentIdx, currentNode,
                                      scale, childIdx, nodes, farPointers, null, null);
                        }
                        continue;
                    }
                    candidateTEntry[nCandidates] = tetResult.tEntry;
                    candidateIdx[nCandidates] = childIdx;
                    nCandidates++;
                }

                // ----- INSERTION SORT ascending by tEntry, tiebreak childIdx ascending -----
                // Direct tandem sort of the two parallel arrays; max 8 elements.
                // P3 mirrors this exact shape in .cl/.comp: same loop, same comparator.
                for (int i = 1; i < nCandidates; i++) {
                    float ti = candidateTEntry[i];
                    int ci = candidateIdx[i];
                    int j = i - 1;
                    while (j >= 0 && (candidateTEntry[j] > ti
                                      || (candidateTEntry[j] == ti && candidateIdx[j] > ci))) {
                        candidateTEntry[j + 1] = candidateTEntry[j];
                        candidateIdx[j + 1] = candidateIdx[j];
                        j--;
                    }
                    candidateTEntry[j + 1] = ti;
                    candidateIdx[j + 1] = ci;
                }

                childCount = nCandidates;
                // Pack the sorted childIdx order into the sorted-order word
                packedOrder = ESVTStack.packSortedOrder(childCount, candidateIdx);

                // ----- VISIT in sorted order, PRUNE when tEntry >= bestT -----
                boolean descendedInner = false;
                for (int si = 0; si < childCount; si++) {
                    int childIdx = candidateIdx[si];
                    float childTEntry = candidateTEntry[si];

                    // front-to-back: prune — next ordered child's tEntry >= bestT → BREAK
                    // (sorted ⇒ all remaining also >= bestT, cannot improve result)
                    if (childTEntry >= bestT) {
                        if (sink != null) {
                            for (int rest = si; rest < childCount; rest++) {
                                emitChild(ESVTTraversalSink.Event.CHILD_SKIPPED_PRUNED, parentIdx, currentNode, scale,
                                          candidateIdx[rest], nodes, farPointers, candidateTEntry[rest] + tShift, null);
                            }
                        }
                        break; // prune: next tEntry >= bestT, break
                    }

                    // Re-derive vertices and full intersection result for this child
                    getChildVerticesFromParent(currentVerts, childIdx, parentType, scratchVerts);
                    if (!intersector.intersectTetrahedron(rayOrigin, rayDir,
                            scratchVerts[0], scratchVerts[1], scratchVerts[2], scratchVerts[3],
                            tetResult)) {
                        // No longer intersects (shouldn't happen since we collected above, but be safe)
                        continue;
                    }
                    int childEntryFace = tetResult.entryFace;

                    if (currentNode.isChildLeaf(childIdx) || smallerThanAPixel(scratchVerts, childTEntry + tShift)) {
                        int childNodeIdx = childIndex(currentNode, childIdx, parentIdx, farPointers);
                        var childNode = (childNodeIdx >= 0 && childNodeIdx < nodes.length)
                            ? read(nodes, childNodeIdx) : null;

                        float refinedT = childTEntry;
                        Vector3f refinedNormal = null;

                        // only a leaf carries a contour: a node the stop draws is the whole tetrahedron, whatever its descriptor holds
                        if (currentNode.isChildLeaf(childIdx) && contours != null && childNode != null && childNode.hasContour()) {
                            if (!refineWithContour(childNode, contours, childEntryFace, childTEntry,
                                                   tetResult.tExit, rayOrigin, rayDir)) {
                                if (sink != null) {
                                    emitChild(ESVTTraversalSink.Event.CHILD_SKIPPED_CONTOUR_MISS, parentIdx,
                                              currentNode, scale, childIdx, nodes, farPointers, childTEntry + tShift,
                                              tetResult.tExit + tShift);
                                }
                                continue; // the slab misses the ray inside this leaf
                            }
                            refinedT = contourT;
                            refinedNormal = contourNormalHit;
                        }

                        // Global min-t: only update bestResult if this hit is closer.
                        if (sink != null) {
                            emitChild(refinedT < bestT ? ESVTTraversalSink.Event.CHILD_HIT
                                                       : ESVTTraversalSink.Event.CHILD_SKIPPED_NOT_CLOSER,
                                      parentIdx, currentNode, scale, childIdx, nodes, farPointers, refinedT + tShift,
                                      tetResult.tExit + tShift);
                        }
                        if (refinedT < bestT) {
                            bestT = refinedT;
                            byte childType = childNode != null ? childNode.getTetType() : 0;
                            bestResult.setHit(refinedT,
                                rayOrigin.x + refinedT * rayDir.x,
                                rayOrigin.y + refinedT * rayDir.y,
                                rayOrigin.z + refinedT * rayDir.z,
                                parentIdx, childIdx, childType,
                                (byte) childEntryFace, scale);
                            bestResult.exitFace = (byte) tetResult.exitFace;
                            // null without a contour: a nearer leaf must not keep a farther leaf's normal
                            bestResult.normal = refinedNormal;
                        }
                        // Continue to check other children at same level (may find closer hit)
                        continue;
                    }

                    // Non-leaf: fail loud on OOB before any state mutation
                    int childNodeIdx = childIndex(currentNode, childIdx, parentIdx, farPointers);
                    if (childNodeIdx < 0 || childNodeIdx >= nodes.length) {
                        throw new IllegalStateException(
                            "child pointer out of bounds: " + childNodeIdx
                            + " (node " + parentIdx + ", child " + childIdx
                            + ", nodes.length " + nodes.length + ")");
                    }

                    if (sink != null) {
                        emitChild(ESVTTraversalSink.Event.CHILD_ENTERED, parentIdx, currentNode, scale, childIdx, nodes,
                                  farPointers, childTEntry + tShift, tetResult.tExit + tShift);
                    }

                    // Push current state; store packed sorted order + next resume position
                    stack.write(scale, parentIdx, tMax, parentType, (byte) entryFace);
                    // Resume position = si+1 (next slot in sorted order after this non-leaf descent)
                    stack.writeSiblingPos(scale, (byte) (si + 1));
                    stack.writeSortedOrder(scale, packedOrder);
                    stack.writeVerts(scale,
                        currentVerts[0], currentVerts[1], currentVerts[2],
                        currentVerts[3], currentVerts[4], currentVerts[5],
                        currentVerts[6], currentVerts[7], currentVerts[8],
                        currentVerts[9], currentVerts[10], currentVerts[11]);

                    // Descend
                    currentVerts[0] = scratchVerts[0].x; currentVerts[1] = scratchVerts[0].y; currentVerts[2] = scratchVerts[0].z;
                    currentVerts[3] = scratchVerts[1].x; currentVerts[4] = scratchVerts[1].y; currentVerts[5] = scratchVerts[1].z;
                    currentVerts[6] = scratchVerts[2].x; currentVerts[7] = scratchVerts[2].y; currentVerts[8] = scratchVerts[2].z;
                    currentVerts[9] = scratchVerts[3].x; currentVerts[10] = scratchVerts[3].y; currentVerts[11] = scratchVerts[3].z;

                    parentIdx = childNodeIdx;
                    parentType = read(nodes, childNodeIdx).getTetType();
                    entryFace = childEntryFace >= 0 ? childEntryFace : 0;
                    tMax = tetResult.tExit;
                    scale--;
                    sortedPos = 0;
                    descendedInner = true;
                    descended = true;
                    break;
                }
                descended = descendedInner;

            } else {
                // ----- RESUME: we popped back to this node; continue sorted-order visit -----
                // Restore the packed sorted order (already read above during pop restore or passed through)
                packedOrder = stack.readSortedOrder(scale);
                childCount = ESVTStack.sortedCount(packedOrder);

                boolean descendedResume = false;
                for (int si = sortedPos; si < childCount; si++) {
                    int childIdx = ESVTStack.sortedChildAt(packedOrder, si);

                    // Re-derive vertices + re-intersect (per design: resume re-intersects, no stored tEntry)
                    getChildVerticesFromParent(currentVerts, childIdx, parentType, scratchVerts);
                    if (!intersector.intersectTetrahedron(rayOrigin, rayDir,
                            scratchVerts[0], scratchVerts[1], scratchVerts[2], scratchVerts[3],
                            tetResult)) {
                        continue;
                    }
                    float childTEntry = tetResult.tEntry;
                    int childEntryFace = tetResult.entryFace;

                    // front-to-back: prune — next ordered child's tEntry >= bestT → BREAK
                    if (childTEntry >= bestT) {
                        if (sink != null) {
                            // the later children of the order are not intersected again, so have no entry distance here
                            for (int rest = si; rest < childCount; rest++) {
                                emitChild(ESVTTraversalSink.Event.CHILD_SKIPPED_PRUNED, parentIdx, currentNode, scale,
                                          ESVTStack.sortedChildAt(packedOrder, rest), nodes, farPointers,
                                          rest == si ? childTEntry + tShift : null, null);
                            }
                        }
                        break; // prune: next tEntry >= bestT, break
                    }

                    if (currentNode.isChildLeaf(childIdx) || smallerThanAPixel(scratchVerts, childTEntry + tShift)) {
                        int childNodeIdx = childIndex(currentNode, childIdx, parentIdx, farPointers);
                        var childNode = (childNodeIdx >= 0 && childNodeIdx < nodes.length)
                            ? read(nodes, childNodeIdx) : null;

                        float refinedT = childTEntry;
                        Vector3f refinedNormal = null;

                        // only a leaf carries a contour: a node the stop draws is the whole tetrahedron, whatever its descriptor holds
                        if (currentNode.isChildLeaf(childIdx) && contours != null && childNode != null && childNode.hasContour()) {
                            if (!refineWithContour(childNode, contours, childEntryFace, childTEntry,
                                                   tetResult.tExit, rayOrigin, rayDir)) {
                                if (sink != null) {
                                    emitChild(ESVTTraversalSink.Event.CHILD_SKIPPED_CONTOUR_MISS, parentIdx,
                                              currentNode, scale, childIdx, nodes, farPointers, childTEntry + tShift,
                                              tetResult.tExit + tShift);
                                }
                                continue; // the slab misses the ray inside this leaf
                            }
                            refinedT = contourT;
                            refinedNormal = contourNormalHit;
                        }

                        if (sink != null) {
                            emitChild(refinedT < bestT ? ESVTTraversalSink.Event.CHILD_HIT
                                                       : ESVTTraversalSink.Event.CHILD_SKIPPED_NOT_CLOSER,
                                      parentIdx, currentNode, scale, childIdx, nodes, farPointers, refinedT + tShift,
                                      tetResult.tExit + tShift);
                        }
                        if (refinedT < bestT) {
                            bestT = refinedT;
                            byte childType = childNode != null ? childNode.getTetType() : 0;
                            bestResult.setHit(refinedT,
                                rayOrigin.x + refinedT * rayDir.x,
                                rayOrigin.y + refinedT * rayDir.y,
                                rayOrigin.z + refinedT * rayDir.z,
                                parentIdx, childIdx, childType,
                                (byte) childEntryFace, scale);
                            bestResult.exitFace = (byte) tetResult.exitFace;
                            // null without a contour: a nearer leaf must not keep a farther leaf's normal
                            bestResult.normal = refinedNormal;
                        }
                        continue;
                    }

                    // Non-leaf: fail loud on OOB before any state mutation
                    int childNodeIdx = childIndex(currentNode, childIdx, parentIdx, farPointers);
                    if (childNodeIdx < 0 || childNodeIdx >= nodes.length) {
                        throw new IllegalStateException(
                            "child pointer out of bounds: " + childNodeIdx
                            + " (node " + parentIdx + ", child " + childIdx
                            + ", nodes.length " + nodes.length + ")");
                    }

                    if (sink != null) {
                        emitChild(ESVTTraversalSink.Event.CHILD_ENTERED, parentIdx, currentNode, scale, childIdx, nodes,
                                  farPointers, childTEntry + tShift, tetResult.tExit + tShift);
                    }

                    // Push: store resume at si+1
                    stack.write(scale, parentIdx, tMax, parentType, (byte) entryFace);
                    stack.writeSiblingPos(scale, (byte) (si + 1));
                    stack.writeSortedOrder(scale, packedOrder);
                    stack.writeVerts(scale,
                        currentVerts[0], currentVerts[1], currentVerts[2],
                        currentVerts[3], currentVerts[4], currentVerts[5],
                        currentVerts[6], currentVerts[7], currentVerts[8],
                        currentVerts[9], currentVerts[10], currentVerts[11]);

                    currentVerts[0] = scratchVerts[0].x; currentVerts[1] = scratchVerts[0].y; currentVerts[2] = scratchVerts[0].z;
                    currentVerts[3] = scratchVerts[1].x; currentVerts[4] = scratchVerts[1].y; currentVerts[5] = scratchVerts[1].z;
                    currentVerts[6] = scratchVerts[2].x; currentVerts[7] = scratchVerts[2].y; currentVerts[8] = scratchVerts[2].z;
                    currentVerts[9] = scratchVerts[3].x; currentVerts[10] = scratchVerts[3].y; currentVerts[11] = scratchVerts[3].z;

                    parentIdx = childNodeIdx;
                    parentType = read(nodes, childNodeIdx).getTetType();
                    entryFace = childEntryFace >= 0 ? childEntryFace : 0;
                    tMax = tetResult.tExit;
                    scale--;
                    sortedPos = 0;
                    descendedResume = true;
                    descended = true;
                    break;
                }
                descended = descendedResume;
            }

            if (!descended) {
                // No more children to visit — pop to parent
                if (scale >= MAX_DEPTH - 1) {
                    break;
                }

                scale++;
                if (!stack.hasEntry(scale)) {
                    break;
                }

                parentIdx = stack.readNode(scale);
                parentType = stack.readType(scale);
                entryFace = stack.readEntryFace(scale);
                tMax = stack.readTmax(scale);

                // Restore parent vertices from stack
                float[] restoredVerts = stack.readVerts(scale);
                if (restoredVerts != null) {
                    System.arraycopy(restoredVerts, 0, currentVerts, 0, 12);
                }

                // Resume at the stored sorted position for this level
                sortedPos = stack.readSiblingPos(scale);
            }
        }

        // Return global best hit after stack exhaustion (bestT preserved across all pop/resume)
        bestResult.iterations = iterations;
        if (sink != null && iterations >= MAX_ITERATIONS) {
            emit(ESVTTraversalSink.Event.ITERATION_LIMIT, -1, null, scale);
        }
        if (bestResult.hit) {
            bestResult.t += tShift;
        }
        return bestResult;
    }

    /**
     * Clip a leaf hit to the contour slab of {@code childNode}. Must be called while {@link #scratchVerts}
     * holds the leaf tetrahedron's vertices.
     *
     * <p><b>Contour frame (Luciferase-r8jrw):</b> a contour plane is {@code n . u = pos}, where {@code u} is the
     * point measured from the tetrahedron's anchor vertex (vertex 0, the minimum corner of its cube) in units of
     * the tetrahedron's size. The ray origin is therefore taken as
     * {@code origin - anchor} and the plane position scales with the tetrahedron's size. The raycast_esvt.comp shader and the
     * esvt_ray_traversal.cl kernel do the same.
     *
     * <p><b>Clip (owner decision 2026-12-22).</b> The slab is {@code pos +- thick / 2}. The builder makes it hold the
     * surface inside the leaf, so the ray's part inside the leaf is cut to the part inside the slab: the interval
     * {@code [tEntry, tExit]} becomes its intersection with the slab's, and a leaf whose interval is empty is not hit
     * (the traversal goes on to the next one). A ray parallel to the slab (its direction has no component along the
     * normal, to 1e-10) is inside the slab or outside it for its whole length, by its origin. The hit is at the slab's
     * centre plane, held to the clipped interval. A leaf the contour does not name a slot for (the ray entered
     * through no face, as when it starts inside the leaf) is not clipped. Only a node stamped with
     * {@link ESVTNodeUnified#hasContourClip()} is clipped: the contours of an earlier builder (no stamp) only refine
     * the hit, as the readers did before the clip, and never drop a leaf.
     *
     * <p>The contour is chosen by the face the ray enters through; the builder writes the same value in all four
     * slots.
     *
     * <p>Sets {@link #contourT} and {@link #contourNormalHit}.
     *
     * @return false when the slab misses the ray's part inside the leaf: no hit in this leaf
     */
    private boolean refineWithContour(ESVTNodeUnified childNode, int[] contours, int entryFace,
                                      float tEntry, float tExit, Point3f rayOrigin, Vector3f rayDir) {
        contourT = tEntry;
        contourNormalHit = null;

        int contourMask = childNode.getContourMask();
        if (entryFace < 0 || (contourMask & (1 << entryFace)) == 0) {
            return true;
        }
        int contourIdx = childNode.getContourPtr() + Integer.bitCount(contourMask & ((1 << entryFace) - 1));
        if (contourIdx < 0 || contourIdx >= contours.length) {
            return true;
        }
        int contour = contours[contourIdx];
        if (contour == 0) {
            return true; // 0 is no contour (the producer never writes it)
        }

        // Anchor = componentwise minimum of the four vertices; size = the cube edge (every tetrahedron spans it)
        float ax = Math.min(Math.min(scratchVerts[0].x, scratchVerts[1].x), Math.min(scratchVerts[2].x, scratchVerts[3].x));
        float ay = Math.min(Math.min(scratchVerts[0].y, scratchVerts[1].y), Math.min(scratchVerts[2].y, scratchVerts[3].y));
        float az = Math.min(Math.min(scratchVerts[0].z, scratchVerts[1].z), Math.min(scratchVerts[2].z, scratchVerts[3].z));
        float bx = Math.max(Math.max(scratchVerts[0].x, scratchVerts[1].x), Math.max(scratchVerts[2].x, scratchVerts[3].x));
        float tetScale = bx - ax;

        contourRayOrigin.set(rayOrigin.x - ax, rayOrigin.y - ay, rayOrigin.z - az);

        var decoded = ESVTContour.decodeNormal(contour);
        var posThick = ESVTContour.decodePosThick(contour);
        float contourPos = posThick[0] * tetScale;
        float halfThick = posThick[1] * tetScale * 0.5f;
        float denom = decoded.x * rayDir.x + decoded.y * rayDir.y + decoded.z * rayDir.z;
        float originDot = decoded.x * contourRayOrigin.x + decoded.y * contourRayOrigin.y
                          + decoded.z * contourRayOrigin.z;
        // Only a stamped node has a slab that holds the surface; the contours of an earlier builder refine the hit
        if (!slabClip || !childNode.hasContourClip()) {
            if (Math.abs(denom) > 1e-10f) {
                float newT = (contourPos - originDot) / denom;
                if (newT >= tEntry && newT <= tExit) {
                    contourT = newT;
                    decoded.normalize();
                    if (decoded.x * rayDir.x + decoded.y * rayDir.y + decoded.z * rayDir.z > 0) {
                        decoded.negate();
                    }
                    contourNormalHit = decoded;
                }
            }
            return true;
        }
        if (Math.abs(denom) > 1e-10f) {
            float t1 = (contourPos - halfThick - originDot) / denom;
            float t2 = (contourPos + halfThick - originDot) / denom;
            float lo = Math.max(tEntry, Math.min(t1, t2));
            float hi = Math.min(tExit, Math.max(t1, t2));
            if (lo > hi) {
                return false;
            }
            float newT = (contourPos - originDot) / denom;
            contourT = Math.max(lo, Math.min(hi, newT));
            decoded.normalize();
            if (decoded.x * rayDir.x + decoded.y * rayDir.y + decoded.z * rayDir.z > 0) {
                decoded.negate();
            }
            contourNormalHit = decoded;
            return true;
        }
        return Math.abs(originDot - contourPos) <= halfThick;
    }

    /**
     * Get child tetrahedron vertices using actual parent vertex positions (Bey subdivision, with the Morton index
     * converted to a Bey index for the parent's type); the arithmetic is {@link ESVTChildGeometry#childVertices}.
     *
     * @param parentVerts Parent vertices as float[12] (v0.xyz, v1.xyz, v2.xyz, v3.xyz)
     * @param mortonIdx Morton-ordered child index (0-7) from tree traversal
     * @param parentType Type of parent tetrahedron (0-5) for Morton-to-Bey conversion
     * @param childVerts Output array for child vertex positions
     */
    private void getChildVerticesFromParent(float[] parentVerts, int mortonIdx, byte parentType, Point3f[] childVerts) {
        ESVTChildGeometry.childVertices(parentVerts, mortonIdx, parentType, childScratch);
        for (int i = 0; i < 4; i++) {
            childVerts[i].set(childScratch[3 * i], childScratch[3 * i + 1], childScratch[3 * i + 2]);
        }
    }

    /**
     * Cast multiple rays (batch processing).
     */
    public ESVTResult[] castRays(ESVTRay[] rays, ESVTNodeUnified[] nodes, int rootIdx) {
        return castRays(rays, nodes, null, null, rootIdx);
    }

    /**
     * Cast multiple rays with contour refinement and far pointer support (batch processing).
     */
    public ESVTResult[] castRays(ESVTRay[] rays, ESVTNodeUnified[] nodes, int[] contours, int[] farPointers, int rootIdx) {
        var results = new ESVTResult[rays.length];
        for (int i = 0; i < rays.length; i++) {
            results[i] = castRay(rays[i], nodes, contours, farPointers, rootIdx);
        }
        return results;
    }

    /**
     * Create a traversal instance for the current thread.
     */
    public static ESVTTraversal create() {
        return new ESVTTraversal();
    }
}
