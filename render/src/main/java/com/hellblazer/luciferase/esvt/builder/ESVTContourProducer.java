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

import com.hellblazer.luciferase.esvt.core.ESVTContour;
import com.hellblazer.luciferase.geometry.Point3i;

import javax.vecmath.Vector3f;
import java.util.Arrays;
import java.util.List;

/**
 * Computes the contour of one ESVT surface leaf (Luciferase-r8jrw). A reader clips the ray to the contour's slab, so
 * the slab must hold every point of the source surface that lies in the leaf. The builder asks for a leaf's contour
 * as it finds the leaf and keeps only the value.
 *
 * <p><b>Triangle path</b> (the producer has the source triangles, {@code esvt build} of an {@code .obj} or
 * {@code .ply}). The triangles whose bounding box meets the leaf are clipped to the leaf's four planes. The leaf
 * normal is the area-weighted sum of the clipped pieces' normals, signed by the voxel normals when there are
 * any, quantised through {@link ESVTContour#encodeNormal}; the slab is the extent of the clipped pieces along the
 * decoded normal, centred on the plane the readers refine to, padded by {@link #slabPad} and rounded outward in
 * {@link ESVTContour#encodeBounds}. A leaf that holds a voxel but that no triangle touches, even at a vertex or along an edge of the closed leaf, gets
 * {@link #EMPTY_SLAB}, which no ray meets. The slab is skipped when it trims less than {@code contourError} of
 * the leaf's extent along the normal (this applies to a thin mesh slab as to a voxel slab), and when it is outside
 * the encodable range.
 *
 * <p><b>Voxel path</b> (no triangles: {@code .vox}, {@code .binvox}, the older overloads). A voxel is a surface
 * voxel when its normal is known: the caller's normal, or, with at least one empty 6-neighbour, the occupancy
 * gradient (the negated sum of the unit offsets to the occupied voxels in its 5x5x5 neighbourhood, weighted by one
 * over the squared distance). The leaf normal is the normalised sum of its surface voxels' normals, quantised. The
 * plane is half a lattice layer beyond the mean surface-voxel centre, {@code d = mean(p . n) + e},
 * {@code e = s * max|n_i| / 2}, clamped to the leaf's extent. The slab then widens, from that plane, to the
 * farthest projection of the boundary voxels' boxes grown by {@link #SURFACE_REACH} on every side, over every
 * voxel whose grown box meets the leaf: the voxels whose box meets it and those just outside it, which only the
 * grown box reaches in. It is padded and skipped as above, and a voxel input at a depth where the slab is wider
 * than the leaf gets no contour (the auto depth is such a depth).
 *
 * <p><b>Frame.</b> The plane is expressed in the frame of {@link ESVTContour}: relative to the tetrahedron's
 * anchor vertex, in units of the tetrahedron's size. All geometry uses the decoded (quantised) direction, and is
 * clamped and trimmed against the tetrahedron the readers draw for the leaf, which the builder passes in.
 *
 * <p>The triangle path works in reused buffers, so one producer serves one build on one thread.
 *
 * @author hal.hildebrand
 */
final class ESVTContourProducer {

    /** Tetree coordinates are integers below 2^21; the ESVT structure is read in the unit cube. */
    private static final float COORDINATE_RANGE = 1 << 21;

    private static final float EPSILON = 1e-6f;

    /**
     * How far past a boundary voxel's box the source surface may lie, in voxels: half a voxel, the distance from the
     * centre of an empty neighbour to the face it shares with a set voxel.
     */
    static final float SURFACE_REACH = 0.5f;

    private final List<Point3i> voxels;
    private final List<Vector3f> callerNormals;
    private final float contourError;
    private final float scale;
    private final float offsetX, offsetY, offsetZ;
    private final VoxelIndex occupied;
    private final Vector3f[] normals;
    private final boolean[] normalKnown;
    /** 0 not computed, 1 boundary voxel, 2 not. */
    private final byte[] boundary;
    private final double[] triangles;
    private int skippedByTrim;
    private int skippedOutOfRange;
    private int skippedNoTriangle;

    // Scratch of contourFromTriangles, reused for every leaf. The producer serves one build on one thread.
    private final double[][] planes = new double[4][4];
    private final double[][] tetFrame = new double[4][3];
    private final double[] clipIn = new double[3 * 64];
    private final double[] clipOut = new double[3 * 64];
    private double[] kept = new double[3 * 16 * 8];
    private int fromTriangles;

    /** A voxel input: no source triangles, so the slabs are the widened voxel slabs. */
    ESVTContourProducer(List<Point3i> voxels, List<Vector3f> callerNormals, float contourError,
                        float scale, float offsetX, float offsetY, float offsetZ) {
        this(voxels, callerNormals, contourError, scale, offsetX, offsetY, offsetZ, null);
    }

