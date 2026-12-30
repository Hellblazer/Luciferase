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
package com.hellblazer.luciferase.esvt.builder;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeConnectivity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Vector3f;
import java.util.*;

/**
 * Builds ESVT GPU-ready data structure from a Tetree spatial index or from voxels.
 *
 * <p><b>Tree shape (Luciferase-r8jrw).</b> The six tetrahedra of types 0-5 tile a cube, and a tetrahedron is
 * identified by its cell, its level and its type. The tree therefore has six roots, one per type, held as the child
 * slots of a <em>cube root</em> at node 0 (type {@link ESVTNodeUnified#CUBE_ROOT_TYPE}); slot {@code k} is the
 * type-{@code k} tetrahedron of the whole unit cube, and below each of them the nodes are its Bey subdivision, as in
 * the lucien Tetree. Every leaf is kept as the tetrahedron it was located in, with the type the point location gave
 * it; a node's type is checked against the type that its parent's type and its Morton child index derive (the
 * upward-walk tables of the Tetree), and a mismatch fails the build. The readers rebuild each node's geometry from
 * the cube root, so a leaf is drawn as the tetrahedron its voxels are in.
 *
 * <p>Nodes are allocated in a child-contiguous depth-first order (parent, then its Morton-ordered child block, then
 * each child's subtree) so child-pointer offsets stay subtree-local and far pointers stay rare. Each node is an 8-byte
 * ESVTNodeUnified with:
 * <ul>
 *   <li>Child mask (8 bits for Bey 8-way subdivision; 6 for the cube root)</li>
 *   <li>Leaf mask (8 bits)</li>
 *   <li>Child pointer (15 bits, relative offset, or a far-pointer index)</li>
 *   <li>Tetrahedron type (3 bits, 0-5, or 6 for the cube root)</li>
 * </ul>
 *
 * <p><b>Contours (Luciferase-r8jrw).</b> {@link #buildFromVoxels} also emits a contour for each surface leaf: a
 * slab around the estimated surface plane, expressed in the frame of {@link com.hellblazer.luciferase.esvt.core.ESVTContour}
 * (relative to the tetrahedron's anchor vertex, in units of its size). The surface normal is supplied by the
 * caller through the overload that takes normals, and is the occupancy gradient otherwise. The same slab fills all
 * four face slots of the node. Interior leaves, internal nodes and leaves whose slab trims less than
 * {@link #contourError()} get none, and {@link #build(Tetree)} emits none (a Tetree carries no voxel occupancy).
 * The geometry is documented on {@link ESVTContourProducer}.
 *
 * @author hal.hildebrand
 */
public class ESVTBuilder {

    private static final Logger log = LoggerFactory.getLogger(ESVTBuilder.class);

    /**
     * Default minimum trim: a contour is kept when its slab, clipped to the leaf tetrahedron, cuts away at least
     * this fraction of the tetrahedron's extent along the normal.
     */
    public static final float DEFAULT_CONTOUR_ERROR = 0.1f;

    /** A {@code contourError} at which no contour is ever emitted (a slab always has some width left). */
    public static final float NO_CONTOURS = 1.0f;

    /** Tetree coordinates are below 2^21; the contour pointer field holds 20 bits. */
    private static final int MAX_CONTOUR_PTR = (1 << 20) - 1;

    /** Tetree coordinates are integers below 2^21; the readers see the tree in the unit cube. */
    private static final float COORDINATE_RANGE = 1 << 21;

    /**
     * Default leaf budget of a voxel build. A leaf costs about 250 bytes while building (the maps that hold it) and 8
     * bytes in the result, so 3 million leaves is about 750 MB while building.
     */
    public static final int DEFAULT_MAX_LEAVES = 3_000_000;

    private final float contourError;

    private final int maxLeaves;

    /** Leaves of the most recent voxel build that the readers draw as another tetrahedron; see the getter. */
    private volatile int leavesDrawnElsewhere;

    /**
     * Test seam: called with the geometry the readers draw for each node and the leaves that hold voxels, after the
     * geometry is rebuilt and before the leaves drawn elsewhere are counted. A test moves the drawn tetrahedron of a
     * leaf to see the build handle one; the rebuild of a builder tree does not disagree with the descent, so no input
     * produces such a leaf otherwise.
     */
    @FunctionalInterface
    interface RenderedGeometryHook {
        void apply(float[][] rendered, boolean[] voxelLeaf);
    }

    volatile RenderedGeometryHook renderedGeometryHook;

    /** A builder with {@link #DEFAULT_CONTOUR_ERROR}. */
    public ESVTBuilder() {
        this(DEFAULT_CONTOUR_ERROR);
    }

    /**
     * @param contourError minimum fraction, in [0, 1], of a leaf tetrahedron's extent along the surface normal
     *                     that a contour's slab must cut away; contours that trim less are skipped.
     *                     {@link #NO_CONTOURS} (1.0) disables contours.
     */
    public ESVTBuilder(float contourError) {
        this(contourError, DEFAULT_MAX_LEAVES);
    }

    /**
     * @param contourError see {@link #ESVTBuilder(float)}
     * @param maxLeaves    the most leaves a voxel build may produce; past it the build fails with
     *                     {@link TreeTooLargeException}
     */
    public ESVTBuilder(float contourError, int maxLeaves) {
        if (!(contourError >= 0.0f && contourError <= 1.0f)) {
            throw new IllegalArgumentException("contourError must be in [0, 1], got: " + contourError);
        }
        if (maxLeaves < 1) {
            throw new IllegalArgumentException("maxLeaves must be at least 1, got: " + maxLeaves);
        }
        this.contourError = contourError;
        this.maxLeaves = maxLeaves;
    }

    /** The most leaves a voxel build may produce. */
    public int maxLeaves() {
        return maxLeaves;
    }

    /**
     * The shallowest depth at which a leaf is no wider than one voxel of a grid of {@code gridResolution} voxels
     * along its side. {@link #voxelFrame} maps the grid cube to 0.8 of the unit cube, so a voxel is
     * {@code 0.8 / grid} wide, and a leaf at depth {@code d} lies in a cell {@code 2^-d} wide:
     * {@code d = ceil(log2(grid / 0.8))}, at least 1 and at most {@link #MAX_DEPTH}.
     */
    public static int depthForVoxelPitch(int gridResolution) {
        if (gridResolution < 1) {
            throw new IllegalArgumentException("gridResolution must be at least 1, got: " + gridResolution);
        }
        int d = 1;
        // 2^-d <= 0.8 / grid  <=>  grid * 5 <= 4 * 2^d, in integers
        while (d < MAX_DEPTH && 5L * gridResolution > 4L * (1L << d)) {
            d++;
        }
        return d;
    }

