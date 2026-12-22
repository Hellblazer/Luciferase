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
 * Text pins for the contour frame in the GPU readers (Luciferase-r8jrw): each test reads the source text of the shader
 * and the kernel and looks for the lines that make them agree with the CPU reader. Nothing here runs either of them.
 * Headless: no GPU, no OpenCL.
 *
 * <p>A contour plane is measured from the tetrahedron's anchor vertex in units of its size. The CPU reader's
 * behaviour is tested by running it ({@code ESVTContourTraversalTest}); the shader and the kernel can only be run
 * on a GPU, so these tests pin the text that makes them agree with it: every call into the contour intersection
 * subtracts the anchor, the anchor is the componentwise minimum, only a stamped node is clipped, a contour index past the
 * contour buffer is no contour, and a hit with no entry face selects no slot. They fail if one reader is edited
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
        assertEquals(2, sites.size(), "raycast_esvt.comp has two drawn-node sites (fresh and resume; a level-of-detail node and a leaf share one)");
        for (var site : sites) {
            assertTrue(site.contains("rayOrigin - tetAnchor(cv0, cv1, cv2, cv3), ray.direction, childScale"),
                       "contour origin must be relative to the tetrahedron anchor, with the child's size: " + site);
        }
    }

    @Test
    void cl_everyContourCallMeasuresFromTheAnchor() {
        var sites = callSites(clSource, "refineHitWithContoursInplace");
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
    void aContourClipsTheLeafHitToItsSlabAndTheShaderAndKernelSkipAMissedLeaf() {
        // The CPU reader clips the ray to the slab and skips a leaf whose clipped interval is empty
        // (ESVTContourClipTest runs that); the shader and the kernel cannot be run here without a device, so pin
        // that each has the slab test and that every call of the refinement is followed by the skip, before bestT is
        // updated
        for (var source : new String[] { compSource, clSource }) {
            assertTrue(source.contains("halfThick"), "the slab's half thickness is used");
            assertFalse(source.contains("intersectContour") || source.contains("contourHit"), "no second slab test");
            assertFalse(source.contains("1e30, -1e30)") || source.contains("1e30f, -1e30f)"),
                        "no parallel-outside sentinel");
        }
        int shaderCalls = 0;
        for (int i = compSource.indexOf("= refineHitWithContours("); i >= 0;
             i = compSource.indexOf("= refineHitWithContours(", i + 1)) {
            var between = compSource.substring(i, compSource.indexOf("contourRef.t < bestT", i));
            assertTrue(between.contains("if (contourRef.miss) {") && between.contains("continue;"),
                       "a leaf the slab misses must be skipped: " + between);
            shaderCalls++;
        }
        assertEquals(2, shaderCalls, "the shader refines at two call sites");
        int kernelCalls = 0;
        for (int i = clSource.indexOf("refineHitWithContoursInplace(\n"); i >= 0;
             i = clSource.indexOf("refineHitWithContoursInplace(\n", i + 1)) {
            var between = clSource.substring(i, clSource.indexOf("contourT < bestT", i));
            assertTrue(between.contains("if (contourMiss != 0) {") && between.contains("continue;"),
                       "a leaf the slab misses must be skipped: " + between);
            kernelCalls++;
        }
        assertEquals(2, kernelCalls, "the kernel refines at two call sites");
    }

    @Test
    void theOctahedralBeyChildrenMatchTheCpuReader() {
        // Bey 4, 6 and 7 once used vertex sets that did not tile the octahedron (CPU: a0d25eb3 fixed only the CPU)
        assertTrue(clSource.contains("case 4: *cv0 = m01; *cv1 = m02; *cv2 = m03; *cv3 = m13; break;"));
        assertTrue(clSource.contains("case 6: *cv0 = m02; *cv1 = m03; *cv2 = m13; *cv3 = m23; break;"));
        assertTrue(clSource.contains("case 7: *cv0 = m02; *cv1 = m12; *cv2 = m13; *cv3 = m23; break;"));
        assertTrue(compSource.contains("cv0 = m01; cv1 = m02; cv2 = m03; cv3 = m13;"));
        assertTrue(compSource.contains("cv0 = m02; cv1 = m03; cv2 = m13; cv3 = m23;"));
        assertTrue(compSource.contains("cv0 = m02; cv1 = m12; cv2 = m13; cv3 = m23;"));
    }

    @Test
    void aHitWithNoEntryFaceSelectsNoContourSlot() {
        assertTrue(compSource.contains("contourMask == 0u || entryFace < 0"));
        assertTrue(clSource.contains("contourMask == 0u || entryFace < 0"));
    }

    @Test
    void onlyAStampedLeafIsClippedAndAnIndexPastTheBufferIsNoContour() {
        // the CPU reader's gate is ESVTNodeUnified.hasContourClip (ESVTContourStampTest runs it); the shader and the
        // kernel read bit 0 of the contour descriptor and refine without clipping when it is clear
        assertTrue(compSource.contains("(node.y & 1u) == 0u"), "the shader tests the clip stamp");
        assertTrue(clSource.contains("(node.contourDescriptor & 1u) == 0u"), "the kernel tests the clip stamp");
        // the bounds check comes before the first read of the contour table
        int shaderRead = compSource.indexOf("int contour = contourData.contours[");
        assertTrue(shaderRead > 0 && compSource.lastIndexOf("contourData.contours.length()", shaderRead) > 0
                   && compSource.lastIndexOf("contourData.contours.length()", shaderRead) > compSource.lastIndexOf("{", shaderRead - 400),
                   "the shader checks the index against the buffer length before it reads");
        int kernelRead = clSource.indexOf("int contour = contours[");
        assertTrue(kernelRead > 0 && clSource.lastIndexOf(">= contourCount", kernelRead) > 0,
                   "the kernel checks the index against contourCount before it reads");
        assertTrue(clSource.contains("const uint contourCount"), "the kernel takes the contour count as an argument");
        assertEquals(2, count(clSource, "contours, contourCount,"), "both kernel call sites pass the count");
    }
}
