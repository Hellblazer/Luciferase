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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Computes the contour of one ESVT surface leaf from the voxels that meet it (Luciferase-r8jrw).
 *
 * <p><b>Surface voxels and normals.</b> A voxel is a surface voxel when its normal is known. The caller may
 * supply a normal per voxel (it wins over the gradient, and marks the voxel as a surface voxel). Otherwise a voxel
 * with at least one empty 6-neighbour takes the occupancy gradient: the negated sum of the unit offsets to the
 * occupied voxels in its 5x5x5 neighbourhood, each weighted by one over its squared distance. That vector points
 * from the solid into the empty side. A voxel with all six neighbours occupied, or with a zero gradient, has no
 * normal.
 *
 * <p><b>Leaf normal.</b> The leaf takes the normalised sum of its surface voxels' unit normals, quantised through
 * {@link ESVTContour#encodeNormal}; all later geometry uses the decoded (quantised) direction, so what the
 * builder computes is what the readers see.
 *
 * <p><b>Surface plane.</b> Each surface voxel is a cube of side {@code s} (the voxel spacing). Along the leaf
 * normal {@code n} a lattice layer is about {@code s * max|n_i|} thick, so the plane is placed half a layer beyond
 * the mean surface-voxel centre: {@code d = mean(p . n) + e}, {@code e = s * max|n_i| / 2}. For an axis-aligned
 * face this is the face of the cube. {@code d} is clamped to the leaf tetrahedron's extent along {@code n}. The
 * slab is {@code [d - e, d + e]}, centred on the plane because the readers refine to the slab centre.
 *
 * <p><b>Trim.</b> The slab, clipped to the tetrahedron, covers some fraction of the tetrahedron's extent along
 * {@code n}; the contour is skipped when {@code 1 - fraction} is below {@code contourError}, and when the slab
 * does not fit the encodable range of the contour value.
 *
 * <p><b>Frame.</b> The plane is expressed in the frame of {@link ESVTContour}: relative to the tetrahedron's
 * anchor vertex, in units of the tetrahedron's size. The slab is clamped and trimmed against the tetrahedron the
 * readers draw for the leaf, which the builder passes in.
 *
 * @author hal.hildebrand
 */
final class ESVTContourProducer {

    /** Tetree coordinates are integers below 2^21; the ESVT structure is read in the unit cube. */
    private static final float COORDINATE_RANGE = 1 << 21;

    private static final float EPSILON = 1e-6f;

    private final List<Point3i> voxels;
    private final List<Vector3f> callerNormals;
    private final float contourError;
    private final float scale;
    private final float offsetX, offsetY, offsetZ;
    private final Set<Point3i> occupied;
    private final Vector3f[] normals;
    private final boolean[] normalKnown;
    private int skippedByTrim;
    private int skippedOutOfRange;

    /**
     * @param voxels        the input voxels
     * @param callerNormals one normal per voxel (null elements and zero vectors mean "none"), or null for none
     * @param contourError  minimum fraction of the tetrahedron's extent along the normal the slab must trim
     * @param scale         voxel spacing in tetree coordinates (voxel to tetree scale)
     * @param offsetX       voxel to tetree translation, x
     * @param offsetY       voxel to tetree translation, y
     * @param offsetZ       voxel to tetree translation, z
     */
    ESVTContourProducer(List<Point3i> voxels, List<Vector3f> callerNormals, float contourError,
                        float scale, float offsetX, float offsetY, float offsetZ) {
        this.voxels = voxels;
        this.callerNormals = callerNormals;
        this.contourError = contourError;
        this.scale = scale;
        this.offsetX = offsetX;
        this.offsetY = offsetY;
        this.offsetZ = offsetZ;
        this.occupied = new HashSet<>(voxels);
        this.normals = new Vector3f[voxels.size()];
        this.normalKnown = new boolean[voxels.size()];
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
                    if ((dx | dy | dz) == 0 || !occupied.contains(new Point3i(v.x + dx, v.y + dy, v.z + dz))) {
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
        return !occupied.contains(new Point3i(v.x + 1, v.y, v.z)) || !occupied.contains(new Point3i(v.x - 1, v.y, v.z))
               || !occupied.contains(new Point3i(v.x, v.y + 1, v.z)) || !occupied.contains(new Point3i(v.x, v.y - 1, v.z))
               || !occupied.contains(new Point3i(v.x, v.y, v.z + 1)) || !occupied.contains(new Point3i(v.x, v.y, v.z - 1));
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
        var sum = new Vector3f();
        int surfaceCount = 0;
        for (int idx : voxelIndices) {
            var n = voxelNormal(idx);
            if (n != null) {
                sum.add(n);
                surfaceCount++;
            }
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

        float clippedWidth = Math.min(hi, d + e) - Math.max(lo, d - e);
        float trim = 1.0f - clippedWidth / (hi - lo);
        if (trim < contourError) {
            skippedByTrim++;
            return 0;
        }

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
