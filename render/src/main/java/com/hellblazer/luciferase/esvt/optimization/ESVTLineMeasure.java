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
package com.hellblazer.luciferase.esvt.optimization;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.traversal.ESVTAccessTrace;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;

import java.util.HashSet;
import java.util.Set;

/**
 * Measures a tree layout by what {@link ESVTTraversal} reads (Luciferase-r8jrw): the number of distinct 64 byte lines
 * of the node array, and separately of the far-pointer table, that the traversal touches per ray.
 *
 * <p>The node array and the far-pointer table are each taken to start on a line boundary: node i lies in line
 * {@code i / 8} (8 byte nodes), far entry i in line {@code i / 16} (4 byte entries). The rays are fixed and need no
 * random numbers: a 48 x 48 grid of rays from each of four cameras that look at the centre of the unit cube with a
 * 40 degree field of view. The mean is over every ray, those that miss the tree included, and the figures are also
 * given for the rays that hit.
 *
 * <p>The figure is what the CPU reader touches. The OpenCL kernel and the GLSL shader follow the same pointers and
 * read the same nodes, but they are not instrumented here.
 */
public final class ESVTLineMeasure {

    /** Bytes in the cache line measured. */
    public static final int LINE_BYTES = 64;
    /** Rays across one camera's grid. */
    public static final int RAYS_ACROSS = 48;
    /** Field of view of every camera, degrees. */
    public static final float FOV_DEGREES = 40.0f;
    /** The camera positions; each looks at (0.5, 0.5, 0.5) with +y up. */
    private static final float[][] CAMERAS = { { 1.25f, 1.15f, 1.05f }, { -0.8f, 0.45f, 0.9f },
                                               { 0.55f, -0.8f, 0.35f }, { 0.3f, 0.7f, -0.9f } };

    private static final int NODES_PER_LINE = LINE_BYTES / 8;
    private static final int FAR_ENTRIES_PER_LINE = LINE_BYTES / 4;

    private ESVTLineMeasure() {
    }

    /**
     * What a set of rays touched.
     *
     * @param rays             rays cast
     * @param hits             rays that hit
     * @param nodeLinesPerRay  mean distinct node-array lines per ray, over every ray
     * @param nodeLinesPerHit  the same over the rays that hit
     * @param farLinesPerRay   mean distinct far-pointer-table lines per ray, over every ray
     * @param nodeReadsPerRay  mean node reads per ray (a node read twice counts twice), over every ray
     */
    public record Figures(int rays, int hits, double nodeLinesPerRay, double nodeLinesPerHit, double farLinesPerRay,
                          double nodeReadsPerRay) {
        @Override
        public String toString() {
            return String.format("%d rays, %d hits: node lines/ray %.3f (%.3f on hits), far lines/ray %.3f, "
                                 + "node reads/ray %.2f", rays, hits, nodeLinesPerRay, nodeLinesPerHit,
                                 farLinesPerRay, nodeReadsPerRay);
        }
    }

    /** Measure {@code data} with the four cameras. */
    public static Figures measure(ESVTData data) {
        var recorder = new Recorder();
        var traversal = new ESVTTraversal();
        traversal.setAccessTrace(recorder);
        int rays = 0, hits = 0;
        long nodeLines = 0, nodeLinesOnHits = 0, farLines = 0, reads = 0;
        var contours = data.hasContours() ? data.contours() : null;
        for (var camera : CAMERAS) {
            for (var ray : rays(camera)) {
                recorder.reset();
                var result = traversal.castRay(ray, data.nodes(), contours, data.farPointers(), 0);
                rays++;
                nodeLines += recorder.nodeLines.size();
                farLines += recorder.farLines.size();
                reads += recorder.nodeReads;
                if (result.hit) {
                    hits++;
                    nodeLinesOnHits += recorder.nodeLines.size();
                }
            }
        }
        return new Figures(rays, hits, (double) nodeLines / rays, hits == 0 ? 0 : (double) nodeLinesOnHits / hits,
                           (double) farLines / rays, (double) reads / rays);
    }

    /** The rays of the camera at {@code camera}: a grid across a field of view, looking at the cube's centre. */
    public static java.util.List<ESVTRay> rays(float[] camera) {
        float fx = 0.5f - camera[0], fy = 0.5f - camera[1], fz = 0.5f - camera[2];
        float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        fx /= fl;
        fy /= fl;
        fz /= fl;
        // right = forward x up, with up = +y
        float rx = -fz, ry = 0, rz = fx;
        float rl = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        rx /= rl;
        ry /= rl;
        rz /= rl;
        float ux = ry * fz - rz * fy, uy = rz * fx - rx * fz, uz = rx * fy - ry * fx;
        float half = (float) Math.tan(Math.toRadians(FOV_DEGREES / 2));
        var rays = new java.util.ArrayList<ESVTRay>(RAYS_ACROSS * RAYS_ACROSS);
        for (int j = 0; j < RAYS_ACROSS; j++) {
            for (int i = 0; i < RAYS_ACROSS; i++) {
                float a = ((i + 0.5f) / RAYS_ACROSS * 2 - 1) * half;
                float b = ((j + 0.5f) / RAYS_ACROSS * 2 - 1) * half;
                float dx = fx + a * rx + b * ux, dy = fy + a * ry + b * uy, dz = fz + a * rz + b * uz;
                float dl = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                rays.add(new ESVTRay(camera[0], camera[1], camera[2], dx / dl, dy / dl, dz / dl));
            }
        }
        return rays;
    }

    private static final class Recorder implements ESVTAccessTrace {
        final Set<Integer> nodeLines = new HashSet<>();
        final Set<Integer> farLines = new HashSet<>();
        long nodeReads;

        void reset() {
            nodeLines.clear();
            farLines.clear();
            nodeReads = 0;
        }

        @Override
        public void nodeRead(int index) {
            nodeReads++;
            nodeLines.add(index / NODES_PER_LINE);
        }

        @Override
        public void farPointerRead(int index) {
            farLines.add(index / FAR_ENTRIES_PER_LINE);
        }
    }
}
