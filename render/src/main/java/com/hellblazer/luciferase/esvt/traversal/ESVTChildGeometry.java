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

import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.TetreeConnectivity;

/**
 * The tetrahedron geometry the ESVT readers reconstruct while they descend the tree. A tree covers the unit cube
 * with six root tetrahedra, one per type, held as the child slots of a cube root (node type
 * {@link ESVTNodeUnified#CUBE_ROOT_TYPE}); slot {@code k} is the type-{@code k} root, whose vertices are
 * {@link #cubeRootChildVertices}. Every other child is a Bey child of its parent, picked by the child's Morton
 * index. {@link ESVTTraversal} uses this to place each node, the contour producer uses it to see each leaf where the
 * readers will see it, and the builder checks each leaf against it (Luciferase-r8jrw).
 *
 * <p>The six roots are path-ordered: vertex 0 is the cube's anchor corner, vertex 3 the opposite corner, and the
 * two between them follow an edge path from one to the other, the order of {@code Tet.coordinates()}. The Bey
 * children below take their vertex order from the parent's, so only a path-ordered root gives children and
 * descendants equal to the lucien tetrahedra of the same cell and type. {@code Constants.SIMPLEX_STANDARD} lists
 * the vertices of types 1, 3 and 5 in a different order and does not; it is still what {@link #rootVertices} returns
 * for the older single-root form.
 *
 * <p>The OpenCL kernel and the GLSL shader carry the same arithmetic: the cube-root slots, the Bey vertex order,
 * and a vertex stack that restores a parent's vertices on the way back up.
 *
 * <p>A vertex array holds four vertices as {@code float[12]}: v0.xyz, v1.xyz, v2.xyz, v3.xyz.
 */
public final class ESVTChildGeometry {

    /** The type of a cube root: node 0 of a tree covering the whole unit cube. */
    public static final int CUBE_ROOT = ESVTNodeUnified.CUBE_ROOT_TYPE;

    /**
     * The six root tetrahedra of the unit cube, path-ordered (the order of {@code Tet.coordinates()} for the level-0
     * tetrahedron of each type): indexed by type, then v0.xyz ... v3.xyz.
     */
    private static final float[][] CUBE_ROOT_SIMPLEX = {
        {0, 0, 0, 1, 0, 0, 1, 0, 1, 1, 1, 1},
        {0, 0, 0, 1, 0, 0, 1, 1, 0, 1, 1, 1},
        {0, 0, 0, 0, 1, 0, 1, 1, 0, 1, 1, 1},
        {0, 0, 0, 0, 1, 0, 0, 1, 1, 1, 1, 1},
        {0, 0, 0, 0, 0, 1, 0, 1, 1, 1, 1, 1},
        {0, 0, 0, 0, 0, 1, 1, 0, 1, 1, 1, 1}};

    private ESVTChildGeometry() {
    }

    /**
     * The vertices of the root tetrahedron of {@code type} as a child of the cube root, path-ordered.
     *
     * @param type the root tetrahedron's type, 0-5 (the cube root's child slot)
     * @param out  receives the 12 coordinates
     */
    public static void cubeRootChildVertices(int type, float[] out) {
        if (type < 0 || type > 5) {
            throw new IllegalArgumentException("A cube root has child slots 0-5, got: " + type);
        }
        System.arraycopy(CUBE_ROOT_SIMPLEX[type], 0, out, 0, 12);
    }

    /**
     * The type of a child: for a cube root the slot index (slot {@code k} is the type-{@code k} root), otherwise the
     * Morton-indexed child type of the parent's type.
     */
    public static int childType(int parentType, int mortonIdx) {
        if (parentType == CUBE_ROOT) {
            return mortonIdx;
        }
        return Constants.TYPE_TO_TYPE_OF_CHILD_MORTON[parentType][mortonIdx];
    }

    /**
     * The vertices of the root tetrahedron of {@code rootType} in the older single-root form, in the unit cube:
     * {@code Constants.SIMPLEX_STANDARD} (not path-ordered for types 1, 3 and 5; see the class comment).
     *
     * @param out receives the 12 coordinates
     */
    public static void rootVertices(int rootType, float[] out) {
        var standard = Constants.SIMPLEX_STANDARD[rootType];
        for (int i = 0; i < 4; i++) {
            out[3 * i] = standard[i].x;
            out[3 * i + 1] = standard[i].y;
            out[3 * i + 2] = standard[i].z;
        }
    }