    /**
     * @param voxels        the input voxels
     * @param callerNormals one normal per voxel (null elements and zero vectors mean "none"), or null for none
     * @param contourError  minimum fraction of the tetrahedron's extent along the normal the slab must trim
     * @param scale         voxel spacing in tetree coordinates (voxel to tetree scale)
     * @param offsetX       voxel to tetree translation, x
     * @param offsetY       voxel to tetree translation, y
     * @param offsetZ       voxel to tetree translation, z
     * @param triangles     the source triangles in Tetree units, nine doubles each, or null for a voxel input
     */
    ESVTContourProducer(List<Point3i> voxels, List<Vector3f> callerNormals, float contourError,
                        float scale, float offsetX, float offsetY, float offsetZ, double[] triangles) {
        this.triangles = triangles;
        this.voxels = voxels;
        this.callerNormals = callerNormals;
        this.contourError = contourError;
        this.scale = scale;
        this.offsetX = offsetX;
        this.offsetY = offsetY;
        this.offsetZ = offsetZ;
        this.occupied = new VoxelIndex(voxels);
        this.normals = new Vector3f[voxels.size()];
        this.normalKnown = new boolean[voxels.size()];
        this.boundary = new byte[voxels.size()];
    }

    /**
     * The unit normal of a voxel, or null when it is not a surface voxel.
     */
    Vector3f voxelNormal(int voxelIndex) {
        if (!normalKnown[voxelIndex]) {
            normals[voxelIndex] = computeVoxelNormal(voxelIndex);
            normalKnown[voxelIndex] = true;
        }
        return normals[voxelIndex];
    }

