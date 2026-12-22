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

import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.render.model.ModelFixtures;
import com.hellblazer.luciferase.render.model.SolidOracle;
import com.hellblazer.luciferase.render.model.SurfaceMesh;
import com.hellblazer.luciferase.render.model.TriangleVoxelizer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Source geometry for the contour oracles (Luciferase-r8jrw): each scene is a solid that was voxelised, with the
 * voxels the builder takes and a sampler of the source surface, written down from the source and not from the tree.
 *
 * <p>All surface points are in the unit cube the readers see (the frame of {@link ContourFixtures}). A scene is
 * either analytic (a sphere sampled by voxel centre, a block of whole voxels) or a closed triangle mesh run through
 * {@link TriangleVoxelizer}, whose surface is the triangles themselves.
 */
public final class ContourScenes {

    private ContourScenes() {
    }

    /**
     * One scene: its voxels, the grid they are built on, samples of the source surface, and for a mesh its triangles in
     * voxel-grid coordinates (what the builder takes besides the voxels); null for an analytic scene.
     */
    public record Scene(String name, int grid, List<Point3i> voxels, List<double[]> surface, float[] triangles) {

        public Scene(String name, int grid, List<Point3i> voxels, List<double[]> surface) {
            this(name, grid, voxels, surface, null);
        }

        /** The same scene as a voxel file: no triangles. */
        public Scene asVoxelInput() {
            return new Scene(name + " (voxels only)", grid, voxels, surface, null);
        }
    }

    /** Spacing of the surface samples, in voxel pitches. */
    public static final double STEP = 0.125;

    /** The voxels of {@code sphere(c, c, c, radius)} on {@code grid}, and the sphere that produced them. */
    public static Scene sphere(int grid, int c, float radius) {
        var fx = new ContourFixtures(grid);
        var voxels = ContourFixtures.sphere(c, c, c, radius);
        // A voxel is set when its centre is within `radius` of (c, c, c) in index space: index i is the voxel's
        // centre at grid coordinate i + 0.5, so the source sphere is centred on fx.centre(c) with radius
        // radius * spacing in the unit cube.
        double cx = fx.centre(c), r = radius * fx.spacing();
        int n = (int) Math.ceil(4 * Math.PI * radius * radius / (STEP * STEP));
        var surface = new ArrayList<double[]>(n);
        double golden = Math.PI * (3 - Math.sqrt(5));
        for (int i = 0; i < n; i++) {
            double y = 1 - 2.0 * (i + 0.5) / n;
            double rho = Math.sqrt(Math.max(0, 1 - y * y));
            double phi = golden * i;
            surface.add(new double[] {cx + r * rho * Math.cos(phi), cx + r * y, cx + r * rho * Math.sin(phi)});
        }
        return new Scene("sphere r" + radius + " g" + grid, grid, voxels, surface);
    }

    /** The block [x0,x1) x [y0,y1) x [z0,z1) of whole voxels: its source surface is the six faces of the box. */
    public static Scene block(int grid, int x0, int x1, int y0, int y1, int z0, int z1) {
        var fx = new ContourFixtures(grid);
        int[] lo = {x0, y0, z0}, hi = {x1, y1, z1};
        var surface = new ArrayList<double[]>();
        for (int axis = 0; axis < 3; axis++) {
            int a = (axis + 1) % 3, b = (axis + 2) % 3;
            for (int side = 0; side < 2; side++) {
                int na = (int) Math.round((hi[a] - lo[a]) / STEP), nb = (int) Math.round((hi[b] - lo[b]) / STEP);
                for (int i = 0; i <= na; i++) {
                    for (int j = 0; j <= nb; j++) {
                        var p = new double[3];
                        p[axis] = fx.unit(side == 0 ? lo[axis] : hi[axis]);
                        p[a] = fx.unit(0) + (lo[a] + (hi[a] - lo[a]) * (double) i / na) * fx.spacing();
                        p[b] = fx.unit(0) + (lo[b] + (hi[b] - lo[b]) * (double) j / nb) * fx.spacing();
                        surface.add(p);
                    }
                }
            }
        }
        return new Scene("block g" + grid, grid, ContourFixtures.block(x0, x1, y0, y1, z0, z1), surface);
    }

