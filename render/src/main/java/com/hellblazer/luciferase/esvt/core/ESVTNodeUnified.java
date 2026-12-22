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
package com.hellblazer.luciferase.esvt.core;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.TetreeConnectivity;
import com.hellblazer.luciferase.sparse.core.SparseVoxelNode;

import java.nio.ByteBuffer;

/**
 * ESVT (Efficient Sparse Voxel Tetrahedra) Node Structure - 8 bytes
 *
 * Based on H0 validation (2025-12-27): Child types derived from TetreeConnectivity
 * tables instead of stored, enabling 8-byte nodes matching ESVO.
 *
 * Structure: 8 bytes total (matches ESVO)
 *
 * childDescriptor (32 bits) - matches ESVO layout exactly:
 *   Bits 0-7:   leafmask (8 bits) - which children are leaves
 *   Bits 8-15:  childmask (8 bits) - which children exist (Bey 8-way subdivision)
 *   Bit 16:     far flag (1 bit) - far pointer flag
 *   Bits 17-31: childptr (15 bits) - child pointer offset (max 32767)
 *
 * contourDescriptor (32 bits):
 *   Bit 0:      contour clip stamp (1 bit) - the node's contours were written by a builder that makes the slab
 *               hold the surface, so a reader may clip the ray to it (see Contours below); 0 for a node from an
 *               earlier builder, whose contours only refine the hit
 *   Bits 1-3:   tetType (3 bits) - tetrahedron type (0-5 for S0-S5), or {@link #CUBE_ROOT_TYPE} (6) for the
 *               cube root of a tree built over the whole unit cube (see below)
 *   Bits 4-7:   contourMask (4 bits) - which faces have contours (4 tet faces)
 *   Bits 8-11:  normalMask (4 bits) - which faces have custom normals
 *   Bits 12-31: contourPtr (20 bits) - contour data pointer
 *
 * Cube root (Luciferase-r8jrw): the six tetrahedra of types 0-5 tile the unit cube, so a tree that covers the cube
 *   has six roots, one per type, not one. Node 0 of such a tree has type {@link #CUBE_ROOT_TYPE}; it is not a
 *   tetrahedron but the cube, and its child slot {@code k} (k = 0-5; the childMask bit {@code k}) is the root
 *   tetrahedron of type {@code k}, the standard simplex of that type (path-ordered, see
 *   {@code ESVTChildGeometry#cubeRootChildVertices}). Below those six roots the tree is the Bey subdivision of
 *   each, as before. A tree whose node 0 has a type of 0-5 is the older single-root form: it covers the one
 *   sixth of the cube inside that root; the traversal still draws it in memory, and the file readers refuse a file that
 *   holds it (see {@link ESVTData}).
 *
 * Contours (contourMask, contourPtr, and the {@code contours} array of {@link ESVTData}):
 *   A contour is a slab {@code n . u in [pos - thickness/2, pos + thickness/2]} with {@code u} the point
 *   measured FROM THE TETRAHEDRON'S ANCHOR VERTEX, IN UNITS OF THE TETRAHEDRON'S SIZE. The anchor is the
 *   componentwise minimum of the four vertices (the minimum corner of the tetrahedron's cube, vertex 0) and the
 *   size is the cube edge, {@code max.x - min.x}, which every tetrahedron of the tree spans. In world terms the
 *   plane is {@code n . (p - anchor) = pos * size}. The ESVT frame is not the ESVO one, where a contour is
 *   relative to the voxel centre. The three readers subtract the anchor the same way:
 *   {@code ESVTTraversal} (CPU), {@code raycast_esvt.comp} (GLSL) and {@code esvt_ray_traversal.cl} (OpenCL).
 *   The readers clip the ray to the slab of a leaf stamped with the contour clip stamp (bit 0 of the descriptor,
 *   owner decision 2026-12-22; a leaf without the stamp only has its hit refined, as before the clip): the part of the ray inside the leaf is cut to
 *   the part inside the slab, a leaf where nothing is left is not hit and the scan goes on to the next, and the hit is
 *   the slab's centre plane {@code n . u = pos} held to the clipped part. A ray parallel to the slab is inside it or
 *   outside it for its whole length. A leaf with no slot for the entry face is not clipped. Where the builder has
 *   the source triangles, the slab is the extent of the triangles that cross the leaf, so the clip trims the leaf to
 *   the surface, and a leaf no triangle touches carries an empty slab (outside the leaf) that the clip always drops.
 *   Without triangles the slab holds every voxel box of the leaf's boundary grown by half a voxel, about two voxels
 *   thick, and a leaf not wider than that gets no contour.
 *   Only leaves carry contours, and a node's slot for a face is
 *   {@code contourPtr + bitCount(contourMask & ((1 << face) - 1))}, the face being the ray's entry face into the
 *   leaf. {@code ESVTBuilder.buildFromVoxels} writes the same slab in every face slot (mask 0xF) of each surface
 *   leaf. The encoding ({@link ESVTContour}) limits {@code pos +- thickness/2} to {@code +-48} normal units
 *   (the decoded normal has a largest component of 31); a plane outside that range cannot be stored, and the
 *   producer leaves that leaf without a contour.
 *
 * Key insight: Child types are derived via TetreeConnectivity.PARENT_TYPE_TO_CHILD_TYPE[type][childIdx]
 * Benchmark: 1.04ns lookup vs 0.84ns extraction = 0.20ns difference (negligible)
 *
 * @author hal.hildebrand
 */
