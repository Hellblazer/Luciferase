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
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.lucien.tetree.TetreeConnectivity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Source pins for the cube root in the GPU readers (Luciferase-r8jrw). Headless: no GPU, no OpenCL, no GL.
 *
 * <p>The OpenCL kernel runs only where there is a GPU, and the GLSL shader is compiled by glslangValidator in the
 * "GPU Shader Validation" workflow, which also runs it under Mesa software GL 4.5 in a best-effort step (this laptop
 * has GL 4.1, and the compute shader needs 4.3). What can be checked without running either is that the text they carry means
 * what the CPU reader means. These tests parse the cube-root table and the Bey child cases out of both sources and
 * evaluate them against {@link ESVTChildGeometry}, and pin the structure that carries the vertices through the
 * traversal. They fail if a source is edited back to a single root, to the scaled child formula, or to an order of
 * the child vertices the CPU does not use. They do not show that either source compiles or computes the right
 * numbers; the parity tests do that where a GPU is present.
 */
class ESVTCubeRootSourcePinTest {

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

    /** The numbers of the vector literals between {@code start} and the next "};", three per vertex. */
    private static float[] table(String source, String start, String literal) {
        int from = source.indexOf(start);
        assertTrue(from >= 0, "table not found: " + start);
        int to = source.indexOf("};", from);
        var m = Pattern.compile(literal + "\\(\\s*(\\d)\\s*,\\s*(\\d)\\s*,\\s*(\\d)\\s*\\)").matcher(
        source.substring(from, to));
        var values = new float[24 * 3];
        int n = 0;
        while (m.find()) {
            for (int g = 1; g <= 3; g++) {
                values[n++] = Float.parseFloat(m.group(g));
            }
        }
        assertEquals(24 * 3, n, "24 vertices in " + start);
        return values;
    }

    @Test
    void theCubeRootTablesAreTheCpuTable() {
        var kernel = table(clSource, "CUBE_ROOT_SIMPLEX[24] = {", "\\(float3\\)");
        var shader = table(compSource, "CUBE_ROOT_SIMPLEX[6][4] = {", "vec3");
        for (int type = 0; type < 6; type++) {
            var cpu = new float[12];
            ESVTChildGeometry.cubeRootChildVertices(type, cpu);
            for (int i = 0; i < 12; i++) {
                assertEquals(cpu[i], kernel[type * 12 + i], 0.0f, "kernel type " + type + " coordinate " + i);
                assertEquals(cpu[i], shader[type * 12 + i], 0.0f, "shader type " + type + " coordinate " + i);
            }
        }
    }

    /** Evaluate one "case N: cv0 = a; cv1 = b; cv2 = c; cv3 = d; break;" line against a parent. */
    private static float[] evaluateCase(String source, int bey, float[] parent, boolean pointers) {
        var names = new HashMap<String, float[]>();
        for (int v = 0; v < 4; v++) {
            names.put("pv" + v, new float[] { parent[3 * v], parent[3 * v + 1], parent[3 * v + 2] });
        }
        int[][] edges = { { 0, 1 }, { 0, 2 }, { 0, 3 }, { 1, 2 }, { 1, 3 }, { 2, 3 } };
        for (var e : edges) {
            var mid = new float[3];
            for (int k = 0; k < 3; k++) {
                mid[k] = (parent[3 * e[0] + k] + parent[3 * e[1] + k]) * 0.5f;
            }
            names.put("m" + e[0] + e[1], mid);
        }
        String star = pointers ? "\\*" : "";
        var pattern = Pattern.compile((bey == 7 ? "(?:case 7|default)" : "case " + bey) + ":\\s*" + star + "cv0 = (\\w+);\\s*" + star
                                      + "cv1 = (\\w+);\\s*" + star + "cv2 = (\\w+);\\s*" + star + "cv3 = (\\w+);");
        var m = pattern.matcher(source);
        assertTrue(m.find(), "Bey case " + bey + " not found");
        var out = new float[12];
        for (int v = 0; v < 4; v++) {
            var value = names.get(m.group(v + 1));
            assertNotNull(value, "unknown vertex " + m.group(v + 1));
            System.arraycopy(value, 0, out, 3 * v, 3);
        }
        return out;
    }