    /** A closed mesh voxelised on {@code grid} (the longest side spans the grid), with its triangles as the surface. */
    public static Scene mesh(String name, SurfaceMesh mesh, int grid) throws Exception {
        var model = TriangleVoxelizer.voxelize(mesh, grid, Path.of(name));
        if (model.grid() != grid) {
            throw new IllegalStateException(name + ": the voxel model spans " + model.grid() + ", not " + grid);
        }
        var fx = new ContourFixtures(grid);
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int v = 0; v < mesh.vertexCount(); v++) {
            minX = Math.min(minX, mesh.x(v));
            minY = Math.min(minY, mesh.y(v));
            minZ = Math.min(minZ, mesh.z(v));
            maxX = Math.max(maxX, mesh.x(v));
            maxY = Math.max(maxY, mesh.y(v));
            maxZ = Math.max(maxZ, mesh.z(v));
        }
        double side = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        double toGrid = grid / side;
        var surface = new ArrayList<double[]>();
        double[][] p = new double[3][3];
        for (int t = 0; t < mesh.triangleCount(); t++) {
            for (int c = 0; c < 3; c++) {
                int v = mesh.index(t, c);
                p[c][0] = (mesh.x(v) - minX) * toGrid;
                p[c][1] = (mesh.y(v) - minY) * toGrid;
                p[c][2] = (mesh.z(v) - minZ) * toGrid;
            }
            double e1 = dist(p[0], p[1]), e2 = dist(p[0], p[2]), e3 = dist(p[1], p[2]);
            int n = (int) Math.ceil(Math.max(e1, Math.max(e2, e3)) / STEP);
            for (int i = 0; i <= n; i++) {
                for (int j = 0; j <= n - i; j++) {
                    double u = (double) i / n, v = (double) j / n, w = 1 - u - v;
                    var q = new double[3];
                    for (int a = 0; a < 3; a++) {
                        double g = w * p[0][a] + u * p[1][a] + v * p[2][a];
                        q[a] = (g * fx.scale() + fx.offset()) / ContourFixtures.COORDINATE_RANGE;
                    }
                    surface.add(q);
                }
            }
        }
        return new Scene(name + " g" + grid, grid, model.voxels(), surface, TriangleVoxelizer.gridTriangles(mesh, grid));
    }

    private static double dist(double[] a, double[] b) {
        return Math.sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]));
    }

    /** The sphere mesh of the build tests. */
    public static Scene sphereMesh(int grid) throws Exception {
        return mesh("sphere mesh", ModelFixtures.sphere(), grid);
    }

    /** The two boxes of {@link SolidOracle} as a closed mesh. */
    public static Scene boxesMesh(int grid) throws Exception {
        return mesh("boxes mesh", SolidOracle.mesh(), grid);
    }

    /**
     * One tilted sliver triangle, open: the surface of the deep cases (depth 9), which a closed mesh cannot reach
     * inside the leaf budget. Its longest side spans the grid and it is about a tenth as wide, so a few hundred voxels
     * cover it.
     */
    public static Scene sheetMesh(int grid) throws Exception {
        var v = new float[] {0, 0, 0, 4, 0.5f, 1, 3.7f, 0.9f, 1.3f};
        var tri = new int[] {0, 1, 2};
        return mesh("sheet mesh", SurfaceMesh.of(v, tri), grid);
    }

    /** The cube mesh turned about y by 30 degrees and about x by 20 degrees: oblique planes, thin shell. */
    public static Scene tiltedCubeMesh(int grid) throws Exception {
        var cube = ModelFixtures.cube(4f);
        double ay = Math.toRadians(30), ax = Math.toRadians(20);
        var v = new float[3 * cube.vertexCount()];
        for (int i = 0; i < cube.vertexCount(); i++) {
            double x = cube.x(i) - 2, y = cube.y(i) - 2, z = cube.z(i) - 2;
            double x1 = x * Math.cos(ay) + z * Math.sin(ay), z1 = -x * Math.sin(ay) + z * Math.cos(ay);
            double y1 = y * Math.cos(ax) - z1 * Math.sin(ax), z2 = y * Math.sin(ax) + z1 * Math.cos(ax);
            v[3 * i] = (float) x1;
            v[3 * i + 1] = (float) y1;
            v[3 * i + 2] = (float) z2;
        }
        var tri = new int[3 * cube.triangleCount()];
        for (int t = 0; t < cube.triangleCount(); t++) {
            for (int c = 0; c < 3; c++) {
                tri[3 * t + c] = cube.index(t, c);
            }
        }
        return mesh("tilted cube mesh", SurfaceMesh.of(v, tri), grid);
    }
}
