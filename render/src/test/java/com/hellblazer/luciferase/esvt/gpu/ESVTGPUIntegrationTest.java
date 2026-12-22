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
        nodes[0] = new ESVTNodeUnified(ESVTNodeUnified.CUBE_ROOT_TYPE);
        nodes[0].setValid(true);
        nodes[0].setChildMask(0b00000001);
        nodes[0].setLeafMask(0b00000001);
        nodes[0].setChildPtr(1);

        nodes[1] = new ESVTNodeUnified((byte) 0);
        nodes[1].setValid(true);

        var esvtData = new ESVTData(nodes, ESVTNodeUnified.CUBE_ROOT_TYPE, 1, 1, 1);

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
     * renderer's matrices. The shader agrees when it misses none of the pixels the CPU hits ({@link #NO_DIFFERENCE}) and lights none more. The cameras sit off every symmetry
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
            int maxMissed = 0, maxShaderOnly = 0;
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
                maxMissed = Math.max(maxMissed, cpuHits - agreed);
                maxShaderOnly = Math.max(maxShaderOnly, shaderOnly);
                if (cpuHits - agreed > NO_DIFFERENCE) {
                    failures.add("camera " + cam + ": the shader lights " + agreed + " of " + cpuHits + " CPU hits");
                }
                if (shaderOnly > NO_DIFFERENCE) {
                    failures.add("camera " + cam + ": the shader lights " + shaderOnly + " pixels the CPU misses");
                }
            }
            System.out.printf("SHADER_PARITY maxima over %d cameras: CPU hits the shader misses %d, shader-only %d%n",
                              cameras.length, maxMissed, maxShaderOnly);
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
     * The shader against the CPU reader on a tree built from a mesh and its triangles (Luciferase-r8jrw, owner decision
     * 2026-12-22): thin contour slabs, and the empty slab on every leaf no triangle crosses. Both clip the ray to the
     * slab, so the pixels lit are those of the clipped picture. As in
     * {@link #testCubeRootShaderLitPixelsMatchTheCpuReader} it passes when the shader misses at most
     * {@link #NO_DIFFERENCE} of the CPU's hits and lights as many extra; and in each view the CPU reader with the clip
     * off hits at least 3 percent more rays than with it on, so a shader that did not clip would light the extra
     * pixels and fail. The same tree without its clip stamps must not be clipped by either reader, and with the second
     * half of its contour table gone the leaves that point past the end are no contour. The tree has far pointers and
     * contours, so the test calls {@code uploadData}, which uploads both tables. Needs a GL 4.3 context (mesa-software-test, RUN_GPU_TESTS=true).
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testClippedMeshTreeShaderLitPixelsMatchTheCpuReader() throws Exception {
        // The shader has no footprint stop unless asked (FLAG_LOD_STOP), so 128 pixels would do as well;
        // testShaderParityAtEveryResolutionAndCameraDistance covers 128 and 256.
        final int size = 256;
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

            renderer = new ESVTComputeRenderer(size, size);
            renderer.initialize();
            // a mesh-built tree, whose slabs are thin and clip a fifth of the rays that meet the shell, and a
            // voxel-built tree, whose slabs are two voxels thick and clip next to nothing
            var scene = com.hellblazer.luciferase.esvt.builder.ContourScenes.sphereMesh(40);
            var trees = new java.util.LinkedHashMap<String, ESVTData>();
            var builder = new ESVTBuilder();
            trees.put("mesh", builder.buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles()));
            assertEquals(0, builder.leavesDrawnElsewhere());
            trees.put("voxels", new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64));
            // the mesh tree as an earlier builder wrote it (no clip stamps): neither reader clips it
            var meshTree = trees.get("mesh");
            trees.put("mesh unstamped", ContourFixtures.withoutClipStamp(meshTree));
            // the mesh tree with the second half of its contour table gone: a contour index past the end is no contour
            trees.put("mesh truncated", new ESVTData(meshTree.nodes(),
                                                     java.util.Arrays.copyOf(meshTree.contours(), meshTree.contours().length / 2),
                                                     meshTree.farPointers(), meshTree.rootType(), meshTree.maxDepth(),
                                                     meshTree.leafCount(), meshTree.internalCount(),
                                                     meshTree.gridResolution(), meshTree.leafVoxelCoords()));
            var failures = new ArrayList<String>();
            int maxMissed = 0, maxShaderOnly = 0, totalKnifeEdges = 0;
            for (var tree : trees.entrySet()) {
            var data = tree.getValue();
            assertTrue(data.hasContours());
            assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.nodes()[0].getTetType(), "a builder tree has a cube root");
            if (memory != null) {
                memory.dispose();
            }
            memory = new ESVTGPUMemory(data);
            memory.uploadToGPU();
            // the contour table and the far-pointer table reach the shader through uploadData, not through the memory
            renderer.uploadData(data);
            boolean thin = tree.getKey().equals("mesh");  // the trees whose clip the test shows at work

            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            // The (2,2,2) camera puts its centre column of rays in the plane x = z that two root tetrahedra share. The
            // camera 4 sits inside the sphere: every ray starts inside a leaf tetrahedron, so every pixel is a
            // hit at t = 0 in all three readers (the origin-inside rule of Luciferase-r8jrw). The mesh tree is also
            // seen from 2.65 away (cameras 5 to 8, along four near-axis directions, with the field of view that fills the
            // frame with the sphere): a ray enters the cube more than 2 away, so the shader moves it to start 0.25 before
            // the cube (REORIGIN_DISTANCE), and its tmin and hit point must use the distance from the camera, as the reader
            // does. Cameras farther away are in testShaderParityAtEveryResolutionAndCameraDistance.
            var cameraList = new ArrayList<Vector3f>(java.util.List.of(new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                           new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(2.0f, 2.0f, 2.0f),
                                           new Vector3f(0.47f, 0.52f, 0.40f)));
            var fovList = new ArrayList<Float>(java.util.List.of(40.0f, 40.0f, 40.0f, 40.0f, 40.0f));
            if (thin) {
                for (var direction : new Vector3f[] { new Vector3f(0.15f, 0.1f, 1.0f), new Vector3f(-0.1f, 0.2f, -1.0f),
                                                      new Vector3f(1.0f, 0.1f, 0.15f), new Vector3f(-1.0f, -0.15f, 0.1f) }) {
                    var far = new Vector3f(direction);
                    far.normalize();
                    far.scale(2.65f);
                    far.add(lookAt);
                    // every ray of the view enters the cube more than 2 away, so every one is moved
                    float nearest = (float) Math.sqrt(Math.pow(Math.max(0, Math.max(-far.x, far.x - 1)), 2)
                                                      + Math.pow(Math.max(0, Math.max(-far.y, far.y - 1)), 2)
                                                      + Math.pow(Math.max(0, Math.max(-far.z, far.z - 1)), 2));
                    assertTrue(nearest > 2.0f, "the camera is " + nearest + " from the cube");
                    cameraList.add(far);
                    fovList.add((float) Math.toDegrees(2 * Math.atan(0.7 / 2.65)));
                }
            }
            var cameras = cameraList.toArray(new Vector3f[0]);
            var cpu = new ESVTTraversal();
            var unclipped = new ESVTTraversal();
            unclipped.setSlabClip(false);
            for (int cam = 0; cam < cameras.length; cam++) {
                float fov = fovList.get(cam);
                renderer.renderFrame(memory, cameras[cam], lookAt, fov);
                var lit = readLitPixels(renderer.getOutputTexture(), size);
                var rays = lookAtRays(cameras[cam], lookAt, fov, size);
                int cpuHits = 0, agreed = 0, shaderOnly = 0, litTotal = 0, noClipHits = 0, knifeEdges = 0, knifeEdgeHits = 0;
                var shown = new ArrayList<String>();
                for (int i = 0; i < size * size; i++) {
                    boolean cpuHit = cpu.castRay(rays[i], data.nodes(), data.contours(), data.farPointers(), 0).hit;
                    if (cpuHit) {
                        cpuHits++;
                    }
                    if (unclipped.castRay(rays[i], data.nodes(), data.contours(), data.farPointers(), 0).hit) {
                        noClipHits++;
                    }
                    if (lit[i]) {
                        litTotal++;
                    }
                    if (cpuHit != lit[i] && isKnifeEdge(cpu, rays[i], data, cpuHit)) {
                        // the CPU reader itself answers the other way for a nudge of the ray of 1e-7 (see isKnifeEdge)
                        knifeEdges++;
                        if (cpuHit) {
                            knifeEdgeHits++;
                        }
                        System.out.println("   knife-edge pixel (" + (i % size) + "," + (i / size) + ") cpu " + cpuHit
                                           + " shader " + lit[i]);
                        continue;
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
                System.out.printf("SHADER_PARITY clipped %s tree camera %d: CPU hits %d (%d without the clip), shader lit %d, agreed %d (%.2f%% of CPU hits), "
                                  + "shader-only %d (%.2f%%)%n", tree.getKey(), cam, cpuHits, noClipHits, litTotal, agreed,
                                  cpuHits == 0 ? 0.0 : 100.0 * agreed / cpuHits, shaderOnly,
                                  cpuHits == 0 ? 0.0 : 100.0 * shaderOnly / cpuHits);
                shown.forEach(m -> System.out.println("   " + m));
                // the last camera is inside the shell: every ray hits the far side, clipped or not
                if (tree.getKey().equals("mesh unstamped") && noClipHits != cpuHits) {
                    failures.add("mesh unstamped camera " + cam + ": the CPU reader hits " + cpuHits + " rays and " + noClipHits
                                 + " with the clip off; an unstamped tree is not clipped");
                }
                if (thin && cam != 4 && noClipHits < 1.03 * cpuHits) {
                    failures.add(tree.getKey() + " camera " + cam + ": the clip removes only " + (noClipHits - cpuHits) + " of "
                                 + noClipHits + " hits, too few to show a shader clipping");
                }
                if (cpuHits < 300) {
                    failures.add(tree.getKey() + " camera " + cam + ": only " + cpuHits + " CPU hits, the view shows too little");
                }
                maxMissed = Math.max(maxMissed, cpuHits - agreed - knifeEdgeHits);
                maxShaderOnly = Math.max(maxShaderOnly, shaderOnly);
                totalKnifeEdges += knifeEdges;
                if (knifeEdges > KNIFE_EDGES_PER_VIEW) {
                    failures.add(tree.getKey() + " camera " + cam + ": " + knifeEdges + " knife-edge pixels, over "
                                 + KNIFE_EDGES_PER_VIEW + " a view");
                }
                // an excused pixel is neither agreed nor missed nor extra: it is left out of all three
                if (cpuHits - agreed - knifeEdgeHits > NO_DIFFERENCE) {
                    failures.add(tree.getKey() + " camera " + cam + ": the shader lights " + agreed + " of " + cpuHits + " CPU hits");
                }
                if (shaderOnly > NO_DIFFERENCE) {
                    failures.add(tree.getKey() + " camera " + cam + ": the shader lights " + shaderOnly + " pixels the CPU misses");
                }
            }
            }
            System.out.printf("SHADER_PARITY clipped maxima over %d trees (5 cameras each, 9 for the mesh tree): CPU hits the shader misses %d, shader-only %d, "
                              + "knife-edge pixels excused %d%n", trees.size(), maxMissed, maxShaderOnly, totalKnifeEdges);
            if (totalKnifeEdges > KNIFE_EDGES_ALLOWED) {
                failures.add(totalKnifeEdges + " knife-edge pixels, over " + KNIFE_EDGES_ALLOWED);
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

    /** The setup the two level-of-detail tests share: a hidden GL 4.3 window (or an assumption failure). Returns the window, NULL when none. */
    private static long openGlWindow(String title) {
        if (!glfwInit()) {
            Assumptions.assumeTrue(false, "GLFW initialization failed");
            return NULL;
        }
        glfwDefaultWindowHints();
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        if (Platform.get() == Platform.MACOSX) {
            glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
        }
        long window = glfwCreateWindow(128, 128, title, NULL, NULL);
        if (window == NULL) {
            glfwTerminate();
            Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
            return NULL;
        }
        glfwMakeContextCurrent(window);
        GL.createCapabilities();
        return window;
    }

    /** The cameras of the footprint tests: three directions at one distance from the centre of the cube, the field of view that fills the frame with the shape (0.7 of the cube's half-width at the target). */
    private static Vector3f[] cameraRing(float distance) {
        var directions = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                          new Vector3f(0.15f, 0.1f, 1.0f) };
        var cameras = new Vector3f[directions.length];
        for (int i = 0; i < directions.length; i++) {
            var eye = new Vector3f(directions[i]);
            eye.normalize();
            eye.scale(distance);
            eye.add(new Vector3f(0.5f, 0.5f, 0.5f));
            cameras[i] = eye;
        }
        return cameras;
    }

    private static float fillingFov(float distance) {
        return (float) Math.toDegrees(2 * Math.atan(0.7 / distance));
    }

    /**
     * The shader against the CPU reader at 128 and 256 pixels and at camera distances of 3, 30, 100 and 300, on the
     * mesh-built sphere and the voxel-built sphere (Luciferase-r8jrw). The shader once stopped at any node smaller than
     * {@code (1 + t) * 2 / width}, whatever the field of view and the camera distance: at 128 pixels that lit
     * the entry of every level-5 interior node a ray met past t = 1 (9 to 22 percent more pixels than the reader hits),
     * from 3 away 4 to 6 percent more, and from 100 away the whole frame; and its rays, from the inverse of the product of
     * projection and view, were off by more than half a pixel from 300 away. That stop is now a level-of-detail setting,
     * off by default, so the picture is the reader's at every resolution and distance: no CPU hit missed, no pixel lit
     * that the reader misses, apart from the knife-edge pixels ({@link #isKnifeEdge}), at most
     * {@link #FOOTPRINT_KNIFE_EDGES_PER_VIEW} a view and {@link #FOOTPRINT_KNIFE_EDGES_ALLOWED} over the test (13 measured over the 48 views on Mesa llvmpipe, 11 of them from 300 away, where a ray's float error is the size of the nudge). Needs a GL 4.3
     * context (mesa-software-test, RUN_GPU_TESTS=true).
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testShaderParityAtEveryResolutionAndCameraDistance() throws Exception {
        var errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);
        long window = NULL;
        try {
            window = openGlWindow("ESVT shader parity by resolution and distance");
            var scene = com.hellblazer.luciferase.esvt.builder.ContourScenes.sphereMesh(40);
            var trees = new java.util.LinkedHashMap<String, ESVTData>();
            trees.put("mesh", new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles()));
            trees.put("voxels", new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64));
            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            var cpu = new ESVTTraversal();
            var failures = new ArrayList<String>();
            int knifeEdgesTotal = 0, views = 0;
            for (int size : new int[] { 128, 256 }) {
                var renderer = new ESVTComputeRenderer(size, size);
                try {
                    renderer.initialize();
                    for (var tree : trees.entrySet()) {
                        var data = tree.getValue();
                        var memory = new ESVTGPUMemory(data);
                        try {
                            memory.uploadToGPU();
                            renderer.uploadData(data);
                            for (float distance : new float[] { 3f, 30f, 100f, 300f }) {
                                var cameras = cameraRing(distance);
                                for (int cam = 0; cam < cameras.length; cam++) {
                                    float fov = fillingFov(distance);
                                    renderer.renderFrame(memory, cameras[cam], lookAt, fov);
                                    var lit = readLitPixels(renderer.getOutputTexture(), size);
                                    var rays = lookAtRays(cameras[cam], lookAt, fov, size);
                                    int cpuHits = 0, missed = 0, shaderOnly = 0, knifeEdges = 0;
                                    for (int i = 0; i < size * size; i++) {
                                        boolean cpuHit = cpu.castRay(rays[i], data.nodes(), data.contours(), data.farPointers(), 0).hit;
                                        cpuHits += cpuHit ? 1 : 0;
                                        if (cpuHit != lit[i]) {
                                            if (isKnifeEdge(cpu, rays[i], data, cpuHit)) {
                                                knifeEdges++;
                                            } else if (cpuHit) {
                                                missed++;
                                            } else {
                                                shaderOnly++;
                                            }
                                        }
                                    }
                                    views++;
                                    knifeEdgesTotal += knifeEdges;
                                    String view = tree.getKey() + " " + size + " px, camera " + distance + "/" + cam;
                                    System.out.printf("SHADER_FOOTPRINT parity %s: CPU hits %d, shader misses %d, shader-only %d, knife-edge %d%n",
                                                      view, cpuHits, missed, shaderOnly, knifeEdges);
                                    if (cpuHits < size * size / 40) {
                                        failures.add(view + ": only " + cpuHits + " CPU hits, the view shows too little");
                                    }
                                    if (missed > NO_DIFFERENCE || shaderOnly > NO_DIFFERENCE) {
                                        failures.add(view + ": the shader misses " + missed + " CPU hits and lights " + shaderOnly + " more");
                                    }
                                    if (knifeEdges > FOOTPRINT_KNIFE_EDGES_PER_VIEW) {
                                        failures.add(view + ": " + knifeEdges + " knife-edge pixels, over " + FOOTPRINT_KNIFE_EDGES_PER_VIEW + " a view");
                                    }
                                }
                            }
                        } finally {
                            memory.dispose();
                        }
                    }
                } finally {
                    renderer.dispose();
                }
            }
            System.out.printf("SHADER_FOOTPRINT parity: %d views, %d knife-edge pixels excused%n", views, knifeEdgesTotal);
            if (knifeEdgesTotal > FOOTPRINT_KNIFE_EDGES_ALLOWED) {
                failures.add(knifeEdgesTotal + " knife-edge pixels, over " + FOOTPRINT_KNIFE_EDGES_ALLOWED);
            }
            assertTrue(failures.isEmpty(), String.join("; ", failures));
        } finally {
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            glfwTerminate();
            glfwSetErrorCallback(null);
            errorCallback.free();
        }
    }

    /** Knife-edge pixels the resolution-and-distance parity test excuses over its 48 views. */
    private static final int FOOTPRINT_KNIFE_EDGES_ALLOWED = 16;

    /**
     * The level-of-detail stop, on (Luciferase-r8jrw): the shader draws a node smaller than the footprint of the pixel
     * where the ray meets it as a leaf. The CPU reader has the same stop ({@code ESVTTraversal.setPixelFootprint}),
     * given each ray's footprint (the angle between the ray and its right neighbour's, times the distance from the
     * camera), and the shader's picture is the reader's with the stop: within 0.3 percent of the pixels the reader
     * hits, in both directions, at 16 and 32 pixels (a pixel is wider than a node of depth 5 or 4 there; at 128 pixels the
     * leaves of depth 6 are wider than a pixel and the stop never fires) from 3, 30 and 300 away. The stop is worth
     * having and is bounded: on the reader the traversal makes fewer node visits with it (at most 90 percent of those
     * without it at 16 pixels), a node is drawn at its entry, so
     * a hit never moves away from the camera, and the ray passes a leaf within the node's diagonal, 1.74 times its
     * size, which is under 1.74 footprints, so a pixel it lights that the full traversal misses has a pixel the full traversal hits within 2 pixels. Needs a GL 4.3 context
     * (mesa-software-test, RUN_GPU_TESTS=true).
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testTheLevelOfDetailStopMatchesTheReaderReducesVisitsAndBoundsTheError() throws Exception {
        var errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);
        long window = NULL;
        try {
            window = openGlWindow("ESVT level of detail");
            var scene = com.hellblazer.luciferase.esvt.builder.ContourScenes.sphereMesh(40);
            var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles());
            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            var full = new ESVTTraversal();
            var lod = new ESVTTraversal();
            var failures = new ArrayList<String>();
            for (int size : new int[] { 16, 32 }) {
                var renderer = new ESVTComputeRenderer(size, size);
                var memory = new ESVTGPUMemory(data);
                try {
                    renderer.initialize();
                    memory.uploadToGPU();
                    renderer.uploadData(data);
                    renderer.setLodStopEnabled(true);
                    assertTrue(renderer.isLodStopEnabled());
                    for (float distance : new float[] { 3f, 30f, 300f }) {
                        var cameras = cameraRing(distance);
                        for (int cam = 0; cam < cameras.length; cam++) {
                            float fov = fillingFov(distance);
                            renderer.renderFrame(memory, cameras[cam], lookAt, fov);
                            var lit = readLitPixels(renderer.getOutputTexture(), size);
                            var rays = lookAtRays(cameras[cam], lookAt, fov, size);
                            boolean[] fullHit = new boolean[size * size];
                            boolean[] lodHit = new boolean[size * size];
                            long fullVisits = 0, lodVisits = 0;
                            double worstError = 0, advance = 0;
                            for (int i = 0; i < size * size; i++) {
                                int x = i % size, y = i / size;
                                var next = lookAtRay(cameras[cam], lookAt, fov, size, x, y, 1.0f, 0.0f);
                                float angle = (float) Math.sqrt(Math.pow(next.directionX - rays[i].directionX, 2)
                                                                + Math.pow(next.directionY - rays[i].directionY, 2)
                                                                + Math.pow(next.directionZ - rays[i].directionZ, 2));
                                full.setPixelFootprint(0, 0);
                                lod.setPixelFootprint(0, angle);
                                var f = full.castRay(rays[i], data.nodes(), data.contours(), data.farPointers(), 0);
                                var l = lod.castRay(rays[i], data.nodes(), data.contours(), data.farPointers(), 0);
                                fullHit[i] = f.hit;
                                lodHit[i] = l.hit;
                                fullVisits += f.iterations;
                                lodVisits += l.iterations;
                                if (f.hit && l.hit) {
                                    // the stop draws a node at its entry, which is no later than the first leaf inside it
                                    worstError = Math.max(worstError, (l.t - f.t) / Math.max(f.t, 1e-9));
                                    advance = Math.max(advance, (f.t - l.t) / Math.max(f.t * angle, 1e-9));
                                }
                            }
                            int cpuHits = 0, missed = 0, shaderOnly = 0, farFromSurface = 0;
                            for (int i = 0; i < size * size; i++) {
                                cpuHits += lodHit[i] ? 1 : 0;
                                if (lodHit[i] && !lit[i]) {
                                    missed++;
                                } else if (lit[i] && !lodHit[i]) {
                                    shaderOnly++;
                                }
                                if (lodHit[i] && !fullHit[i] && !hitWithin(fullHit, size, i % size, i / size, 2)) {
                                    farFromSurface++;
                                }
                            }
                            String view = size + " px, camera " + distance + "/" + cam;
                            System.out.printf("SHADER_LOD %s: reader hits with the stop %d, shader misses %d, shader-only %d; "
                                              + "visits %d against %d (%.1f%%); hit moved nearer by %.2f footprints at most, farther by %.1e of its distance; "
                                              + "lit by the stop with no true hit within 2 pixels %d%n",
                                              view, cpuHits, missed, shaderOnly, lodVisits, fullVisits, 100.0 * lodVisits / fullVisits,
                                              advance, worstError, farFromSurface);
                            if (cpuHits < size * size / 40) {
                                failures.add(view + ": only " + cpuHits + " hits, the view shows too little");
                            }
                            if (missed + shaderOnly > Math.max(2, 0.003 * cpuHits)) {
                                failures.add(view + ": the shader and the reader with the stop differ at " + missed + " + " + shaderOnly + " pixels");
                            }
                            if (worstError > 1e-5) {
                                failures.add(view + ": the stop moved a hit away from the camera, by " + worstError + " of its distance");
                            }
                            if (farFromSurface > 0) {
                                failures.add(view + ": " + farFromSurface + " pixels lit by the stop have no true hit within 2 pixels");
                            }
                            if (size == 16 && lodVisits > 0.9 * fullVisits) {
                                failures.add(view + ": the stop saves only " + (fullVisits - lodVisits) + " of " + fullVisits + " visits");
                            }
                            if (lodVisits > fullVisits) {
                                failures.add(view + ": the stop adds visits: " + lodVisits + " against " + fullVisits);
                            }
                        }
                    }
                } finally {
                    memory.dispose();
                    renderer.dispose();
                }
            }
            assertTrue(failures.isEmpty(), String.join("; ", failures));
        } finally {
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            glfwTerminate();
            glfwSetErrorCallback(null);
            errorCallback.free();
        }
    }

    /** True when a pixel of {@code hit} within {@code radius} pixels (Chebyshev) of (x, y) is set. */
    private static boolean hitWithin(boolean[] hit, int size, int x, int y, int radius) {
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int xx = x + dx, yy = y + dy;
                if (xx >= 0 && xx < size && yy >= 0 && yy < size && hit[yy * size + xx]) {
                    return true;
                }
            }
        }
        return false;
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

    /** A scene of the ESVO parity test: the tree and the voxel boxes {x0,y0,z0,x1,y1,z1} it holds. */
    private record EsvoScene(String name, com.hellblazer.luciferase.esvo.core.ESVOOctreeData data, java.util.List<double[]> boxes) {
    }

    /**
     * One camera of the ESVO parity test. {@code lod} marks a view whose pixels are wider than a leaf voxel, where the
     * size-based stop ends the traversal at a voxel larger than a leaf: the analytic boxes are not the reference there,
     * only the reader is. {@code inside} marks a camera inside the octree.
     */
    private record EsvoView(String scene, String label, int size, Vector3f eye, Vector3f target, int minHits, boolean lod) {
    }

    /**
     * Runs the ESVO compute shader ({@code raycast.comp}) on four octrees and compares the pixels it lights, and the
     * colour of each, with the CPU reader {@code ESVOTraversal.castRay} on the same tree and with analytic ray-box tests.
     *
     * <ul>
     *   <li>a single node whose eight children are all leaves, which is the unit cube;</li>
     *   <li>a solid block of voxels built by {@code OctreeBuilder} (depth 5, [8,24)^3 of 32, the box
     *       [0.25,0.75]^3);</li>
     *   <li>a solid sphere of voxels built by {@code OctreeBuilder} (depth 5), whose analytic reference is every voxel
     *       box;</li>
     *   <li>a solid block at depth 6 ([4,60)^3 of 64, 175616 voxels, 200897 nodes), which the builder lays out with far
     *       pointers (26 of them): nodes whose children are more than 16383 nodes away read their offset from the
     *       far-pointer table, in the reader and in the shader.</li>
     * </ul>
     *
     * <p>The views: four cameras at 128 x 128 for the first three scenes (the fourth 4.2 from the target, past the unit
     * that the shader's normalized ray could cover before Luciferase-r8jrw) and three for the far-pointer block; a
     * 32 x 32 view of the block and 32 x 32 and 16 x 16 views of the sphere in which a pixel is two to six leaf voxels
     * wide, so that the size-based stop acts; and cameras inside the octree, in empty space and inside the solid.
     *
     * <p>The rays are the shader's: from the pixel's point on the near plane to its point on the far plane, with the
     * span t in [0,1], and the footprint of a pixel at the near plane and its growth to the far plane for the size
     * stop. They are built here from the camera position, the target and the field of view, independently of the
     * matrices the renderer gets.
     *
     * <p>A view passes when the reader's hits the shader does not light, the pixels the shader lights and the reader misses, and
     * the reader against the boxes are 0 ({@link #NO_DIFFERENCE}), and in each of the following counts at most
     * {@link #allowedDifferences} pixels differ (5 percent of the pixels compared, at most 8): the pixels where both hit
     * and the shader's colour is not the reader's normal (2 in all views on Mesa, both at entry points 0.000005 voxel from an edge) (the
     * reader reports the face of the voxel it hit that the unclamped hit point is nearest, as the shader does); and, in
     * a view that is not {@code lod}, 0 pixels where the reader's normal differs from the analytic entry
     * face of the first voxel on the pixels whose entry point is not within {@link #TIE_VOXELS} voxel of a voxel edge and whose ray starts
     * outside the voxel. A {@code lod} view must also show that the size stop acts, by the reader hitting pixels the
     * boxes do not. A view with too few hits fails, so a blank picture cannot agree with a blank reference. The maxima
     * over the views are logged as an {@code ESVO_PARITY maxima} line.
     *
     * <p>The test lives in this class because the best-effort Mesa step selects it; it is not gating (owner decision).
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testEsvoShaderLitPixelsMatchTheCpuHits() throws Exception {
        final float fov = 40.0f, near = 0.1f, far = 20.0f;
        var errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);
        boolean glfwInitialized = false;
        long window = NULL;
        com.hellblazer.luciferase.esvo.gpu.OctreeGPUMemory memory = null;
        var renderers = new java.util.HashMap<Integer, com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer>();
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
            window = glfwCreateWindow(128, 128, "ESVO shader parity", NULL, NULL);
            if (window == NULL) {
                Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
                return;
            }
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println("ESVO_PARITY context: " + glGetString(GL_RENDERER) + ", " + glGetString(GL_VERSION));

            // The scenes
            var scenes = new java.util.LinkedHashMap<String, EsvoScene>();
            var unitCube = new com.hellblazer.luciferase.esvo.core.ESVOOctreeData(1024);
            unitCube.setNode(0, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified((byte) 0xFF, (byte) 0xFF, false, 0,
                                                                                         (byte) 0, 0));
            scenes.put("unit cube", new EsvoScene("unit cube", unitCube, java.util.List.of(new double[] { 0, 0, 0, 1, 1, 1 })));
            try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(5)) {
                var block = builder.buildFromVoxels(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5);
                scenes.put("block", new EsvoScene("block", block, java.util.List.of(new double[] { 0.25, 0.25, 0.25, 0.75, 0.75, 0.75 })));
            }
            try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(5)) {
                var voxels = ContourFixtures.sphere(16, 16, 16, 10f);
                var boxes = new ArrayList<double[]>();
                for (var v : voxels) {
                    boxes.add(new double[] { v.x / 32.0, v.y / 32.0, v.z / 32.0, (v.x + 1) / 32.0, (v.y + 1) / 32.0, (v.z + 1) / 32.0 });
                }
                scenes.put("sphere", new EsvoScene("sphere", builder.buildFromVoxels(voxels, 5), boxes));
            }
            try (var builder = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(6)) {
                var farBlock = builder.buildFromVoxels(ContourFixtures.block(4, 60, 4, 60, 4, 60), 6);
                assertTrue(farBlock.getFarPointers().length > 0, "the far-pointer scene must use far pointers");
                scenes.put("far block", new EsvoScene("far block", farBlock,
                                                       java.util.List.of(new double[] { 4 / 64.0, 4 / 64.0, 4 / 64.0, 60 / 64.0, 60 / 64.0, 60 / 64.0 })));
                System.out.println("ESVO_PARITY far block: " + farBlock.getNodeCount() + " nodes, " + farBlock.getFarPointers().length
                                   + " far pointers");
            }

            var target = new Vector3f(0.5f, 0.5f, 0.5f);
            var cameras = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                           new Vector3f(0.55f, -0.8f, 0.35f), new Vector3f(2.4f, 1.8f, 3.2f) };
            var views = new ArrayList<EsvoView>();
            for (var scene : new String[] { "unit cube", "block", "sphere" }) {
                for (int cam = 0; cam < cameras.length; cam++) {
                    views.add(new EsvoView(scene, "camera " + cam, 128, cameras[cam], target, 300, false));
                }
            }
            for (int cam = 0; cam < 3; cam++) {
                views.add(new EsvoView("far block", "camera " + cam, 128, cameras[cam], target, 300, false));
            }
            views.add(new EsvoView("block", "32x32 camera B", 32, cameras[3], target, 30, false));
            views.add(new EsvoView("sphere", "32x32 camera B", 32, cameras[3], target, 30, true));
            views.add(new EsvoView("sphere", "16x16 camera A", 16, new Vector3f(1.9f, 1.4f, 2.0f), target, 20, true));
            views.add(new EsvoView("sphere", "16x16 camera B", 16, cameras[3], target, 8, true));
            views.add(new EsvoView("unit cube", "inside the solid", 128, new Vector3f(0.5f, 0.45f, 0.4f), new Vector3f(0.5f, 0.5f, 0.9f), 300, false));
            views.add(new EsvoView("block", "inside, in empty space", 128, new Vector3f(0.12f, 0.15f, 0.1f), target, 300, false));
            views.add(new EsvoView("block", "inside the solid", 128, new Vector3f(0.5f, 0.45f, 0.4f), new Vector3f(0.5f, 0.5f, 0.9f), 300, false));
            views.add(new EsvoView("sphere", "inside, in empty space", 128, new Vector3f(0.08f, 0.1f, 0.12f), target, 300, false));

            var failures = new ArrayList<String>();
            var maxima = new int[5];
            com.hellblazer.luciferase.esvo.core.ESVOTraversal.Tree tree = null;
            for (var view : views) {
                var scene = scenes.get(view.scene());
                var data = scene.data();
                int size = view.size();
                var renderer = renderers.get(size);
                if (renderer == null) {
                    renderer = new com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer(size, size);
                    renderer.initialize();
                    renderers.put(size, renderer);
                }
                // The tree is on the GPU once per scene and renderer size
                var nodes = data.nodes();
                tree = com.hellblazer.luciferase.esvo.core.ESVOTraversal.Tree.of(data);
                if (memory != null) {
                    memory.dispose();
                }
                memory = new com.hellblazer.luciferase.esvo.gpu.OctreeGPUMemory(nodes.length);
                for (int i = 0; i < nodes.length; i++) {
                    memory.writeNode(i, nodes[i].getChildDescriptor(), nodes[i].getContourDescriptor());
                }
                memory.uploadToGPU();
                renderer.uploadData(data);

                var frame = lookAtFrame(view.eye(), view.target(), fov);
                var viewMatrix = viewMatrix(frame, view.eye());
                var proj = projectionMatrix(fov, near, far);
                var identity = new javax.vecmath.Matrix4f();
                identity.setIdentity();
                renderer.renderFrame(memory, viewMatrix, proj, identity, identity);
                var rgb = readRgb(renderer.getOutputTexture(), size);

                // The footprint of a pixel at the near plane and its growth to the far plane
                float tanHalf = (float) Math.tan(Math.toRadians(fov) / 2.0);
                float originSize = 2.0f * near * tanHalf / size;
                float directionSize = 2.0f * (far - near) * tanHalf / size;

                int cpuHits = 0, agreed = 0, shaderOnly = 0, litTotal = 0, boxHits = 0, readerVsBox = 0, readerOnlyVsBox = 0;
                int normalPixels = 0, normalAgreed = 0, analyticPixels = 0, analyticAgreed = 0;
                var shown = new ArrayList<String>();
                for (int y = 0; y < size; y++) {
                    for (int x = 0; x < size; x++) {
                        var ray = nearFarRay(frame, view.eye(), fov, near, far, x, y, size);
                        boolean boxHit = false;
                        for (var box : scene.boxes()) {
                            if (rayHitsBox(ray, box)) {
                                boxHit = true;
                                break;
                            }
                        }
                        var readerRay = new com.hellblazer.luciferase.esvo.core.ESVORay((float) ray[0], (float) ray[1], (float) ray[2],
                                                                                       (float) ray[3], (float) ray[4], (float) ray[5],
                                                                                       originSize, directionSize);
                        var result = com.hellblazer.luciferase.esvo.core.ESVOTraversal.castRay(readerRay, tree);
                        boolean cpuHit = result.hit;
                        int i = y * size + x;
                        int r = rgb[i * 4] & 0xFF, g = rgb[i * 4 + 1] & 0xFF, b = rgb[i * 4 + 2] & 0xFF;
                        boolean shaderHit = Math.abs(r - 26) > 3 || Math.abs(g - 26) > 3 || Math.abs(b - 38) > 3;
                        if (boxHit) {
                            boxHits++;
                        }
                        if (boxHit != cpuHit) {
                            readerVsBox++;
                        }
                        if (cpuHit && !boxHit) {
                            readerOnlyVsBox++;
                        }
                        if (cpuHit) {
                            cpuHits++;
                        }
                        if (shaderHit) {
                            litTotal++;
                        }
                        if (cpuHit && shaderHit) {
                            agreed++;
                            // The shader writes the normal as n * 0.5 + 0.5
                            normalPixels++;
                            boolean same = Math.abs((r / 255.0f * 2 - 1) - result.nx) < 0.05f
                                           && Math.abs((g / 255.0f * 2 - 1) - result.ny) < 0.05f
                                           && Math.abs((b / 255.0f * 2 - 1) - result.nz) < 0.05f;
                            if (same) {
                                normalAgreed++;
                            } else if (shown.size() < 8) {
                                shown.add("pixel (" + x + "," + y + ") colour (" + r + "," + g + "," + b + ") reader normal ("
                                          + result.nx + "," + result.ny + "," + result.nz + "), entry point "
                                          + entryEdgeDistance(ray, scene.boxes(), scene.name().equals("far block") ? 64 : scene.name().equals("unit cube") ? 2 : 32)
                                          + " voxels from the nearest voxel edge along its face");
                            }
                            if (!view.lod()) {
                                var entry = entryFace(ray, scene.boxes(), scene.name().equals("far block") ? 64 : scene.name().equals("unit cube") ? 2 : 32);
                                if (entry != null) {
                                    analyticPixels++;
                                    if (entry[0] == result.nx && entry[1] == result.ny && entry[2] == result.nz) {
                                        analyticAgreed++;
                                    }
                                }
                            }
                        } else if (shaderHit) {
                            shaderOnly++;
                        }
                        if (cpuHit != shaderHit && shown.size() < 8) {
                            shown.add("pixel (" + x + "," + y + ") reader " + cpuHit + " shader " + shaderHit + " box " + boxHit);
                        }
                    }
                }
                System.out.printf("ESVO_PARITY %s %s (%dx%d): reader hits %d, shader lit %d, agreed %d (%.2f%% of reader hits), "
                                  + "shader-only %d (%.2f%%); normals agree on %d of %d; analytic box hits %d, reader differs from "
                                  + "boxes on %d (reader-only %d), analytic normal agrees on %d of %d%n",
                                  view.scene(), view.label(), size, size, cpuHits, litTotal, agreed,
                                  cpuHits == 0 ? 0.0 : 100.0 * agreed / cpuHits, shaderOnly,
                                  cpuHits == 0 ? 0.0 : 100.0 * shaderOnly / cpuHits, normalAgreed, normalPixels, boxHits,
                                  readerVsBox, readerOnlyVsBox, analyticAgreed, analyticPixels);
                shown.forEach(m -> System.out.println("   " + m));
                var label = view.scene() + " " + view.label();
                maxima[0] = Math.max(maxima[0], cpuHits - agreed);
                maxima[1] = Math.max(maxima[1], shaderOnly);
                maxima[2] = Math.max(maxima[2], normalPixels - normalAgreed);
                if (!view.lod()) {
                    maxima[3] = Math.max(maxima[3], analyticPixels - analyticAgreed);
                    maxima[4] = Math.max(maxima[4], readerVsBox);
                }
                if (!view.lod() && readerVsBox > NO_DIFFERENCE) {
                    failures.add(label + ": the CPU reader differs from the boxes on " + readerVsBox + " of " + boxHits
                                 + " pixels, so it is no reference");
                }
                if (view.lod() && readerOnlyVsBox < 0.02 * cpuHits) {
                    failures.add(label + ": the reader hits only " + readerOnlyVsBox + " pixels the boxes miss, so the size stop does not act");
                }
                if (cpuHits < view.minHits()) {
                    failures.add(label + ": only " + cpuHits + " CPU hits, the view shows too little");
                }
                if (cpuHits - agreed > NO_DIFFERENCE) {
                    failures.add(label + ": the shader lights " + agreed + " of " + cpuHits + " CPU hits");
                }
                if (shaderOnly > NO_DIFFERENCE) {
                    failures.add(label + ": the shader lights " + shaderOnly + " pixels the CPU misses");
                }
                if (normalPixels - normalAgreed > allowedDifferences(normalPixels)) {
                    failures.add(label + ": the shader's normal is the reader's on " + normalAgreed + " of " + normalPixels + " pixels");
                }
                if (!view.lod() && analyticPixels - analyticAgreed > NO_DIFFERENCE) {
                    failures.add(label + ": the reader's normal is the analytic entry face on " + analyticAgreed + " of " + analyticPixels
                                 + " pixels");
                }
            }
            System.out.printf("ESVO_PARITY maxima over %d views: reader hits the shader misses %d, shader-only %d, colours that differ %d, "
                              + "reader normal off the analytic face %d, reader off the boxes %d%n", views.size(), maxima[0], maxima[1],
                              maxima[2], maxima[3], maxima[4]);
            assertTrue(failures.isEmpty(), String.join("; ", failures));
        } finally {
            for (var renderer : renderers.values()) {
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
     * Two ESVT renderers and an ESVO renderer, alive together, each draw the picture of its own camera.
     *
     * <p>The camera block (binding 2) and the render-flags block (binding 3) are global GL state. Each renderer's
     * {@code initialize()} binds its own blocks there, and the ESVO renderer's camera block is a different layout from
     * the ESVT one, so a renderer that binds them once at {@code initialize()} reads, in its next frame, the blocks of
     * whichever renderer was created last (Luciferase-r8jrw: found for the ESVO renderer, where a 128 x 128 view drawn
     * after a 32 x 32 renderer was created lit 5 to 50 percent of the reader's hits; the ESVT renderer had the same
     * defect). Here renderers A and B (ESVT) and C (ESVO) are created in that order and then drawn A, B, C, A with
     * different cameras, each compared with the CPU reader of its own format.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testTwoRenderersKeepTheirOwnCameras() throws Exception {
        final int size = 128;
        var errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);
        boolean glfwInitialized = false;
        long window = NULL;
        ESVTGPUMemory esvtMemory = null;
        com.hellblazer.luciferase.esvo.gpu.OctreeGPUMemory esvoMemory = null;
        ESVTComputeRenderer a = null, b = null;
        com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer c = null;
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
            window = glfwCreateWindow(size, size, "two renderers", NULL, NULL);
            if (window == NULL) {
                Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
                return;
            }
            glfwMakeContextCurrent(window);
            GL.createCapabilities();

            var esvtData = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64);
            esvtMemory = new ESVTGPUMemory(esvtData);
            esvtMemory.uploadToGPU();
            var esvoData = new com.hellblazer.luciferase.esvo.core.OctreeBuilder(5)
                    .buildFromVoxels(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5);
            var esvoNodes = esvoData.nodes();
            esvoMemory = new com.hellblazer.luciferase.esvo.gpu.OctreeGPUMemory(esvoNodes.length);
            for (int i = 0; i < esvoNodes.length; i++) {
                esvoMemory.writeNode(i, esvoNodes[i].getChildDescriptor(), esvoNodes[i].getContourDescriptor());
            }
            esvoMemory.uploadToGPU();

            a = new ESVTComputeRenderer(size, size);
            a.initialize();
            b = new ESVTComputeRenderer(size, size);
            b.initialize();
            c = new com.hellblazer.luciferase.esvo.gpu.ComputeShaderRenderer(size, size);
            c.initialize();
            c.uploadData(esvoData);

            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            var failures = new ArrayList<String>();
            var cpu = new ESVTTraversal();
            // [renderer, camera]: A, B, C, A again with a third camera
            var esvtCameras = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                               new Vector3f(0.55f, -0.8f, 0.35f) };
            // "A-beam" is renderer A on its two-pass beam path (a coarse pass, then the pass that skips empty space by it)
            var plan = new Object[][] { { "A", esvtCameras[0] }, { "B", esvtCameras[1] }, { "C", new Vector3f(1.25f, 1.15f, 1.05f) },
                                        { "A", esvtCameras[2] }, { "C", new Vector3f(-0.8f, 0.45f, 0.9f) },
                                        { "A-beam", esvtCameras[0] }, { "B", esvtCameras[0] }, { "A-beam", esvtCameras[1] } };
            for (var step : plan) {
                var name = (String) step[0];
                var eye = (Vector3f) step[1];
                int cpuHits = 0, agreed = 0, shaderOnly = 0;
                if (name.equals("C")) {
                    float fov = 40.0f, near = 0.1f, far = 20.0f;
                    var frame = lookAtFrame(eye, lookAt, fov);
                    var identity = new javax.vecmath.Matrix4f();
                    identity.setIdentity();
                    c.renderFrame(esvoMemory, viewMatrix(frame, eye), projectionMatrix(fov, near, far), identity, identity);
                    var rgb = readRgb(c.getOutputTexture(), size);
                    float tanHalf = (float) Math.tan(Math.toRadians(fov) / 2.0);
                    var tree = com.hellblazer.luciferase.esvo.core.ESVOTraversal.Tree.of(esvoData);
                    for (int y = 0; y < size; y++) {
                        for (int x = 0; x < size; x++) {
                            var r = nearFarRay(frame, eye, fov, near, far, x, y, size);
                            var ray = new com.hellblazer.luciferase.esvo.core.ESVORay((float) r[0], (float) r[1], (float) r[2], (float) r[3],
                                                                                       (float) r[4], (float) r[5],
                                                                                       2.0f * near * tanHalf / size,
                                                                                       2.0f * (far - near) * tanHalf / size);
                            boolean hit = com.hellblazer.luciferase.esvo.core.ESVOTraversal.castRay(ray, tree).hit;
                            int i = (y * size + x) * 4;
                            boolean lit = Math.abs((rgb[i] & 0xFF) - 26) > 3 || Math.abs((rgb[i + 1] & 0xFF) - 26) > 3
                                          || Math.abs((rgb[i + 2] & 0xFF) - 38) > 3;
                            cpuHits += hit ? 1 : 0;
                            agreed += hit && lit ? 1 : 0;
                            shaderOnly += !hit && lit ? 1 : 0;
                        }
                    }
                } else {
                    var renderer = name.startsWith("A") ? a : b;
                    if (name.equals("A-beam")) {
                        float fov = 40.0f;
                        var frame = lookAtFrame(eye, lookAt, fov);
                        var identity = new javax.vecmath.Matrix4f();
                        identity.setIdentity();
                        renderer.renderFrameWithBeamOptimization(esvtMemory, viewMatrix(frame, eye), projectionMatrix(fov, 0.1f, 100.0f),
                                                                 identity, identity);
                    } else {
                        renderer.renderFrame(esvtMemory, eye, lookAt, 40.0f);
                    }
                    var lit = readLitPixels(renderer.getOutputTexture(), size);
                    var rays = lookAtRays(eye, lookAt, 40.0f, size);
                    for (int i = 0; i < size * size; i++) {
                        boolean hit = cpu.castRay(rays[i], esvtData.nodes(), esvtData.contours(), esvtData.farPointers(), 0).hit;
                        cpuHits += hit ? 1 : 0;
                        agreed += hit && lit[i] ? 1 : 0;
                        shaderOnly += !hit && lit[i] ? 1 : 0;
                    }
                }
                System.out.printf("TWO_RENDERERS %s eye %s: reader hits %d, agreed %d, shader-only %d%n", name, eye, cpuHits, agreed,
                                  shaderOnly);
                if (cpuHits < 100) {
                    failures.add(name + " " + eye + ": only " + cpuHits + " reader hits, the view shows too little");
                }
                // The beam path is held to the same 0 missed and 0 extra as the plain frames: on this sphere the old start
                // (the nearest of the coarse texels x/B and x/B + 1, less 1 percent) lost 1 of 2597 and 3 of 1954 of the reader's hits,
                // and about 100 pixels changed distance; testBeamPathAgainstPlainPathInHitDistance holds the distances.
                int allowedMissed = NO_DIFFERENCE;
                if (cpuHits - agreed > allowedMissed || shaderOnly > NO_DIFFERENCE) {
                    failures.add(name + " " + eye + ": the shader lights " + agreed + " of " + cpuHits + " reader hits and "
                                 + shaderOnly + " more");
                }
            }
            assertTrue(failures.isEmpty(), String.join("; ", failures));
        } finally {
            for (var r : new ESVTComputeRenderer[] { a, b }) {
                if (r != null) {
                    r.dispose();
                }
            }
            if (c != null) {
                c.dispose();
            }
            if (esvtMemory != null) {
                esvtMemory.dispose();
            }
            if (esvoMemory != null) {
                esvoMemory.dispose();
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
     * The beam path against the plain path and the reader, pixel by pixel and in hit distance (Luciferase-r8jrw). The shader
     * writes the distance of each hit in place of the colour (setDistanceOutputForTesting), so a ray that lands on a
     * farther surface than the one it should have hit is seen, which the count of lit pixels cannot show.
     * <p>Three scenes (a sphere, an L of two slabs with a rod in front of them, and one-voxel rods in front of a wall), seen
     * from 3, 3 and 2 cameras. At every pixel of every view the plain path must give the reader's distance (a hit within 2e-4,
     * or a miss), and the beam path the plain path's: 0 pixels missed, lit where the plain path is dark, hit farther or hit
     * nearer. A pixel the beam path changes is printed with the coarse values around it and the reader's distance. On Mesa
     * llvmpipe all 8 views have 0 of each. A rod that falls between two coarse rays, with the wall behind it seen by both,
     * is something nothing computed from the coarse values can know. Each view prints (BEAM_WINDOW) the pixels whose first hit
     * is nearer than all nine coarse samples of their window, and how many of those are nearer by more than 0.1 (the rods
     * stand 0.25 in front of the wall): on Mesa llvmpipe 0 of those in every view, and 66 and 88 pixels nearer by less (the
     * edges of rods, the sphere's curve), at each of which the beam path equals the plain path. So no pixel of these views
     * is a rod in front of the wall seen by every coarse ray around it, and this test does not show that the path is safe for
     * one.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testBeamPathAgainstPlainPathInHitDistance() throws Exception {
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
            window = glfwCreateWindow(size, size, "beam distance", NULL, NULL);
            if (window == NULL) {
                Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
                return;
            }
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            renderer = new ESVTComputeRenderer(size, size);
            renderer.initialize();
            renderer.setDistanceOutputForTesting(true);

            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            var oblique = new Vector3f[] { new Vector3f(1.25f, 1.15f, 1.05f), new Vector3f(-0.8f, 0.45f, 0.9f),
                                           new Vector3f(0.55f, -0.8f, 0.35f) };
            var front = new Vector3f[] { new Vector3f(0.43f, 0.52f, -1.6f), new Vector3f(0.61f, 0.4f, -1.3f) };
            var scenes = new String[] { "sphere", "slabs", "rods" };
            var failures = new ArrayList<String>();
            for (var scene : scenes) {
                var voxels = switch (scene) {
                    case "sphere" -> ContourFixtures.sphere(16, 16, 16, 7f);
                    case "slabs" -> {
                        var all = new ArrayList<>(ContourFixtures.block(4, 28, 4, 6, 4, 28));
                        all.addAll(ContourFixtures.block(4, 6, 4, 20, 4, 28));
                        all.addAll(ContourFixtures.block(20, 22, 6, 25, 15, 17));
                        yield all;
                    }
                    default -> {
                        var all = new ArrayList<>(ContourFixtures.block(4, 28, 4, 28, 25, 28));
                        for (int x = 7; x < 27; x += 3) {
                            all.addAll(ContourFixtures.block(x, x + 1, 5, 27, 15, 16));
                        }
                        yield all;
                    }
                };
                var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, 5, 32);
                if (memory != null) {
                    memory.dispose();
                }
                memory = new ESVTGPUMemory(data);
                memory.uploadToGPU();
                var eyes = scene.equals("rods") ? front : oblique;
                for (var eye : eyes) {
                    var forward = new Vector3f(lookAt.x - eye.x, lookAt.y - eye.y, lookAt.z - eye.z);
                    forward.normalize();
                    var readerT = readerDistances(data, lookAtRays(eye, lookAt, 40.0f, size), forward, 0.1f, size);
                    renderer.renderFrame(memory, eye, lookAt, 40.0f);
                    var plain = readDistances(renderer.getOutputTexture(), size);
                    float fov = 40.0f;
                    var frame = lookAtFrame(eye, lookAt, fov);
                    var identity = new javax.vecmath.Matrix4f();
                    identity.setIdentity();
                    renderer.renderFrameWithBeamOptimization(memory, viewMatrix(frame, eye), projectionMatrix(fov, 0.1f, 100.0f),
                                                             identity, identity);
                    var beam = readDistances(renderer.getOutputTexture(), size);
                    var coarse = readCoarse(renderer);

                    int readerHits = 0, plainWrong = 0, missed = 0, extra = 0, farther = 0, nearer = 0, beamWrong = 0;
                    var lost = new ArrayList<String>();
                    for (int i = 0; i < size * size; i++) {
                        boolean reader = !Float.isNaN(readerT[i]), pl = !Float.isNaN(plain[i]), bm = !Float.isNaN(beam[i]);
                        readerHits += reader ? 1 : 0;
                        if (reader != pl || reader && Math.abs(readerT[i] - plain[i]) > 2e-4f) {
                            plainWrong++;
                        }
                        boolean different = false;
                        if (pl && !bm) {
                            missed++;
                            different = true;
                        } else if (!pl && bm) {
                            extra++;
                        } else if (pl && Math.abs(beam[i] - plain[i]) > 2e-4f) {
                            different = true;
                            if (beam[i] > plain[i]) {
                                farther++;
                            } else {
                                nearer++;
                            }
                        }
                        if (reader && (!bm || Math.abs(beam[i] - readerT[i]) > 2e-4f)) {
                            beamWrong++;
                        }
                        if (different && lost.size() < 6) {
                            lost.add(lostPixel(i % size, i / size, readerT[i], plain[i], beam[i], coarse, renderer));
                        }
                    }
                    // pixels whose own first hit is nearer than all nine coarse samples of their window (the window of getBeamStart):
                    // a surface between the coarse rays, which no coarse value shows; the shader's guard is all that stands there
                    int betweenRays = 0, betweenBeamDiffers = 0, farBetween = 0, farBetweenBeamDiffers = 0;
                    {
                        int b = renderer.getCoarseSize(), cw = renderer.getCoarseWidthForTesting(), ch = renderer.getCoarseHeightForTesting();
                        for (int i = 0; i < size * size; i++) {
                            int x = i % size, y = i / size;
                            if (Float.isNaN(plain[i])) {
                                continue;
                            }
                            int kx = Math.floorDiv(x - b / 2, b), ky = Math.floorDiv(y - b / 2, b);
                            if (kx < 0 || ky < 0 || kx + 1 >= cw || ky + 1 >= ch) {
                                continue;
                            }
                            int cx = kx + (((x - b / 2 - kx * b) * 2 >= b) ? 1 : 0), cy = ky + (((y - b / 2 - ky * b) * 2 >= b) ? 1 : 0);
                            float nearest = Float.MAX_VALUE;
                            boolean all = true;
                            for (int dy = -1; dy <= 1 && all; dy++) {
                                for (int dx = -1; dx <= 1 && all; dx++) {
                                    float t = coarse[Math.max(0, Math.min(ch - 1, cy + dy)) * cw + Math.max(0, Math.min(cw - 1, cx + dx))];
                                    all = t > 0.0f && t < 1.0e29f;
                                    nearest = Math.min(nearest, t);
                                }
                            }
                            if (all && plain[i] < nearest - 2e-4f) {
                                boolean differs = Float.isNaN(beam[i]) || Math.abs(beam[i] - plain[i]) > 2e-4f;
                                betweenRays++;
                                betweenBeamDiffers += differs ? 1 : 0;
                                if (plain[i] < nearest - 0.1f) {
                                    // nearer by more than a tenth of the unit cube, a rod in front of the wall (they are 0.25 apart)
                                    farBetween++;
                                    farBetweenBeamDiffers += differs ? 1 : 0;
                                }
                            }
                        }
                    }
                    System.out.printf("BEAM_WINDOW %s eye %s: %d pixels hit nearer than all nine coarse samples of their window (the beam path "
                                      + "differs from the plain path at %d of them), %d of them by more than 0.1 (differs at %d)%n", scene, eye,
                                      betweenRays, betweenBeamDiffers, farBetween, farBetweenBeamDiffers);
                    System.out.printf("BEAM_DISTANCE %s eye %s: reader hits %d, plain differs from reader %d beam: missed %d, extra %d, "
                                      + "farther %d, nearer %d, differs from reader %d%n", scene, eye, readerHits, plainWrong,
                                      missed, extra, farther, nearer, beamWrong);
                    lost.forEach(l -> System.out.println("BEAM_LOST " + scene + " " + l));
                    if (readerHits < 100) {
                        failures.add(scene + " " + eye + ": only " + readerHits + " reader hits");
                    }
                    // Every pixel of the 8 views: the plain path equals the reader and the beam path equals the plain path, as
                    // measured on Mesa llvmpipe (Luciferase-r8jrw).
                    if (plainWrong != 0) {
                        failures.add(scene + " " + eye + ": the plain path differs from the reader at " + plainWrong + " pixels");
                    }
                    if (extra != 0 || nearer != 0) {
                        failures.add(scene + " " + eye + ": the beam path lights " + extra + " pixels the plain path leaves dark and hits "
                                     + nearer + " nearer");
                    }
                    if (missed != 0 || farther != 0 || beamWrong != 0) {
                        failures.add(scene + " " + eye + ": the beam path misses " + missed + " pixels, hits " + farther
                                     + " farther than the plain path, and differs from the reader at " + beamWrong + "; first "
                                     + lost);
                    }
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
     * The beam path is opt-in (Luciferase-r8jrw): with {@code setBeamOptimizationEnabled(true)} the ordinary
     * {@code renderFrame} call runs the coarse pass and the fine pass, and with it off (the default) it runs the plain pass
     * only. The frames of the two paths are equal on every scene of {@link #testBeamPathAgainstPlainPathInHitDistance}, so the
     * test tells them apart by the coarse texture, which only the beam path writes: it holds the first frame's depths after
     * a plain render of another view, and takes the new view's after a beam render of it. The frame the flag gives equals
     * the one {@code renderFrameWithBeamOptimization} gives.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
    void testBeamFlagSelectsTheBeamPathForTheOrdinaryRenderCall() throws Exception {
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
            window = glfwCreateWindow(size, size, "beam flag", NULL, NULL);
            if (window == NULL) {
                Assumptions.assumeTrue(false, "no OpenGL 4.3 context (macOS stops at 4.1)");
                return;
            }
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            renderer = new ESVTComputeRenderer(size, size);
            renderer.initialize();
            renderer.setDistanceOutputForTesting(true);
            assertFalse(renderer.isBeamOptimizationEnabled(), "off by default");

            var all = new ArrayList<>(ContourFixtures.block(4, 28, 4, 28, 25, 28));
            for (int x = 7; x < 27; x += 3) {
                all.addAll(ContourFixtures.block(x, x + 1, 5, 27, 15, 16));
            }
            memory = new ESVTGPUMemory(new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(all, 5, 32));
            memory.uploadToGPU();
            var eyeA = new Vector3f(0.43f, 0.52f, -1.6f);
            var eyeB = new Vector3f(0.61f, 0.4f, -1.3f);
            var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
            float fov = 40.0f;
            var identity = new javax.vecmath.Matrix4f();
            identity.setIdentity();

            // flag on, as the first call of a new renderer: the ordinary call runs the coarse pass, and its frame is the beam
            // frame. (The coarse pass of a renderer's first beam frame wrote nothing on Mesa while no image was bound at the
            // output unit; the renderer binds it now.)
            renderer.setBeamOptimizationEnabled(true);
            assertTrue(renderer.isBeamOptimizationEnabled());
            renderer.renderFrame(memory, eyeA, lookAt, fov);
            var coarseA = readCoarse(renderer);
            assertTrue(hits(coarseA) > 100, "the coarse pass wrote the depths of view A: " + hits(coarseA) + " texels");
            var frameOn = readRgb(renderer.getOutputTexture(), size);
            renderer.renderFrameWithBeamOptimization(memory, viewMatrix(lookAtFrame(eyeA, lookAt, fov), eyeA),
                                                     projectionMatrix(fov, 0.1f, 100.0f), identity, identity);
            assertArrayEquals(readRgb(renderer.getOutputTexture(), size), frameOn, "flag on: renderFrame gives the beam frame");

            // flag off: the plain pass of another view leaves the coarse texture as it was
            renderer.setBeamOptimizationEnabled(false);
            renderer.renderFrame(memory, eyeB, lookAt, fov);
            assertArrayEquals(coarseA, readCoarse(renderer), "flag off: renderFrame runs no coarse pass");

            // flag on again: the coarse texture takes the depths of view B
            renderer.setBeamOptimizationEnabled(true);
            renderer.renderFrame(memory, eyeB, lookAt, fov);
            assertFalse(java.util.Arrays.equals(coarseA, readCoarse(renderer)), "flag on: renderFrame runs the coarse pass of view B");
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
     * The wall of the rods scene of {@link #testBeamPathAgainstPlainPathInHitDistance} has no holes: for each of its two
     * cameras, every pixel whose ray meets the box of the wall (4 to 28 by 4 to 28 by 25 to 28 voxels, in the builder's frame:
     * {@link ESVTBuilder#voxelFrame}) is a hit of the reader on the wall alone. The box counts are pinned (2,045 and 2,680
     * pixels of 128 x 128); the builder before commit 2d8a2fd9 left holes in the wall (478 and 546 of those pixels found
     * no hit, measured once by the same loop at that commit). No GPU needed.
     */
    @Test
    void theWallOfTheRodsSceneHasNoHolesInTheBuildersFrame() {
        final int size = 128;
        var wall = ContourFixtures.block(4, 28, 4, 28, 25, 28);
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(wall, 5, 32);
        var frame = ESVTBuilder.voxelFrame(wall, 32);
        var lo = frame.toUnitCube(new com.hellblazer.luciferase.geometry.Point3i(4, 4, 25));
        var hi = frame.toUnitCube(new com.hellblazer.luciferase.geometry.Point3i(28, 28, 28));
        var lookAt = new Vector3f(0.5f, 0.5f, 0.5f);
        var eyes = new Vector3f[] { new Vector3f(0.43f, 0.52f, -1.6f), new Vector3f(0.61f, 0.4f, -1.3f) };
        int[] pinned = { 2045, 2680 };
        var cpu = new ESVTTraversal();
        for (int view = 0; view < eyes.length; view++) {
            var rays = lookAtRays(eyes[view], lookAt, 40.0f, size);
            int meets = 0, missing = 0;
            for (var ray : rays) {
                double tIn = 0, tOut = Double.POSITIVE_INFINITY;
                double[] o = { ray.originX, ray.originY, ray.originZ }, d = { ray.directionX, ray.directionY, ray.directionZ };
                for (int a = 0; a < 3 && tIn <= tOut; a++) {
                    double t1 = (lo[a] - o[a]) / d[a], t2 = (hi[a] - o[a]) / d[a];
                    tIn = Math.max(tIn, Math.min(t1, t2));
                    tOut = Math.min(tOut, Math.max(t1, t2));
                }
                if (tIn <= tOut) {
                    meets++;
                    missing += cpu.castRay(ray, data.nodes(), data.contours(), data.farPointers(), 0).hit ? 0 : 1;
                }
            }
            assertEquals(0, missing, "view " + view + ": pixels whose ray meets the wall box and find no hit on the wall");
            assertEquals(pinned[view], meets, "view " + view + ": pixels whose ray meets the wall box");
        }
    }

    /**
     * The hit distance of each reader ray, NaN for a miss, measured from where the shader's ray starts: on the near plane
     * ({@code near / cos} of the angle to the view axis along the ray from the eye), not from the eye.
     */
    private static float[] readerDistances(ESVTData data, ESVTRay[] rays, Vector3f forward, float near, int size) {
        var cpu = new ESVTTraversal();
        var t = new float[size * size];
        for (int i = 0; i < t.length; i++) {
            var r = cpu.castRay(rays[i], data.nodes(), data.contours(), data.farPointers(), 0);
            float cos = rays[i].directionX * forward.x + rays[i].directionY * forward.y + rays[i].directionZ * forward.z;
            t[i] = r.hit ? r.t - near / cos : Float.NaN;
        }
        return t;
    }

    /** The distances the shader wrote into the RGBA8 output texture (four bytes of a float, little endian), NaN for a miss. */
    private static float[] readDistances(int texture, int size) {
        var rgb = readRgb(texture, size);
        var t = new float[size * size];
        for (int i = 0; i < t.length; i++) {
            int bits = (rgb[i * 4] & 0xFF) | (rgb[i * 4 + 1] & 0xFF) << 8 | (rgb[i * 4 + 2] & 0xFF) << 16 | (rgb[i * 4 + 3] & 0xFF) << 24;
            t[i] = Float.intBitsToFloat(bits);
        }
        return t;
    }

    /** The coarse texels that hold a depth (the rest are 1e30 for a miss). */
    private static int hits(float[] coarse) {
        int n = 0;
        for (float t : coarse) {
            if (t > 0.0f && t < 1.0e29f) {
                n++;
            }
        }
        return n;
    }

    /** The coarse texture, row by row from row 0. */
    private static float[] readCoarse(ESVTComputeRenderer renderer) {
        int w = renderer.getCoarseWidthForTesting(), h = renderer.getCoarseHeightForTesting();
        var values = java.nio.ByteBuffer.allocateDirect(w * h * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
        glBindTexture(GL_TEXTURE_2D, renderer.getCoarseTextureIdForTesting());
        glGetTexImage(GL_TEXTURE_2D, 0, GL_RED, GL_FLOAT, values);
        assertEquals(GL_NO_ERROR, glGetError(), "reading the coarse texture back");
        var out = new float[w * h];
        values.get(out);
        return out;
    }

    /** One pixel the beam path changed: the three distances and the coarse texels that bracket it (k0, k0 + 1 on each axis). */
    private static String lostPixel(int x, int y, float reader, float plain, float beam, float[] coarse, ESVTComputeRenderer renderer) {
        int b = renderer.getCoarseSize(), w = renderer.getCoarseWidthForTesting();
        int kx = Math.floorDiv(x - b / 2, b), ky = Math.floorDiv(y - b / 2, b);
        var sb = new StringBuilder(String.format("pixel (%d,%d): reader %.5f, plain %.5f, beam %.5f; coarse", x, y, reader, plain, beam));
        for (int dy = 0; dy < 2; dy++) {
            for (int dx = 0; dx < 2; dx++) {
                int cx = kx + dx, cy = ky + dy;
                boolean in = cx >= 0 && cy >= 0 && cx < w && cy < renderer.getCoarseHeightForTesting();
                sb.append(String.format(" (%d,%d)=%s", cx, cy, in ? String.format("%.5f", coarse[cy * w + cx]) : "outside"));
            }
        }
        return sb.toString();
    }

    /**
     * How far, in voxels, from the nearest voxel edge along the face the ray enters by, at the entry of the first box the
     * ray meets; "n/a" when no box is entered from outside. A hit point this close to an edge is nearly equidistant
     * from two faces of its voxel, so the face the shader and the reader pick can differ by rounding.
     */
    private static String entryEdgeDistance(double[] ray, java.util.List<double[]> boxes, int voxelsPerUnit) {
        double best = Double.POSITIVE_INFINITY;
        double[] bestBox = null;
        int bestAxis = -1;
        for (var box : boxes) {
            double tMin = Double.NEGATIVE_INFINITY, tMax = Double.POSITIVE_INFINITY;
            int axisOfMax = -1;
            boolean empty = false;
            for (int axis = 0; axis < 3; axis++) {
                double o = ray[axis], d = ray[3 + axis];
                if (Math.abs(d) < 1e-12) {
                    if (o < box[axis] || o > box[3 + axis]) {
                        empty = true;
                        break;
                    }
                    continue;
                }
                double t1 = (box[axis] - o) / d, t2 = (box[3 + axis] - o) / d;
                if (Math.min(t1, t2) > tMin) {
                    tMin = Math.min(t1, t2);
                    axisOfMax = axis;
                }
                tMax = Math.min(tMax, Math.max(t1, t2));
            }
            if (!empty && tMin <= tMax && tMax >= 0 && tMin <= 1 && tMin > 0 && tMin < best) {
                best = tMin;
                bestBox = box;
                bestAxis = axisOfMax;
            }
        }
        if (bestBox == null) {
            return "n/a";
        }
        double nearest = Double.POSITIVE_INFINITY;
        for (int axis = 0; axis < 3; axis++) {
            if (axis != bestAxis) {
                // The point in voxel units, and its distance to the nearest voxel edge on this axis
                double p = (ray[axis] + best * ray[3 + axis]) * voxelsPerUnit;
                double frac = p - Math.floor(p);
                nearest = Math.min(nearest, Math.min(frac, 1.0 - frac));
            }
        }
        return String.format("%.6f", nearest);
    }

    /**
     * The unit normal of the face by which the ray enters the first of the boxes it meets, or null when the ray starts
     * inside that box or its entry point is within {@link #TIE_VOXELS} voxel of a voxel edge along the face (where the face nearest to
     * it is a tie). {nx, ny, nz}.
     */
    private static float[] entryFace(double[] ray, java.util.List<double[]> boxes, int voxelsPerUnit) {
        double best = Double.POSITIVE_INFINITY;
        int bestAxis = -1;
        double[] bestBox = null;
        for (var box : boxes) {
            double tMin = Double.NEGATIVE_INFINITY, tMax = Double.POSITIVE_INFINITY;
            int axisOfMax = -1;
            boolean empty = false;
            for (int axis = 0; axis < 3; axis++) {
                double o = ray[axis], d = ray[3 + axis], lo = box[axis], hi = box[3 + axis];
                if (Math.abs(d) < 1e-12) {
                    if (o < lo || o > hi) {
                        empty = true;
                        break;
                    }
                    continue;
                }
                double t1 = (lo - o) / d, t2 = (hi - o) / d;
                double enter = Math.min(t1, t2);
                if (enter > tMin) {
                    tMin = enter;
                    axisOfMax = axis;
                }
                tMax = Math.min(tMax, Math.max(t1, t2));
            }
            if (empty || tMin > tMax || tMax < 0 || tMin > 1) {
                continue;
            }
            if (tMin < best) {
                best = tMin;
                bestAxis = axisOfMax;
                bestBox = box;
            }
        }
        if (bestBox == null || best <= 0 || bestAxis < 0) {
            return null;
        }
        for (int axis = 0; axis < 3; axis++) {
            if (axis == bestAxis) {
                continue;
            }
            // Within TIE_VOXELS of a voxel edge the nearest face of the voxel is a tie, decided by rounding
            double p = (ray[axis] + best * ray[3 + axis]) * voxelsPerUnit;
            double frac = p - Math.floor(p);
            if (Math.min(frac, 1.0 - frac) < TIE_VOXELS) {
                return null;
            }
        }
        var n = new float[3];
        n[bestAxis] = ray[3 + bestAxis] > 0 ? -1.0f : 1.0f;
        return n;
    }

    /**
     * How close to a voxel edge, in voxels, the entry point of a ray is when the face of the voxel it is nearest to is a
     * tie that rounding decides. The 0.01 of the first version held for every view with room to spare: the closest
     * entry points on Mesa were 0.000005 voxel from an edge, so the rule is 1e-4 (Luciferase-r8jrw).
     */
    private static final double TIE_VOXELS = 1e-4;

    /**
     * The most pixels of a view that may differ between the shader and the reference: 5 percent of the pixels compared,
     * and no more than 8. It was 8 or 0.1 percent, whichever is more, which let 8 pixels differ in a view with 24 hits
     * (a third of them). The Mesa log shows 0 differing hits and 0 shader-only pixels in every view, so a count that
     * must be 0 is checked against 0 ({@link #NO_DIFFERENCE}); this is for the one that has a tie in it, the colour.
     */
    private static int allowedDifferences(int compared) {
        return Math.min(8, (int) Math.ceil(0.05 * compared));
    }

    /**
     * Pixels the shader may light that the reader does not hit, or the reverse. 0 for every test but the clipped-mesh
     * parity one, where a pixel whose answer the reader itself cannot hold is excused ({@link #isKnifeEdge}).
     */
    private static final int NO_DIFFERENCE = 0;

    /**
     * Knife-edge pixels (see {@link #isKnifeEdge}) the clipped-mesh parity test excuses in one view, and over all of its
     * views. Measured on Mesa 26.2.4 llvmpipe: 1 pixel over 20 views (the unstamped mesh tree, second camera), 0 in the
     * other 19; the limits are that count, 1 a view, and one more over the test.
     */
    private static final int KNIFE_EDGES_PER_VIEW = 1;

    /** Knife-edge pixels the resolution-and-distance test excuses in one view: 3 were measured, at 256 pixels from 300 away. */
    private static final int FOOTPRINT_KNIFE_EDGES_PER_VIEW = 3;

    private static final int KNIFE_EDGES_ALLOWED = 2;

    /**
     * Whether the CPU reader's answer for {@code ray} flips when the ray's direction is nudged by up to 1.2e-7 in one
     * component (two ulps of a value near 1, the float error that the shader's own unprojection of a pixel carries):
     * a ray whose answer rests on the last bit has no right answer for the shader to match, and the shader's and the
     * reader's arithmetic round it differently. The test excuses such a pixel only where the two disagree, and only a
     * few of them ({@link #KNIFE_EDGES_PER_VIEW} a view, {@link #KNIFE_EDGES_ALLOWED} over the whole test); an excused pixel counts as neither agreed, missed nor extra.
     */
    private static boolean isKnifeEdge(ESVTTraversal cpu, ESVTRay ray, ESVTData data, boolean answer) {
        for (int axis = 0; axis < 3; axis++) {
            for (int k = -2; k <= 2; k++) {
                if (k == 0) {
                    continue;
                }
                var q = new ESVTRay(ray.originX, ray.originY, ray.originZ, ray.directionX, ray.directionY, ray.directionZ);
                float d = k * 6e-8f;
                if (axis == 0) {
                    q.directionX += d;
                } else if (axis == 1) {
                    q.directionY += d;
                } else {
                    q.directionZ += d;
                }
                if (cpu.castRay(q, data.nodes(), data.contours(), data.farPointers(), 0).hit != answer) {
                    return true;
                }
            }
        }
        return false;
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
        var rgb = readRgb(texture, size);
        var lit = new boolean[size * size];
        for (int i = 0; i < lit.length; i++) {
            int r = rgb[i * 4] & 0xFF, g = rgb[i * 4 + 1] & 0xFF, b = rgb[i * 4 + 2] & 0xFF;
            // The shader writes (0.1, 0.1, 0.15) for a miss; a hit colour is a unit normal mapped to 0..1
            lit[i] = Math.abs(r - 26) > 3 || Math.abs(g - 26) > 3 || Math.abs(b - 38) > 3;
        }
        return lit;
    }

    /** The RGBA8 bytes of the output texture, row 0 first. */
    private static byte[] readRgb(int texture, int size) {
        var pixels = ByteBuffer.allocateDirect(size * size * 4);
        glBindTexture(GL_TEXTURE_2D, texture);
        glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        assertEquals(GL_NO_ERROR, glGetError(), "reading the output texture back");
        var bytes = new byte[size * size * 4];
        pixels.get(bytes);
        return bytes;
    }

    /** One ray per pixel centre of a size x size look-at camera (up = +y), pixel row 0 at the bottom, as the shader. */
    private static ESVTRay[] lookAtRays(Vector3f eye, Vector3f target, float fovDegrees, int size) {
        var rays = new ESVTRay[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                rays[y * size + x] = lookAtRay(eye, target, fovDegrees, size, x, y, 0.0f, 0.0f);
            }
        }
        return rays;
    }

    /** The ray of pixel (x, y), through the point {@code dx}, {@code dy} pixels from its centre. */
    private static ESVTRay lookAtRay(Vector3f eye, Vector3f target, float fovDegrees, int size, int x, int y, float dx, float dy) {
        var forward = new Vector3f(target.x - eye.x, target.y - eye.y, target.z - eye.z);
        forward.normalize();
        var right = new Vector3f();
        right.cross(forward, new Vector3f(0, 1, 0));
        right.normalize();
        var up = new Vector3f();
        up.cross(right, forward);
        float tanHalf = (float) Math.tan(Math.toRadians(fovDegrees) / 2.0);
        float ndcX = (x + 0.5f + dx) / size * 2.0f - 1.0f;
        float ndcY = (y + 0.5f + dy) / size * 2.0f - 1.0f;
        var d = new Vector3f(forward);
        d.scaleAdd(ndcX * tanHalf, right, d);
        d.scaleAdd(ndcY * tanHalf, up, d);
        d.normalize();
        return new ESVTRay(eye.x, eye.y, eye.z, d.x, d.y, d.z);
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