    @Test
    void theBeyChildrenAreTheCpuChildrenInTheCpuVertexOrder() {
        // An irregular parent, so that a permuted vertex order cannot coincide with the right one
        float[] parent = { 0.1f, 0.2f, 0.3f, 0.9f, 0.15f, 0.35f, 0.4f, 0.8f, 0.25f, 0.55f, 0.6f, 0.95f };
        var cpu = new float[12];
        for (int parentType = 0; parentType < 6; parentType++) {
            for (int morton = 0; morton < 8; morton++) {
                ESVTChildGeometry.childVertices(parent, morton, parentType, cpu);
                int bey = TetreeConnectivity.INDEX_TO_BEY_NUMBER[parentType][morton];
                var kernel = evaluateCase(clSource, bey, parent, true);
                var shader = evaluateCase(compSource, bey, parent, false);
                assertArrayEquals(cpu, kernel, 1e-6f, "kernel, parent type " + parentType + " Morton " + morton);
                assertArrayEquals(cpu, shader, 1e-6f, "shader, parent type " + parentType + " Morton " + morton);
            }
        }
    }

    @Test
    void theShaderCarriesTheVerticesOnAStackAndTakesTheTypeFromTheNode() {
        // one push at each of the two descents, one restore at each of the two pops
        assertEquals(2, count(compSource, "stackV0[scale] = pv0;"));
        assertEquals(2, count(compSource, "pv0 = stackV0[scale];"));
        for (int v = 1; v < 4; v++) {
            assertEquals(2, count(compSource, "stackV" + v + "[scale] = pv" + v + ";"));
            assertEquals(2, count(compSource, "pv" + v + " = stackV" + v + "[scale];"));
        }
        // the child's type is the type its node stores: the cube root's slot index is not a Bey index
        assertEquals(2, count(compSource, "parentType = getTetType(esvt.nodes[parentIdx]);"));
        assertEquals(2, count(clSource, "parentType = getTetType(nodes[parentIdx]);"));
        assertFalse(compSource.contains("PARENT_TYPE_TO_CHILD_TYPE[parentType"));
        assertFalse(clSource.contains("PARENT_TYPE_TO_CHILD_TYPE[parentType"));
    }

    @Test
    void theContourSizeIsTheRealTetrahedronSize() {
        // scaleExp2 * 0.5 took the child's edge to be half the edge of the walk's root, which holds only when the
        // walk starts at one tetrahedron of edge 1; under a cube root the walk has one more level, so it was off by a
        // factor of 2 and every contour plane sat at the wrong height. The size is read from the vertices.
        assertFalse(clSource.contains("float childScale = scaleExp2"));
        assertFalse(compSource.contains("float childScale = scaleExp2"));
        assertEquals(2, count(clSource, "float childScale = tetSize(cv0, cv1, cv2, cv3);"));
        // the shader visits in the collect scan and the resume loop, a leaf and a level-of-detail node sharing one site each
        assertEquals(2, count(compSource, "float childScale = tetSize(cv0, cv1, cv2, cv3);"));
        assertFalse(compSource.contains("raySize >= scaleExp2"));
    }

    @Test
    void aSingleForwardDistanceIsAHitOnlyFromInsideTheTetrahedron() {
        // A ray that grazes one face of a tetrahedron it does not start in (a ray in the plane two root tetrahedra
        // share) gives one forward distance. Taking that as "the origin is inside" made a hit at t = 0, the camera.
        // The kernel and the shader take it as a hit only when the origin is inside, and both count the hits.
        // MollerTrumboreIntersectionTest checks the CPU reader's rule by running it. Whitespace is collapsed so a
        // line break or an indent change does not break the pin.
        assertTrue(squash(clSource).contains("hitCount >= 1 && maxFace >= 0 && tMax > -base && pointInTetrahedron("));
        var shader = squash(compSource);
        assertTrue(shader.contains("hitCount >= 1 && result.exitFace >= 0 && result.tExit > -base && pointInTetrahedron("));
        assertEquals(4, shader.split("hitCount\\+\\+;", -1).length - 1, "one count for each face of the tetrahedron");
    }

