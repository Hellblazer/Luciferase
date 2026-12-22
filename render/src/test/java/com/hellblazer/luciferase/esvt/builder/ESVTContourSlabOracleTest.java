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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The slab of every contoured leaf contains the source surface inside that leaf (Luciferase-r8jrw). A reader that
 * clips the ray to the slab (the 2026-12-22 decision) drops a leaf whose slab misses the ray's crossing of the
 * surface, so a slab that excludes surface is a hole in the picture.
 *
 * <p>The oracle is the source geometry and not the tree: points of the surface (a sphere sampled by voxel centre, a
 * block of whole voxels, and three closed meshes through the triangle voxelizer) are placed in the leaves the
 * readers draw, and each one that lies inside a contoured leaf is tested against that leaf's decoded slab,
 * {@code pos +- thick / 2} along the decoded normal, in the contour frame. The decoded slab is what a reader sees, so
 * the quantisation of the normal, position and thickness is part of what is tested; {@link #TOLERANCE} is the
 * excursion allowed past the slab, in voxel pitches, for float rounding of the sample points.
 */
@Timeout(600)
class ESVTContourSlabOracleTest {

    /** Excursion of a surface point past its leaf's slab, in voxel pitches, that is still counted inside. */
    static final double TOLERANCE = 1e-3;

    /** What the oracle found for one build. */
    record Verdict(String label, int leaves, int contoured, int samples, int sampledInContoured, int outside,
                   double worst, double meanThicknessPitches, int emptySlabs) {
    }

    /** Cell key of a point at {@code depth}, over the unit cube. */
    private static long cellKey(int cx, int cy, int cz) {
        return ((long) cx << 40) | ((long) cy << 20) | cz;
    }

    static Verdict check(ContourScenes.Scene scene, int depth, float contourError) {
        var data = new ESVTBuilder(contourError).buildFromVoxels(scene.voxels(), depth, scene.grid(), null,
                                                                 scene.triangles());
        var fx = new ContourFixtures(scene.grid());
        return check(scene, depth, data, fx);
    }

    static Verdict check(ContourScenes.Scene scene, int depth, ESVTData data, ContourFixtures fx) {
        var drawn = ContourFixtures.reconstruct(data);
        double edge = 1.0 / (1 << depth);
        // The leaves of each cell, so a surface point finds the leaves around it without a scan
        var byCell = new HashMap<Long, List<Integer>>();
        for (int leaf : drawn.leafNodes()) {
            var v = drawn.verts()[leaf];
            var a = ContourFixtures.anchor(v);
            long key = cellKey((int) Math.round(a[0] / edge), (int) Math.round(a[1] / edge),
                               (int) Math.round(a[2] / edge));
            byCell.computeIfAbsent(key, k -> new ArrayList<>()).add(leaf);
        }
        int contoured = 0, emptySlabs = 0;
        double thickness = 0, trim = 0;
        for (int leaf : drawn.leafNodes()) {
            if (data.nodes()[leaf].getContourMask() != 0) {
                contoured++;
                int contour = data.contours()[data.nodes()[leaf].getContourPtr()];
                var v = drawn.verts()[leaf];
                float h = ContourFixtures.size(v);
                float magnitude = ESVTContour.decodeNormal(contour).length();
                if (ESVTContour.decodePosThick(contour)[0] < 40f) {
                    thickness += ESVTContour.decodePosThick(contour)[1] / magnitude * h / fx.spacing();
                } else {
                    emptySlabs++;
                }
            }
        }
        int samples = 0, inContoured = 0, outside = 0;
        double worst = 0;
        double pitch = fx.spacing();
        for (var p : scene.surface()) {
            samples++;
            int cx = (int) Math.floor(p[0] / edge), cy = (int) Math.floor(p[1] / edge), cz = (int) Math.floor(p[2] / edge);
            var leaves = byCell.get(cellKey(cx, cy, cz));
            if (leaves == null) {
                continue;
            }
            var pf = new float[] {(float) p[0], (float) p[1], (float) p[2]};
            for (int leaf : leaves) {
                var node = data.nodes()[leaf];
                if (node.getContourMask() == 0) {
                    continue;
                }
                var v = drawn.verts()[leaf];
                if (ContourFixtures.minBarycentric(v, pf) <= 1e-4) {
                    continue; // on a face or outside: not inside this leaf
                }
                inContoured++;
                int contour = data.contours()[node.getContourPtr()];
                var anchor = ContourFixtures.anchor(v);
                float h = ContourFixtures.size(v);
                var n = ESVTContour.decodeNormal(contour);
                float[] pt = ESVTContour.decodePosThick(contour);
                double s = (n.x * (p[0] - anchor[0]) + n.y * (p[1] - anchor[1]) + n.z * (p[2] - anchor[2])) / h;
                double lo = pt[0] - pt[1] / 2, hi = pt[0] + pt[1] / 2;
                double excursion = Math.max(lo - s, s - hi);
                if (excursion > 0) {
                    double pitches = excursion / n.length() * h / pitch;
                    worst = Math.max(worst, pitches);
                    if (pitches > TOLERANCE) {
                        outside++;
                    }
                }
            }
        }
        return new Verdict(scene.name() + " depth " + depth, drawn.leafNodes().size(), contoured, samples, inContoured,
                           outside, worst, contoured == emptySlabs ? 0 : thickness / (contoured - emptySlabs), emptySlabs);
    }

    private static int autoDepth(ContourScenes.Scene scene) {
        var builder = new ESVTBuilder();
        return builder.deepestDepthWithinBudget(scene.voxels(), ESVTBuilder.depthForVoxelPitch(scene.grid()),
                                                scene.grid());
    }

    /**
     * Check the scene at depths 5, 6 and the auto depth; the counts are printed for the report. A scene that examines
     * fewer than {@code minExamined} surface samples in contoured leaves fails, because it proves nothing.
     */
    private void run(ContourScenes.Scene scene, boolean contoursAtEveryDepth, int minExamined) {
        var depths = new java.util.TreeSet<Integer>(List.of(5, 6, autoDepth(scene)));
        var failures = new ArrayList<String>();
        int examined = 0;
        for (int depth : depths) {
            var v = check(scene, depth, 0.001f);
            System.out.printf("SLAB %s: %d leaves, %d contoured; %d surface samples, %d in contoured leaves; "
                              + "%d outside the slab, worst %.4f pitch; mean slab %.3f pitch; %d empty slabs%n", v.label,
                              v.leaves, v.contoured, v.samples, v.sampledInContoured, v.outside, v.worst,
                              v.meanThicknessPitches, v.emptySlabs);
            // A voxel input at a depth where the leaf is finer than the voxel has no contour: the slab, grown by half a
            // voxel, is wider than the leaf and trims nothing
            assertTrue(!contoursAtEveryDepth || v.contoured > 0, v.label + ": the scene has contoured leaves");
            examined += v.sampledInContoured;
            if (v.outside != 0) {
                failures.add(v.label + ": " + v.outside + " surface samples lie outside the slab of the contoured "
                             + "leaf that holds them, worst " + v.worst + " pitch");
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
        // a scene that examined nothing proves nothing
        assertTrue(examined >= minExamined, scene.name() + ": the oracle examined only " + examined
                                       + " surface samples in contoured leaves");
    }

    // Voxel inputs: the voxels are all the builder has
    @Test
    void sphereVoxelSlabHoldsTheSurface() {
        run(ContourScenes.sphere(64, 32, 14f), false, 10_000);
        run(ContourScenes.sphere(40, 20, 12f), false, 10_000);
    }

    @Test
    void blockVoxelSlabHoldsTheSurface() {
        run(ContourScenes.block(64, 16, 48, 16, 48, 12, 30), false, 10_000);
    }

    @Test
    void meshesAsVoxelFilesHoldTheSurface() throws Exception {
        run(ContourScenes.sphereMesh(40).asVoxelInput(), false, 500);
        // not the boxes mesh: its planes lie on voxel faces, which are leaf boundaries, so no sample is inside a leaf
        run(ContourScenes.tiltedCubeMesh(40).asVoxelInput(), false, 500);
    }

    // Mesh inputs: the builder also has the triangles
    @Test
    void meshSlabHoldsTheSurface() throws Exception {
        run(ContourScenes.sphereMesh(40), true, 100_000);
        run(ContourScenes.boxesMesh(40), true, 100_000);
        run(ContourScenes.tiltedCubeMesh(40), true, 100_000);
    }
}