public final class ESVTNodeUnified implements SparseVoxelNode {

    // Node size in bytes
    public static final int SIZE_BYTES = 8;

    /**
     * The type of the cube root: node 0 of a tree that covers the whole unit cube with six root tetrahedra, one per
     * type. Its child slot {@code k} holds the root tetrahedron of type {@code k}.
     */
    public static final byte CUBE_ROOT_TYPE = 6;

    // === Node data (8 bytes total) ===
    private int childDescriptor;    // First 32 bits
    private int contourDescriptor;  // Second 32 bits

    // === Bit masks for childDescriptor (matches ESVO exactly) ===
    private static final int LEAF_MASK_BITS = 0xFF;             // Bits 0-7: leafmask
    private static final int CHILD_MASK_BITS = 0xFF00;          // Bits 8-15: childmask
    private static final int CHILD_MASK_SHIFT = 8;
    private static final int FAR_FLAG_BIT = 0x10000;            // Bit 16: far flag
    private static final int CHILD_PTR_MASK = 0xFFFE0000;       // Bits 17-31: childptr (15 bits)
    private static final int CHILD_PTR_SHIFT = 17;
    private static final int MAX_CHILD_PTR = (1 << 15) - 1;     // 32767 - max direct pointer

    // === Bit masks for contourDescriptor (ESVT-specific) ===
    private static final int TET_TYPE_MASK = 0x0E;              // Bits 1-3: tet type (3 bits)
    private static final int TET_TYPE_SHIFT = 1;
    private static final int CONTOUR_MASK_BITS = 0xF0;          // Bits 4-7: contour mask (4 bits)
    private static final int CONTOUR_MASK_SHIFT = 4;
    private static final int NORMAL_MASK_BITS = 0xF00;          // Bits 8-11: normal mask (4 bits)
    private static final int NORMAL_MASK_SHIFT = 8;
    private static final int CONTOUR_PTR_MASK = 0xFFFFF000;     // Bits 12-31: contour ptr (20 bits)
    private static final int CONTOUR_PTR_SHIFT = 12;
    private static final int CONTOUR_CLIP_STAMP = 0x1;          // Bit 0: contour clip stamp

    // === Constructors ===

    /**
     * Create empty node
     */
    public ESVTNodeUnified() {
        this.childDescriptor = 0;
        this.contourDescriptor = 0;
    }

    /**
     * Create node from raw descriptors (for loading from buffer)
     */
    public ESVTNodeUnified(int childDescriptor, int contourDescriptor) {
        this.childDescriptor = childDescriptor;
        this.contourDescriptor = contourDescriptor;
    }

    /**
     * Create node with tetrahedron type
     */
    public ESVTNodeUnified(byte tetType) {
        this.childDescriptor = 0; // Validity derived from masks
        this.contourDescriptor = (tetType & 0x7) << TET_TYPE_SHIFT;
    }