    @Test
    void theBoundaryToleranceIsTheSameInTheCpuReaderTheKernelAndTheShader() throws Exception {
        // A ray in the plane two root tetrahedra share crosses a tetrahedron along edges, where the barycentric u and v
        // are exactly 0 or 1 and float rounding decides. The three readers give the same answer there only while they
        // allow the same slack, so the three values are pinned to each other, and each source must apply it to both
        // bounds. The kernel and shader values are read out of their text; the CPU value by reflection.
        var field = com.hellblazer.luciferase.esvt.traversal.MollerTrumboreIntersection.class
                                                                                      .getDeclaredField("BOUNDARY_TOLERANCE");
        field.setAccessible(true);
        float cpu = field.getFloat(null);

        var kernel = Pattern.compile("#define BOUNDARY_TOLERANCE ([0-9.eE+-]+)f").matcher(clSource);
        assertTrue(kernel.find(), "the kernel defines BOUNDARY_TOLERANCE");
        var shader = Pattern.compile("const float BOUNDARY_TOLERANCE = ([0-9.eE+-]+);").matcher(compSource);
        assertTrue(shader.find(), "the shader declares BOUNDARY_TOLERANCE");

        assertEquals(1e-5f, cpu, 0f, "the CPU value");
        assertEquals(cpu, Float.parseFloat(kernel.group(1)), 0f, "the kernel value");
        assertEquals(cpu, Float.parseFloat(shader.group(1)), 0f, "the shader value");

        // The slack grows with the depth: the larger of BOUNDARY_TOLERANCE and the float error of a position over the
        // triangle's edge. A ray along an edge that several leaves share enters none of them at depth 9 with the
        // constant alone (the clip then drops the hit); the float error constant is pinned the same way.
        var errField = com.hellblazer.luciferase.esvt.traversal.MollerTrumboreIntersection.class
                                                                                         .getDeclaredField("BOUNDARY_FLOAT_ERROR");
        errField.setAccessible(true);
        float cpuError = errField.getFloat(null);
        var kernelError = Pattern.compile("#define BOUNDARY_FLOAT_ERROR ([0-9.eE+-]+)f").matcher(clSource);
        assertTrue(kernelError.find(), "the kernel defines BOUNDARY_FLOAT_ERROR");
        var shaderError = Pattern.compile("const float BOUNDARY_FLOAT_ERROR = ([0-9.eE+-]+);").matcher(compSource);
        assertTrue(shaderError.find(), "the shader declares BOUNDARY_FLOAT_ERROR");
        assertEquals(4e-7f, cpuError, 0f, "the CPU value");
        assertEquals(cpuError, Float.parseFloat(kernelError.group(1)), 0f, "the kernel value");
        assertEquals(cpuError, Float.parseFloat(shaderError.group(1)), 0f, "the shader value");

        var cl = squash(clSource);
        // floatError is BOUNDARY_FLOAT_ERROR but for a small cell (ESVTShaderSourcePinTest)
        assertTrue(cl.contains("float floatError = BOUNDARY_FLOAT_ERROR;"));
        assertTrue(squash(compSource).contains("float floatError = BOUNDARY_FLOAT_ERROR;"));
        assertTrue(cl.contains("float tol = max(BOUNDARY_TOLERANCE, floatError / min(length(edge1), length(edge2)));"));
        assertTrue(cl.contains("u < -tol || u > 1.0f + tol"));
        assertTrue(cl.contains("v < -tol || u + v > 1.0f + tol"));
        var comp = squash(compSource);
        assertTrue(comp.contains("float tol = max(BOUNDARY_TOLERANCE, floatError / min(length(edge1), length(edge2)));"));
        assertTrue(comp.contains("u < -tol || u > 1.0 + tol"));
        assertTrue(comp.contains("v < -tol || u + v > 1.0 + tol"));
    }

