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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The work sizes a frame is dispatched with. The ESVO and ESVT kernels read and write their ray buffers at the work
 * item's index without checking it, so a work item past the last ray is an access outside the buffers.
 */
class AbstractOpenCLRendererDispatchTest {

    @Test
    void oneWorkItemPerRayWhateverTheFrameSize() {
        for (int rayCount : new int[] { 1, 10, 63, 64, 65, 1000, 4096, 801 * 601, 1001 * 601 }) {
            var size = AbstractOpenCLRenderer.workSize(rayCount);

            assertEquals(rayCount, size.global(), "work items for " + rayCount + " rays");
            assertEquals(rayCount % AbstractOpenCLRenderer.LOCAL_WORK_SIZE == 0 ? AbstractOpenCLRenderer.LOCAL_WORK_SIZE : 0,
                         size.local(), "a group size that divides the rays, or the driver's choice, for " + rayCount);
        }
    }
}