    /**
     * The vertices of a child tetrahedron, by Bey subdivision of the parent's vertices.
     *
     * <p>Child indices in the tree are Morton-ordered, but the vertex computation is Bey-ordered, so the Morton
     * index is converted with {@link TetreeConnectivity#INDEX_TO_BEY_NUMBER} for the parent's type.
     *
     * <p>When {@code parentType} is {@link #CUBE_ROOT} the "parent" is the cube and the child is the root tetrahedron
     * of type {@code mortonIdx} (the slot index); {@code parentVerts} is not read.
     *
     * @param parentVerts the parent's vertices
     * @param mortonIdx   Morton-ordered child index, 0-7 (0-5 for a cube root)
     * @param parentType  type of the parent tetrahedron, 0-5, or {@link #CUBE_ROOT}
     * @param childVerts  receives the child's 12 coordinates; may not alias {@code parentVerts}
     */
    public static void childVertices(float[] parentVerts, int mortonIdx, int parentType, float[] childVerts) {
        if (parentType == CUBE_ROOT) {
            cubeRootChildVertices(mortonIdx, childVerts);
            return;
        }
        int beyIdx = TetreeConnectivity.INDEX_TO_BEY_NUMBER[parentType][mortonIdx];

        float p0x = parentVerts[0], p0y = parentVerts[1], p0z = parentVerts[2];
        float p1x = parentVerts[3], p1y = parentVerts[4], p1z = parentVerts[5];
        float p2x = parentVerts[6], p2y = parentVerts[7], p2z = parentVerts[8];
        float p3x = parentVerts[9], p3y = parentVerts[10], p3z = parentVerts[11];

        // Edge midpoints
        float m01x = (p0x + p1x) * 0.5f, m01y = (p0y + p1y) * 0.5f, m01z = (p0z + p1z) * 0.5f;
        float m02x = (p0x + p2x) * 0.5f, m02y = (p0y + p2y) * 0.5f, m02z = (p0z + p2z) * 0.5f;
        float m03x = (p0x + p3x) * 0.5f, m03y = (p0y + p3y) * 0.5f, m03z = (p0z + p3z) * 0.5f;
        float m12x = (p1x + p2x) * 0.5f, m12y = (p1y + p2y) * 0.5f, m12z = (p1z + p2z) * 0.5f;
        float m13x = (p1x + p3x) * 0.5f, m13y = (p1y + p3y) * 0.5f, m13z = (p1z + p3z) * 0.5f;
        float m23x = (p2x + p3x) * 0.5f, m23y = (p2y + p3y) * 0.5f, m23z = (p2z + p3z) * 0.5f;

        // Bey subdivision children (Bey index, not Morton): 0-3 are the corner children, 4-7 the octahedral ones
        switch (beyIdx) {
            case 0 -> set(childVerts, p0x, p0y, p0z, m01x, m01y, m01z, m02x, m02y, m02z, m03x, m03y, m03z);
            case 1 -> set(childVerts, m01x, m01y, m01z, p1x, p1y, p1z, m12x, m12y, m12z, m13x, m13y, m13z);
            case 2 -> set(childVerts, m02x, m02y, m02z, m12x, m12y, m12z, p2x, p2y, p2z, m23x, m23y, m23z);
            case 3 -> set(childVerts, m03x, m03y, m03z, m13x, m13y, m13z, m23x, m23y, m23z, p3x, p3y, p3z);
            case 4 -> set(childVerts, m01x, m01y, m01z, m02x, m02y, m02z, m03x, m03y, m03z, m13x, m13y, m13z);
            case 5 -> set(childVerts, m01x, m01y, m01z, m02x, m02y, m02z, m12x, m12y, m12z, m13x, m13y, m13z);
            case 6 -> set(childVerts, m02x, m02y, m02z, m03x, m03y, m03z, m13x, m13y, m13z, m23x, m23y, m23z);
            case 7 -> set(childVerts, m02x, m02y, m02z, m12x, m12y, m12z, m13x, m13y, m13z, m23x, m23y, m23z);
            default -> throw new IllegalArgumentException("Bey child index out of range: " + beyIdx);
        }
    }

    private static void set(float[] out, float ax, float ay, float az, float bx, float by, float bz,
                            float cx, float cy, float cz, float dx, float dy, float dz) {
        out[0] = ax; out[1] = ay; out[2] = az;
        out[3] = bx; out[4] = by; out[5] = bz;
        out[6] = cx; out[7] = cy; out[8] = cz;
        out[9] = dx; out[10] = dy; out[11] = dz;
    }
}