    @Test
    void theReoriginIsTheSameInTheCpuReaderTheKernelAndTheShader() throws Exception {
        // A ray whose entry into the unit cube is over REORIGIN_DISTANCE away starts REORIGIN_MARGIN before it, computed
        // with one rounding (fma) along the direction, which no reader rewrites, and the distance reported adds the shift back. A camera
        // 100 away otherwise loses the leaves and the slabs of a depth-9 tree to float error.
        for (var name : new String[] { "REORIGIN_DISTANCE", "REORIGIN_MARGIN" }) {
            var field = com.hellblazer.luciferase.esvt.traversal.ESVTTraversal.class.getDeclaredField(name);
            field.setAccessible(true);
            float cpu = field.getFloat(null);
            var kernel = Pattern.compile("#define " + name + " ([0-9.eE+-]+)f").matcher(clSource);
            assertTrue(kernel.find(), "the kernel defines " + name);
            var shader = Pattern.compile("const float " + name + " = ([0-9.eE+-]+);").matcher(compSource);
            assertTrue(shader.find(), "the shader declares " + name);
            assertEquals(cpu, Float.parseFloat(kernel.group(1)), 0f, name + " in the kernel");
            assertEquals(cpu, Float.parseFloat(shader.group(1)), 0f, name + " in the shader");
        }
        var distance = com.hellblazer.luciferase.esvt.traversal.ESVTTraversal.class.getDeclaredField("REORIGIN_DISTANCE");
        distance.setAccessible(true);
        assertEquals(2f, distance.getFloat(null), 0f);
        var margin = com.hellblazer.luciferase.esvt.traversal.ESVTTraversal.class.getDeclaredField("REORIGIN_MARGIN");
        margin.setAccessible(true);
        assertEquals(0.25f, margin.getFloat(null), 0f);

        var cl = squash(clSource);
        assertTrue(cl.contains("float givenLength = length(rayDir);"), "the kernel measures the direction");
        assertTrue(cl.contains("if (rootHit_tEntry * givenLength > REORIGIN_DISTANCE)"));
        assertTrue(cl.contains("tShift = rootHit_tEntry - REORIGIN_MARGIN / givenLength;"));
        assertTrue(cl.contains("rayOrigin = fma((float3)(tShift), rayDir, rayOrigin);"));
        assertTrue(cl.contains("bestT + tShift"), "the kernel adds the shift back to the distance");
        var comp = squash(compSource);
        assertTrue(comp.contains("float givenLength = length(ray.direction);"), "the shader measures the direction");
        assertTrue(comp.contains("if (rootHit.tEntry * givenLength > REORIGIN_DISTANCE)"));
        assertTrue(comp.contains("tShift = rootHit.tEntry - REORIGIN_MARGIN / givenLength;"));
        assertTrue(comp.contains("rayOrigin = fma(vec3(tShift), ray.direction, rayOrigin);"));
        assertTrue(comp.contains("rayTmin = ray.tmin - tShift;"));
        assertTrue(comp.contains("(childHit.tEntry + tShift) * ray.dir_sz + ray.orig_sz"),
                   "the footprint test uses the distance from the camera");
    }

