// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.gpu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** The result buffers are native memory: reading them without them must throw. No device is needed. */
class ESVTOpenCLRendererResultGuardTest {

    @Test
    void theResultsOfARendererWithoutBuffersCannotBeRead() {
        // not closed: close() on a renderer that never acquired the OpenCL context would still release it
        var renderer = new ESVTOpenCLRenderer(64, 1);
        assertThrows(IllegalStateException.class, renderer::hitResults);
        assertThrows(IllegalStateException.class, renderer::hitNormals);
    }
}
