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

import com.hellblazer.luciferase.esvo.gpu.ESVOKernels;
import com.hellblazer.luciferase.esvt.gpu.ESVTKernels;
import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The global size a frame is dispatched with, and the kernels' own guard against the work items that rounding adds.
 * Both run without a device; {@link OpenCLRendererWorkItemCanaryTest} shows the guard at work on one.
 */
class AbstractOpenCLRendererDispatchTest {

    @Test
    void theGlobalSizeIsTheRaysRoundedUpToTheGroupSize() {
        int group = AbstractOpenCLRenderer.LOCAL_WORK_SIZE;
        for (int rayCount : new int[] { 1, 10, 63, 64, 65, 1000, 4096, 801 * 601, 1009 * 601 }) {
            int global = AbstractOpenCLRenderer.globalWorkSize(rayCount);

            assertEquals(0, global % group, "a multiple of the group size for " + rayCount + " rays");
            assertTrue(global >= rayCount && global < rayCount + group, global + " work items for " + rayCount + " rays");
        }
    }

    /** The first thing each kernel does with its index, before any buffer is touched, is compare it with the rays. */
    @Test
    void theKernelsReturnFromAWorkItemPastTheLastRay() {
        assertGuarded(ESVOKernels.getOpenCLKernel(), "traverseOctree");
        assertGuarded(ESVTKernels.getOpenCLKernel(), "traverseESVT");
    }

    private static void assertGuarded(String source, String kernel) {
        int start = source.indexOf("__kernel void " + kernel + "(");
        assertTrue(start >= 0, "no kernel " + kernel);
        var guard = Pattern.compile("int gid = get_global_id\\(0\\);\\s*(//[^\\n]*\\s*)*"
                                    + "if \\(\\(uint\\) gid >= rayCount\\) \\{\\s*return;\\s*\\}");
        var body = source.substring(source.indexOf('{', start));
        var found = guard.matcher(body);

        assertTrue(found.find(), kernel + " does not return from a work item past the last ray");
        assertFalse(body.substring(0, found.start()).contains("gid"), kernel + " uses its index before the guard");
    }
}
