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
package com.hellblazer.luciferase.esvo.validation;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.gpu.ESVOOpenCLRenderer;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.vecmath.Vector3f;
import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The ESVO kernel against the CPU reader {@link ESVOTraversal} on the edge cases of a ray: from a corner of the cube, from
 * outside it, from an empty cell inside it, on its boundary, and along an axis (Luciferase-r8jrw).
 *
 * <p>The class was {@code @Disabled} ("OpenCL not functional on Apple Silicon", "pending gpu-framework integration") and
 * could not have run: it drove the kernel through a hand-built argument list and a 32-byte node of the old
 * {@code gpu-test-framework}, neither of which the kernel has (it reads {@code ESVONodeUnified} nodes and a far table), and
 * compared it with {@code ESVOCPUTraversal}, which reads another node layout again. It now builds the tree with
 * {@link OctreeBuilder}, draws it with {@link ESVOOpenCLRenderer} and compares every pixel with the reader.
 *
 * <p>Two halves. The reader against the geometry of the scene (the block {@code [0.25, 0.75)^3}) runs everywhere. The
 * kernel against the reader needs an OpenCL device, so it runs only with {@code RUN_GPU_TESTS=true} on a machine that has
 * one. The timing comparison of the two is {@code @Tag("performance")}; the weekly
 * performance job runs it.
 */
@DisplayName("ESVO CPU reader and OpenCL kernel on ray edge cases")
class ESVOAlgorithmValidationTest {

    /** The rays are traversed over the span t in [0, 1]: a ray of direction d covers origin + t * span * d. */
    private static final float SPAN = 8.0f;
    private static final float EPS = 1e-4f;

    /** The voxels [8, 24)^3 of a depth 5 tree: the cube [0.25, 0.75)^3 of the unit space. */
    private static ESVOOctreeData block() {
        try (var builder = new OctreeBuilder(5)) {
            return builder.buildFromVoxels(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5);
        }
    }

