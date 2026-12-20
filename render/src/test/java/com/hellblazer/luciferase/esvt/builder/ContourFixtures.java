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
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.lucien.tetree.Tet;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shapes and coordinate helpers shared by the ESVT contour tests (Luciferase-r8jrw).
 *
 * <p>{@link #scale()} and {@link #offset()} reproduce the voxel to tetree transform of
 * {@code ESVTBuilder.buildFromVoxels(voxels, depth, gridResolution)} for an explicit grid resolution, so a test can
 * place an analytic surface in the same unit cube the traversal reads.
 */
public final class ContourFixtures {

    /** Tetree coordinates are integers below 2^21; the traversal reads the unit cube. */
    public static final float COORDINATE_RANGE = 1 << 21;

    private final int grid;
    private final float scale;
    private final float offset;

    public ContourFixtures(int gridResolution) {
        this.grid = gridResolution;
        // Same float arithmetic as ESVTBuilder.buildFromVoxels with an explicit grid resolution
        int tetreeMaxCoord = (1 << 21) - 1;
        float targetMin = tetreeMaxCoord * 0.1f;
        float targetMax = tetreeMaxCoord * 0.9f;
        float targetRange = targetMax - targetMin;
        float maxRange = gridResolution;
        this.scale = targetRange / maxRange;
        float off = targetMin - 0 * scale;
        off += (targetRange - maxRange * scale) / 2.0f;
        this.offset = off;
    }

    public int grid() {
        return grid;
    }

    /** Voxel spacing in tetree coordinates. */
    public float scale() {
        return scale;
    }

    /** Voxel to tetree translation (the same on every axis for an explicit grid). */
    public float offset() {
        return offset;
    }

    /** Voxel spacing in the unit cube. */
    public float spacing() {
        return scale / COORDINATE_RANGE;
    }

    /** One coordinate of a voxel centre in the unit cube. */
    public float unit(int voxelCoordinate) {
        return (voxelCoordinate * scale + offset) / COORDINATE_RANGE;
    }

    /** The leaf tetrahedron a voxel falls in, at {@code level}. */
    public Tet tetOf(Point3i voxel, int level) {
        return Tet.locatePointS0Tree(voxel.x * scale + offset, voxel.y * scale + offset, voxel.z * scale + offset,
                                     (byte) level);
    }

    /** The four vertices of {@code tet} in the unit cube, as the producer takes them: float[12]. */
    public static float[] verts(Tet tet) {
        var v = new float[12];
        var c = tet.coordinates();
        for (int i = 0; i < 4; i++) {
            v[3 * i] = c[i].x / COORDINATE_RANGE;
            v[3 * i + 1] = c[i].y / COORDINATE_RANGE;
            v[3 * i + 2] = c[i].z / COORDINATE_RANGE;
        }
        return v;
    }

    /** The anchor of the cell of {@code tet} in the unit cube. */
    public static float[] cell(Tet tet) {
        return new float[] { tet.x / COORDINATE_RANGE, tet.y / COORDINATE_RANGE, tet.z / COORDINATE_RANGE };
    }

    /** Voxel indices grouped by the leaf tetrahedron they fall in; the key is "x,y,z,level". */
    public Map<String, List<Integer>> groupByLeaf(List<Point3i> voxels, int level) {
        var groups = new HashMap<String, List<Integer>>();
        for (int i = 0; i < voxels.size(); i++) {
            var tet = tetOf(voxels.get(i), level);
            groups.computeIfAbsent(key(tet), k -> new ArrayList<>()).add(i);
        }
        return groups;
    }

    public static String key(Tet tet) {
        return tet.x + "," + tet.y + "," + tet.z + "," + tet.l();
    }

    /** All voxels of the box [x0,x1) x [y0,y1) x [z0,z1). */
    public static List<Point3i> block(int x0, int x1, int y0, int y1, int z0, int z1) {
        var voxels = new ArrayList<Point3i>();
        for (int z = z0; z < z1; z++) {
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        return voxels;
    }

    /** All voxels whose centre lies within {@code radius} voxels of (cx, cy, cz). */
    public static List<Point3i> sphere(int cx, int cy, int cz, float radius) {
        var voxels = new ArrayList<Point3i>();
        int r = (int) Math.ceil(radius);
        for (int z = cz - r; z <= cz + r; z++) {
            for (int y = cy - r; y <= cy + r; y++) {
                for (int x = cx - r; x <= cx + r; x++) {
                    float dx = x - cx, dy = y - cy, dz = z - cz;
                    if (dx * dx + dy * dy + dz * dz <= radius * radius) {
                        voxels.add(new Point3i(x, y, z));
                    }
                }
            }
        }
        return voxels;
    }

    /**
     * Decode a contour into the plane it describes in the unit cube: the direction of its decoded normal and the
     * offset {@code n . x} of the plane (the centre of the slab) for the tetrahedron {@code tet}.
     *
     * @return {nx, ny, nz, offset}
     */
    public static float[] plane(int contour, Tet tet) {
        var decoded = ESVTContour.decodeNormal(contour);
        float magnitude = decoded.length();
        var n = new Vector3f(decoded);
        n.scale(1.0f / magnitude);
        float h = tet.length() / COORDINATE_RANGE;
        float pos = ESVTContour.decodePosThick(contour)[0];
        float anchorDot = n.x * (tet.x / COORDINATE_RANGE) + n.y * (tet.y / COORDINATE_RANGE)
                          + n.z * (tet.z / COORDINATE_RANGE);
        return new float[] { n.x, n.y, n.z, anchorDot + pos / magnitude * h };
    }

    /** The height z at which {@code plane} (from {@link #plane}) passes over the point (x, y). */
    public static float heightAt(float[] plane, float x, float y) {
        return (plane[3] - plane[0] * x - plane[1] * y) / plane[2];
    }

    /** The width of the slab of {@code contour}, as a distance in the unit cube, for the tetrahedron {@code tet}. */
    public static float slabWidth(int contour, Tet tet) {
        float magnitude = ESVTContour.decodeNormal(contour).length();
        float h = tet.length() / COORDINATE_RANGE;
        return ESVTContour.decodePosThick(contour)[1] / magnitude * h;
    }

    // ---- hand-built structure: a type-0 root with one leaf child ----

    /** Height of the plane in {@link #leafWithHorizontalPlane}, in leaf-size units above the leaf's anchor. */
    public static final float LEAF_PLANE = 0.5f;
    /** Half the slab thickness of that plane, in leaf-size units. */
    public static final float LEAF_HALF_SLAB = 0.05f;

    /**
     * A type-0 root holding one leaf child at Morton index {@code morton}. Its geometry is exactly what the readers
     * rebuild by Bey subdivision, so a contour placed against it tests the readers and not the builder. With
     * {@code withContour} the leaf carries a horizontal plane at {@link #LEAF_PLANE} of the leaf's size above its
     * anchor, in all four face slots.
     */
    public static ESVTData leafWithHorizontalPlane(int morton, boolean withContour) {
        var root = new ESVTNodeUnified((byte) 0);
        root.setChildMask(1 << morton);
        root.setLeafMask(1 << morton);
        root.setChildPtr(1);
        var leaf = new ESVTNodeUnified(root.getChildType(morton));
        int[] contours = new int[0];
        if (withContour) {
            int normal = ESVTContour.encodeNormal(new Vector3f(0, 1, 0));
            float magnitude = ESVTContour.decodeNormal(normal).length();
            int value = ESVTContour.encodeBounds(normal, magnitude * (LEAF_PLANE - LEAF_HALF_SLAB),
                                                 magnitude * (LEAF_PLANE + LEAF_HALF_SLAB));
            contours = new int[] { value, value, value, value };
            leaf.setContourMask(0xF);
            leaf.setContourPtr(0);
        }
        return new ESVTData(new ESVTNodeUnified[] { root, leaf }, contours, 0, 2, 1, 1);
    }

    /** The leaf of {@link #leafWithHorizontalPlane}: four vertices as float[12] (v0.xyz ... v3.xyz). */
    public static float[] leafVertices(int morton) {
        var rootVerts = new float[12];
        ESVTChildGeometry.rootVertices(0, rootVerts);
        var verts = new float[12];
        ESVTChildGeometry.childVertices(rootVerts, morton, 0, verts);
        return verts;
    }
}