    /** The deepest tree the Tetree's 21 levels allow. */
    public static final int MAX_DEPTH = 21;

    /**
     * A voxel build needs more leaves than the builder's budget: at the requested depth the leaves are small against
     * the voxels, and every voxel marks all the leaves its box meets, so the leaf count grows with each level: about
     * 6 times for a sphere shell at grid 40 (5,244 leaves at depth 4, 161,224 at 6, 1,043,672 at 7), and by no more
     * than 8 times, the growth of volume. Lower the depth, or the grid.
     */
    public static final class TreeTooLargeException extends IllegalStateException {
        private final int depth;
        private final int maxLeaves;

        TreeTooLargeException(int depth, int maxLeaves) {
            super("a depth of " + depth + " needs more than " + maxLeaves + " leaf tetrahedra; lower the depth");
            this.depth = depth;
            this.maxLeaves = maxLeaves;
        }

        /** The depth that was asked for. */
        public int depth() {
            return depth;
        }

        /** The budget that was passed. */
        public int maxLeaves() {
            return maxLeaves;
        }
    }

    /** The minimum trim a contour must reach to be emitted. */
    public float contourError() {
        return contourError;
    }

    /**
     * For the most recent {@code buildFromVoxels} on this builder: the number of voxel-holding leaves that the
     * readers draw as a different tetrahedron than the one the leaf is (a different cell or a different type). The
     * readers rebuild every node from the cube root, and this counts the leaves for which that rebuild disagrees with
     * the leaf's own cell and type; it is 0 when the tree is true to its voxels. The same number is in the build log.
     * The value belongs to the latest build on this instance; do not read it while another thread builds with it.
     */
    public int leavesDrawnElsewhere() {
        return leavesDrawnElsewhere;
    }

    /**
     * How a voxel list maps into the unit cube the readers see: {@code unit = (voxel * scale + offset) / 2^21}, in
     * the Tetree's integer coordinates scaled to 2^21. A voxel {@code i} is the box from its mapped point to the
     * mapped point of {@code i + 1} on each axis, so the grid {@code [0, g]} fills 80 percent of the cube (the grid cube
     * is centred; a model shorter than the grid on an axis sits at the low end of that axis, with the aspect ratio kept).
     */
    public record VoxelFrame(float scale, float offsetX, float offsetY, float offsetZ, int gridResolution) {

        /** The voxel's point in the Tetree's integer coordinates, as the float arithmetic the builder uses. */
        public float[] toTetreeCoordinates(Point3i voxel) {
            return new float[] {voxel.x * scale + offsetX, voxel.y * scale + offsetY, voxel.z * scale + offsetZ};
        }

        /** The voxel's point in the unit cube. */
        public float[] toUnitCube(Point3i voxel) {
            var t = toTetreeCoordinates(voxel);
            return new float[] {t[0] / COORDINATE_RANGE, t[1] / COORDINATE_RANGE, t[2] / COORDINATE_RANGE};
        }
    }