    private static com.hellblazer.luciferase.esvo.core.ESVOResult cast(ESVOTraversal.Tree tree, float ox, float oy, float oz,
                                                                      float dx, float dy, float dz) {
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        return ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dx / len * SPAN, dy / len * SPAN, dz / len * SPAN), tree);
    }

    /** The distance of the hit, in world units. */
    private static float distance(com.hellblazer.luciferase.esvo.core.ESVOResult r) {
        return r.t * SPAN;
    }

    @Test
    @DisplayName("the reader hits the block where the geometry says, on the edge case rays")
    void theReaderHitsTheBlockWhereTheGeometrySays() {
        var tree = ESVOTraversal.Tree.of(block());
        float diagonal = (float) Math.sqrt(3);

        // straight through the centre, from outside: the face at z = 0.25 is 1.25 away
        var centre = cast(tree, 0.5f, 0.5f, -1.0f, 0, 0, 1);
        assertTrue(centre.hit, "through the centre");
        assertEquals(1.25f, distance(centre), EPS, "through the centre");

        // from the corner of the cube along its diagonal: the block's corner is 0.25 along each axis
        var corner = cast(tree, 0, 0, 0, 1, 1, 1);
        assertTrue(corner.hit, "from the corner");
        assertEquals(0.25f * diagonal, distance(corner), EPS, "from the corner");

        // from outside the cube, along the x axis
        var outside = cast(tree, -1.0f, 0.5f, 0.5f, 1, 0, 0);
        assertTrue(outside.hit, "from outside");
        assertEquals(1.25f, distance(outside), EPS, "from outside");

        // near the far corner of the cube, looking back along the diagonal: the block's corner is 0.249 from it on each axis
        var near = cast(tree, 0.999f, 0.999f, 0.999f, -1, -1, -1);
        assertTrue(near.hit, "from near the boundary");
        assertEquals(0.249f * diagonal, distance(near), 2 * EPS, "from near the boundary");

        // from an empty cell inside the cube, towards the block
        var inside = cast(tree, 0.1f, 0.5f, 0.5f, 1, 0, 0);
        assertTrue(inside.hit, "from an empty cell inside");
        assertEquals(0.15f, distance(inside), EPS, "from an empty cell inside");

        // away from the block, and beside it: nothing
        assertFalse(cast(tree, 0.5f, 0.5f, -1.0f, 0, 0, -1).hit, "away from the block");
        assertFalse(cast(tree, 0.1f, 0.5f, -1.0f, 0, 0, 1).hit, "along the axis, beside the block");
        assertFalse(cast(tree, 0.0f, 0.0f, 0.0f, -1, -1, -1).hit, "from the corner, outwards");
    }

    // The kernel against the reader

    /** The rays the renderer sent to the kernel in its last frame (the renderer is final, so by reflection). */
    private static FloatBuffer raysOf(ESVOOpenCLRenderer renderer) throws ReflectiveOperationException {
        Field field = AbstractOpenCLRenderer.class.getDeclaredField("cpuRayBuffer");
        field.setAccessible(true);
        return ((FloatBuffer) field.get(renderer)).duplicate();
    }

    /** What the kernel did on one view: the pixels the reader hits, those the kernel lit as well, those only it lit. */
    private record View(int readerHits, int agreed, int kernelOnly, float worstDistance) {}

    private static View compare(ESVOOpenCLRenderer renderer, ESVOTraversal.Tree tree, int size) throws ReflectiveOperationException {
        var image = renderer.getOutputImage();
        var rays = raysOf(renderer);
        var results = renderer.getResultBufferForTesting();
        int readerHits = 0, agreed = 0, kernelOnly = 0;
        float worstDistance = 0;
        for (int i = 0; i < size * size; i++) {
            int b = i * 8;
            var ray = new ESVORay(rays.get(b), rays.get(b + 1), rays.get(b + 2), rays.get(b + 3) * SPAN, rays.get(b + 4) * SPAN,
                                  rays.get(b + 5) * SPAN);
            var reader = ESVOTraversal.castRay(ray, tree);
            boolean lit = !((image.get(i * 4) & 0xFF) == 20 && (image.get(i * 4 + 1) & 0xFF) == 20 && (image.get(i * 4 + 2) & 0xFF) == 30);
            readerHits += reader.hit ? 1 : 0;
            agreed += reader.hit && lit ? 1 : 0;
            kernelOnly += !reader.hit && lit ? 1 : 0;
            if (reader.hit && lit) {
                worstDistance = Math.max(worstDistance, Math.abs(results.get(i * 4 + 3) - reader.t * SPAN));
            }
        }
        return new View(readerHits, agreed, kernelOnly, worstDistance);
    }

    /** The eyes of the edge cases, all looking at the middle of the block. */
    private static final Vector3f[] EYES = { new Vector3f(0, 0, 0),                    // a corner of the cube
                                             new Vector3f(-1.0f, 0.5f, 0.5f),         // outside, on an axis
                                             new Vector3f(0.1f, 0.1f, 0.1f),          // an empty cell inside
                                             new Vector3f(0.999f, 0.999f, 0.999f),    // near the far corner
                                             new Vector3f(0.5f, 0.5f, -0.6f) };       // outside, in front

    /**
     * The kernel agrees with the reader on every pixel, exactly: every reader hit is lit and none is lit that the reader misses.
     * Seen on the Apple OpenCL GPU of the laptop this was written on (5 eyes, 0 pixels differ), and on no other device: the
     * Mesa GL job runs the GL shaders, not this kernel, and no CI job has an OpenCL device. The assertion stays exact until a
     * second device shows grazing-ray differences (as {@code DAGOpenCLRendererBuilderTreeTest} allows for 1 in 8,000 on a
     * large DAG); then it takes a tolerance with that device named. The zero direction components of the eye on an axis are
     * what {@code KernelDirectionClampPinTest} pins in the source for CI.
     */
    @Test
    @DisplayName("the kernel hits what the reader hits, from the edge case eyes")
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelHitsWhatTheReaderHitsFromTheEdgeCaseEyes() throws Exception {
        assumeTrue(ESVOOpenCLRenderer.isOpenCLAvailable(), "no OpenCL device");
        var data = block();
        var tree = ESVOTraversal.Tree.of(data);
        int size = 64;
        var failures = new ArrayList<String>();
        try (var renderer = new ESVOOpenCLRenderer(size, size)) {
            renderer.initialize();
            renderer.uploadData(data);
            for (var eye : EYES) {
                renderer.renderFrame(eye, new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);
                var view = compare(renderer, tree, size);
                System.out.printf("ESVO_EDGE_CASES eye %s: reader hits %d, kernel agreed %d, kernel-only %d, worst distance %.2e%n", eye,
                                  view.readerHits(), view.agreed(), view.kernelOnly(), view.worstDistance());
                if (view.readerHits() < 100) {
                    failures.add(eye + ": only " + view.readerHits() + " reader hits");
                }
                if (view.readerHits() != view.agreed() || view.kernelOnly() != 0) {
                    failures.add(eye + ": kernel lights " + view.agreed() + " of " + view.readerHits() + " reader hits and "
                                 + view.kernelOnly() + " more");
                }
                if (view.worstDistance() > 2e-2f) {
                    failures.add(eye + ": distance off by " + view.worstDistance());
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * The kernel is faster than the reader on a frame of enough rays. A timing bound: it runs under {@code -Pperformance}
     * with {@code RUN_GPU_TESTS=true} on a machine with a device, which the weekly performance job
     * ({@code weekly-performance.yml}) is; the weekly GPU job leaves it out. The correctness of the same frames is the
     * test above.
     */
    @Test
    @Tag("performance")
    @Tag("wall-clock")
    @DisplayName("the kernel is faster than the reader on a large frame")
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelIsFasterThanTheReaderOnALargeFrame() throws Exception {
        assumeTrue(ESVOOpenCLRenderer.isOpenCLAvailable(), "no OpenCL device");
        var data = block();
        var tree = ESVOTraversal.Tree.of(data);
        var eye = new Vector3f(1.25f, 1.15f, 1.05f);
        var at = new Vector3f(0.5f, 0.5f, 0.5f);
        double speedup = 0;
        for (int size : new int[] { 32, 128, 512 }) {
            try (var renderer = new ESVOOpenCLRenderer(size, size)) {
                renderer.initialize();
                renderer.uploadData(data);
                renderer.renderFrame(eye, at, 40.0f);   // the first frame builds the kernel
                long gpuStart = System.nanoTime();
                renderer.renderFrame(eye, at, 40.0f);
                long gpu = System.nanoTime() - gpuStart;
                var rays = raysOf(renderer);
                long cpuStart = System.nanoTime();
                for (int i = 0; i < size * size; i++) {
                    int b = i * 8;
                    ESVOTraversal.castRay(new ESVORay(rays.get(b), rays.get(b + 1), rays.get(b + 2), rays.get(b + 3) * SPAN,
                                                      rays.get(b + 4) * SPAN, rays.get(b + 5) * SPAN), tree);
                }
                long cpu = System.nanoTime() - cpuStart;
                speedup = (double) cpu / gpu;
                System.out.printf("ESVO_EDGE_CASES timing %dx%d: reader %.2f ms, kernel frame %.2f ms, %.2fx%n", size, size, cpu / 1e6,
                                  gpu / 1e6, speedup);
            }
        }
        assertTrue(speedup > 1.0, "the kernel frame is not faster than the reader at 512 x 512: " + speedup + "x");
    }
}
