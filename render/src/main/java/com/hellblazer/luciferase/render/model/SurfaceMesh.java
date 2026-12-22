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
package com.hellblazer.luciferase.render.model;

import java.util.Arrays;

/**
 * A triangle mesh: vertex positions and triangle vertex indices. Polygons read from a file are already split into
 * triangle fans.
 *
 * @author hal.hildebrand
 */
public final class SurfaceMesh {

    private float[] xyz = new float[3 * 64];
    private int[]   tri = new int[3 * 64];
    private int     vertexCount;
    private int     triangleCount;

    public int vertexCount() {
        return vertexCount;
    }

    public int triangleCount() {
        return triangleCount;
    }

    public float x(int v) {
        return xyz[3 * v];
    }

    public float y(int v) {
        return xyz[3 * v + 1];
    }

    public float z(int v) {
        return xyz[3 * v + 2];
    }

    /** Vertex index {@code corner} (0 to 2) of triangle {@code t}. */
    public int index(int t, int corner) {
        return tri[3 * t + corner];
    }

    /** The caller has checked {@link ModelLimits#MAX_VERTICES}. */
    void addVertex(float x, float y, float z) {
        if (3 * (vertexCount + 1) > xyz.length) {
            xyz = Arrays.copyOf(xyz, (int) Math.min(3L * ModelLimits.MAX_VERTICES, 2L * xyz.length));
        }
        xyz[3 * vertexCount] = x;
        xyz[3 * vertexCount + 1] = y;
        xyz[3 * vertexCount + 2] = z;
        vertexCount++;
    }

    /** The caller has checked {@link ModelLimits#MAX_TRIANGLES}. */
    void addTriangle(int a, int b, int c) {
        if (3 * (triangleCount + 1) > tri.length) {
            tri = Arrays.copyOf(tri, (int) Math.min(3L * ModelLimits.MAX_TRIANGLES, 2L * tri.length));
        }
        tri[3 * triangleCount] = a;
        tri[3 * triangleCount + 1] = b;
        tri[3 * triangleCount + 2] = c;
        triangleCount++;
    }

    /**
     * Build a mesh from arrays (tests and callers that already hold the geometry), under the same limits as the
     * readers: at most {@link ModelLimits#MAX_VERTICES} vertices and {@link ModelLimits#MAX_TRIANGLES} triangles.
     */
    public static SurfaceMesh of(float[] xyz, int[] tri) {
        if (xyz.length % 3 != 0 || tri.length % 3 != 0) {
            throw new IllegalArgumentException("xyz and tri lengths must be multiples of 3");
        }
        if (xyz.length / 3 > ModelLimits.MAX_VERTICES) {
            throw new IllegalArgumentException(xyz.length / 3 + " vertices, over the limit of "
                                               + ModelLimits.MAX_VERTICES);
        }
        if (tri.length / 3 > ModelLimits.MAX_TRIANGLES) {
            throw new IllegalArgumentException(tri.length / 3 + " triangles, over the limit of "
                                               + ModelLimits.MAX_TRIANGLES);
        }
        var m = new SurfaceMesh();
        for (int i = 0; i < xyz.length; i += 3) {
            m.addVertex(xyz[i], xyz[i + 1], xyz[i + 2]);
        }
        for (int i = 0; i < tri.length; i += 3) {
            for (int k = 0; k < 3; k++) {
                if (tri[i + k] < 0 || tri[i + k] >= m.vertexCount) {
                    throw new IllegalArgumentException("triangle index out of range: " + tri[i + k]);
                }
            }
            m.addTriangle(tri[i], tri[i + 1], tri[i + 2]);
        }
        return m;
    }
}