    // === Tetrahedron Type Operations (ESVT-specific) ===

    /**
     * Get the tetrahedron type (0-5 for S0-S5), or {@link #CUBE_ROOT_TYPE} for a cube root
     */
    public byte getTetType() {
        return (byte) ((contourDescriptor & TET_TYPE_MASK) >> TET_TYPE_SHIFT);
    }

    /**
     * Set the tetrahedron type (0-5 for S0-S5, or {@link #CUBE_ROOT_TYPE} for a cube root)
     */
    public void setTetType(byte type) {
        if (type < 0 || type > CUBE_ROOT_TYPE) {
            throw new IllegalArgumentException("Tet type must be 0-" + CUBE_ROOT_TYPE + ", got: " + type);
        }
        contourDescriptor = (contourDescriptor & ~TET_TYPE_MASK) |
                           ((type & 0x7) << TET_TYPE_SHIFT);
    }

    /**
     * Get the type of a child tetrahedron using Morton-indexed lookup table.
     * This is the key H0 optimization - derive child types instead of storing them.
     *
     * <p><b>CRITICAL:</b> The childIdx parameter is a Morton index (0-7), NOT a Bey index.
     * This matches how children are stored in the tree (Morton order) and how
     * ESVTTraversal accesses them via BEY_NUMBER_TO_INDEX conversion.</p>
     *
     * <p>For a cube root the child in slot {@code k} is the root tetrahedron of type {@code k}.</p>
     *
     * @param childIdx The child index (0-7, Morton order; 0-5 for a cube root)
     * @return The child's tetrahedron type (0-5)
     */
    public byte getChildType(int childIdx) {
        if (childIdx < 0 || childIdx > 7) {
            throw new IllegalArgumentException("Child index must be 0-7, got: " + childIdx);
        }
        if (getTetType() == CUBE_ROOT_TYPE) {
            if (childIdx > 5) {
                throw new IllegalArgumentException("A cube root has child slots 0-5, got: " + childIdx);
            }
            return (byte) childIdx;
        }
        // Use Morton-indexed table (from t8code t8_dtet_type_of_child_morton)
        return Constants.TYPE_TO_TYPE_OF_CHILD_MORTON[getTetType()][childIdx];
    }

    // === Child Mask Operations (bits 8-15) ===

    /**
     * Get the child mask - which children exist (8 possible from Bey subdivision)
     */
    public int getChildMask() {
        return (childDescriptor & CHILD_MASK_BITS) >> CHILD_MASK_SHIFT;
    }

    public void setChildMask(int mask) {
        childDescriptor = (childDescriptor & ~CHILD_MASK_BITS) |
                         ((mask & 0xFF) << CHILD_MASK_SHIFT);
    }

    /**
     * Check if a child exists at given index (0-7)
     */
    public boolean hasChild(int childIdx) {
        if (childIdx < 0 || childIdx > 7) {
            throw new IllegalArgumentException("Child index must be 0-7");
        }
        return (getChildMask() & (1 << childIdx)) != 0;
    }

    // === Leaf Mask Operations (bits 0-7) ===

    /**
     * Get the leaf mask - which children are leaf nodes
     */
    public int getLeafMask() {
        return childDescriptor & LEAF_MASK_BITS;
    }

    public void setLeafMask(int mask) {
        childDescriptor = (childDescriptor & ~LEAF_MASK_BITS) | (mask & 0xFF);
    }

    /**
     * Check if a child is a leaf node
     */
    public boolean isChildLeaf(int childIdx) {
        if (childIdx < 0 || childIdx > 7) {
            throw new IllegalArgumentException("Child index must be 0-7");
        }
        return (getLeafMask() & (1 << childIdx)) != 0;
    }

    // === Child Pointer Operations (bits 17-30) ===

    /**
     * Get child pointer offset (15 bits, max 32767)
     */
    public int getChildPtr() {
        return (childDescriptor & CHILD_PTR_MASK) >>> CHILD_PTR_SHIFT;
    }

    public void setChildPtr(int ptr) {
        if (ptr < 0 || ptr > MAX_CHILD_PTR) {
            throw new IllegalArgumentException("Child pointer must fit in 15 bits (max " + MAX_CHILD_PTR + "), got: " + ptr);
        }
        childDescriptor = (childDescriptor & ~CHILD_PTR_MASK) |
                         (ptr << CHILD_PTR_SHIFT);
    }

