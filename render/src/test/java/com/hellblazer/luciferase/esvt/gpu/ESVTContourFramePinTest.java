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
package com.hellblazer.luciferase.esvt.gpu;

import com.hellblazer.luciferase.esvo.gpu.ShaderResourceLoader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Source pins for the contour frame in the GPU readers (Luciferase-r8jrw). Headless: no GPU, no OpenCL.
 *
 * <p>A contour plane is measured from the tetrahedron's anchor vertex in units of its size. The CPU reader's
 * behaviour is tested by running it ({@code ESVTContourTraversalTest}); the shader and the kernel can only be run
 * on a GPU, so these tests pin the text that makes them agree with it: every call into the contour intersection
 * subtracts the anchor, the anchor is the componentwise minimum, a ray parallel to and outside the slab gets a
 * sentinel no real slab can equal, and a hit with no entry face selects no slot. They fail if one reader is edited
 * back to the world-origin frame. They do not show that the GPU computes the right numbers; the parity tests do
 * that where a GPU is available.
 */
class ESVTContourFramePinTest {

    private static String clSource;
    private static String compSource;

    @BeforeAll
    static void loadSources() {
        ShaderResourceLoader.clearCache();
        clSource = ShaderResourceLoader.loadShader("kernels/esvt_ray_traversal.cl");
        compSource = ShaderResourceLoader.loadShader("shaders/raycast_esvt.comp");
        assertNotNull(clSource);
        assertNotNull(compSource);
    }

    private static int count(String source, String needle) {
        int count = 0;
        for (int i = source.indexOf(needle); i >= 0; i = source.indexOf(needle, i + 1)) {
            count++;
        }
        return count;
    }

    /** The text from each call of {@code callee} (an assignment or a statement, not a definition) to its ';'. */
    private static java.util.List<String> callSites(String source, String callee) {
        var sites = new java.util.ArrayList<String>();
        for (int i = source.indexOf(callee + "("); i >= 0; i = source.indexOf(callee + "(", i + 1)) {
            int lineStart = source.lastIndexOf('\n', i) + 1;
            var prefix = source.substring(lineStart, i).trim();
            // a definition starts the line with its return type; a call is an assignment or a bare statement
            if (!prefix.isEmpty() && !prefix.endsWith("=")) {
                continue;
            }
            sites.add(source.substring(i, source.indexOf(';', i)));
        }
        return sites;
    }

    @Test
    void comp_everyContourCallMeasuresFromTheAnchor() {
        var sites = callSites(compSource, "refineHitWithContours");
        assertEquals(4, sites.size(), "raycast_esvt.comp has four leaf-hit sites (fresh and resume, two scans)");
        for (var site : sites) {
            assertTrue(site.contains("ray.origin - tetAnchor(cv0, cv1, cv2, cv3), ray.direction, childScale"),
                       "contour origin must be relative to the tetrahedron anchor, with the child's size: " + site);
        }
    }

    @Test
    void cl_everyContourCallMeasuresFromTheAnchor() {
        var sites = new java.util.ArrayList<>(callSites(clSource, "refineHitWithContoursInplace"));
        // The unused wrapper refineHitWithContours forwards its own parameters; it is not a traversal site
        sites.removeIf(site -> site.startsWith("refineHitWithContoursInplace(node, entryFace"));
        assertEquals(2, sites.size(), "esvt_ray_traversal.cl has two leaf-hit sites (fresh and resume)");
        for (var site : sites) {
            assertTrue(site.contains("rayOrigin - tetAnchor(cv0, cv1, cv2, cv3), rayDir, childScale"),
                       "contour origin must be relative to the tetrahedron anchor, with the child's size: " + site);
        }
    }

    @Test
    void bothReadersTakeTheAnchorAsTheComponentwiseMinimum() {
        assertTrue(compSource.contains("return min(min(v0, v1), min(v2, v3));"));
        assertTrue(clSource.contains("tetAnchor(float3 v0, float3 v1, float3 v2, float3 v3)"));
        int start = clSource.indexOf("float3 tetAnchor(");
        var body = clSource.substring(start, clSource.indexOf("\n}", start));
        for (var axis : new String[] { "x", "y", "z" }) {
            assertTrue(body.contains("v0." + axis) && body.contains("v1." + axis) && body.contains("v2." + axis)
                       && body.contains("v3." + axis), "kernel anchor must take the minimum of all four " + axis);
        }
    }

    @Test
    void parallelOutsideSlabIsASentinelNoRealSlabCanEqual() {
        assertTrue(compSource.contains("return vec2(1e30, -1e30);"));
        assertTrue(compSource.contains("contourHit.x > contourHit.y"), "shader must test the sentinel by entry > exit");
        assertTrue(clSource.contains("return (float2)(1e30f, -1e30f);"));
        assertTrue(clSource.contains("contourHit.x > contourHit.y"), "kernel must test the sentinel by entry > exit");
        assertFalse(compSource.contains("return vec2(-1.0, -1.0)") || compSource.contains("return vec2(-1, -1)"),
                    "the old (-1,-1) sentinel is a legal slab and must not return");
    }

    @Test
    void aHitWithNoEntryFaceSelectsNoContourSlot() {
        assertTrue(compSource.contains("contourMask == 0u || entryFace < 0"));
        assertTrue(clSource.contains("contourMask == 0u || entryFace < 0"));
    }
}
