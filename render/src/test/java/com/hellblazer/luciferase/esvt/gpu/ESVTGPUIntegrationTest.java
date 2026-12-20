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

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.io.ESVTDeserializer;
import com.hellblazer.luciferase.esvt.io.ESVTSerializer;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.Platform;

import javax.vecmath.Vector3f;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.system.MemoryUtil.NULL;

/**
 * Integration tests for ESVT GPU rendering pipeline.
 *
 * GPU tests are disabled by default (require OpenGL context and sandbox bypass).
 * Run with: RUN_GPU_TESTS=true mvn test -Dtest=ESVTGPUIntegrationTest
 *
 * @author hal.hildebrand
 */
class ESVTGPUIntegrationTest {

    @TempDir
    Path tempDir;

    /**
     * Test ESVTGPUMemory creation and node operations (no GPU required)
     */
    @Test
    void testESVTGPUMemoryNodeOperations() {
        // Create a small test tree
        var nodes = new ESVTNodeUnified[4];

        // Root node (type 0)
        nodes[0] = new ESVTNodeUnified((byte) 0);
        nodes[0].setValid(true);
        nodes[0].setChildMask(0b00001111); // 4 children
        nodes[0].setLeafMask(0b00001111);  // All are leaves
        nodes[0].setChildPtr(1);           // Children start at index 1

        // Child nodes (types derived from parent type 0)
        for (int i = 1; i < 4; i++) {
            nodes[i] = new ESVTNodeUnified(nodes[0].getChildType(i - 1));
            nodes[i].setValid(true);
        }

        // Create ESVTData
        var esvtData = new ESVTData(nodes, 0, 2, 3, 1);

        // Verify data
        assertEquals(4, esvtData.nodeCount());
        assertEquals(0, esvtData.rootType());
        assertEquals(32, esvtData.sizeInBytes()); // 4 * 8 bytes
        assertNotNull(esvtData.root());
    }

    /**
     * Test ESVTData serialization round-trip via ESVTSerializer/ESVTDeserializer (no GPU required).
     * Uses the far-pointer-aware file path to avoid the silent data loss of the deleted
     * fromByteBuffer() helper (Luciferase-7wzml.30).
     */
    @Test
    void testESVTDataByteBufferSerialization() throws IOException {
        // Create nodes
        var nodes = new ESVTNodeUnified[2];
        nodes[0] = new ESVTNodeUnified((byte) 0);
        nodes[0].setValid(true);
        nodes[0].setChildMask(0b00000001);
        nodes[0].setLeafMask(0b00000001);
        nodes[0].setChildPtr(1);

        nodes[1] = new ESVTNodeUnified((byte) 0);
        nodes[1].setValid(true);

        var esvtData = new ESVTData(nodes, 0, 1, 1, 1);

        // Verify node-only GPU buffer is still intact
        ByteBuffer buffer = esvtData.toByteBuffer();
        assertNotNull(buffer);
        assertEquals(16, buffer.remaining()); // 2 * 8 bytes

        // Round-trip through the far-pointer-aware serializer/deserializer
        var tmpFile = tempDir.resolve("test.esvt");
        try (var ser = new ESVTSerializer()) {
            ser.serialize(esvtData, tmpFile);
        }
        ESVTData restored;
        try (var des = new ESVTDeserializer()) {
            restored = des.deserialize(tmpFile);
        }
        assertEquals(esvtData.nodeCount(), restored.nodeCount());
        assertEquals(esvtData.rootType(), restored.rootType());
        assertEquals(esvtData.farPointerCount(), restored.farPointerCount());

        // Verify node content
        assertTrue(restored.root().isValid());
        assertEquals(0b00000001, restored.root().getChildMask());
    }

    /**
     * Test ESVTNodeUnified child type derivation.
     * The mapping is: Morton index → Bey index (via INDEX_TO_BEY_NUMBER) → child type (via PARENT_TYPE_TO_CHILD_TYPE)
     */
    @Test
    void testChildTypeDerivation() {
        // Parent type 0 should produce specific child types
        var parent = new ESVTNodeUnified((byte) 0);

        // For parent type 0 (t8code dtet labeling, RDR-010 Luciferase-4pd):
        // INDEX_TO_BEY_NUMBER[0] = {0,1,4,5,2,7,6,3} (Morton → Bey, unchanged)
        // PARENT_TYPE_TO_CHILD_TYPE[0] = {0,0,0,0,4,5,2,1} (Bey → child type, t8code type_of_child)
        assertEquals(0, parent.getChildType(0));  // Morton 0 → Bey 0 → type 0
        assertEquals(0, parent.getChildType(1));  // Morton 1 → Bey 1 → type 0
        assertEquals(4, parent.getChildType(2));  // Morton 2 → Bey 4 → type 4
        assertEquals(5, parent.getChildType(3));  // Morton 3 → Bey 5 → type 5
        assertEquals(0, parent.getChildType(4));  // Morton 4 → Bey 2 → type 0
        assertEquals(1, parent.getChildType(5));  // Morton 5 → Bey 7 → type 1
        assertEquals(2, parent.getChildType(6));  // Morton 6 → Bey 6 → type 2
        assertEquals(0, parent.getChildType(7));  // Morton 7 → Bey 3 → type 0

        // Parent type 3 should produce different child types
        var parent3 = new ESVTNodeUnified((byte) 3);

        // INDEX_TO_BEY_NUMBER[3] = {0,1,5,4,6,7,2,3}
        // PARENT_TYPE_TO_CHILD_TYPE[3] = {3,3,3,3,5,4,1,2} (t8code type_of_child)
        assertEquals(3, parent3.getChildType(0));  // Morton 0 → Bey 0 → type 3
        assertEquals(1, parent3.getChildType(4));  // Morton 4 → Bey 6 → type 1
        assertEquals(2, parent3.getChildType(5));  // Morton 5 → Bey 7 → type 2
    }

