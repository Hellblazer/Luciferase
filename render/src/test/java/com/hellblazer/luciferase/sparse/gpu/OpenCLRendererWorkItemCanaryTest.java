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
package com.hellblazer.luciferase.sparse.gpu;

import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.gpu.ESVOOpenCLRenderer;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.gpu.ESVTOpenCLRenderer;
import com.hellblazer.luciferase.resource.compute.opencl.OpenCLBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.lwjgl.system.MemoryUtil;

import javax.vecmath.Vector3f;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A frame whose pixel count is no multiple of the work group size is dispatched with more work items than it has rays.
 * Each renderer's result buffer is replaced by a longer one filled with a mark, one dispatch is run, and nothing past
 * the last ray may have been written.
 */
@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true", disabledReason = "needs an OpenCL device; set RUN_GPU_TESTS=true")
class OpenCLRendererWorkItemCanaryTest {

    private static final int   WIDTH  = 61;
    private static final int   HEIGHT = 37;
    private static final float MARK   = 12345.0f;

    @Test
    void theOctreeRendererWritesNothingPastTheLastRay() throws Exception {
        assumeTrue(ESVOOpenCLRenderer.isOpenCLAvailable(), "no OpenCL device");
        try (var builder = new OctreeBuilder(5); var renderer = new ESVOOpenCLRenderer(WIDTH, HEIGHT)) {
            renderer.initialize();
            renderer.uploadData(builder.buildFromVoxels(ContourFixtures.sphere(16, 16, 16, 9.0f), 5));
            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);

            assertEquals(0, writtenPastTheLastRay(renderer), "entries written past the last ray");
        }
    }

    @Test
    void theTetrahedralRendererWritesNothingPastTheLastRay() throws Exception {
        assumeTrue(ESVTOpenCLRenderer.isOpenCLAvailable(), "no OpenCL device");
        try (var renderer = new ESVTOpenCLRenderer(WIDTH, HEIGHT)) {
            renderer.initialize();
            renderer.uploadData(new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(16, 16, 16, 9.0f), 5, 32));
            renderer.renderFrame(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(0.5f, 0.5f, 0.5f), 40.0f);

            assertEquals(0, writtenPastTheLastRay(renderer), "entries written past the last ray");
        }
    }

    /** Dispatch the frame's rays again into a marked buffer padded to the next multiple of the work group size. */
    private static int writtenPastTheLastRay(AbstractOpenCLRenderer<?, ?> renderer) throws Exception {
        int rays = WIDTH * HEIGHT;
        int group = AbstractOpenCLRenderer.LOCAL_WORK_SIZE;
        int padded = (rays + group - 1) / group * group;
        var marks = new float[padded * 4];
        Arrays.fill(marks, MARK);
        var own = renderer.resultBuffer;
        var host = MemoryUtil.memAllocFloat(marks.length);
        try (var marked = OpenCLBuffer.create(marks.length, OpenCLBuffer.BufferAccess.READ_WRITE)) {
            marked.upload(marks);
            renderer.resultBuffer = marked;
            renderer.executeKernel();
            marked.download(host);
        } finally {
            renderer.resultBuffer = own;
        }
        try {
            int written = 0;
            for (int i = rays; i < padded; i++) {
                for (int k = 0; k < 4; k++) {
                    if (host.get(i * 4 + k) != MARK) {
                        written++;
                        break;
                    }
                }
            }
            return written;
        } finally {
            MemoryUtil.memFree(host);
        }
    }
}