    /**
     * The frame {@code buildFromVoxels(voxels, maxDepth, gridResolution)} uses.
     *
     * @param voxels         the voxels (not empty)
     * @param gridResolution full grid size, or -1 for the bounding box of the voxels
     */
    public static VoxelFrame voxelFrame(List<Point3i> voxels, int gridResolution) {
        int minX, minY, minZ, maxX, maxY, maxZ;
        int effectiveGridResolution = gridResolution;
        if (gridResolution > 0) {
            // Use explicit grid bounds - preserves spatial relationships
            minX = minY = minZ = 0;
            maxX = maxY = maxZ = gridResolution - 1;
        } else {
            // Compute bounding box from actual voxels (legacy behavior)
            minX = minY = minZ = Integer.MAX_VALUE;
            maxX = maxY = maxZ = Integer.MIN_VALUE;
            for (var voxel : voxels) {
                minX = Math.min(minX, voxel.x);
                minY = Math.min(minY, voxel.y);
                minZ = Math.min(minZ, voxel.z);
                maxX = Math.max(maxX, voxel.x);
                maxY = Math.max(maxY, voxel.y);
                maxZ = Math.max(maxZ, voxel.z);
            }
            effectiveGridResolution = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ)) + 1;
        }

        float rangeX = maxX - minX + 1;
        float rangeY = maxY - minY + 1;
        float rangeZ = maxZ - minZ + 1;
        float maxRange = Math.max(rangeX, Math.max(rangeY, rangeZ));

        // Target range: use 80% of the coordinate space to leave margin
        int tetreeMaxCoord = (1 << 21) - 1;
        float targetMin = tetreeMaxCoord * 0.1f;
        float targetMax = tetreeMaxCoord * 0.9f;
        float targetRange = targetMax - targetMin;

        float scale = targetRange / maxRange;
        float offsetX = targetMin - minX * scale;
        float offsetY = targetMin - minY * scale;
        float offsetZ = targetMin - minZ * scale;

        // Center smaller dimensions within the target range
        offsetX += (targetRange - rangeX * scale) / 2.0f;
        offsetY += (targetRange - rangeY * scale) / 2.0f;
        offsetZ += (targetRange - rangeZ * scale) / 2.0f;
        return new VoxelFrame(scale, offsetX, offsetY, offsetZ, effectiveGridResolution);
    }

    /**
     * Build ESVT data from a Tetree.
     *
     * <p>Every leaf of the Tetree becomes a leaf of the ESVT, as the tetrahedron its key names (cell, level and
     * type); the nodes above it are its ancestors under the upward-walk tables, and the six level-0 tetrahedra hang
     * from the cube root. Pyramid-rooted tetrahedra ({@code Tet.minTetLevel() != Tet.NO_TET_ANCESTOR}) are not
     * supported; construction is deferred to Luciferase-q3p (RDR-012 D2 shallow-only-live contract) and fails loud in
     * {@link #computeMortonChildIndex}.
     *
     * @param tetree The source Tetree spatial index
     * @param <ID> Entity ID type
     * @param <Content> Content type
     * @return ESVTData ready for GPU transfer
     */
    public <ID extends EntityID, Content> ESVTData build(Tetree<ID, Content> tetree) {
        log.debug("Building ESVT from Tetree with {} entities", tetree.entityCount());
        var leaves = new ArrayList<Tet>();
        for (var key : tetree.getSortedSpatialIndices()) {
            leaves.add(Tet.tetrahedron(key));
        }
        return assemble(leaves, null, null, 0, null);
    }

    /**
     * Convenience method to build ESVT data directly from voxel coordinates.
     * Locates each voxel in the tetrahedron that holds it, then builds the ESVT from those leaves.
     *
     * <p><b>Coordinate Transformation:</b> Input voxels are automatically transformed
     * to the Tetree's coordinate space (which uses integer Morton coordinates up to 2^21).
     * The transformation maps the voxel bounding box to fill most of the coordinate space
     * while preserving aspect ratio. ESVT ray traversal then interprets this tree in
     * normalized [0,1] space.
     *
     * @param voxels   List of voxel coordinates (Point3i with x, y, z)
     * @param maxDepth Maximum tree depth (determines resolution)
     * @return ESVTData ready for GPU transfer
     */
    public ESVTData buildFromVoxels(List<Point3i> voxels, int maxDepth) {
        // Default: use voxel bounding box for scaling
        return buildFromVoxels(voxels, maxDepth, -1);
    }

    /**
     * Build ESVT from voxel coordinates with explicit grid resolution.
     *
     * <p>When gridResolution is positive, coordinates are scaled relative to
     * [0, gridResolution-1] bounds, preserving spatial relationships. When negative,
     * coordinates are scaled to fit the actual voxel bounding box (legacy behavior).
     *
     * <p>A voxel is a box: voxel {@code i} spans {@code [i * scale + offset, (i + 1) * scale + offset]} on each axis of
     * the Tetree coordinates (see {@link VoxelFrame}). Every tetrahedron of level {@code maxDepth} whose interior meets
     * the box of at least one voxel is a leaf (an exact separating-axis test, {@link ESVTVoxelOverlap}; touching is
     * not meeting), of whatever type: the six types tile the cell, so no one type holds every voxel. The leaves
     * therefore cover the union of the voxel boxes at every depth, and a depth finer than the voxels keeps the
     * voxels' resolution instead of leaving holes between them; a depth coarser than the voxels merges them, and the
     * leaves overhang the model by up to one leaf. The leaf count is bounded by {@link #maxLeaves()}: past it the build
     * fails with {@link TreeTooLargeException}.
     *
     * @param voxels         List of voxel coordinates (Point3i with x, y, z)
     * @param maxDepth       Maximum tree depth (determines resolution)
     * @param gridResolution Full grid size (e.g., 64 for 64x64x64), or -1 for auto
     * @return ESVTData ready for GPU transfer
     */
    public ESVTData buildFromVoxels(List<Point3i> voxels, int maxDepth, int gridResolution) {
        return buildFromVoxels(voxels, maxDepth, gridResolution, null);
    }

    /**
     * Build ESVT from voxel coordinates with explicit grid resolution and caller-supplied surface normals.
     *
     * <p>{@code normals} runs parallel to {@code voxels}. A non-null, non-zero entry is the unit-direction
     * (it is normalised here) of the surface at that voxel, pointing from the solid into the empty side, and wins
     * over the occupancy gradient; the voxel counts as a surface voxel whatever its neighbours. A null or zero
     * entry falls back to the gradient for that voxel. A null list means gradient normals throughout.
     *
     * @param voxels         List of voxel coordinates (Point3i with x, y, z)
     * @param maxDepth       The depth of the leaves (determines resolution), at least 1
     * @param gridResolution Full grid size, or -1 for auto
     * @param normals        One surface normal per voxel, or null
     * @return ESVTData ready for GPU transfer, with contours on its surface leaves
     * @throws IllegalArgumentException if {@code normals} is non-null and its size differs from {@code voxels}, or
     *                                  {@code maxDepth} is below 1 or above {@link #MAX_DEPTH}
     */
    public ESVTData buildFromVoxels(List<Point3i> voxels, int maxDepth, int gridResolution,
                                    List<Vector3f> normals) {
        return buildFromVoxels(voxels, maxDepth, gridResolution, normals, null);
    }

    /**
     * Build ESVT from voxel coordinates and the triangles of the surface they came from.
     *
     * <p>{@code triangles} holds nine floats per triangle (three vertices, x y z each) in the voxel grid's coordinates:
     * the frame {@code TriangleVoxelizer} voxelises in, where voxel {@code i} spans {@code [i, i + 1]}. Each leaf is
     * given the triangles that cross it, and its contour slab is the extent of those triangles inside the leaf along
     * the leaf's normal, so the slab holds the surface instead of the voxels that stand for it. Without triangles
     * ({@code null}, a voxel file) the slab is the voxel boxes' projection grown by half a voxel
     * ({@link ESVTContourProducer#SURFACE_REACH}).
     *
     * @param triangles nine floats per triangle in voxel-grid coordinates, or null
     * @see #buildFromVoxels(List, int, int, List)
     */
    public ESVTData buildFromVoxels(List<Point3i> voxels, int maxDepth, int gridResolution,
                                    List<Vector3f> normals, float[] triangles) {
        if (triangles != null && triangles.length % 9 != 0) {
            throw new IllegalArgumentException("triangles holds nine floats per triangle, got " + triangles.length);
        }
        if (normals != null && voxels != null && normals.size() != voxels.size()) {
            throw new IllegalArgumentException("normals must run parallel to voxels: " + normals.size()
                                               + " normals for " + voxels.size() + " voxels");
        }
        if (maxDepth < 1 || maxDepth > MAX_DEPTH) {
            throw new IllegalArgumentException("maxDepth must be between 1 and " + MAX_DEPTH + ", got: " + maxDepth);
        }
        leavesDrawnElsewhere = 0;
        if (voxels == null || voxels.isEmpty()) {
            log.warn("Empty voxel list, returning empty ESVT");
            return new ESVTData(new ESVTNodeUnified[0], 0, 0, 0, 0);
        }

        log.debug("Building ESVT from {} voxels at maxDepth {}, gridResolution {}",
                voxels.size(), maxDepth, gridResolution);

        var frame = voxelFrame(voxels, gridResolution);
        log.debug("Transforming voxels: scale={}, grid={}", frame.scale(), frame.gridResolution());

        // Each voxel marks every tetrahedron of the target level whose interior its box meets
        var leafVoxels = new LinkedHashMap<NodeId, int[]>();
        var leafTets = new LinkedHashMap<NodeId, Tet>();
        var placed = new boolean[voxels.size()];
        var tetreeTriangles = triangles == null || triangles.length == 0 ? null : triangleTetreeCoordinates(triangles, frame);
        ESVTContourProducer contourProducer = null;
        if (contourError < NO_CONTOURS) {
            contourProducer = new ESVTContourProducer(voxels, normals, contourError, frame.scale(),
                                                      frame.offsetX(), frame.offsetY(), frame.offsetZ(),
                                                      tetreeTriangles);
        }
        // The contour of a leaf is computed as the leaf is found, from the leaf's geometry as the readers draw it (the
        // floats descend works with), and only the encoded value is kept: a leaf's voxels and triangles are not
        // stored. leafVoxels holds, for each leaf, its first voxel and its contour.
        final var producer = contourProducer;
        enumerateLeaves(voxelBoxes(voxels, frame), voxels.size(), tetreeTriangles, maxDepth, (tet, drawn, type, level, meets, tris) -> {
            if (leafTets.size() >= maxLeaves) {
                throw new TreeTooLargeException(maxDepth, maxLeaves);
            }
            int ax = Integer.MAX_VALUE, ay = Integer.MAX_VALUE, az = Integer.MAX_VALUE;
            for (int v = 0; v < 4; v++) {
                ax = Math.min(ax, (int) tet[3 * v]);
                ay = Math.min(ay, (int) tet[3 * v + 1]);
                az = Math.min(az, (int) tet[3 * v + 2]);
            }
            var leaf = new Tet(ax, ay, az, (byte) level, (byte) type);
            var id = NodeId.of(leaf);
            leafTets.put(id, leaf);
            int contour = 0;
            if (producer != null) {
                contour = producer.contourFor(drawn, id.x() / COORDINATE_RANGE, id.y() / COORDINATE_RANGE,
                                              id.z() / COORDINATE_RANGE, meets, tris);
            }
            leafVoxels.put(id, new int[] {meets[0], contour});
            for (int idx : meets) {
                placed[idx] = true;
            }
        });
        int unlocated = 0;
        for (boolean p : placed) {
            if (!p) {
                unlocated++;
            }
        }
        if (unlocated > 0) {
            log.warn("{} of {} voxels lie outside the unit cube or meet no tetrahedron and are left out of the tree",
                     unlocated, voxels.size());
        }
        log.debug("{} voxels meet {} leaf tetrahedra", voxels.size() - unlocated, leafTets.size());

        var leaves = new ArrayList<>(leafTets.values());
        leafTets.clear(); // this frame stays on the stack through the assembly, and would keep the entries with it
        return assemble(leaves, leafVoxels, contourProducer, frame.gridResolution(), voxels);
    }

    /**
     * The triangles in Tetree units, nine doubles each: grid coordinate {@code g} maps to {@code g * scale + offset},
     * the arithmetic the voxel boxes use, so a triangle lies on the voxel boxes it was voxelised into.
     */
    private static double[] triangleTetreeCoordinates(float[] grid, VoxelFrame frame) {
        var out = new double[grid.length];
        for (int t = 0; t < grid.length / 9; t++) {
            for (int c = 0; c < 3; c++) {
                out[9 * t + 3 * c] = (double) grid[9 * t + 3 * c] * frame.scale() + frame.offsetX();
                out[9 * t + 3 * c + 1] = (double) grid[9 * t + 3 * c + 1] * frame.scale() + frame.offsetY();
                out[9 * t + 3 * c + 2] = (double) grid[9 * t + 3 * c + 2] * frame.scale() + frame.offsetZ();
            }
        }
        return out;
    }

    /**
     * Receives each leaf of {@link #descend}: its vertices in Tetree units and as the readers compute them (unit cube
     * floats, valid for the call only), type, level, the voxels that meet it, and the triangles whose bounding box
     * meets its own (empty when the build has no triangles).
     */
    @FunctionalInterface
    private interface LeafVisitor {
        void leaf(double[] tet, float[] drawn, int type, int level, int[] meets, int[] triangles);
    }

    /** The voxel boxes in Tetree units: lo.xyz then hi.xyz per voxel; the same float arithmetic as the frame. */
    private static double[] voxelBoxes(List<Point3i> voxels, VoxelFrame frame) {
        int n = voxels.size();
        var boxes = new double[6 * n];
        for (int i = 0; i < n; i++) {
            var v = voxels.get(i);
            // Voxel i spans [i * scale + offset, (i + 1) * scale + offset], and neighbours share the boundary value
            // exactly
            boxes[6 * i] = v.x * frame.scale() + frame.offsetX();
            boxes[6 * i + 1] = v.y * frame.scale() + frame.offsetY();
            boxes[6 * i + 2] = v.z * frame.scale() + frame.offsetZ();
            boxes[6 * i + 3] = (v.x + 1) * frame.scale() + frame.offsetX();
            boxes[6 * i + 4] = (v.y + 1) * frame.scale() + frame.offsetY();
            boxes[6 * i + 5] = (v.z + 1) * frame.scale() + frame.offsetZ();
        }
        return boxes;
    }

    /**
     * Top-down enumeration of the leaves: the tetrahedra of level {@code maxDepth} whose interior meets at least one
     * voxel box. Each node carries the voxels that meet it; a child keeps those of them that meet the child. The
     * geometry of every node is {@link ESVTChildGeometry#childVertices}, the code the readers draw with, so the
     * tetrahedron tested is the tetrahedron drawn.
     */
    private static void enumerateLeaves(double[] boxes, int voxelCount, double[] triangles, int maxDepth,
                                        LeafVisitor visitor) {
        var all = new int[voxelCount];
        for (int i = 0; i < voxelCount; i++) {
            all[i] = i;
        }
        var allTriangles = new int[triangles == null ? 0 : triangles.length / 9];
        for (int i = 0; i < allTriangles.length; i++) {
            allTriangles[i] = i;
        }
        var rootVerts = new float[12];
        for (int type = 0; type < 6; type++) {
            ESVTChildGeometry.cubeRootChildVertices(type, rootVerts);
            descend(rootVerts, type, 0, all, allTriangles, boxes, triangles, maxDepth, visitor);
        }
    }

    /** A triangle whose bounding box is within this many Tetree units of the tetrahedron's is kept. */
    private static final double TRIANGLE_REACH = 1.0;

    private static void descend(float[] verts, int type, int level, int[] candidates, int[] triangleCandidates,
                                double[] boxes, double[] triangles, int maxDepth, LeafVisitor visitor) {
        var tet = new double[12];
        for (int i = 0; i < 12; i++) {
            tet[i] = (double) verts[i] * COORDINATE_RANGE;
        }
        int kept = 0;
        var meeting = new int[candidates.length];
        for (int idx : candidates) {
            int o = 6 * idx;
            if (ESVTVoxelOverlap.overlaps(tet, boxes[o], boxes[o + 1], boxes[o + 2], boxes[o + 3], boxes[o + 4],
                                          boxes[o + 5])) {
                meeting[kept++] = idx;
            }
        }
        if (kept == 0) {
            return;
        }
        var meets = kept == meeting.length ? meeting : Arrays.copyOf(meeting, kept);
        // The triangles that may cross the tetrahedron: the bounding box test only, the producer clips exactly
        int[] crossing = triangleCandidates;
        if (triangles != null && triangleCandidates.length > 0) {
            double loX = Double.MAX_VALUE, loY = Double.MAX_VALUE, loZ = Double.MAX_VALUE;
            double hiX = -Double.MAX_VALUE, hiY = -Double.MAX_VALUE, hiZ = -Double.MAX_VALUE;
            for (int v = 0; v < 4; v++) {
                loX = Math.min(loX, tet[3 * v]);
                loY = Math.min(loY, tet[3 * v + 1]);
                loZ = Math.min(loZ, tet[3 * v + 2]);
                hiX = Math.max(hiX, tet[3 * v]);
                hiY = Math.max(hiY, tet[3 * v + 1]);
                hiZ = Math.max(hiZ, tet[3 * v + 2]);
            }
            loX -= TRIANGLE_REACH;
            loY -= TRIANGLE_REACH;
            loZ -= TRIANGLE_REACH;
            hiX += TRIANGLE_REACH;
            hiY += TRIANGLE_REACH;
            hiZ += TRIANGLE_REACH;
            var keptTriangles = new int[triangleCandidates.length];
            int count = 0;
            for (int t : triangleCandidates) {
                int o = 9 * t;
                double tx0 = Math.min(triangles[o], Math.min(triangles[o + 3], triangles[o + 6]));
                double tx1 = Math.max(triangles[o], Math.max(triangles[o + 3], triangles[o + 6]));
                if (tx1 < loX || tx0 > hiX) {
                    continue;
                }
                double ty0 = Math.min(triangles[o + 1], Math.min(triangles[o + 4], triangles[o + 7]));
                double ty1 = Math.max(triangles[o + 1], Math.max(triangles[o + 4], triangles[o + 7]));
                if (ty1 < loY || ty0 > hiY) {
                    continue;
                }
                double tz0 = Math.min(triangles[o + 2], Math.min(triangles[o + 5], triangles[o + 8]));
                double tz1 = Math.max(triangles[o + 2], Math.max(triangles[o + 5], triangles[o + 8]));
                if (tz1 < loZ || tz0 > hiZ) {
                    continue;
                }
                keptTriangles[count++] = t;
            }
            crossing = count == keptTriangles.length ? keptTriangles : Arrays.copyOf(keptTriangles, count);
        }
        if (level == maxDepth) {
            visitor.leaf(tet, verts, type, level, meets, crossing);
            return;
        }
        var child = new float[12];
        for (int m = 0; m < 8; m++) {
            ESVTChildGeometry.childVertices(verts, m, type, child);
            descend(child, ESVTChildGeometry.childType(type, m), level + 1, meets, crossing, boxes, triangles, maxDepth,
                    visitor);
        }
    }

    /**
     * The deepest depth, at most {@code maxDepth}, at which {@link #buildFromVoxels(List, int, int)} stays within
     * {@link #maxLeaves()}: the leaf count of a depth is the number of tetrahedra of that level that meet a voxel, and
     * it grows with the depth, so the depths are counted in turn (each count stops at the budget) until one does not
     * fit. The work is a little more than that of the build at the depth returned. Returns 0 when not even depth 1
     * fits (a budget under 48).
     *
     * @param voxels         the voxels (not empty)
     * @param maxDepth       the depth asked for, at least 1
     * @param gridResolution as for {@code buildFromVoxels}
     */
    public int deepestDepthWithinBudget(List<Point3i> voxels, int maxDepth, int gridResolution) {
        if (maxDepth > MAX_DEPTH) {
            throw new IllegalArgumentException("maxDepth must be at most " + MAX_DEPTH + ", got: " + maxDepth);
        }
        var boxes = voxelBoxes(voxels, voxelFrame(voxels, gridResolution));
        int fit = 0;
        for (int depth = 1; depth <= maxDepth; depth++) {
            var count = new int[1];
            int tried = depth;
            try {
                enumerateLeaves(boxes, voxels.size(), null, depth, (tet, drawn, type, level, meets, tris) -> {
                    if (++count[0] > maxLeaves) {
                        throw new TreeTooLargeException(tried, maxLeaves);
                    }
                });
            } catch (TreeTooLargeException e) {
                break;
            }
            fit = depth;
        }
        return fit;
    }

    /**
     * Identity of a node: its cell anchor, its level and its type. A cell holds six tetrahedra, one of each type,
     * so the type is part of the key; the cube root is the one node with level -1.
     */
    private record NodeId(int x, int y, int z, int level, int type) {
        static final NodeId CUBE = new NodeId(0, 0, 0, -1, ESVTNodeUnified.CUBE_ROOT_TYPE);

        static NodeId of(Tet tet) {
            return new NodeId(tet.x, tet.y, tet.z, tet.l(), tet.type());
        }
    }

    /**
     * A node while building. {@code leafTet} is the tetrahedron the node was located as, when it is a leaf of the
     * input (null for an ancestor and for the cube root). {@code mortonIdx} is the node's slot in its parent's child
     * mask: the Morton child index for a Bey child, the type for a child of the cube root.
     *
     * <p>Ancestors are known by their id alone. A level-0 tetrahedron of a type other than 0 is not a lucien
     * {@link Tet} (lucien's level 0 is the one type-0 root), but the id of one is all the builder needs.
     */
    private record NodeEntry(NodeId id, Tet leafTet, byte tetType, boolean isLeaf, NodeId parentId, int mortonIdx) {}

    /** The id one level up from {@code id}, by the upward-walk table {@code CID_TYPE_TO_PARENTTYPE} (level >= 1). */
    private static NodeId parentOf(NodeId id) {
        int cell = Constants.lengthAtLevel((byte) id.level());
        byte parentType = TetreeConnectivity.CID_TYPE_TO_PARENTTYPE[cubeIdOf(id)][id.type()];
        return new NodeId(id.x() & ~cell, id.y() & ~cell, id.z() & ~cell, id.level() - 1, parentType);
    }

    /** The position of the node's cell inside its parent's cell: bit {@code level} of each anchor coordinate. */
    private static int cubeIdOf(NodeId id) {
        int h = Constants.lengthAtLevel((byte) id.level());
        return ((id.x() & h) != 0 ? 1 : 0) | ((id.y() & h) != 0 ? 2 : 0) | ((id.z() & h) != 0 ? 4 : 0);
    }

    /**
     * The slot of a node in its parent's child mask. For a child of the cube root (level 0) that is its type; for
     * any other node it is the Morton (SFC) child index, which depends on the node's own type and on where its cell
     * sits in the parent's cell: {@code TYPE_CUBE_ID_TO_LOCAL_INDEX[type][cubeId]}.
     */
    private static int mortonIndexOf(NodeId id) {
        if (id.level() == 0) {
            return id.type();
        }
        return Constants.TYPE_CUBE_ID_TO_LOCAL_INDEX[id.type()][cubeIdOf(id)];
    }

    /**
     * The slot of a tetrahedron in its parent's child mask (see {@link #mortonIndexOf}), for a pure-Tetree
     * tetrahedron; a pyramid-rooted one fails loud.
     */
    // Package-private for direct unit testing of the pyramid-rooted precondition guard (Luciferase-rzn79).
    byte computeMortonChildIndex(Tet tet) {
        if (tet.minTetLevel() != Tet.NO_TET_ANCESTOR) {
            // Pyramid-rooted tet: the ancestor types are undefined above the tet/pyramid boundary
            // (deferred to Luciferase-q3p). Fail loud at the call site.
            throw new IllegalArgumentException(
            "ESVTBuilder.computeMortonChildIndex does not support pyramid-rooted tetrahedra: tet has "
            + "minTetLevel=" + tet.minTetLevel() + " (!= NO_TET_ANCESTOR). Pyramid ancestor-type "
            + "resolution is deferred to Luciferase-q3p.");
        }
        return (byte) mortonIndexOf(NodeId.of(tet));
    }

    /**
     * Fail loud when a node's own type is not the type its parent derives for that child slot (the
     * {@code TYPE_TO_TYPE_OF_CHILD_MORTON} table, or the slot index under the cube root).
     */
    // Package-private for direct unit testing.
    static void checkDerivedType(int parentType, int mortonIdx, int actualType) {
        int derived = ESVTChildGeometry.childType(parentType, mortonIdx);
        if (derived != actualType) {
            throw new IllegalStateException(
                "ESVTBuilder: a node of type " + actualType + " in slot " + mortonIdx + " of a parent of type "
                + parentType + " should have type " + derived + " by the child-type table. The tree would not match "
                + "the tetrahedra the readers rebuild from the cube root (Luciferase-r8jrw).");
        }
    }

    /**
     * Build the node entries: every leaf, its ancestors up to level 0, and the cube root above the level-0
     * tetrahedra. A tetrahedron that is a leaf and also an ancestor of another leaf is internal.
     */
    private Map<NodeId, NodeEntry> buildTree(Collection<Tet> leafTets) {
        var leafOf = new LinkedHashMap<NodeId, Tet>();
        var ids = new LinkedHashSet<NodeId>();
        // One instance of each parent id, which its children's entries share: a NodeId apiece for two million nodes is
        // tens of megabytes of a large build's peak
        var parents = new HashMap<NodeId, NodeId>();
        for (var leaf : leafTets) {
            computeMortonChildIndex(leaf); // fails loud on a pyramid-rooted tetrahedron
            var id = NodeId.of(leaf);
            leafOf.putIfAbsent(id, leaf);
            while (true) {
                boolean seen = !ids.add(id);
                if (id.level() == 0) {
                    parents.put(NodeId.CUBE, NodeId.CUBE);
                    break;
                }
                var parent = parentOf(id);
                parents.putIfAbsent(parent, parent);
                if (seen) {
                    break; // its ancestors are already in
                }
                id = parent;
            }
        }
        var nodes = new LinkedHashMap<NodeId, NodeEntry>();
        if (ids.isEmpty()) {
            return nodes;
        }
        nodes.put(NodeId.CUBE, new NodeEntry(NodeId.CUBE, null, ESVTNodeUnified.CUBE_ROOT_TYPE, false, null, 0));
        for (var id : ids) {
            var parentId = id.level() == 0 ? NodeId.CUBE : parents.get(parentOf(id));
            nodes.put(id, new NodeEntry(id, leafOf.get(id), (byte) id.type(), !parents.containsKey(id), parentId,
                                        mortonIndexOf(id)));
        }
        return nodes;
    }

    /**
     * The children of each node, sorted by slot.
     */
    private static Map<NodeId, List<NodeEntry>> childrenOf(Collection<NodeEntry> entries) {
        var children = new HashMap<NodeId, List<NodeEntry>>();
        for (var entry : entries) {
            if (entry.parentId != null) {
                children.computeIfAbsent(entry.parentId, k -> new ArrayList<>()).add(entry);
            }
        }
        for (var list : children.values()) {
            list.sort(Comparator.comparingInt(NodeEntry::mortonIdx));
        }
        return children;
    }

    /**
     * Lay nodes out child-contiguous: a parent is immediately followed by its slot-ordered child block, then
     * each child's subtree is emitted (depth-first). Siblings stay CONTIGUOUS in slot order (required by the
     * childMask + childPtr addressing), while child-pointer offsets stay subtree-local, so only a handful of
     * near-root nodes (whose earlier siblings have huge subtrees) need far pointers (Luciferase-yhue6). Parents always
     * precede their children. The cube root is node 0.
     */
    private List<NodeEntry> sortChildContiguous(Map<NodeId, NodeEntry> allNodes,
                                                Map<NodeId, List<NodeEntry>> children) {
        var result = new ArrayList<NodeEntry>(allNodes.size());
        var root = allNodes.get(NodeId.CUBE);
        result.add(root);
        var stack = new ArrayDeque<NodeEntry>();
        stack.push(root);
        while (!stack.isEmpty()) {
            var parent = stack.pop();
            var kids = children.get(parent.id);
            if (kids == null) {
                continue;
            }
            // Append this parent's children as a contiguous block, then recurse into them left-to-right (pushed in
            // reverse so child 0's subtree is laid out first, keeping its child block closest to it).
            result.addAll(kids);
            for (int j = kids.size() - 1; j >= 0; j--) {
                stack.push(kids.get(j));
            }
        }
        if (result.size() != allNodes.size()) {
            throw new IllegalStateException("Child-contiguous layout placed " + result.size() + " of "
                                            + allNodes.size() + " nodes");
        }
        return result;
    }

    /**
     * Build the data from the leaf tetrahedra.
     *
     * @param leafTets            the leaf tetrahedra
     * @param voxelIndicesOfLeaf  for each leaf, the first input voxel that meets it and its contour value (0: none),
     *                            as {@code {voxel, contour}}; null when the build has no voxels
     * @param contourProducer     computes leaf contours, or null for none
     * @param gridResolution      the original voxel grid resolution (0 when not from voxels)
     * @param voxels              the input voxels, or null
     */
    private ESVTData assemble(List<Tet> leafTets, Map<NodeId, int[]> voxelIndicesOfLeaf,
                              ESVTContourProducer contourProducer,
                              int gridResolution, List<Point3i> voxels) {
        // Phase 1: the node entries
        var allNodes = buildTree(leafTets);
        if (allNodes.isEmpty()) {
            log.warn("Empty tree, returning empty ESVT");
            return new ESVTData(new ESVTNodeUnified[0], 0, 0, 0, 0);
        }
        log.debug("After buildTree: {} nodes", allNodes.size());
        var children = childrenOf(allNodes.values());

        // Phase 2: lay nodes out child-contiguous
        var nodeList = sortChildContiguous(allNodes, children);
        var indexMap = new HashMap<NodeId, Integer>();
        for (int i = 0; i < nodeList.size(); i++) {
            indexMap.put(nodeList.get(i).id, i);
        }

        // Phase 3: types come from the tetrahedra; each is checked against what its parent derives
        for (var entry : nodeList) {
            if (entry.parentId != null) {
                checkDerivedType(nodeList.get(indexMap.get(entry.parentId)).tetType, entry.mortonIdx, entry.tetType);
            }
        }
        // nodeList holds every entry: the map they were built in is done with. A large build reaches its peak between
        // here and the contours (Luciferase-8znoq.73)
        allNodes.clear();

        // Phase 4: create ESVT nodes with pointers
        var buildResult = createNodes(nodeList, indexMap, children);
        children.clear();

        // Phase 5: statistics
        int leafCount = 0;
        int internalCount = 0;
        int maxDepth = 0;
        for (var entry : nodeList) {
            maxDepth = Math.max(maxDepth, entry.id.level());
            if (entry.isLeaf) {
                leafCount++;
            } else {
                internalCount++;
            }
        }

        if (voxelIndicesOfLeaf == null) {
            log.info("Built ESVT: {} nodes, depth {}, {} leaves, {} internal, {} far pointers",
                    buildResult.nodes.length, maxDepth, leafCount, internalCount, buildResult.farPointers.length);
            return new ESVTData(buildResult.nodes, new int[0], buildResult.farPointers,
                                ESVTNodeUnified.CUBE_ROOT_TYPE, maxDepth, leafCount, internalCount);
        }

        // Phase 6: collect leaf voxel positions
        int[] leafVoxelCoords = new int[leafCount * 3];
        int leafIdx = 0;
        for (var entry : nodeList) {
            if (entry.isLeaf) {
                var indices = voxelIndicesOfLeaf.get(entry.id);
                var voxel = indices == null ? null : voxels.get(indices[0]);
                if (voxel != null) {
                    leafVoxelCoords[leafIdx * 3] = voxel.x;
                    leafVoxelCoords[leafIdx * 3 + 1] = voxel.y;
                    leafVoxelCoords[leafIdx * 3 + 2] = voxel.z;
                } else {
                    log.warn("No voxel mapping found for leaf {}", entry.id);
                }
                leafIdx++;
            }
        }

        // Phase 7: the geometry the readers draw for each leaf, and the contours
        var drawnElsewhere = drawnAsAnotherTetrahedron(nodeList, indexMap, voxelIndicesOfLeaf);
        indexMap.clear();
        int voxelLeaves = 0;
        int elsewhere = 0;
        for (int i = 0; i < nodeList.size(); i++) {
            var entry = nodeList.get(i);
            if (entry.isLeaf && voxelIndicesOfLeaf.containsKey(entry.id)) {
                voxelLeaves++;
                if (drawnElsewhere[i]) {
                    elsewhere++;
                }
            }
        }
        leavesDrawnElsewhere = elsewhere;
        int[] contours = new int[0];
        if (contourProducer != null) {
            contours = attachContours(nodeList, buildResult.nodes, voxelIndicesOfLeaf, contourProducer,
                                      voxelLeaves, elsewhere, drawnElsewhere);
        } else {
            log.info("Leaves: {} hold voxels; {} of them are drawn as a different tetrahedron than the one their voxels "
                     + "are in", voxelLeaves, elsewhere);
        }

        log.info("Built ESVT with voxel tracking: {} nodes, depth {}, {} leaves, {} internal, grid={}, {} far pointers, "
                 + "{} contour values", buildResult.nodes.length, maxDepth, leafCount, internalCount, gridResolution,
                 buildResult.farPointers.length, contours.length);

        return new ESVTData(buildResult.nodes, contours, buildResult.farPointers,
                            ESVTNodeUnified.CUBE_ROOT_TYPE, maxDepth, leafCount, internalCount,
                            gridResolution, leafVoxelCoords);
    }

    /**
     * The geometry each node has for the readers, rebuilt top-down exactly as the traversal does: the six cube-root
     * children from the standard simplices, every other node by Bey subdivision of its parent.
     */
    private static float[][] renderedGeometry(List<NodeEntry> nodeList, Map<NodeId, Integer> indexMap) {
        var rendered = new float[nodeList.size()][];
        for (int i = 0; i < nodeList.size(); i++) {
            var entry = nodeList.get(i);
            var verts = new float[12];
            if (entry.parentId != null) {
                var parentIdx = indexMap.get(entry.parentId);
                ESVTChildGeometry.childVertices(rendered[parentIdx], entry.mortonIdx,
                                                nodeList.get(parentIdx).tetType, verts);
            }
            rendered[i] = verts;
        }
        return rendered;
    }

    /**
     * For each node, whether it is a leaf with voxels that the readers draw as another tetrahedron than its own. The
     * drawn geometry, twelve floats a node, is this method's alone, so that a large build no longer holds it while it
     * attaches the contours.
     */
    private boolean[] drawnAsAnotherTetrahedron(List<NodeEntry> nodeList, Map<NodeId, Integer> indexMap,
                                                Map<NodeId, int[]> voxelIndicesOfLeaf) {
        var rendered = renderedGeometry(nodeList, indexMap);
        var hook = renderedGeometryHook;
        if (hook != null) {
            var voxelLeaf = new boolean[nodeList.size()];
            for (int i = 0; i < voxelLeaf.length; i++) {
                voxelLeaf[i] = nodeList.get(i).isLeaf && voxelIndicesOfLeaf.containsKey(nodeList.get(i).id);
            }
            hook.apply(rendered, voxelLeaf);
        }
        var elsewhere = new boolean[nodeList.size()];
        for (int i = 0; i < nodeList.size(); i++) {
            var entry = nodeList.get(i);
            elsewhere[i] = entry.isLeaf && voxelIndicesOfLeaf.containsKey(entry.id)
                           && !drawnAsOwnTetrahedron(rendered[i], entry.leafTet);
        }
        return elsewhere;
    }

    /** True when the four drawn vertices are the four vertices of the leaf's own tetrahedron (any order). */
    private static boolean drawnAsOwnTetrahedron(float[] drawn, Tet tet) {
        var own = tet.coordinates();
        float tolerance = 1e-3f * tet.length() / COORDINATE_RANGE;
        for (int v = 0; v < 4; v++) {
            boolean found = false;
            for (var c : own) {
                if (Math.abs(drawn[3 * v] - c.x / COORDINATE_RANGE) <= tolerance
                    && Math.abs(drawn[3 * v + 1] - c.y / COORDINATE_RANGE) <= tolerance
                    && Math.abs(drawn[3 * v + 2] - c.z / COORDINATE_RANGE) <= tolerance) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    /**
     * Give each surface leaf its contour: the same slab in all four face slots, mask 0xF. Leaves whose contour has
     * the same value share one block of four slots. Internal nodes, interior leaves and leaves whose contour is
     * skipped keep an empty mask.
     *
     * <p>The contours were computed as the leaves were found, against the tetrahedron the readers draw for the leaf:
     * the contour frame is that tetrahedron's anchor and size, and the voxels are placed from its cell. Here each
     * non-zero value is given its block. A leaf the readers draw as another tetrahedron than the one the contour was
     * computed against gets no contour and no stamp.
     *
     * @return the contour array: four values per distinct contour, in the order the blocks were first used
     */
    private int[] attachContours(List<NodeEntry> nodeList, ESVTNodeUnified[] nodes,
                                 Map<NodeId, int[]> voxelIndicesOfLeaf, ESVTContourProducer producer,
                                 int voxelLeaves, int drawnElsewhere, boolean[] drawnAsAnotherTetrahedron) {
        var values = new ArrayList<Integer>();
        // A contour fills four identical slots, so leaves with the same value share one block
        var blockOf = new HashMap<Integer, Integer>();
        boolean exhausted = false;
        int contoured = 0;
        for (int i = 0; i < nodeList.size(); i++) {
            var entry = nodeList.get(i);
            if (!entry.isLeaf) {
                continue;
            }
            var indices = voxelIndicesOfLeaf.get(entry.id);
            if (indices == null) {
                continue;
            }
            int contour = indices[1];
            if (contour == 0 || drawnAsAnotherTetrahedron[i]) {
                // a leaf the readers draw as another tetrahedron has its contour in the wrong frame: none, no stamp
                continue;
            }
            var block = blockOf.get(contour);
            if (block == null) {
                if (values.size() > MAX_CONTOUR_PTR) {
                    exhausted = true;
                    continue;
                }
                block = values.size();
                blockOf.put(contour, block);
                for (int face = 0; face < 4; face++) {
                    values.add(contour);
                }
            }
            nodes[i].setContourPtr(block);
            nodes[i].setContourMask(0xF);
            nodes[i].setContourClip(true);
            contoured++;
        }
        log.info("Contours: {} leaves hold voxels; {} of them are drawn as a different tetrahedron than the one their "
                 + "voxels are in; {} leaves got a contour, sharing {} blocks; "
                 + "{} surface leaves skipped for a plane outside +-48 normal units, {} for trimming less than "
                 + "contourError; {} slabs from source triangles, {} leaves no triangle touches",
                 voxelLeaves, drawnElsewhere, contoured, values.size() / 4, producer.skippedOutOfRange(),
                 producer.skippedByTrim(), producer.fromTriangles(), producer.skippedNoTriangle());
        if (exhausted) {
            log.warn("Contour pointer space (20 bits) exhausted at {} values; later surface leaves have no contour",
                     values.size());
        }
        return values.stream().mapToInt(Integer::intValue).toArray();
    }

    /** Maximum child pointer value that fits in 15 bits */
    private static final int MAX_CHILD_PTR = (1 << 15) - 1; // 32767

    /** Result of createNodes containing both nodes and any far pointers needed */
    private record NodeBuildResult(ESVTNodeUnified[] nodes, int[] farPointers) {}

    /**
     * Create ESVT nodes from collected entries.
     *
     * <p>Children are stored contiguously in slot order.</p>
     *
     * <p>When child pointers exceed 15 bits (32767), far pointers are used:
     * the actual pointer is stored in a separate array and the node's childPtr
     * becomes an index into that array with the far flag set.</p>
     *
     * @param nodeList List of node entries in child-contiguous order (parents precede their children)
     * @param indexMap Map from node id to node index
     * @param childrenOf Children of each node, sorted by slot
     * @return NodeBuildResult containing nodes and any far pointers needed
     */
    private NodeBuildResult createNodes(List<NodeEntry> nodeList, Map<NodeId, Integer> indexMap,
                                        Map<NodeId, List<NodeEntry>> childrenOf) {
        var nodes = new ESVTNodeUnified[nodeList.size()];
        var farPointersList = new ArrayList<Integer>();

        for (int i = 0; i < nodeList.size(); i++) {
            var entry = nodeList.get(i);
            var node = new ESVTNodeUnified(entry.tetType);

            if (!entry.isLeaf) {
                int childMask = 0;
                int leafMask = 0;
                int minChildIdx = Integer.MAX_VALUE;

                var kids = childrenOf.get(entry.id);
                if (kids != null) {
                    for (var child : kids) {
                        int childIdxInArray = indexMap.get(child.id);
                        childMask |= (1 << child.mortonIdx);
                        minChildIdx = Math.min(minChildIdx, childIdxInArray);
                        if (child.isLeaf) {
                            leafMask |= (1 << child.mortonIdx);
                        }
                    }
                }

                node.setChildMask(childMask);
                node.setLeafMask(leafMask);

                if (minChildIdx != Integer.MAX_VALUE) {
                    // Relative offset from the current node index. The child-contiguous layout keeps children
                    // after their parent, so this is always >= 1 and stays subtree-local (Luciferase-yhue6).
                    int relativeOffset = minChildIdx - i;

                    if (relativeOffset <= MAX_CHILD_PTR) {
                        node.setChildPtr(relativeOffset);
                    } else {
                        // Far pointer: the actual offset goes in a side array; the node stores the far-array INDEX
                        // in its 15-bit child-ptr field. That index must itself fit in 15 bits, so the far table is
                        // capped at MAX_CHILD_PTR entries. Fail loud and attributable if a pathologically wide tree
                        // exhausts it, rather than surfacing the opaque setChildPtr overflow (Luciferase-yhue6).
                        int farIndex = farPointersList.size();
                        if (farIndex > MAX_CHILD_PTR) {
                            throw new IllegalStateException(
                                "ESVT far-pointer table overflow: " + (farIndex + 1) + " far pointers needed but the "
                                + "15-bit far index caps at " + MAX_CHILD_PTR + ". The tree is too wide for the "
                                + "current far-pointer encoding (node " + i + ", relativeOffset " + relativeOffset
                                + "). A wider far index or a paged layout is required for models this large.");
                        }
                        farPointersList.add(relativeOffset);
                        node.setChildPtr(farIndex);
                        node.setFar(true);
                        log.debug("Node {} using far pointer: farIdx={} -> relativeOffset={}",
                            i, farIndex, relativeOffset);
                    }
                }
            } else {
                node.setLeafMask(0xFF);
                node.setChildMask(0);
            }

            nodes[i] = node;
        }

        int[] farPointers = farPointersList.stream().mapToInt(Integer::intValue).toArray();
        if (farPointers.length > 0) {
            log.info("Created {} far pointers for large tree", farPointers.length);
        }

        return new NodeBuildResult(nodes, farPointers);
    }
}