    /**
     * Test ESVTComputeRenderer creation (no GPU required for construction)
     */
    @Test
    void testESVTComputeRendererCreation() {
        var renderer = new ESVTComputeRenderer(800, 600);

        assertNotNull(renderer);
        assertEquals(800, renderer.getFrameWidth());
        assertEquals(600, renderer.getFrameHeight());
        assertFalse(renderer.isInitialized());
        assertFalse(renderer.isDisposed());
    }

    /**
     * Test ESVT shader file exists and can be loaded
     */
    @Test
    void testESVTShaderFileExists() {
        var shaderStream = getClass().getResourceAsStream("/shaders/raycast_esvt.comp");
        assertNotNull(shaderStream, "ESVT shader file should exist in resources");
    }

    /**
     * GPU integration test - requires OpenGL context
     * Run with: RUN_GPU_TESTS=true mvn test -Pgpu-macos
     * The gpu-macos profile automatically adds -XstartOnFirstThread on macOS.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testGPURenderingPipeline() {
        System.out.println("\n=== ESVT GPU Rendering Test ===");
        System.out.println("Platform: " + Platform.get().getName());

        // Note: -XstartOnFirstThread is passed by Maven profile but may not appear
        // in ManagementFactory.getInputArguments() as it's processed early by the JVM.
        // We'll detect macOS issues via GLFW initialization failure instead.

        // Setup GLFW error callback
        GLFWErrorCallback errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);

        boolean glfwInitialized = false;
        long window = NULL;
        ESVTGPUMemory esvtMemory = null;
        ESVTComputeRenderer renderer = null;

        try {
            // Initialize GLFW
            if (!glfwInit()) {
                System.out.println("GLFW initialization failed - skipping GPU test");
                Assumptions.assumeTrue(false, "GLFW initialization failed");
                return;
            }
            glfwInitialized = true;
            System.out.println("GLFW initialized");

            // Configure for headless OpenGL 4.3
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);

            if (Platform.get() == Platform.MACOSX) {
                glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
            }

            // Create hidden window
            window = glfwCreateWindow(256, 256, "ESVT Test", NULL, NULL);
            if (window == NULL) {
                // macOS only supports OpenGL 4.1, but compute shaders require 4.3
                if (Platform.get() == Platform.MACOSX) {
                    System.out.println("macOS only supports OpenGL 4.1 - compute shaders require 4.3");
                    Assumptions.assumeTrue(false,
                        "macOS does not support OpenGL 4.3 compute shaders (max is 4.1)");
                } else {
                    System.out.println("Failed to create GLFW window - skipping GPU test");
                    Assumptions.assumeTrue(false, "Failed to create GLFW window");
                }
                return;
            }
            System.out.println("GLFW window created");

            // Make OpenGL context current
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println("OpenGL context created");

            // Print GPU info
            System.out.println("Vendor: " + glGetString(GL_VENDOR));
            System.out.println("Renderer: " + glGetString(GL_RENDERER));
            System.out.println("OpenGL: " + glGetString(GL_VERSION));

            // Create test ESVT data
            var nodes = createTestTetrahedralTree();
            var esvtData = new ESVTData(nodes, 0, 3, 4, 3);
            System.out.println("Created ESVT data: " + esvtData);

            // Upload to GPU
            esvtMemory = new ESVTGPUMemory(esvtData);
            esvtMemory.uploadToGPU();
            System.out.println("Uploaded ESVT data to GPU");

            // Create and initialize renderer
            renderer = new ESVTComputeRenderer(256, 256);
            renderer.initialize();
            System.out.println("Initialized ESVT renderer");

            // Render a frame
            var cameraPos = new Vector3f(2.0f, 2.0f, 2.0f);
            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            renderer.renderFrame(esvtMemory, cameraPos, lookAt, 60.0f);
            System.out.println("Rendered frame");

            // Verify output texture was created
            int outputTexture = renderer.getOutputTexture();
            assertTrue(outputTexture > 0, "Output texture should be created");
            System.out.println("Output texture ID: " + outputTexture);

            // Check for OpenGL errors
            int error = glGetError();
            assertEquals(GL_NO_ERROR, error, "No OpenGL errors should occur");

            System.out.println("\n=== ESVT GPU Rendering Test PASSED ===\n");

        } finally {
            // Cleanup
            if (renderer != null) {
                renderer.dispose();
            }
            if (esvtMemory != null) {
                esvtMemory.dispose();
            }
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            if (glfwInitialized) {
                glfwTerminate();
            }
            // Unregister before free: GLFW keeps the callback pointer after glfwTerminate, so freeing
            // it first leaves a dangling pointer (Luciferase-8znoq.87).
            glfwSetErrorCallback(null);
            if (errorCallback != null) {
                errorCallback.free();
            }
        }
    }

    /**
     * Runs the GLSL ray caster on a voxel-built sphere (a cube root tree, Luciferase-r8jrw) and compares which pixels
     * it lights with which pixels the CPU reader hits for the same camera. Before this test nothing executed the
     * shader's cube-root descent, its vertex stack or its isValid test on a builder tree.
     *
     * <p>A pixel is lit when its colour is not the background. The CPU rays pass through the pixel centres of a
     * look-at camera built here from the camera position, the target and the field of view, independently of the
     * renderer's matrices. The shader agrees when it lights at least 98 percent of the pixels the CPU hits and lights
     * at most 2 percent more than that (the thresholds of the OpenCL parity test). The cameras sit off every symmetry
     * plane of the cube, one of them on the -x side, which the old single type-0 root did not cover, and one inside the
     * sphere, where every ray starts inside a leaf tetrahedron. The test fails
     * when fewer than 300 pixels are hit, so that a blank picture cannot agree with a blank mask.
     *
     * <p>Needs a GL 4.3 context: the mesa-software-test job (llvmpipe, GL 4.5) runs it in its best-effort step; macOS
     * (GL 4.1) skips it.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testCubeRootShaderLitPixelsMatchTheCpuReader() {
        final int size = 128;
        var errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);
        boolean glfwInitialized = false;
        long window = NULL;
        ESVTGPUMemory memory = null;
        ESVTComputeRenderer renderer = null;
        try {
            if (!glfwInit()) {
                Assumptions.assumeTrue(false, "GLFW initialization failed");
                return;
            }
            glfwInitialized = true;
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            if (Platform.get() == Platform.MACOSX) {
                glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
            }
            window = glfwCreateWindow(size, size, "ESVT shader parity", NULL, NULL);
            if (window == NULL) {
                Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
                return;
            }
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println("SHADER_PARITY context: " + glGetString(GL_RENDERER) + ", " + glGetString(GL_VERSION));

            var builder = new ESVTBuilder(ESVTBuilder.NO_CONTOURS);
            var data = builder.buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64);
            assertEquals(0, builder.leavesDrawnElsewhere());
            assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.nodes()[0].getTetType(), "a builder tree has a cube root");

            memory = new ESVTGPUMemory(data);
            memory.uploadToGPU();
            renderer = new ESVTComputeRenderer(size, size);
            renderer.initialize();

            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            float fov = 40.0f;
            // The (2,2,2) camera puts its centre column of rays in the plane x = z that two root tetrahedra share. The
            // last camera sits inside the sphere: every ray starts inside a leaf tetrahedron, so every pixel is a
            // hit at t = 0 in all three readers (the origin-inside rule of Luciferase-r8jrw)
            var cameras = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                           new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(2.0f, 2.0f, 2.0f),
                                           new Vector3f(0.47f, 0.52f, 0.40f) };
            var cpu = new ESVTTraversal();
            var failures = new ArrayList<String>();
            for (int cam = 0; cam < cameras.length; cam++) {
                renderer.renderFrame(memory, cameras[cam], lookAt, fov);
                var lit = readLitPixels(renderer.getOutputTexture(), size);
                var rays = lookAtRays(cameras[cam], lookAt, fov, size);
                int cpuHits = 0, agreed = 0, shaderOnly = 0, litTotal = 0;
                var shown = new ArrayList<String>();
                for (int i = 0; i < size * size; i++) {
                    boolean cpuHit = cpu.castRay(rays[i], data.nodes(), data.contours(), data.farPointers(), 0).hit;
                    if (cpuHit) {
                        cpuHits++;
                    }
                    if (lit[i]) {
                        litTotal++;
                    }
                    if (cpuHit && lit[i]) {
                        agreed++;
                    } else if (lit[i]) {
                        shaderOnly++;
                    }
                    if (cpuHit != lit[i] && shown.size() < 8) {
                        shown.add("pixel (" + (i % size) + "," + (i / size) + ") cpu " + cpuHit + " shader " + lit[i]);
                    }
                }
                System.out.printf("SHADER_PARITY camera %d: CPU hits %d, shader lit %d, agreed %d (%.2f%% of CPU hits), "
                                  + "shader-only %d (%.2f%%)%n", cam, cpuHits, litTotal, agreed,
                                  cpuHits == 0 ? 0.0 : 100.0 * agreed / cpuHits, shaderOnly,
                                  cpuHits == 0 ? 0.0 : 100.0 * shaderOnly / cpuHits);
                shown.forEach(m -> System.out.println("   " + m));
                if (cpuHits < 300) {
                    failures.add("camera " + cam + ": only " + cpuHits + " CPU hits, the view shows too little");
                }
                if (agreed < 0.98 * cpuHits) {
                    failures.add("camera " + cam + ": the shader lights " + agreed + " of " + cpuHits + " CPU hits");
                }
                if (shaderOnly > 0.02 * cpuHits) {
                    failures.add("camera " + cam + ": the shader lights " + shaderOnly + " pixels the CPU misses");
                }
            }
            assertTrue(failures.isEmpty(), String.join("; ", failures));
        } finally {
            if (renderer != null) {
                renderer.dispose();
            }
            if (memory != null) {
                memory.dispose();
            }
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            if (glfwInitialized) {
                glfwTerminate();
            }
            glfwSetErrorCallback(null);
            errorCallback.free();
        }
    }

    /**
     * The ESVO compute shader ({@code raycast.comp}) reads its camera from a std140 uniform block of four {@code mat4}.
     * GLSL stores a {@code mat4} by column, so {@code ComputeShaderRenderer.putMatrixInBuffer} has to write each matrix
     * column by column; it wrote rows, and the shader got the transpose of every matrix (Luciferase-r8jrw: the same
     * defect as {@code ESVTComputeRenderer}'s, where the ESVT picture was wrong).
     *
     * <p>This runs the repo's own upload ({@code updateCameraUniforms}, reached by reflection because it is private)
     * and a one-line compute shader that carries the uniform block text out of {@code raycast.comp} unchanged, and
     * compares {@code camera.viewMatrix * p} and the other three products with the same products computed on the CPU.
     * A picture would be a better test, but {@code raycast.comp} has no miss colour (it writes the normal as colour for
     * every pixel), and under Mesa its picture of a solid cube seen from the front is not a square even with the
     * fix, so there is no pixel oracle; that is a separate matter and is not claimed fixed here.
     *
     * <p>Needs a GL 4.3 context, like the other test in this class that carries the RUN_GPU_TESTS gate.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testEsvoCameraBlockReachesTheShaderAsTheMatricesWereGiven() throws Exception {
        var errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);
        boolean glfwInitialized = false;
        long window = NULL;
        com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer renderer = null;
        int program = 0, shader = 0, ssbo = 0;
        try {
            if (!glfwInit()) {
                Assumptions.assumeTrue(false, "GLFW initialization failed");
                return;
            }
            glfwInitialized = true;
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            if (Platform.get() == Platform.MACOSX) {
                glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
            }
            window = glfwCreateWindow(64, 64, "ESVO camera block", NULL, NULL);
            if (window == NULL) {
                Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
                return;
            }
            glfwMakeContextCurrent(window);
            GL.createCapabilities();

            renderer = new com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer(64, 64);
            renderer.initialize();

            // Four matrices that are not symmetric, so that a transpose shows
            var view = new javax.vecmath.Matrix4f(0.6f, 0.0f, -0.8f, 0.3f,  -0.3f, 0.9f, -0.2f, -1.1f,
                                                  0.7f, 0.4f, 0.5f, -2.0f,   0.0f, 0.0f, 0.0f, 1.0f);
            var proj = new javax.vecmath.Matrix4f(1.7f, 0.0f, 0.0f, 0.0f,  0.0f, 1.9f, 0.0f, 0.0f,
                                                  0.0f, 0.0f, -1.2f, -0.6f,  0.0f, 0.0f, -1.0f, 0.0f);
            var objectToWorld = new javax.vecmath.Matrix4f(2.0f, 0.0f, 0.0f, 1.5f,  0.0f, 0.5f, 0.0f, -0.5f,
                                                           0.0f, 0.0f, 1.25f, 3.0f,  0.0f, 0.0f, 0.0f, 1.0f);
            var octreeToObject = new javax.vecmath.Matrix4f(1.0f, 0.2f, 0.0f, 0.1f,  0.0f, 1.0f, 0.3f, 0.2f,
                                                            0.4f, 0.0f, 1.0f, 0.3f,  0.0f, 0.0f, 0.0f, 1.0f);

            var update = renderer.getClass().getDeclaredMethod("updateCameraUniforms", javax.vecmath.Matrix4f.class,
                    javax.vecmath.Matrix4f.class, javax.vecmath.Matrix4f.class, javax.vecmath.Matrix4f.class);
            update.setAccessible(true);
            update.invoke(renderer, view, proj, objectToWorld, octreeToObject);

            // The uniform block, as raycast.comp declares it
            var source = new String(getClass().getResourceAsStream("/shaders/raycast.comp").readAllBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8);
            int blockStart = source.indexOf("layout(std140, binding = 2) uniform CameraData {");
            int blockEnd = source.indexOf("} camera;", blockStart) + "} camera;".length();
            assertTrue(blockStart >= 0 && blockEnd > blockStart, "raycast.comp declares the CameraData block");
            var probe = "#version 430\nlayout(local_size_x = 1) in;\n" + source.substring(blockStart, blockEnd) + "\n"
                        + "layout(std430, binding = 5) buffer Out { vec4 result[]; };\n"
                        + "void main() {\n  vec4 p = vec4(1.0, 2.0, 3.0, 1.0);\n"
                        + "  result[0] = camera.viewMatrix * p;\n  result[1] = camera.projMatrix * p;\n"
                        + "  result[2] = camera.objectToWorld * p;\n  result[3] = camera.octreeToObject * p;\n}\n";
            shader = glCreateShader(GL_COMPUTE_SHADER);
            glShaderSource(shader, probe);
            glCompileShader(shader);
            assertEquals(GL_TRUE, glGetShaderi(shader, GL_COMPILE_STATUS), glGetShaderInfoLog(shader));
            program = glCreateProgram();
            glAttachShader(program, shader);
            glLinkProgram(program);
            assertEquals(GL_TRUE, glGetProgrami(program, GL_LINK_STATUS), glGetProgramInfoLog(program));

            ssbo = glGenBuffers();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
            glBufferData(GL_SHADER_STORAGE_BUFFER, 4 * 16, GL_DYNAMIC_READ);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, ssbo);
            glUseProgram(program);
            glDispatchCompute(1, 1, 1);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);
            var out = ByteBuffer.allocateDirect(4 * 16).order(java.nio.ByteOrder.nativeOrder());
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, out);
            assertEquals(GL_NO_ERROR, glGetError());

            var matrices = new javax.vecmath.Matrix4f[] { view, proj, objectToWorld, octreeToObject };
            var names = new String[] { "viewMatrix", "projMatrix", "objectToWorld", "octreeToObject" };
            for (int m = 0; m < 4; m++) {
                var expected = new javax.vecmath.Vector4f(1.0f, 2.0f, 3.0f, 1.0f);
                matrices[m].transform(expected);
                var got = new float[] { out.getFloat(m * 16), out.getFloat(m * 16 + 4), out.getFloat(m * 16 + 8),
                                        out.getFloat(m * 16 + 12) };
                System.out.printf("ESVO_CAMERA_BLOCK %s * (1,2,3,1): shader (%.4f, %.4f, %.4f, %.4f), CPU (%.4f, %.4f, %.4f, %.4f)%n",
                                  names[m], got[0], got[1], got[2], got[3], expected.x, expected.y, expected.z, expected.w);
                assertArrayEquals(new float[] { expected.x, expected.y, expected.z, expected.w }, got, 1e-4f,
                                  names[m] + " * (1,2,3,1) in the shader");
            }
        } finally {
            if (ssbo != 0) {
                glDeleteBuffers(ssbo);
            }
            if (program != 0) {
                glDeleteProgram(program);
            }
            if (shader != 0) {
                glDeleteShader(shader);
            }
            if (renderer != null) {
                renderer.dispose();
            }
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            if (glfwInitialized) {
                glfwTerminate();
            }
            glfwSetErrorCallback(null);
            errorCallback.free();
        }
    }

    /**
     * Runs the ESVO compute shader ({@code raycast.comp}) on three octrees from four cameras each and compares the
     * pixels it lights with the hits of the CPU reader {@code ESVOTraversal.castRay} on the same tree and with an
     * analytic ray-box test.
     *
     * <ul>
     *   <li>a single node whose eight children are all leaves, which is the unit cube;</li>
     *   <li>a solid block of voxels built by {@code OctreeBuilder} (depth 5, [8,24)^3 of 32, the box
     *       [0.25,0.75]^3);</li>
     *   <li>a solid sphere of voxels built by {@code OctreeBuilder}, whose analytic reference is every voxel box.</li>
     * </ul>
     *
     * <p>The rays are the shader's: from the pixel's point on the near plane to its point on the far plane, with the
     * span t in [0,1]. They are built here from the camera position, the target and the field of view, independently
     * of the matrices the renderer gets. The fourth camera is 4.2 from the target, past the unit that the shader's
     * normalized ray could cover before Luciferase-r8jrw.
     *
     * <p>Before that bead the shader lit nothing: its {@code t_max} used the entry expression of {@code t_min}, so
     * the span was empty for every ray, and it had no miss colour. Its stack was written at a depth counter and read
     * at the scale, and its POP ran the reference's bit tricks on positions in [0,1) where they need [1,2), so a ray
     * that left a voxel lost the voxels behind it. The reader had no branch that hit a leaf voxel and the same POP
     * defect, and {@code OctreeBuilder} numbered the children of a node in HashMap order.
     *
     * <p>The shader agrees when it lights at least 98 percent of the reader's hits and at most 2 percent more; the
     * reader agrees when it differs from the boxes on at most 1 percent of the box hits; a view with fewer than 300
     * hits fails, so a blank picture cannot agree with a blank reference. Voxels are 1/32 across and a pixel at these
     * distances is about a third of that, so the shader's size-based stop (a voxel smaller than a pixel counts as a hit)
     * does not act at the leaf level and the shader and the reader look at the same boxes.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testEsvoShaderLitPixelsMatchTheCpuHits() throws Exception {
        final int size = 128;
        final float fov = 40.0f, near = 0.1f, far = 20.0f;
        var errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);
        boolean glfwInitialized = false;
        long window = NULL;
        com.hellblazer.luciferase.esvo.gpu.OctreeGPUMemory memory = null;
        com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer renderer = null;
        try {
            if (!glfwInit()) {
                Assumptions.assumeTrue(false, "GLFW initialization failed");
                return;
            }
            glfwInitialized = true;
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            if (Platform.get() == Platform.MACOSX) {
                glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
            }
            window = glfwCreateWindow(size, size, "ESVO shader parity", NULL, NULL);
            if (window == NULL) {
                Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
                return;
            }
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println("ESVO_PARITY context: " + glGetString(GL_RENDERER) + ", " + glGetString(GL_VERSION));

            renderer = new com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer(size, size);
            renderer.initialize();

            // The scenes: nodes and the CPU reference as a list of boxes {x0,y0,z0,x1,y1,z1}
            var unitCube = new com.hellblazer.luciferase.esvo.core.ESVOOctreeData(1024);
            unitCube.setNode(0, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified((byte) 0xFF, (byte) 0xFF, false, 0,
                                                                                         (byte) 0, 0));
            var scenes = new java.util.LinkedHashMap<String, Object[]>();
            scenes.put("unit cube", new Object[] { unitCube, java.util.List.<double[]>of(new double[] { 0, 0, 0, 1, 1, 1 }) });
            try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(5)) {
                var block = builder.buildFromVoxels(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5);
                scenes.put("block", new Object[] { block, java.util.List.<double[]>of(new double[] { 0.25, 0.25, 0.25, 0.75, 0.75, 0.75 }) });
            }
            try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(5)) {
                var voxels = ContourFixtures.sphere(16, 16, 16, 10f);
                var sphere = builder.buildFromVoxels(voxels, 5);
                var boxes = new ArrayList<double[]>();
                for (var v : voxels) {
                    boxes.add(new double[] { v.x / 32.0, v.y / 32.0, v.z / 32.0, (v.x + 1) / 32.0, (v.y + 1) / 32.0, (v.z + 1) / 32.0 });
                }
                scenes.put("sphere", new Object[] { sphere, boxes });
            }

            var target = new Vector3f(0.5f, 0.5f, 0.5f);
            // The last camera is 4.2 from the target: past the unit that the old normalized ray could cover
            var cameras = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                           new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(2.4f, 1.8f, 3.2f) };
            var failures = new ArrayList<String>();
            for (var scene : scenes.entrySet()) {
                var data = (com.hellblazer.luciferase.esvo.core.ESVOOctreeData) scene.getValue()[0];
                @SuppressWarnings("unchecked") var boxes = (java.util.List<double[]>) scene.getValue()[1];
                var nodes = data.nodes();
                // ESVOTraversal is a port of the CUDA reference, whose bits 0-7 are a NON-leaf mask (a set bit means
                // descend); the builder writes a leaf mask (a set bit means the child is a leaf, as the shader reads
                // it, Luciferase-7stji). The reader gets the same tree with bits 0-7 turned into childMask & ~leafMask.
                // It also reads the child pointer from bits 17-31, so the valid flag (bit 31) is cleared,
                var readerNodes = new com.hellblazer.luciferase.esvo.core.ESVONode[nodes.length];
                for (int i = 0; i < nodes.length; i++) {
                    int descriptor = nodes[i].getChildDescriptor() & 0x7FFFFFFF;
                    int nonLeaf = nodes[i].getChildMask() & ~nodes[i].getLeafMask() & 0xFF;
                    assertFalse(nodes[i].isFar(), "these trees need no far pointers");
                    // and it reads the pointer as an absolute index where the builder writes an offset from the node
                    int absolute = nodes[i].getChildPtr() + i;
                    descriptor = (descriptor & 0x1FFFF) | (absolute << 17);
                    readerNodes[i] = new com.hellblazer.luciferase.esvo.core.ESVONode((descriptor & ~0xFF) | nonLeaf,
                                                                                     nodes[i].getContourDescriptor());
                }
                memory = new com.hellblazer.luciferase.esvo.gpu.OctreeGPUMemory(nodes.length);
                for (int i = 0; i < nodes.length; i++) {
                    memory.writeNode(i, nodes[i].getChildDescriptor(), nodes[i].getContourDescriptor());
                }
                memory.uploadToGPU();
                renderer.uploadData(data);
                for (int cam = 0; cam < cameras.length; cam++) {
                    var frame = lookAtFrame(cameras[cam], target, fov);
                    var view = viewMatrix(frame, cameras[cam]);
                    var proj = projectionMatrix(fov, near, far);
                    var identity = new javax.vecmath.Matrix4f();
                    identity.setIdentity();
                    renderer.renderFrame(memory, view, proj, identity, identity);
                    var lit = readLitPixels(renderer.getOutputTexture(), size);
                    int cpuHits = 0, agreed = 0, shaderOnly = 0, litTotal = 0, boxHits = 0, readerVsBox = 0;
                    var shown = new ArrayList<String>();
                    for (int y = 0; y < size; y++) {
                        for (int x = 0; x < size; x++) {
                            var ray = nearFarRay(frame, cameras[cam], fov, near, far, x, y, size);
                            boolean boxHit = false;
                            for (var box : boxes) {
                                if (rayHitsBox(ray, box)) {
                                    boxHit = true;
                                    break;
                                }
                            }
                            var readerRay = new com.hellblazer.luciferase.esvo.core.ESVORay((float) ray[0], (float) ray[1],
                                                                                           (float) ray[2], (float) ray[3],
                                                                                           (float) ray[4], (float) ray[5]);
                            boolean cpuHit = com.hellblazer.luciferase.esvo.core.ESVOTraversal.castRay(readerRay, readerNodes, 0).hit;
                            boolean shaderHit = lit[y * size + x];
                            if (boxHit) {
                                boxHits++;
                            }
                            if (boxHit != cpuHit) {
                                readerVsBox++;
                            }
                            if (cpuHit) {
                                cpuHits++;
                            }
                            if (shaderHit) {
                                litTotal++;
                            }
                            if (cpuHit && shaderHit) {
                                agreed++;
                            } else if (shaderHit) {
                                shaderOnly++;
                            }
                            if (cpuHit != shaderHit && shown.size() < 8) {
                                shown.add("pixel (" + x + "," + y + ") reader " + cpuHit + " shader " + shaderHit + " box " + boxHit);
                            }
                        }
                    }
                    System.out.printf("ESVO_PARITY %s camera %d: reader hits %d, shader lit %d, agreed %d (%.2f%% of reader hits), "
                                      + "shader-only %d (%.2f%%); analytic box hits %d, reader differs from boxes on %d%n",
                                      scene.getKey(), cam, cpuHits, litTotal, agreed,
                                      cpuHits == 0 ? 0.0 : 100.0 * agreed / cpuHits, shaderOnly,
                                      cpuHits == 0 ? 0.0 : 100.0 * shaderOnly / cpuHits, boxHits, readerVsBox);
                    shown.forEach(m -> System.out.println("   " + m));
                    var label = scene.getKey() + " camera " + cam;
                    if (readerVsBox > 0.01 * boxHits) {
                        failures.add(label + ": the CPU reader differs from the boxes on " + readerVsBox + " of " + boxHits
                                     + " pixels, so it is no reference");
                    }
                    if (cpuHits < 300) {
                        failures.add(label + ": only " + cpuHits + " CPU hits, the view shows too little");
                    }
                    if (agreed < 0.98 * cpuHits) {
                        failures.add(label + ": the shader lights " + agreed + " of " + cpuHits + " CPU hits");
                    }
                    if (shaderOnly > 0.02 * cpuHits) {
                        failures.add(label + ": the shader lights " + shaderOnly + " pixels the CPU misses");
                    }
                }
                memory.dispose();
                memory = null;
            }
            assertTrue(failures.isEmpty(), String.join("; ", failures));
        } finally {
            if (renderer != null) {
                renderer.dispose();
            }
            if (memory != null) {
                memory.dispose();
            }
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            if (glfwInitialized) {
                glfwTerminate();
            }
            glfwSetErrorCallback(null);
            errorCallback.free();
        }
    }

    /** The camera's right, up and forward vectors: {right, up, forward}. */
    private static Vector3f[] lookAtFrame(Vector3f eye, Vector3f target, float fovDegrees) {
        var forward = new Vector3f(target.x - eye.x, target.y - eye.y, target.z - eye.z);
        forward.normalize();
        var right = new Vector3f();
        right.cross(forward, new Vector3f(0, 1, 0));
        right.normalize();
        var up = new Vector3f();
        up.cross(right, forward);
        return new Vector3f[] { right, up, forward };
    }