    // === Far Flag Operations (bit 16) ===

    public boolean isFar() {
        return (childDescriptor & FAR_FLAG_BIT) != 0;
    }

    public void setFar(boolean far) {
        if (far) {
            childDescriptor |= FAR_FLAG_BIT;
        } else {
            childDescriptor &= ~FAR_FLAG_BIT;
        }
    }

    // === Valid Flag Operations (derived from childMask, like ESVO) ===

    /**
     * Check if this node is valid. A node is valid if it has children or is a leaf.
     * This matches ESVO's approach where validity is derived from the masks.
     */
    public boolean isValid() {
        return getChildMask() != 0 || getLeafMask() != 0;
    }

    /**
     * Set valid flag.
     *
     * <p>This method is a no-op for backward compatibility. Validity is now
     * derived from the child and leaf masks rather than stored explicitly.
     *
     * @param valid ignored
     * @deprecated Use {@link #setChildMask(int)} or {@link #setLeafMask(int)} directly instead.
     *             Validity is now derived from masks: a node is valid if childMask or leafMask is non-zero.
     */
    @Deprecated
    public void setValid(boolean valid) {
        // No-op for backward compatibility - validity is now derived from masks
    }

    // === Contour Operations (4 faces for tetrahedra) ===

    /**
     * True when this node's contours hold the surface inside the node (Luciferase-r8jrw): the slab was built from the
     * surface, so a reader clips the ray to it and drops a leaf whose slab the ray misses. A node without the stamp
     * has contours from an earlier builder, whose slab need not hold the surface; a reader only refines the hit with
     * them and never clips. The bit is the one the layout left reserved, so older files read as unstamped.
     */
    public boolean hasContourClip() {
        return (contourDescriptor & CONTOUR_CLIP_STAMP) != 0;
    }

    public void setContourClip(boolean stamped) {
        contourDescriptor = stamped ? contourDescriptor | CONTOUR_CLIP_STAMP : contourDescriptor & ~CONTOUR_CLIP_STAMP;
    }

    /**
     * Get contour mask - which faces have contour data (4 bits for 4 tet faces)
     */
    public int getContourMask() {
        return (contourDescriptor & CONTOUR_MASK_BITS) >> CONTOUR_MASK_SHIFT;
    }

    public void setContourMask(int mask) {
        contourDescriptor = (contourDescriptor & ~CONTOUR_MASK_BITS) |
                           ((mask & 0xF) << CONTOUR_MASK_SHIFT);
    }

    /**
     * Get normal mask - which faces have custom normals (4 bits)
     */
    public int getNormalMask() {
        return (contourDescriptor & NORMAL_MASK_BITS) >> NORMAL_MASK_SHIFT;
    }

    public void setNormalMask(int mask) {
        contourDescriptor = (contourDescriptor & ~NORMAL_MASK_BITS) |
                           ((mask & 0xF) << NORMAL_MASK_SHIFT);
    }

    /**
     * Get contour pointer (20 bits)
     */
    public int getContourPtr() {
        return (contourDescriptor & CONTOUR_PTR_MASK) >>> CONTOUR_PTR_SHIFT;
    }

    public void setContourPtr(int ptr) {
        if (ptr < 0 || ptr >= (1 << 20)) {
            throw new IllegalArgumentException("Contour pointer must fit in 20 bits, got: " + ptr);
        }
        contourDescriptor = (contourDescriptor & ~CONTOUR_PTR_MASK) |
                           (ptr << CONTOUR_PTR_SHIFT);
    }

    public boolean hasContour(int faceIdx) {
        if (faceIdx < 0 || faceIdx > 3) {
            throw new IllegalArgumentException("Face index must be 0-3 for tetrahedra");
        }
        return (getContourMask() & (1 << faceIdx)) != 0;
    }

    /**
     * Check if this node has any contour data.
     *
     * @return true if any face has contour data
     */
    public boolean hasContour() {
        return getContourMask() != 0;
    }

    // === Sparse Indexing Algorithm (same as ESVO) ===