    @Test
    void theLevelOfDetailStopIsOffByDefaultAndTheShaderFootprintComesFromTheProjection() throws Exception {
        // The pixel-footprint stop is a setting (Luciferase-r8jrw): off in the renderer, the CPU reader and, having none, the
        // kernel; the shader reads it from bit 3 of the render flags, which the renderer writes from its setter.
        var comp = squash(compSource);
        assertTrue(comp.contains("const uint FLAG_LOD_STOP = 8u;"));
        assertTrue(comp.contains("bool lodStop = (renderFlags.flags & FLAG_LOD_STOP) != 0u;"));
        assertTrue(comp.contains("bool drawn = isChildLeaf(node, childIdx); if (!drawn && lodStop) {"));
        assertTrue(comp.contains("float footprint = (childHit.tEntry + tShift) * ray.dir_sz + ray.orig_sz;"),
                   "the footprint is of the distance from the camera");
        assertTrue(comp.contains("drawn = footprint >= tetSize(cv0, cv1, cv2, cv3);"));
        assertEquals(2, comp.split("bool drawn = isChildLeaf", -1).length - 1, "both visit sites");
        assertTrue(!comp.contains("(1 + t) * 2") && !comp.contains("float pixelSize = 2.0 / float(imageSize"),
                   "the footprint is not a constant of the width");
        assertTrue(comp.contains("ray.dir_sz = max(length(directionRight - ray.direction), length(directionLower - ray.direction));"),
                   "the footprint is the larger of the pixel's two sides");
        assertTrue(comp.contains("ray.orig_sz = length(ray.origin - eye) * ray.dir_sz;"), "the footprint at the ray origin is its distance from the camera times the angle");
        assertEquals(2, count(comp, "if (isChildLeaf(node, childIdx)) { // only a leaf carries a contour"),
                     "the contour refinement is only of a leaf, at both visit sites: a node the stop draws is the whole tetrahedron");
        assertTrue(comp.contains("const uint FLAG_RAY_OUTPUT = 16u;"));
        assertTrue(comp.contains("uint component = (renderFlags.flags >> 8) & 15u;"));
        assertTrue(comp.contains("mat4 invProj = inverse(camera.projMatrix); mat4 invView = inverse(camera.viewMatrix);"),
                   "rays come from the inverse of the projection and of the view, not of their product");
        assertTrue(!comp.contains("inverse(camera.projMatrix * camera.viewMatrix)"));

        var flag = Class.forName("com.hellblazer.luciferase.esvt.gpu.ESVTComputeRenderer").getDeclaredField("FLAG_LOD_STOP");
        flag.setAccessible(true);
        assertEquals(8, flag.getInt(null), "the renderer's bit is the shader's");
        var rayFlag = Class.forName("com.hellblazer.luciferase.esvt.gpu.ESVTComputeRenderer").getDeclaredField("FLAG_RAY_OUTPUT");
        rayFlag.setAccessible(true);
        assertEquals(16, rayFlag.getInt(null), "the renderer's ray-output bit is the shader's");
        assertTrue(!new com.hellblazer.luciferase.esvt.gpu.ESVTComputeRenderer(8, 8).isLodStopEnabled(), "the renderer's stop is off by default");
        var lodField = com.hellblazer.luciferase.esvt.traversal.ESVTTraversal.class.getDeclaredField("pixelPerDistance");
        lodField.setAccessible(true);
        assertEquals(0f, lodField.getFloat(new com.hellblazer.luciferase.esvt.traversal.ESVTTraversal()), 0f, "the reader's stop is off by default");
        assertTrue(!squash(clSource).contains("footprint"), "the kernel has no stop");
    }

    @Test
    void theOriginInsideToleranceIsTheSameInTheCpuReaderTheKernelAndTheShader() throws Exception {
        // The "origin is inside" test (a single forward hit is a hit at t = 0 only when the origin is inside) has its
        // own slack on the barycentric coordinates. A value of -1e-5 written out in three places could drift in one;
        // each copy is now a named constant, and the three values and their uses are pinned.
        var field = com.hellblazer.luciferase.esvt.traversal.MollerTrumboreIntersection.class
                                                                                      .getDeclaredField("INSIDE_TOLERANCE");
        field.setAccessible(true);
        float cpu = field.getFloat(null);

        var kernel = Pattern.compile("#define INSIDE_TOLERANCE ([0-9.eE+-]+)f").matcher(clSource);
        assertTrue(kernel.find(), "the kernel defines INSIDE_TOLERANCE");
        var shader = Pattern.compile("const float INSIDE_TOLERANCE = ([0-9.eE+-]+);").matcher(compSource);
        assertTrue(shader.find(), "the shader declares INSIDE_TOLERANCE");

        assertEquals(1e-5f, cpu, 0f, "the CPU value");
        assertEquals(cpu, Float.parseFloat(kernel.group(1)), 0f, "the kernel value");
        assertEquals(cpu, Float.parseFloat(shader.group(1)), 0f, "the shader value");

        // it is applied to the least of the four coordinates
        var use = "leastBarycentric(p, v0, v1, v2, v3) >= -INSIDE_TOLERANCE;";
        assertTrue(squash(clSource).contains(use), "the kernel applies it to the least coordinate");
        assertTrue(squash(compSource).contains(use), "the shader applies it to the least coordinate");
        assertTrue(clSource.contains("fmin(fmin(l0, l1), fmin(l2, l3))"), "the kernel takes all four coordinates");
        assertTrue(compSource.contains("min(min(l0, l1), min(l2, l3))"), "the shader takes all four coordinates");
        // The CPU copy is run at the boundary by MollerTrumboreIntersectionTest.theOriginInsideSlackIsOneTolerance
    }

    private static String squash(String source) {
        return source.replaceAll("\\s+", " ");
    }
}
