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
    private final Set<Point3i> occupied;
    private final Vector3f[] normals;
    private final boolean[] normalKnown;
    /** 0 not computed, 1 boundary voxel, 2 not. */
    private final byte[] boundary;
    private final double[] triangles;
    private int skippedByTrim;
    private int skippedOutOfRange;
    private int skippedNoTriangle;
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
        this.occupied = new HashSet<>(voxels);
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
        return contourFor(tetVerts, cellX, cellY, cellZ, voxelIndices, null);
    }

    /**
     * As {@link #contourFor(float[], float, float, float, int[])}; when the producer has triangles, the slab comes
     * from the triangles in {@code triangleIndices} (those whose bounding box meets the leaf) clipped to the leaf,
     * and the voxels give only the sign of the normal. A leaf no triangle crosses gets {@link #EMPTY_SLAB}.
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
        // surface lies in the boxes of the boundary voxels that meet the leaf, and, for a solid sampled at voxel
        // centres, up to half a voxel past them (between the centre of a set voxel and the centre of an empty
        // neighbour). So the slab reaches, from the plane, to the farthest of the projections of those boxes grown by
        // SURFACE_REACH of a voxel on every side.
        float needLo = Float.POSITIVE_INFINITY, needHi = Float.NEGATIVE_INFINITY;
        for (int idx : voxelIndices) {
            if (!isBoundaryVoxel(idx)) {
                continue;
            }
            var v = voxels.get(idx);
            float p0 = 0, p1 = 0;
            float[] axisLo = {boxEdge(v.x - SURFACE_REACH, offsetX) - cellX, boxEdge(v.y - SURFACE_REACH, offsetY) - cellY,
                              boxEdge(v.z - SURFACE_REACH, offsetZ) - cellZ};
            float[] axisHi = {boxEdge(v.x + 1 + SURFACE_REACH, offsetX) - cellX,
                              boxEdge(v.y + 1 + SURFACE_REACH, offsetY) - cellY,
                              boxEdge(v.z + 1 + SURFACE_REACH, offsetZ) - cellZ};
            float[] component = {n.x, n.y, n.z};
            for (int a = 0; a < 3; a++) {
                float c0 = component[a] * axisLo[a] / h, c1 = component[a] * axisHi[a] / h;
                p0 += Math.min(c0, c1);
                p1 += Math.max(c0, c1);
            }
            needLo = Math.min(needLo, p0);
            needHi = Math.max(needHi, p1);
        }
        if (needLo <= needHi) {
            // only the part of the slab inside the tetrahedron matters
            e = Math.max(e, Math.max(d - Math.max(needLo, lo), Math.min(needHi, hi) - d));
        }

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
                    if ((dx | dy | dz) != 0 && !occupied.contains(new Point3i(v.x + dx, v.y + dy, v.z + dz))) {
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
     * The contour of a leaf that no source triangle crosses: a slab along the x axis from 44 to 46 normal units, past
     * the 31 that any point of the tetrahedron reaches ({@code u} runs from 0 to 1 tet sizes on each axis and the
     * decoded normal is (31, 0, 0)). A reader that clips the ray to the slab finds no ray inside it and drops the leaf.
     */
    static final int EMPTY_SLAB = ESVTContour.encodeBounds(ESVTContour.encodeNormal(new Vector3f(1, 0, 0)), 44f, 46f);

    /** Leaves that hold voxels, have triangles, and none of them crosses the leaf. */
    int skippedNoTriangle() {
        return skippedNoTriangle;
    }

    /** Leaves whose slab came from the source triangles. */
    int fromTriangles() {
        return fromTriangles;
    }

    /** Relative slack, in tetrahedron sizes, with which a triangle is clipped to the tetrahedron. */
    private static final double CLIP_SLACK = 1e-6;

    /** Padding of the slab past the farthest clipped vertex, in tetrahedron sizes. */
    private static final double SLAB_PAD = 1e-4;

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
        double[][] planes = new double[4][4];
        double[][] tv = new double[4][3];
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

        var polys = new java.util.ArrayList<double[]>();
        double sx = 0, sy = 0, sz = 0;
        double[] reference = null;
        for (int t : triangleIndices) {
            double[] poly = new double[3 * 12];
            int count = 3;
            for (int c = 0; c < 3; c++) {
                poly[3 * c] = ((triangles[9 * t + 3 * c] / COORDINATE_RANGE) - ax) / h;
                poly[3 * c + 1] = ((triangles[9 * t + 3 * c + 1] / COORDINATE_RANGE) - ay) / h;
                poly[3 * c + 2] = ((triangles[9 * t + 3 * c + 2] / COORDINATE_RANGE) - az) / h;
            }
            for (int f = 0; f < 4 && count >= 3; f++) {
                poly = clip(poly, count, planes[f]);
                count = poly.length / 3;
            }
            if (count < 3) {
                continue;
            }
            // area vector of the clipped polygon (a fan from vertex 0)
            double nx = 0, ny = 0, nz = 0;
            for (int i = 1; i + 1 < count; i++) {
                double ux = poly[3 * i] - poly[0], uy = poly[3 * i + 1] - poly[1], uz = poly[3 * i + 2] - poly[2];
                double vx = poly[3 * i + 3] - poly[0], vy = poly[3 * i + 4] - poly[1], vz = poly[3 * i + 5] - poly[2];
                nx += uy * vz - uz * vy;
                ny += uz * vx - ux * vz;
                nz += ux * vy - uy * vx;
            }
            double area2 = Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (area2 < 1e-12) {
                continue; // the triangle only touches the tetrahedron
            }
            polys.add(poly);
            if (reference == null) {
                reference = new double[] {nx, ny, nz};
            }
            double sign = nx * reference[0] + ny * reference[1] + nz * reference[2] < 0 ? -1 : 1;
            sx += sign * nx;
            sy += sign * ny;
            sz += sign * nz;
        }
        if (polys.isEmpty()) {
            skippedNoTriangle++;
            return EMPTY_SLAB;
        }
        double len = Math.sqrt(sx * sx + sy * sy + sz * sz);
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
        for (var poly : polys) {
            for (int i = 0; i + 2 < poly.length; i += 3) {
                double p = nx * poly[i] + ny * poly[i + 1] + nz * poly[i + 2];
                lo = Math.min(lo, p);
                hi = Math.max(hi, p);
            }
        }
        lo -= SLAB_PAD;
        hi += SLAB_PAD;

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

    /** Sutherland-Hodgman against one plane, keeping what lies within {@link #CLIP_SLACK} of the inside. */
    private static double[] clip(double[] poly, int count, double[] plane) {
        var out = new double[3 * (count + 1)];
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
        return java.util.Arrays.copyOf(out, 3 * n);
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