    /**
     * Calculate the relative offset of a child within this node's children.
     * Uses popcount-based sparse indexing (identical to ESVO).
     *
     * @param childIdx The child index (0-7)
     * @return The relative offset (0-based) within this node's children
     */
    public int getChildOffset(int childIdx) {
        if (!hasChild(childIdx)) {
            throw new IllegalArgumentException("Child " + childIdx + " does not exist");
        }
        int mask = getChildMask();
        int bitsBeforeChild = mask & ((1 << childIdx) - 1);
        return Integer.bitCount(bitsBeforeChild);
    }

    /**
     * Calculate the actual index of a child in the sparse array.
     * Uses relative pointer - adds currentNodeIdx to the stored offset.
     *
     * @param childIdx The child index (0-7)
     * @param currentNodeIdx The index of this node in the array
     * @return The actual index in the node array
     */
    public int getChildIndex(int childIdx, int currentNodeIdx) {
        return currentNodeIdx + getChildPtr() + getChildOffset(childIdx);
    }

    /**
     * Calculate the actual index of a child, resolving far pointers if needed.
     * Uses relative pointer - adds currentNodeIdx to the stored offset.
     *
     * <p>A far node stores an index into {@code farPointers} rather than the direct
     * relative offset. If {@code isFar()} is {@code true} but {@code farPointers} is
     * {@code null} or too short to cover {@code childPtr}, the data is corrupt — the
     * far-pointer table is a mandatory companion of any far node. This method
     * throws {@link IllegalStateException} in that case rather than silently
     * returning a wrong child index (which would cause silent memory-corruption-style
     * traversal on the hot path).
     *
     * @param childIdx The child index (0-7)
     * @param currentNodeIdx The index of this node in the array
     * @param farPointers Array of far pointers (required when {@code isFar()}, may be null/empty otherwise)
     * @return The actual index in the node array
     * @throws IllegalStateException if this is a far node but {@code farPointers} is null or too short
     */
    public int getChildIndex(int childIdx, int currentNodeIdx, int[] farPointers) {
        int relativeOffset = getChildPtr();
        if (isFar()) {
            if (farPointers == null || relativeOffset >= farPointers.length) {
                throw new IllegalStateException(
                    "Far node requires far-pointer table but table is "
                    + (farPointers == null ? "null" : "too short (length=" + farPointers.length
                       + ", ptr=" + relativeOffset + ")") + " — absent or short far table = data corruption");
            }
            relativeOffset = farPointers[relativeOffset];
        }
        return currentNodeIdx + relativeOffset + getChildOffset(childIdx);
    }

    /**
     * Get the total number of children this node has.
     */
    public int getChildCount() {
        return Integer.bitCount(getChildMask());
    }

    // === Raw Access (for GPU transfer) ===

    public int getChildDescriptor() {
        return childDescriptor;
    }

    public int getContourDescriptor() {
        return contourDescriptor;
    }

    /**
     * Write this node to a ByteBuffer (for GPU transfer).
     * Writes exactly 8 bytes.
     */
    @Override
    public void writeTo(ByteBuffer buffer) {
        buffer.putInt(childDescriptor);
        buffer.putInt(contourDescriptor);
    }

    /**
     * Create a node from a ByteBuffer (static factory).
     * Reads exactly 8 bytes.
     */
    public static ESVTNodeUnified fromByteBuffer(ByteBuffer buffer) {
        int child = buffer.getInt();
        int contour = buffer.getInt();
        return new ESVTNodeUnified(child, contour);
    }

    /**
     * Read node data from a ByteBuffer into this instance.
     * Reads exactly 8 bytes. Implements {@link SparseVoxelNode#readFrom}.
     */
    @Override
    public void readFrom(ByteBuffer buffer) {
        this.childDescriptor = buffer.getInt();
        this.contourDescriptor = buffer.getInt();
    }

    @Override
    public String toString() {
        return String.format("ESVTNode[child=0x%08X, contour=0x%08X, " +
                           "type=%d, childMask=%02X, leafMask=%02X, ptr=%d, far=%b]",
            childDescriptor, contourDescriptor,
            getTetType(), getChildMask(), getLeafMask(), getChildPtr(), isFar());
    }
}
