/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.vecmath.Vector3f;
import java.lang.reflect.Field;
import java.nio.FloatBuffer;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OpenCL ESVO kernel on trees {@link OctreeBuilder} wrote, against the CPU reader {@link ESVOTraversal}
 * (Luciferase-r8jrw).
 *
 * <p>The builder writes no contour pointer: every node has contour pointer 0, voxels included. The kernel counted a
 * node a hit only when its contour pointer was not 0, so on a builder tree it hit nothing. It reads the leaf mask of
 * the node as well now: a node with no children and the leaf mask 0xFF is a voxel.
 *
 * <p>The CPU half (the hit condition on the node words the builder writes) runs everywhere. The kernel runs only
 * with {@code RUN_GPU_TESTS=true} on a machine with an OpenCL device.
 */
class ESVOOpenCLRendererBuilderTreeTest {

    private static final int SIZE = 64;

    /** The rays the renderer sent to the kernel in its last frame (the renderer is final, so by reflection). */
    private static FloatBuffer raysOf(ESVOOpenCLRenderer renderer) throws ReflectiveOperationException {
        Field field = AbstractOpenCLRenderer.class.getDeclaredField("cpuRayBuffer");
        field.setAccessible(true);
        return ((FloatBuffer) field.get(renderer)).duplicate();
    }

    private static ESVOOctreeData build(int lo, int hi, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            // hi < 0: a sphere of radius -hi voxels in the middle of the tree instead of a block
            var voxels = hi < 0 ? ContourFixtures.sphere(1 << (depth - 1), 1 << (depth - 1), 1 << (depth - 1), -hi)
                                : ContourFixtures.block(lo, hi, lo, hi, lo, hi);
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /** The builder writes contour pointer 0 on every node, so the kernel's contour test alone sees no voxel. */
    @Test
    void theBuilderWritesNoContourPointerOnAnyNode() {
        var data = build(8, 24, 5);
        int voxels = 0, withContour = 0;
        for (var node : data.nodes()) {
            if ((node.getChildMask() == 0) && node.getLeafMask() == 0xFF) {
                voxels++;
            }
            if (node.getContourDescriptor() != 0) {
                withContour++;
            }
        }
        assertTrue(voxels > 0, "the tree has voxel nodes");
        assertTrue(withContour == 0, withContour + " nodes have a contour pointer");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelHitsWhereTheReaderDoesOnBuilderTrees() throws Exception {
        if (!ESVOOpenCLRenderer.isOpenCLAvailable()) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no OpenCL device");
        }
        var failures = new java.util.ArrayList<String>();
        // [lo, hi, depth]: a block, or with hi < 0 a sphere of radius -hi voxels
        var scenes = new int[][] { { 8, 24, 5 }, { 4, 60, 6 }, { 0, -14, 5 } };
        var cameras = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                       new Vector3f(0.55f, -0.8f, 0.35f) };
        int worst = 0;
        for (var scene : scenes) {
            var data = build(scene[0], scene[1], scene[2]);
            var tree = ESVOTraversal.Tree.of(data);
            try (var renderer = new ESVOOpenCLRenderer(SIZE, SIZE)) {
                renderer.initialize();
                renderer.uploadData(data);
                for (var eye : cameras) {
                    renderer.renderFrame(eye, new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
                    var image = renderer.getOutputImage();
                    var rays = raysOf(renderer);
                    int readerHits = 0, agreed = 0, kernelOnly = 0;
                    for (int i = 0; i < SIZE * SIZE; i++) {
                        int b = i * 8;
                        float span = 8.0f;
                        var ray = new ESVORay(rays.get(b), rays.get(b + 1), rays.get(b + 2), rays.get(b + 3) * span,
                                              rays.get(b + 4) * span, rays.get(b + 5) * span);
                        boolean hit = ESVOTraversal.castRay(ray, tree).hit;
                        int r = image.get(i * 4) & 0xFF, g = image.get(i * 4 + 1) & 0xFF, bl = image.get(i * 4 + 2) & 0xFF;
                        boolean lit = !(r == 20 && g == 20 && bl == 30);
                        readerHits += hit ? 1 : 0;
                        agreed += hit && lit ? 1 : 0;
                        kernelOnly += !hit && lit ? 1 : 0;
                    }
                    int allowed = Math.max(8, (int) Math.ceil(0.001 * readerHits));
                    System.out.printf("OPENCL_BUILDER_PARITY scene [%d,%d) depth %d far pointers %d eye %s: reader hits %d, kernel agreed %d, kernel-only %d%n",
                                      scene[0], scene[1], scene[2], data.getFarPointers().length, eye, readerHits, agreed, kernelOnly);
                    if (readerHits < 100) {
                        failures.add("only " + readerHits + " reader hits");
                    }
                    worst = Math.max(worst, Math.max(readerHits - agreed, kernelOnly));
                    if (readerHits - agreed > allowed || kernelOnly > allowed) {
                        failures.add("scene [" + scene[0] + "," + scene[1] + ") eye " + eye + ": kernel lights " + agreed + " of "
                                     + readerHits + " reader hits and " + kernelOnly + " more");
                    }
                }
            }
        }
        System.out.println("OPENCL_BUILDER_PARITY worst difference over " + scenes.length * cameras.length + " views: " + worst);
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }
}
