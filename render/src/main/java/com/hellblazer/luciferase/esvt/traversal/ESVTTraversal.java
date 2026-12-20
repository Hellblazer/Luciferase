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
import com.hellblazer.luciferase.lucien.Constants;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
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
 *   <li>Test ray against root tetrahedron</li>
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
    private final Vector3f contourRayDir = new Vector3f();

    // Outputs of refineWithContour: the refined hit distance and, when the contour plane refined it, the
    // plane normal facing the ray (null when the hit stays at the tetrahedron entry)
    private float contourT;
    private Vector3f contourNormalHit;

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
        ray.prepareForTraversal();
        stack.reset();

        if (nodes == null || nodes.length == 0 || rootIdx < 0 || rootIdx >= nodes.length) {
            return result;
        }

        var rayOrigin = ray.getOrigin();
        var rayDir = ray.getDirection();

        // Get root node and type
        var rootNode = nodes[rootIdx];
        if (!rootNode.isValid()) {
            return result;
        }
        byte rootType = rootNode.getTetType();

        // Get root tetrahedron vertices (unit [0,1] space)
        // NOTE: These are used for CHILD vertex computation (Bey subdivision),
        // NOT for root bounds testing. The root covers the full [0,1]³ cube.
        getRootVertices(rootType, scratchVerts);

        // Initialize current vertices from root
        currentVerts[0] = scratchVerts[0].x; currentVerts[1] = scratchVerts[0].y; currentVerts[2] = scratchVerts[0].z;
        currentVerts[3] = scratchVerts[1].x; currentVerts[4] = scratchVerts[1].y; currentVerts[5] = scratchVerts[1].z;
        currentVerts[6] = scratchVerts[2].x; currentVerts[7] = scratchVerts[2].y; currentVerts[8] = scratchVerts[2].z;
        currentVerts[9] = scratchVerts[3].x; currentVerts[10] = scratchVerts[3].y; currentVerts[11] = scratchVerts[3].z;

        // =========================================================================
        // ROOT INTERSECTION: Use UNIT CUBE [0,1]³, not tetrahedron!
        // =========================================================================
        // The Tetree uses CUBIC octant subdivision internally (not Bey tetrahedron
        // subdivision at root). The root "type" describes orientation for child
        // subdivision, but spatial coverage is the FULL cube, not just 1/6 of it.
        if (!intersector.intersectUnitCube(rayOrigin, rayDir, aabbResult)) {
            return result;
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
            var currentNode = nodes[parentIdx];
            if (!currentNode.isValid()) {
                // Invalid node — pop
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
                        continue;
                    }
                    // getChildVerticesFromParent: Morton→Bey internally (INDEX_TO_BEY_NUMBER)
                    getChildVerticesFromParent(currentVerts, childIdx, parentType, scratchVerts);
                    if (!intersector.intersectTetrahedron(rayOrigin, rayDir,
                            scratchVerts[0], scratchVerts[1], scratchVerts[2], scratchVerts[3],
                            tetResult)) {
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

                    if (currentNode.isChildLeaf(childIdx)) {
                        int childNodeIdx = currentNode.getChildIndex(childIdx, parentIdx, farPointers);
                        var childNode = (childNodeIdx >= 0 && childNodeIdx < nodes.length)
                            ? nodes[childNodeIdx] : null;

                        float refinedT = childTEntry;
                        Vector3f refinedNormal = null;

                        if (contours != null && childNode != null && childNode.hasContour()) {
                            if (!refineWithContour(childNode, contours, childEntryFace, childTEntry,
                                                   tetResult.tExit, rayOrigin, rayDir)) {
                                // Contour rules this tetrahedron out: continue to next child (do NOT abort subtree)
                                continue;
                            }
                            refinedT = contourT;
                            refinedNormal = contourNormalHit;
                        }

                        // Global min-t: only update bestResult if this hit is closer.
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
                            if (refinedNormal != null) {
                                bestResult.normal = refinedNormal;
                            }
                        }
                        // Continue to check other children at same level (may find closer hit)
                        continue;
                    }

                    // Non-leaf: fail loud on OOB before any state mutation
                    int childNodeIdx = currentNode.getChildIndex(childIdx, parentIdx, farPointers);
                    if (childNodeIdx < 0 || childNodeIdx >= nodes.length) {
                        throw new IllegalStateException(
                            "child pointer out of bounds: " + childNodeIdx
                            + " (node " + parentIdx + ", child " + childIdx
                            + ", nodes.length " + nodes.length + ")");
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
                    parentType = nodes[childNodeIdx].getTetType();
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
                        break; // prune: next tEntry >= bestT, break
                    }

                    if (currentNode.isChildLeaf(childIdx)) {
                        int childNodeIdx = currentNode.getChildIndex(childIdx, parentIdx, farPointers);
                        var childNode = (childNodeIdx >= 0 && childNodeIdx < nodes.length)
                            ? nodes[childNodeIdx] : null;

                        float refinedT = childTEntry;
                        Vector3f refinedNormal = null;

                        if (contours != null && childNode != null && childNode.hasContour()) {
                            if (!refineWithContour(childNode, contours, childEntryFace, childTEntry,
                                                   tetResult.tExit, rayOrigin, rayDir)) {
                                // Contour rules this tetrahedron out: continue to next child (do NOT abort subtree)
                                continue;
                            }
                            refinedT = contourT;
                            refinedNormal = contourNormalHit;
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
                            if (refinedNormal != null) {
                                bestResult.normal = refinedNormal;
                            }
                        }
                        continue;
                    }

                    // Non-leaf: fail loud on OOB before any state mutation
                    int childNodeIdx = currentNode.getChildIndex(childIdx, parentIdx, farPointers);
                    if (childNodeIdx < 0 || childNodeIdx >= nodes.length) {
                        throw new IllegalStateException(
                            "child pointer out of bounds: " + childNodeIdx
                            + " (node " + parentIdx + ", child " + childIdx
                            + ", nodes.length " + nodes.length + ")");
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
                    parentType = nodes[childNodeIdx].getTetType();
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
        return bestResult;
    }

    /**
     * Refine a leaf hit with the contour of {@code childNode}. Must be called while {@link #scratchVerts}
     * holds the leaf tetrahedron's vertices.
     *
     * <p><b>Contour frame (Luciferase-r8jrw):</b> a contour plane is {@code n . u = pos}, where {@code u} is the
     * point measured from the tetrahedron's anchor vertex (vertex 0, the minimum corner of its cube) in units of
     * the tetrahedron's size. The ray origin is therefore passed to {@link ESVTContour#intersectRay} as
     * {@code origin - anchor} with the tetrahedron's size as the scale. The raycast_esvt.comp shader and the
     * esvt_ray_traversal.cl kernel do the same.
     *
     * <p>The contour is chosen by the face the ray enters through. The refined distance is the crossing of the
     * slab's centre plane, taken only when it lies within the tetrahedron's span; otherwise the hit stays at the
     * tetrahedron entry. A ray parallel to the slab and outside it rules the tetrahedron out.
     *
     * @return false when the contour rules the tetrahedron out; true otherwise, with {@link #contourT} and
     *         {@link #contourNormalHit} set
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

        // Anchor = componentwise minimum of the four vertices; size = the cube edge (every tetrahedron spans it)
        float ax = Math.min(Math.min(scratchVerts[0].x, scratchVerts[1].x), Math.min(scratchVerts[2].x, scratchVerts[3].x));
        float ay = Math.min(Math.min(scratchVerts[0].y, scratchVerts[1].y), Math.min(scratchVerts[2].y, scratchVerts[3].y));
        float az = Math.min(Math.min(scratchVerts[0].z, scratchVerts[1].z), Math.min(scratchVerts[2].z, scratchVerts[3].z));
        float bx = Math.max(Math.max(scratchVerts[0].x, scratchVerts[1].x), Math.max(scratchVerts[2].x, scratchVerts[3].x));
        float tetScale = bx - ax;

        contourRayOrigin.set(rayOrigin.x - ax, rayOrigin.y - ay, rayOrigin.z - az);
        contourRayDir.set(rayDir.x, rayDir.y, rayDir.z);
        if (ESVTContour.intersectRay(contour, contourRayOrigin, contourRayDir, tetScale) == null) {
            return false;
        }

        var decoded = ESVTContour.decodeNormal(contour);
        float contourPos = ESVTContour.decodePosThick(contour)[0] * tetScale;
        float denom = decoded.x * rayDir.x + decoded.y * rayDir.y + decoded.z * rayDir.z;
        if (Math.abs(denom) > 1e-10f) {
            float originDot = decoded.x * contourRayOrigin.x + decoded.y * contourRayOrigin.y
                              + decoded.z * contourRayOrigin.z;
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

    /**
     * Get root tetrahedron vertices in [0,1] space.
     */
    private void getRootVertices(int tetType, Point3f[] verts) {
        Point3i[] standard = Constants.SIMPLEX_STANDARD[tetType];
        for (int i = 0; i < 4; i++) {
            verts[i].set(standard[i].x, standard[i].y, standard[i].z);
        }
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