    private Vector3f computeVoxelNormal(int voxelIndex) {
        if (callerNormals != null) {
            var given = callerNormals.get(voxelIndex);
            if (given != null && given.lengthSquared() > EPSILON * EPSILON) {
                var unit = new Vector3f(given);
                unit.normalize();
                return unit;
            }
        }
        var v = voxels.get(voxelIndex);
        if (!hasEmptyFaceNeighbour(v)) {
            return null;
        }
        float gx = 0, gy = 0, gz = 0;
        for (int dz = -2; dz <= 2; dz++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dx = -2; dx <= 2; dx++) {
                    if ((dx | dy | dz) == 0 || !occupied.contains(v.x + dx, v.y + dy, v.z + dz)) {
                        continue;
                    }
                    float d2 = dx * dx + dy * dy + dz * dz;
                    float w = 1.0f / (d2 * (float) Math.sqrt(d2));
                    gx -= dx * w;
                    gy -= dy * w;
                    gz -= dz * w;
                }
            }
        }
        var g = new Vector3f(gx, gy, gz);
        if (g.lengthSquared() < EPSILON * EPSILON) {
            return null;
        }
        g.normalize();
        return g;
    }

    private boolean hasEmptyFaceNeighbour(Point3i v) {
        return !occupied.contains(v.x + 1, v.y, v.z) || !occupied.contains(v.x - 1, v.y, v.z)
               || !occupied.contains(v.x, v.y + 1, v.z) || !occupied.contains(v.x, v.y - 1, v.z)
               || !occupied.contains(v.x, v.y, v.z + 1) || !occupied.contains(v.x, v.y, v.z - 1);
    }

    /** Leaves with a surface that got no contour because the slab trims less than {@code contourError}. */
    int skippedByTrim() {
        return skippedByTrim;
    }

    /** Leaves with a surface that got no contour because the slab is outside the encodable range (+-48). */
    int skippedOutOfRange() {
        return skippedOutOfRange;
    }

    /**
     * Compute the contour of a leaf tetrahedron.
     *
     * <p>Everything is measured in the leaf's own frame: from an anchor, in units of the cube edge. The voxels
     * are placed from {@code cell}, the anchor of the cell they fall in; the tetrahedron's extent comes from
     * {@code tetVerts}, measured from its own anchor. The builder draws every leaf as the tetrahedron its voxels are
     * in, so the two coincide (it counts the leaves for which they do not, and that count is 0).
     *
     * @param tetVerts     the leaf tetrahedron as the readers see it: four vertices in the unit cube, as
     *                     {@code float[12]} (v0.xyz ... v3.xyz); its anchor is the componentwise minimum and its
     *                     size the cube edge, which every tetrahedron of the tree spans
     * @param cellX        anchor of the cell the voxels fall in, unit cube, x
     * @param cellY        anchor of the cell, y
     * @param cellZ        anchor of the cell, z
     * @param voxelIndices indices of the input voxels in the leaf's cell
     * @return the encoded contour value (the same value fills each face slot), or 0 when the leaf gets none:
     *         it holds no surface voxel, the slab trims less than {@code contourError}, or the slab is outside the
     *         encodable range
     */
    int contourFor(float[] tetVerts, float cellX, float cellY, float cellZ, int[] voxelIndices) {
        return contourFor(tetVerts, cellX, cellY, cellZ, voxelIndices, null);
    }

    /**
     * As {@link #contourFor(float[], float, float, float, int[])}; when the producer has triangles, the slab comes
     * from the triangles in {@code triangleIndices} (those whose bounding box meets the leaf) clipped to the leaf,
     * and the voxels give only the sign of the normal. A leaf no triangle touches gets {@link #EMPTY_SLAB}; a triangle that only touches the closed leaf (an edge or a vertex it shares with the leaf) counts, because a ray in a face plane of the leaves enters the leaves that have that face and not those the surface only touches.
     */
    int contourFor(float[] tetVerts, float cellX, float cellY, float cellZ, int[] voxelIndices,
                   int[] triangleIndices) {
        var sum = new Vector3f();
        int surfaceCount = 0;
        for (int idx : voxelIndices) {
            var n = voxelNormal(idx);
            if (n != null) {
                sum.add(n);
                surfaceCount++;
            }
        }
        if (triangles != null) {
            return contourFromTriangles(tetVerts, sum, triangleIndices);
        }
        if (surfaceCount == 0 || sum.lengthSquared() < EPSILON * EPSILON) {
            return 0;
        }
        sum.normalize();

        // Work with the direction the readers will decode
        int encodedNormal = ESVTContour.encodeNormal(sum);
        var decoded = ESVTContour.decodeNormal(encodedNormal);
        float magnitude = decoded.length();
        if (magnitude < EPSILON) {
            return 0;
        }
        var n = new Vector3f(decoded);
        n.scale(1.0f / magnitude);

        // The tetrahedron in its own frame: anchor, size h, and extent [lo, hi] of n . u over its vertices
        float ax = Float.POSITIVE_INFINITY, ay = Float.POSITIVE_INFINITY, az = Float.POSITIVE_INFINITY;
        float bx = Float.NEGATIVE_INFINITY;
        for (int v = 0; v < 4; v++) {
            ax = Math.min(ax, tetVerts[3 * v]);
            ay = Math.min(ay, tetVerts[3 * v + 1]);
            az = Math.min(az, tetVerts[3 * v + 2]);
            bx = Math.max(bx, tetVerts[3 * v]);
        }
        float h = bx - ax;
        if (h <= 0.0f) {
            return 0;
        }
        float lo = Float.POSITIVE_INFINITY, hi = Float.NEGATIVE_INFINITY;
        for (int v = 0; v < 4; v++) {
            float p = n.x * (tetVerts[3 * v] - ax) / h + n.y * (tetVerts[3 * v + 1] - ay) / h
                      + n.z * (tetVerts[3 * v + 2] - az) / h;
            lo = Math.min(lo, p);
            hi = Math.max(hi, p);
        }
        if (hi - lo < EPSILON) {
            return 0;
        }

        // Surface plane and slab along n, in units of h from the anchor
        float spacing = scale / COORDINATE_RANGE / h;
        float e = 0.5f * spacing * Math.max(Math.abs(n.x), Math.max(Math.abs(n.y), Math.abs(n.z)));
        double meanProjection = 0;
        for (int idx : voxelIndices) {
            if (voxelNormal(idx) != null) {
                meanProjection += (n.x * (voxelX(idx) - cellX) + n.y * (voxelY(idx) - cellY)
                                   + n.z * (voxelZ(idx) - cellZ)) / h;
            }
        }
        float d = (float) (meanProjection / surfaceCount) + e;
        d = Math.max(lo, Math.min(hi, d));

        // The slab must hold every part of the surface inside the leaf, because a reader clips the ray to it. The
        // surface lies in the boxes of the boundary voxels, and, for a solid sampled at voxel centres, up to
        // SURFACE_REACH of a voxel past them (between the centre of a set voxel and the centre of an empty neighbour).
        // So the slab reaches, from the plane, to the farthest of the projections of the boundary voxels' boxes grown
        // by SURFACE_REACH on every side, over every voxel whose grown box meets the leaf: the voxels whose box meets
        // it (voxelIndices) and the ones whose box lies just outside it, which only the grown box reaches in.
        float pad = (float) slabPad(h);
        float needLo = Float.POSITIVE_INFINITY, needHi = Float.NEGATIVE_INFINITY;
        for (int idx : voxelIndices) {
            if (!isBoundaryVoxel(idx)) {
                continue;
            }
            float[] reach = grownProjection(voxels.get(idx), n, cellX, cellY, cellZ, h);
            needLo = Math.min(needLo, reach[0]);
            needHi = Math.max(needHi, reach[1]);
        }
        float width = widen(e, d, lo, hi, needLo, needHi) + pad;
        float trim = trimOf(d, width, lo, hi);
        // More voxels only widen the slab and so only lower the trim: a leaf already below the threshold stays so
        if (trim < contourError) {
            skippedByTrim++;
            return 0;
        }
        // The voxels outside the leaf that the surface reaches into it from
        var outer = voxelsReachingIn(tetVerts, voxelIndices);
        for (int idx : outer) {
            float[] reach = grownProjection(voxels.get(idx), n, cellX, cellY, cellZ, h);
            needLo = Math.min(needLo, reach[0]);
            needHi = Math.max(needHi, reach[1]);
        }
        if (outer.length > 0) {
            width = widen(e, d, lo, hi, needLo, needHi) + pad;
            trim = trimOf(d, width, lo, hi);
            if (trim < contourError) {
                skippedByTrim++;
                return 0;
            }
        }
        e = width;

        // The contour frame is exactly these units: n . u = pos with u from the anchor in units of h, and the
        // decoded normal has length `magnitude`
        float slabLo = magnitude * (d - e);
        float slabHi = magnitude * (d + e);
        if (slabLo < -ESVTContour.BOUND_RANGE || slabHi > ESVTContour.BOUND_RANGE) {
            skippedOutOfRange++;
            return 0;
        }
        return ESVTContour.encodeBounds(encodedNormal, slabLo, slabHi);
    }

    /** Slab half-width after reaching to the farthest need inside the leaf's extent [lo, hi]. */
    private static float widen(float e, float d, float lo, float hi, float needLo, float needHi) {
        if (needLo <= needHi) {
            return Math.max(e, Math.max(d - Math.max(needLo, lo), Math.min(needHi, hi) - d));
        }
        return e;
    }

    /** The fraction of the leaf's extent along the normal that the slab [d - e, d + e] trims away. */
    private static float trimOf(float d, float e, float lo, float hi) {
        float clippedWidth = Math.min(hi, d + e) - Math.max(lo, d - e);
        return 1.0f - clippedWidth / (hi - lo);
    }

    /**
     * The projection on {@code n} of the box of voxel {@code v} grown by {@link #SURFACE_REACH} on every side, in
     * units of {@code h} from the anchor of the cell: {lo, hi}.
     */
    private float[] grownProjection(Point3i v, Vector3f n, float cellX, float cellY, float cellZ, float h) {
        float[] axisLo = {boxEdge(v.x - SURFACE_REACH, offsetX) - cellX, boxEdge(v.y - SURFACE_REACH, offsetY) - cellY,
                          boxEdge(v.z - SURFACE_REACH, offsetZ) - cellZ};
        float[] axisHi = {boxEdge(v.x + 1 + SURFACE_REACH, offsetX) - cellX,
                          boxEdge(v.y + 1 + SURFACE_REACH, offsetY) - cellY,
                          boxEdge(v.z + 1 + SURFACE_REACH, offsetZ) - cellZ};
        float[] component = {n.x, n.y, n.z};
        float p0 = 0, p1 = 0;
        for (int a = 0; a < 3; a++) {
            float c0 = component[a] * axisLo[a] / h, c1 = component[a] * axisHi[a] / h;
            p0 += Math.min(c0, c1);
            p1 += Math.max(c0, c1);
        }
        return new float[] {p0, p1};
    }

    /**
     * The boundary voxels that are not in {@code known} and whose box, grown by {@link #SURFACE_REACH}, meets the
     * leaf: voxels the leaf touches across a face, an edge or a corner, or lies half a voxel from.
     */
    private int[] voxelsReachingIn(float[] tetVerts, int[] known) {
        var tet = new double[12];
        double lx = Double.MAX_VALUE, ly = Double.MAX_VALUE, lz = Double.MAX_VALUE;
        double hx = -Double.MAX_VALUE, hy = -Double.MAX_VALUE, hz = -Double.MAX_VALUE;
        for (int v = 0; v < 4; v++) {
            for (int a = 0; a < 3; a++) {
                tet[3 * v + a] = (double) tetVerts[3 * v + a] * COORDINATE_RANGE;
            }
            lx = Math.min(lx, tet[3 * v]);
            ly = Math.min(ly, tet[3 * v + 1]);
            lz = Math.min(lz, tet[3 * v + 2]);
            hx = Math.max(hx, tet[3 * v]);
            hy = Math.max(hy, tet[3 * v + 1]);
            hz = Math.max(hz, tet[3 * v + 2]);
        }
        int x0 = (int) Math.floor((lx - offsetX) / scale - SURFACE_REACH) - 1, x1 = (int) Math.floor((hx - offsetX) / scale + SURFACE_REACH) + 1;
        int y0 = (int) Math.floor((ly - offsetY) / scale - SURFACE_REACH) - 1, y1 = (int) Math.floor((hy - offsetY) / scale + SURFACE_REACH) + 1;
        int z0 = (int) Math.floor((lz - offsetZ) / scale - SURFACE_REACH) - 1, z1 = (int) Math.floor((hz - offsetZ) / scale + SURFACE_REACH) + 1;
        int[] found = new int[16];
        int count = 0;
        for (int z = z0; z <= z1; z++) {
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    int idx = occupied.indexOf(x, y, z);
                    if (idx < 0 || contains(known, idx) || !isBoundaryVoxel(idx)) {
                        continue;
                    }
                    if (!ESVTVoxelOverlap.overlaps(tet, (x - SURFACE_REACH) * scale + offsetX,
                                                   (y - SURFACE_REACH) * scale + offsetY,
                                                   (z - SURFACE_REACH) * scale + offsetZ,
                                                   (x + 1 + SURFACE_REACH) * scale + offsetX,
                                                   (y + 1 + SURFACE_REACH) * scale + offsetY,
                                                   (z + 1 + SURFACE_REACH) * scale + offsetZ)) {
                        continue;
                    }
                    if (count == found.length) {
                        found = Arrays.copyOf(found, 2 * count);
                    }
                    found[count++] = idx;
                }
            }
        }
        return count == found.length ? found : Arrays.copyOf(found, count);
    }

    private static boolean contains(int[] values, int value) {
        for (int v : values) {
            if (v == value) {
                return true;
            }
        }
        return false;
    }

    /** Open-addressing map from voxel coordinates to their index in the input list; no allocation per lookup. */
    private static final class VoxelIndex {
        private final int[] xs, ys, zs, indices;
        private final int mask;

        VoxelIndex(List<Point3i> voxels) {
            int capacity = Integer.highestOneBit(Math.max(16, voxels.size() * 2 - 1)) << 1;
            xs = new int[capacity];
            ys = new int[capacity];
            zs = new int[capacity];
            indices = new int[capacity];
            Arrays.fill(indices, -1);
            mask = capacity - 1;
            for (int i = 0; i < voxels.size(); i++) {
                var v = voxels.get(i);
                int slot = slot(v.x, v.y, v.z);
                while (indices[slot] >= 0 && !(xs[slot] == v.x && ys[slot] == v.y && zs[slot] == v.z)) {
                    slot = (slot + 1) & mask;
                }
                if (indices[slot] < 0) {
                    xs[slot] = v.x;
                    ys[slot] = v.y;
                    zs[slot] = v.z;
                    indices[slot] = i;
                }
            }
        }

        private int slot(int x, int y, int z) {
            int h = x * 0x9E3779B1 + y * 0x85EBCA6B + z * 0xC2B2AE35;
            h ^= h >>> 15;
            h *= 0x2C1B3C6D;
            h ^= h >>> 12;
            return h & mask;
        }

        int indexOf(int x, int y, int z) {
            int slot = slot(x, y, z);
            while (indices[slot] >= 0) {
                if (xs[slot] == x && ys[slot] == y && zs[slot] == z) {
                    return indices[slot];
                }
                slot = (slot + 1) & mask;
            }
            return -1;
        }

        boolean contains(int x, int y, int z) {
            return indexOf(x, y, z) >= 0;
        }
    }

    /**
     * Float error of a reader's plane test, in units of the unit cube (a plane distance), that the slab is padded
     * by. A reader computes {@code n . (origin - anchor)} in 32-bit floats for a ray origin up to 4 from the anchor.
     * That holds by construction, whatever the camera distance: a reader (CPU, kernel and shader) starts a ray
     * where it is when it enters the unit cube within 2 of the origin, so the origin is within 2 + 1.73 = 3.73 of
     * every anchor, and otherwise moves the origin to 0.25 before the entry, within 2 of every anchor
     * ({@code ESVTTraversal.REORIGIN_DISTANCE} and {@code REORIGIN_MARGIN}). The subtraction rounds each coordinate by at most 4 * 2^-24 = 2.4e-7,
     * and the three products and two sums round by at most 5 * 2^-24 of their size, which for a normal whose
     * components sum to at most 1.74 of its length and a difference of at most 4 is 5 * 6e-8 * 1.74 * 4 = 2.1e-6 in
     * the worst case (about 3e-7 for a typical one, the roundings not adding up). The bound used is 2e-6.
     */
    static final double FLOAT_PLANE_ERROR = 2e-6;

    /**
     * Padding of a slab, in units of the leaf's size {@code h} (an edge of its cube in the unit cube): 1e-4 of the
     * leaf, or the float error of a reader's plane test, {@link #FLOAT_PLANE_ERROR} over {@code h}, when that is
     * more. The error is in units of the unit cube, so a smaller leaf needs a larger fraction of itself: at depth 8
     * the floor is 5.1e-4 of the leaf, at depth 12 8.2e-3.
     */
    static double slabPad(double h) {
        return Math.max(1e-4, FLOAT_PLANE_ERROR / h);
    }

    /**
     * A voxel that may hold surface: one with an empty neighbour among its 26 (a face, edge or corner neighbour), or
     * one the caller gave a normal. A voxel of a shell mesh can have all six face neighbours set and still hold
     * surface (where two planes of the mesh meet), so the face neighbours alone do not decide it.
     */
    private boolean isBoundaryVoxel(int idx) {
        if (boundary[idx] == 0) {
            boundary[idx] = (byte) (voxelNormal(idx) != null || hasEmptyNeighbour(voxels.get(idx)) ? 1 : 2);
        }
        return boundary[idx] == 1;
    }

    private boolean hasEmptyNeighbour(Point3i v) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if ((dx | dy | dz) != 0 && !occupied.contains(v.x + dx, v.y + dy, v.z + dz)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** The unit-cube coordinate of voxel coordinate {@code i} (a fraction is a point inside a voxel) on one axis. */
    private float boxEdge(float i, float offset) {
        return (i * scale + offset) / COORDINATE_RANGE;
    }

    /**
     * The contour of a leaf that no source triangle touches: a slab along the x axis from 44 to 46 normal units, past
     * the 31 that any point of the tetrahedron reaches ({@code u} runs from 0 to 1 tet sizes on each axis and the
     * decoded normal is (31, 0, 0)). A reader that clips the ray to the slab finds no ray inside it and drops the leaf.
     */
    static final int EMPTY_SLAB = ESVTContour.encodeBounds(ESVTContour.encodeNormal(new Vector3f(1, 0, 0)), 44f, 46f);

    /** Leaves that hold voxels, have triangles, and none of them touches the closed leaf. */
    int skippedNoTriangle() {
        return skippedNoTriangle;
    }

    /** Leaves whose slab came from the source triangles. */
    int fromTriangles() {
        return fromTriangles;
    }

    /** Relative slack, in tetrahedron sizes, with which a triangle is clipped to the tetrahedron. */
    private static final double CLIP_SLACK = 1e-6;

    /**
     * The contour of a leaf from the source triangles: every triangle that reaches the leaf is clipped to the
     * tetrahedron, the leaf normal is the area-weighted mean of their normals, and the slab runs over the vertices
     * of the clipped polygons projected on the quantised normal. The slab therefore holds the part of the surface that
     * lies in the leaf, and no more than the quantisation of the contour value adds. {@code voxelNormalSum} fixes
     * only the sign (the side of the empty space) when the voxels name one.
     */
    private int contourFromTriangles(float[] tetVerts, Vector3f voxelNormalSum, int[] triangleIndices) {
        if (triangleIndices == null || triangleIndices.length == 0) {
            skippedNoTriangle++;
            return EMPTY_SLAB;
        }
        double ax = Double.POSITIVE_INFINITY, ay = Double.POSITIVE_INFINITY, az = Double.POSITIVE_INFINITY;
        double bx = Double.NEGATIVE_INFINITY;
        for (int v = 0; v < 4; v++) {
            ax = Math.min(ax, tetVerts[3 * v]);
            ay = Math.min(ay, tetVerts[3 * v + 1]);
            az = Math.min(az, tetVerts[3 * v + 2]);
            bx = Math.max(bx, tetVerts[3 * v]);
        }
        double h = bx - ax;
        if (h <= 0.0) {
            return 0;
        }
        // The four inward planes of the tetrahedron, in the leaf's own frame (anchor, units of h): unit normal and
        // offset, positive inside
        var tv = tetFrame;
        for (int v = 0; v < 4; v++) {
            tv[v][0] = (tetVerts[3 * v] - ax) / h;
            tv[v][1] = (tetVerts[3 * v + 1] - ay) / h;
            tv[v][2] = (tetVerts[3 * v + 2] - az) / h;
        }
        for (int f = 0; f < 4; f++) {
            var a = tv[(f + 1) % 4];
            var b = tv[(f + 2) % 4];
            var c = tv[(f + 3) % 4];
            double ux = b[0] - a[0], uy = b[1] - a[1], uz = b[2] - a[2];
            double vx = c[0] - a[0], vy = c[1] - a[1], vz = c[2] - a[2];
            double nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
            double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
            nx /= len;
            ny /= len;
            nz /= len;
            double d = -(nx * a[0] + ny * a[1] + nz * a[2]);
            double inside = nx * tv[f][0] + ny * tv[f][1] + nz * tv[f][2] + d;
            if (inside < 0) {
                nx = -nx;
                ny = -ny;
                nz = -nz;
                d = -d;
            }
            planes[f][0] = nx;
            planes[f][1] = ny;
            planes[f][2] = nz;
            planes[f][3] = d;
        }

        // Each triangle is clipped to the four planes of the closed tetrahedron in two reused buffers; the vertices of
        // the pieces that survive are kept in one flat array, for the slab's extent once the normal is known. A piece
        // can be a polygon, a segment or a point: a triangle that only touches the tetrahedron (along an edge shared
        // with the neighbouring leaves, or at a vertex) still has its contact in the closure of this leaf, and a ray
        // that runs in a face plane enters the leaves that have that face and not the ones that only touch it, so
        // the slab of every leaf whose closure holds a point of the surface must hold that point.
        int keptLen = 0;
        double sx = 0, sy = 0, sz = 0;       // area-weighted normals of the polygons
        double tx = 0, ty = 0, tz = 0;       // unit normals of the triangles that only touch
        boolean haveReference = false, haveTouchReference = false;
        double rx = 0, ry = 0, rz = 0, qx = 0, qy = 0, qz = 0;
        for (int t : triangleIndices) {
            var in = clipIn;
            var out = clipOut;
            for (int c = 0; c < 3; c++) {
                in[3 * c] = ((triangles[9 * t + 3 * c] / COORDINATE_RANGE) - ax) / h;
                in[3 * c + 1] = ((triangles[9 * t + 3 * c + 1] / COORDINATE_RANGE) - ay) / h;
                in[3 * c + 2] = ((triangles[9 * t + 3 * c + 2] / COORDINATE_RANGE) - az) / h;
            }
            // the triangle's own normal, for a piece with no area
            double ex = in[3] - in[0], ey = in[4] - in[1], ez = in[5] - in[2];
            double fx = in[6] - in[0], fy = in[7] - in[1], fz = in[8] - in[2];
            double tnx = ey * fz - ez * fy, tny = ez * fx - ex * fz, tnz = ex * fy - ey * fx;
            int count = 3;
            for (int f = 0; f < 4 && count >= 1; f++) {
                count = clip(in, count, planes[f], out);
                var swap = in;
                in = out;
                out = swap;
            }
            if (count < 1) {
                continue;
            }
            // area vector of the clipped polygon (a fan from vertex 0)
            double nx = 0, ny = 0, nz = 0;
            for (int i = 1; i + 1 < count; i++) {
                double ux = in[3 * i] - in[0], uy = in[3 * i + 1] - in[1], uz = in[3 * i + 2] - in[2];
                double vx = in[3 * i + 3] - in[0], vy = in[3 * i + 4] - in[1], vz = in[3 * i + 5] - in[2];
                nx += uy * vz - uz * vy;
                ny += uz * vx - ux * vz;
                nz += ux * vy - uy * vx;
            }
            if (keptLen + 3 * count > kept.length) {
                kept = java.util.Arrays.copyOf(kept, Math.max(2 * kept.length, keptLen + 3 * count));
            }
            System.arraycopy(in, 0, kept, keptLen, 3 * count);
            keptLen += 3 * count;
            double area2 = Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (area2 >= 1e-12) {
                if (!haveReference) {
                    haveReference = true;
                    rx = nx;
                    ry = ny;
                    rz = nz;
                }
                double sign = nx * rx + ny * ry + nz * rz < 0 ? -1 : 1;
                sx += sign * nx;
                sy += sign * ny;
                sz += sign * nz;
            } else {
                double tl = Math.sqrt(tnx * tnx + tny * tny + tnz * tnz);
                if (tl > 0) {
                    tnx /= tl;
                    tny /= tl;
                    tnz /= tl;
                    if (!haveTouchReference) {
                        haveTouchReference = true;
                        qx = tnx;
                        qy = tny;
                        qz = tnz;
                    }
                    double sign = tnx * qx + tny * qy + tnz * qz < 0 ? -1 : 1;
                    tx += sign * tnx;
                    ty += sign * tny;
                    tz += sign * tnz;
                }
            }
        }
        if (keptLen == 0) {
            skippedNoTriangle++;
            return EMPTY_SLAB;
        }
        double len = Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (len < 1e-12) {
            // only contact, no area: the normal of the triangles that touch
            sx = tx;
            sy = ty;
            sz = tz;
            len = Math.sqrt(sx * sx + sy * sy + sz * sz);
        }
        if (len < 1e-12) {
            skippedNoTriangle++;
            return 0;
        }
        var sum = new Vector3f((float) (sx / len), (float) (sy / len), (float) (sz / len));
        if (voxelNormalSum.lengthSquared() > EPSILON * EPSILON && sum.dot(voxelNormalSum) < 0) {
            sum.negate();
        }
        int encodedNormal = ESVTContour.encodeNormal(sum);
        var decoded = ESVTContour.decodeNormal(encodedNormal);
        float magnitude = decoded.length();
        if (magnitude < EPSILON) {
            return 0;
        }
        double nx = decoded.x / magnitude, ny = decoded.y / magnitude, nz = decoded.z / magnitude;

        double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
        for (int i = 0; i + 2 < keptLen; i += 3) {
            double p = nx * kept[i] + ny * kept[i + 1] + nz * kept[i + 2];
            lo = Math.min(lo, p);
            hi = Math.max(hi, p);
        }
        double pad = slabPad(h);
        lo -= pad;
        hi += pad;

        // extent of the tetrahedron along n, for the trim test
        double tetLo = Double.POSITIVE_INFINITY, tetHi = Double.NEGATIVE_INFINITY;
        for (int v = 0; v < 4; v++) {
            double p = nx * tv[v][0] + ny * tv[v][1] + nz * tv[v][2];
            tetLo = Math.min(tetLo, p);
            tetHi = Math.max(tetHi, p);
        }
        if (tetHi - tetLo < EPSILON) {
            return 0;
        }
        double clippedWidth = Math.min(tetHi, hi) - Math.max(tetLo, lo);
        double trim = 1.0 - clippedWidth / (tetHi - tetLo);
        if (trim < contourError) {
            skippedByTrim++;
            return 0;
        }
        double slabLo = magnitude * lo, slabHi = magnitude * hi;
        if (slabLo < -ESVTContour.BOUND_RANGE || slabHi > ESVTContour.BOUND_RANGE) {
            skippedOutOfRange++;
            return 0;
        }
        fromTriangles++;
        return ESVTContour.encodeBounds(encodedNormal, (float) slabLo, (float) slabHi);
    }

    /**
     * Sutherland-Hodgman against one plane, keeping what lies within {@link #CLIP_SLACK} of the inside. Writes the
     * polygon to {@code out} (room for {@code count + 1} vertices) and returns its vertex count.
     */
    private static int clip(double[] poly, int count, double[] plane, double[] out) {
        int n = 0;
        for (int i = 0; i < count; i++) {
            int j = (i + 1) % count;
            double di = dist(poly, i, plane), dj = dist(poly, j, plane);
            boolean in = di >= -CLIP_SLACK, jn = dj >= -CLIP_SLACK;
            if (in) {
                out[3 * n] = poly[3 * i];
                out[3 * n + 1] = poly[3 * i + 1];
                out[3 * n + 2] = poly[3 * i + 2];
                n++;
            }
            if (in != jn) {
                double t = Math.max(0.0, Math.min(1.0, di / (di - dj)));
                out[3 * n] = poly[3 * i] + t * (poly[3 * j] - poly[3 * i]);
                out[3 * n + 1] = poly[3 * i + 1] + t * (poly[3 * j + 1] - poly[3 * i + 1]);
                out[3 * n + 2] = poly[3 * i + 2] + t * (poly[3 * j + 2] - poly[3 * i + 2]);
                n++;
            }
        }
        return n;
    }

    private static double dist(double[] poly, int i, double[] plane) {
        return plane[0] * poly[3 * i] + plane[1] * poly[3 * i + 1] + plane[2] * poly[3 * i + 2] + plane[3];
    }

    // Voxel centres in the unit cube: voxel i is the box from its mapped point to the mapped point of i + 1, so its
    // centre is half a voxel past the mapped point (the voxel frame of ESVTBuilder)
    private float voxelX(int idx) {
        return ((voxels.get(idx).x + 0.5f) * scale + offsetX) / COORDINATE_RANGE;
    }

    private float voxelY(int idx) {
        return ((voxels.get(idx).y + 0.5f) * scale + offsetY) / COORDINATE_RANGE;
    }

    private float voxelZ(int idx) {
        return ((voxels.get(idx).z + 0.5f) * scale + offsetZ) / COORDINATE_RANGE;
    }
}
