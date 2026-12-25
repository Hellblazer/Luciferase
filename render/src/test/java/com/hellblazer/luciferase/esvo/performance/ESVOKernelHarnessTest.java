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
package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.FloatBuffer;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The check the ESVO benchmarks make before they report a GPU time. The comparison runs everywhere on results made
 * here; the kernel runs only with {@code RUN_GPU_TESTS=true} on a machine with an OpenCL device.
 */
class ESVOKernelHarnessTest {

    private static final int RAYS = 1000; // no multiple of a work group size

    private final float[] rays = ESVOKernelHarness.rays(RAYS);

    @Test
    void resultsThatAreTheReadersAgree() {
        var tree = ESVOTraversal.Tree.of(ESVOKernelHarness.tree(5));
        var results = readersResults(tree);

        var parity = ESVOKernelHarness.compare(tree, rays, results[0], results[1], RAYS);

        assertEquals(RAYS, parity.sampled());
        assertTrue(parity.hits() > RAYS / 20, "the scene is hit by " + parity.hits() + " rays");
    }

    /** A dispatch that did not run leaves the result buffers as they were made. */
    @Test
    void resultsNobodyWroteAreRefused() {
        var tree = ESVOTraversal.Tree.of(ESVOKernelHarness.tree(5));

        var refused = assertThrows(AssertionError.class,
                                   () -> ESVOKernelHarness.compare(tree, rays, FloatBuffer.allocate(RAYS * 4),
                                                                   FloatBuffer.allocate(RAYS * 4), RAYS));

        assertTrue(refused.getMessage().contains("differ from the CPU reader"), refused.getMessage());
    }

    /** A thousandth of the cube: the reader's arithmetic and the kernel's differ by about a millionth. */
    @Test
    void aHitAtAnotherDistanceIsRefused() {
        assertRefused((hits, normals, i) -> hits.put(i * 4 + 3, hits.get(i * 4 + 3) + 0.001f));
    }

    @Test
    void aHitAtAnotherPointIsRefused() {
        assertRefused((hits, normals, i) -> hits.put(i * 4, hits.get(i * 4) + 0.0005f));
    }

    @Test
    void aHitWithoutTheReadersNormalIsRefused() {
        assertRefused((hits, normals, i) -> normals.put(i * 4, 0).put(i * 4 + 1, 0).put(i * 4 + 2, 0));
    }

    /** The tetrahedral kernel's results are held to the reader's in the same way. */
    @Test
    void tetrahedralResultsNobodyWroteAreRefused() {
        var data = ESVOKernelHarness.tetrahedralTree(5);

        var refused = assertThrows(AssertionError.class,
                                   () -> ESVOKernelHarness.compare(data, rays, FloatBuffer.allocate(RAYS * 4),
                                                                   FloatBuffer.allocate(RAYS * 4), RAYS));

        assertTrue(refused.getMessage().contains("differ from the CPU reader"), refused.getMessage());
    }

    /** {@code -Dgpu.disable=true} is how a run says to leave the GPU alone, as gpu-support reads it. */
    @Test
    void aDisabledGpuIsNotUsed() {
        var before = System.setProperty("gpu.disable", "true");
        try {
            assertFalse(ESVOKernelHarness.deviceAvailable());
            var refused = assertThrows(IllegalStateException.class, () -> new ESVOKernelHarness().close());
            assertTrue(refused.getMessage().contains("gpu.disable"), refused.getMessage());
        } finally {
            if (before == null) {
                System.clearProperty("gpu.disable");
            } else {
                System.setProperty("gpu.disable", before);
            }
        }
    }

    private interface Change {
        void to(FloatBuffer hits, FloatBuffer normals, int ray);
    }

    /** The reader's own results are refused once every ray's is changed. */
    private void assertRefused(Change change) {
        var tree = ESVOTraversal.Tree.of(ESVOKernelHarness.tree(5));
        var results = readersResults(tree);
        for (int i = 0; i < RAYS; i++) {
            change.to(results[0], results[1], i);
        }

        assertThrows(AssertionError.class,
                     () -> ESVOKernelHarness.compare(tree, rays, results[0], results[1], RAYS));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theKernelDoesTheWorkTheBenchmarksTime() {
        assumeTrue(ESVOKernelHarness.disabledReason() == null, ESVOKernelHarness.disabledReason());
        assertTrue(ESVOKernelHarness.deviceAvailable(), "RUN_GPU_TESTS=true and no OpenCL GPU device");
        try (var harness = new ESVOKernelHarness()) {
            for (int depth : new int[] { 4, 6, 8 }) {
                var data = ESVOKernelHarness.tree(depth);
                harness.load(data, rays);
                harness.dispatch();

                var parity = harness.verify(ESVOTraversal.Tree.of(data), rays, RAYS);

                assertEquals(RAYS, parity.sampled());
                System.out.println("ESVO_HARNESS_PARITY depth " + depth + " nodes " + data.getNodeCount() + " " + parity);
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
    void theTetrahedralKernelDoesTheWorkTheBenchmarkTimes() {
        assumeTrue(ESVOKernelHarness.disabledReason() == null, ESVOKernelHarness.disabledReason());
        assertTrue(ESVOKernelHarness.deviceAvailable(), "RUN_GPU_TESTS=true and no OpenCL GPU device");
        try (var harness = new ESVOKernelHarness()) {
            for (int depth : new int[] { 4, 6, 8 }) {
                var data = ESVOKernelHarness.tetrahedralTree(depth);
                harness.load(data, rays);
                harness.dispatch();

                var parity = harness.verify(data, rays, RAYS);

                assertEquals(RAYS, parity.rays());
                System.out.println("ESVT_HARNESS_PARITY depth " + depth + " nodes " + data.nodeCount() + " hits "
                                   + parity.cpuHits() + " worst distance " + parity.worstDistanceDifference());
            }
        }
    }

    /** Hits and normals as a kernel that agrees with the reader on every ray writes them. */
    private FloatBuffer[] readersResults(ESVOTraversal.Tree tree) {
        var hits = FloatBuffer.allocate(RAYS * 4);
        var normals = FloatBuffer.allocate(RAYS * 4);
        for (int i = 0; i < RAYS; i++) {
            var reader = ESVOKernelHarness.cast(rays, i, tree);
            if (reader.hit) {
                hits.put(i * 4, reader.x).put(i * 4 + 1, reader.y).put(i * 4 + 2, reader.z).put(i * 4 + 3, reader.t * 8.0f);
                normals.put(i * 4, reader.nx).put(i * 4 + 1, reader.ny).put(i * 4 + 2, reader.nz).put(i * 4 + 3, 1.0f);
            }
        }
        return new FloatBuffer[] { hits, normals };
    }
}