    /** The view matrix for {@link #lookAtFrame}, in vecmath's layout (translation in column 3). */
    private static javax.vecmath.Matrix4f viewMatrix(Vector3f[] frame, Vector3f eye) {
        var right = frame[0];
        var up = frame[1];
        var forward = frame[2];
        var view = new javax.vecmath.Matrix4f();
        view.setIdentity();
        view.m00 = right.x; view.m01 = right.y; view.m02 = right.z; view.m03 = -right.dot(eye);
        view.m10 = up.x; view.m11 = up.y; view.m12 = up.z; view.m13 = -up.dot(eye);
        view.m20 = -forward.x; view.m21 = -forward.y; view.m22 = -forward.z; view.m23 = forward.dot(eye);
        return view;
    }

    /** An OpenGL perspective matrix for a square viewport, in vecmath's layout. */
    private static javax.vecmath.Matrix4f projectionMatrix(float fovDegrees, float near, float far) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(fovDegrees) / 2.0));
        var proj = new javax.vecmath.Matrix4f();
        proj.setZero();
        proj.m00 = f;
        proj.m11 = f;
        proj.m22 = (far + near) / (near - far);
        proj.m23 = 2 * far * near / (near - far);
        proj.m32 = -1;
        return proj;
    }

    /** The ray of pixel (x, y): {origin x,y,z, direction x,y,z}, from its near-plane point to its far-plane point. */
    private static double[] nearFarRay(Vector3f[] frame, Vector3f eye, float fovDegrees, float near, float far, int x, int y,
                                       int size) {
        double tanHalf = Math.tan(Math.toRadians(fovDegrees) / 2.0);
        double ndcX = (x + 0.5) / size * 2.0 - 1.0;
        double ndcY = (y + 0.5) / size * 2.0 - 1.0;
        var point = new double[2][3];
        float[] depths = { near, far };
        for (int k = 0; k < 2; k++) {
            double d = depths[k];
            point[k][0] = eye.x + d * (frame[2].x + ndcX * tanHalf * frame[0].x + ndcY * tanHalf * frame[1].x);
            point[k][1] = eye.y + d * (frame[2].y + ndcX * tanHalf * frame[0].y + ndcY * tanHalf * frame[1].y);
            point[k][2] = eye.z + d * (frame[2].z + ndcX * tanHalf * frame[0].z + ndcY * tanHalf * frame[1].z);
        }
        return new double[] { point[0][0], point[0][1], point[0][2], point[1][0] - point[0][0], point[1][1] - point[0][1],
                              point[1][2] - point[0][2] };
    }

    /** Whether the ray origin + t * direction, t in [0,1], meets the box {x0,y0,z0,x1,y1,z1}. */
    private static boolean rayHitsBox(double[] ray, double[] box) {
        double tMin = 0.0, tMax = 1.0;
        for (int axis = 0; axis < 3; axis++) {
            double o = ray[axis], d = ray[3 + axis], lo = box[axis], hi = box[3 + axis];
            if (Math.abs(d) < 1e-12) {
                if (o < lo || o > hi) {
                    return false;
                }
            } else {
                double t1 = (lo - o) / d, t2 = (hi - o) / d;
                tMin = Math.max(tMin, Math.min(t1, t2));
                tMax = Math.min(tMax, Math.max(t1, t2));
                if (tMin > tMax) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Pixels of the renderer's RGBA8 output texture that are not the shader's background colour, row 0 first. */
    private static boolean[] readLitPixels(int texture, int size) {
        var pixels = ByteBuffer.allocateDirect(size * size * 4);
        glBindTexture(GL_TEXTURE_2D, texture);
        glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        assertEquals(GL_NO_ERROR, glGetError(), "reading the output texture back");
        var lit = new boolean[size * size];
        for (int i = 0; i < lit.length; i++) {
            int r = pixels.get(i * 4) & 0xFF, g = pixels.get(i * 4 + 1) & 0xFF, b = pixels.get(i * 4 + 2) & 0xFF;
            // The shader writes (0.1, 0.1, 0.15) for a miss; a hit colour is a unit normal mapped to 0..1
            lit[i] = Math.abs(r - 26) > 3 || Math.abs(g - 26) > 3 || Math.abs(b - 38) > 3;
        }
        return lit;
    }

    /** One ray per pixel centre of a size x size look-at camera (up = +y), pixel row 0 at the bottom, as the shader. */
    private static ESVTRay[] lookAtRays(Vector3f eye, Vector3f target, float fovDegrees, int size) {
        var forward = new Vector3f(target.x - eye.x, target.y - eye.y, target.z - eye.z);
        forward.normalize();
        var right = new Vector3f();
        right.cross(forward, new Vector3f(0, 1, 0));
        right.normalize();
        var up = new Vector3f();
        up.cross(right, forward);
        float tanHalf = (float) Math.tan(Math.toRadians(fovDegrees) / 2.0);
        var rays = new ESVTRay[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                float ndcX = (x + 0.5f) / size * 2.0f - 1.0f;
                float ndcY = (y + 0.5f) / size * 2.0f - 1.0f;
                var d = new Vector3f(forward);
                d.scaleAdd(ndcX * tanHalf, right, d);
                d.scaleAdd(ndcY * tanHalf, up, d);
                d.normalize();
                rays[y * size + x] = new ESVTRay(eye.x, eye.y, eye.z, d.x, d.y, d.z);
            }
        }
        return rays;
    }

    /**
     * Create a simple test tetrahedral tree with root and some children
     */
    private ESVTNodeUnified[] createTestTetrahedralTree() {
        var nodes = new ESVTNodeUnified[7];

        // Root (type 0)
        nodes[0] = new ESVTNodeUnified((byte) 0);
        nodes[0].setValid(true);
        nodes[0].setChildMask(0b00000111); // 3 children (0, 1, 2)
        nodes[0].setLeafMask(0b00000100);  // Only child 2 is leaf
        nodes[0].setChildPtr(1);

        // Child 0 at index 1 (internal node, has children)
        nodes[1] = new ESVTNodeUnified((byte) 0);
        nodes[1].setValid(true);
        nodes[1].setChildMask(0b00000011); // 2 children
        nodes[1].setLeafMask(0b00000011);  // Both are leaves
        nodes[1].setChildPtr(4);

        // Child 1 at index 2 (internal node, has children)
        nodes[2] = new ESVTNodeUnified((byte) 0);
        nodes[2].setValid(true);
        nodes[2].setChildMask(0b00000001); // 1 child
        nodes[2].setLeafMask(0b00000001);  // Leaf
        nodes[2].setChildPtr(6);

        // Child 2 at index 3 (leaf - no children)
        nodes[3] = new ESVTNodeUnified((byte) 0);
        nodes[3].setValid(true);

        // Grandchildren (all leaves)
        nodes[4] = new ESVTNodeUnified((byte) 0);
        nodes[4].setValid(true);

        nodes[5] = new ESVTNodeUnified((byte) 0);
        nodes[5].setValid(true);

        nodes[6] = new ESVTNodeUnified((byte) 0);
        nodes[6].setValid(true);

        return nodes;
    }
}
