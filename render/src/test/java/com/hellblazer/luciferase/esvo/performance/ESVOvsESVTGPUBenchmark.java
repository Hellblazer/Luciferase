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
package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.gpu.ESVOKernels;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.gpu.ESVTKernels;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.gpu.test.support.TestSupportMatrix;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.lwjgl.opencl.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opencl.CL10.*;

/**
 * GPU Performance Comparison: ESVO (Efficient Sparse Voxel Octrees) vs ESVT (Efficient Sparse Voxel Tetrahedra)
 *
 * <p>Benchmarks both algorithms using OpenCL on Apple M-series GPU.
 * Tests ray traversal performance at various scales to compare:
 * <ul>
 *   <li>ESVO: 8-way octree subdivision with contours</li>
 *   <li>ESVT: 8-way Bey tetrahedral subdivision with contours</li>
 * </ul>
 *
 * <p>With an OpenCL GPU the test fails when a kernel does not build, a call fails, a tree has a child index outside its
 * nodes or a node no parent points at (the host reads the pointers as the kernel does, before the upload), a ray ends as
 * anything but a hit or a miss, or the kernel and the CPU reader disagree about the same tree on the first
 * {@value #SAMPLE_RAYS} rays (Luciferase-8znoq.71). With no GPU the test is skipped.
 *
 * <p>Both formats hold the same topology. The ESVT root is a tetrahedron of type 0, a sixth of the cube, so it takes
 * fewer hits than the ESVO tree. An ESVO child pointer is 14 bits and these trees have no far pointers, so a deeper tree
 * has fewer children per node: every child at depth 4, four at depth 6, three at depth 8.
 *
 * <p>Run with: {@code RUN_GPU_TESTS=true mvn test -Dtest=ESVOvsESVTGPUBenchmark}
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
public class ESVOvsESVTGPUBenchmark {

    private static final Logger log = LoggerFactory.getLogger(ESVOvsESVTGPUBenchmark.class);

    private static final int[] RAY_COUNTS = {1_000, 10_000, 100_000, 1_000_000};
    private static final int[] TREE_DEPTHS = {4, 6, 8};
    private static final int WARMUP_ITERATIONS = 3;
    private static final int BENCHMARK_ITERATIONS = 10;
    /** Children of each node with children, by tree depth: every leaf is at the depth, and offsets stay under 2^14. */
    private static final Map<Integer, Integer> FAN_OUT = Map.of(4, 8, 6, 4, 8, 3);
    private static final float RAY_T_MAX = 10.0f;
    /** The rays the CPU reader traces too; every ray count starts with them. */
    private static final int SAMPLE_RAYS = 1_000;
    /** Fewest of those the reader must hit, so that agreeing with it says something. */
    private static final int MIN_SAMPLE_HITS = 10;
    /** The reader's t of a ray runs from 0 to 1 along this much of the unit direction. */
    private static final float ESVO_SPAN = 8.0f;
    private static final float T_TOLERANCE = 1e-3f;

    private TestSupportMatrix supportMatrix;
    private long clContext;
    private long clQueue;
    private long clDevice;

    // ESVO resources
    private long esvoProgram;
    private long esvoKernel;

    // ESVT resources
    private long esvtProgram;
    private long esvtKernel;

    private boolean gpuAvailable;

    @BeforeAll
    void setup() {
        supportMatrix = new TestSupportMatrix();
        supportMatrix.printMatrix();
        gpuAvailable = initializeGPU();

        if (!gpuAvailable) {
            log.warn("GPU not available, skipping benchmark");
        }
    }

    @AfterAll
    void cleanup() {
        if (gpuAvailable) {
            if (esvoKernel != 0) clReleaseKernel(esvoKernel);
            if (esvoProgram != 0) clReleaseProgram(esvoProgram);
            if (esvtKernel != 0) clReleaseKernel(esvtKernel);
            if (esvtProgram != 0) clReleaseProgram(esvtProgram);
            if (clQueue != 0) clReleaseCommandQueue(clQueue);
            if (clContext != 0) clReleaseContext(clContext);
        }
    }

    /** @return false when there is no OpenCL GPU; anything that fails once there is one is thrown. */
    private boolean initializeGPU() {
        if (supportMatrix.getBackendSupport(TestSupportMatrix.Backend.OPENCL)
            == TestSupportMatrix.SupportLevel.NOT_AVAILABLE) {
            return false;
        }

        try (var stack = MemoryStack.stackPush()) {
            IntBuffer errcode = stack.mallocInt(1);

            // Get platform
            IntBuffer numPlatforms = stack.mallocInt(1);
            clGetPlatformIDs(null, numPlatforms);
            if (numPlatforms.get(0) == 0) {
                log.warn("No OpenCL platforms found");
                return false;
            }

            var platforms = stack.mallocPointer(numPlatforms.get(0));
            clGetPlatformIDs(platforms, (IntBuffer) null);
            long platform = platforms.get(0);

            // Get device
            IntBuffer numDevices = stack.mallocInt(1);
            int err = clGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU, null, numDevices);
            if (err != CL_SUCCESS || numDevices.get(0) == 0) {
                log.warn("No GPU devices found");
                return false;
            }

            var devices = stack.mallocPointer(1);
            clGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU, devices, (IntBuffer) null);
            clDevice = devices.get(0);

            // Print device info
            printDeviceInfo(clDevice);

            // Create context
            var contextProps = stack.mallocPointer(3);
            contextProps.put(CL_CONTEXT_PLATFORM).put(platform).put(0);
            contextProps.flip();

            clContext = clCreateContext(contextProps, clDevice, null, 0, errcode);
            checkError(errcode.get(0), "clCreateContext");

            // Create queue
            clQueue = clCreateCommandQueue(clContext, clDevice, CL_QUEUE_PROFILING_ENABLE, errcode);
            checkError(errcode.get(0), "clCreateCommandQueue");

            esvoProgram = compileProgram(clContext, clDevice, ESVOKernels.getOpenCLKernel(), "ESVO");
            esvoKernel = clCreateKernel(esvoProgram, "traverseOctree", errcode);
            checkError(errcode.get(0), "create the ESVO kernel");

            esvtProgram = compileProgram(clContext, clDevice, ESVTKernels.getOpenCLKernel(), "ESVT");
            esvtKernel = clCreateKernel(esvtProgram, "traverseESVT", errcode);
            checkError(errcode.get(0), "create the ESVT kernel");

            return true;
        }
    }

    private long compileProgram(long context, long device, String source, String name) {
        try (var stack = MemoryStack.stackPush()) {
            IntBuffer errcode = stack.mallocInt(1);

            long program = clCreateProgramWithSource(context, source, errcode);
            checkError(errcode.get(0), name + " program creation");

            int buildErr = clBuildProgram(program, device, "", null, 0);
            if (buildErr != CL_SUCCESS) {
                // Get build log
                var logSize = stack.mallocPointer(1);
                clGetProgramBuildInfo(program, device, CL_PROGRAM_BUILD_LOG, (ByteBuffer) null, logSize);

                ByteBuffer logBuffer = MemoryUtil.memAlloc((int) logSize.get(0));
                try {
                    clGetProgramBuildInfo(program, device, CL_PROGRAM_BUILD_LOG, logBuffer, null);
                    fail("the " + name + " kernel does not compile (" + buildErr + "):\n" + MemoryUtil.memUTF8(logBuffer));
                } finally {
                    MemoryUtil.memFree(logBuffer);
                }
            }

            log.info("{} kernel compiled successfully", name);
            return program;
        }
    }

    private void printDeviceInfo(long device) {
        try (var stack = MemoryStack.stackPush()) {
            var size = stack.mallocPointer(1);

            // Device name
            clGetDeviceInfo(device, CL_DEVICE_NAME, (ByteBuffer) null, size);
            ByteBuffer nameBuffer = stack.malloc((int) size.get(0));
            clGetDeviceInfo(device, CL_DEVICE_NAME, nameBuffer, null);
            log.info("GPU Device: {}", MemoryUtil.memUTF8(nameBuffer));

            // Compute units
            IntBuffer cuBuffer = stack.mallocInt(1);
            clGetDeviceInfo(device, CL_DEVICE_MAX_COMPUTE_UNITS, cuBuffer, null);
            log.info("Compute Units: {}", cuBuffer.get(0));

            // Global memory
            var memBuffer = stack.mallocLong(1);
            clGetDeviceInfo(device, CL_DEVICE_GLOBAL_MEM_SIZE, memBuffer, null);
            log.info("Global Memory: {} MB", memBuffer.get(0) / (1024 * 1024));

            // Max work group size
            clGetDeviceInfo(device, CL_DEVICE_MAX_WORK_GROUP_SIZE, size, null);
            log.info("Max Work Group Size: {}", size.get(0));
        }
    }

    @Test
    @DisplayName("ESVO vs ESVT GPU Performance Comparison")
    void benchmarkESVOvsESVT() {
        Assumptions.assumeTrue(gpuAvailable, "GPU not available");

        System.out.println("\n" + "=".repeat(80));
        System.out.println("ESVO vs ESVT GPU PERFORMANCE COMPARISON");
        System.out.println("=".repeat(80));
        System.out.println();

        var results = new ArrayList<ComparisonResult>();

        var nodeCounts = new HashSet<Integer>();
        for (int depth : TREE_DEPTHS) {
            var shape = shape(depth);
            var esvo = esvoWords(shape);
            var esvt = esvtWords(shape);
            assertTrue(nodeCounts.add(shape.length), "depth " + depth + " is the same tree as another depth");
            checkReadable("ESVO depth " + depth, esvo, 0x3FFF);
            checkReadable("ESVT depth " + depth, esvt, 0x7FFF);
            var sample = generateRays(SAMPLE_RAYS);
            var esvoReader = readEsvo(esvo, sample);
            var esvtReader = readEsvt(esvt, sample);

            System.out.println("-".repeat(60));
            System.out.printf("Tree Depth: %d%n", depth);
            System.out.println("-".repeat(60));

            for (int rayCount : RAY_COUNTS) {
                var result = runComparison(rayCount, depth, esvo, esvt, esvoReader, esvtReader);
                results.add(result);
                printResult(result);
            }
            System.out.println();
        }

        assertEquals(TREE_DEPTHS.length * RAY_COUNTS.length, results.size(), "comparisons run");

        // Print summary
        printSummary(results);
    }

    private ComparisonResult runComparison(int rayCount, int depth, int[] octreeData, int[] esvtData,
                                           float[] esvoReader, float[] esvtReader) {
        try (var stack = MemoryStack.stackPush()) {
            IntBuffer errcode = stack.mallocInt(1);

            // Generate rays
            float[] rayData = generateRays(rayCount);

            // Create ray buffer
            FloatBuffer rayBuffer = MemoryUtil.memAllocFloat(rayData.length);
            rayBuffer.put(rayData).flip();
            long clRayBuffer = clCreateBuffer(clContext, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                rayBuffer, errcode);
            checkError(errcode.get(0), "create ray buffer");

            // Upload the ESVO octree
            IntBuffer octreeBuffer = MemoryUtil.memAllocInt(octreeData.length);
            octreeBuffer.put(octreeData).flip();
            long clOctreeBuffer = clCreateBuffer(clContext, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                octreeBuffer, errcode);
            checkError(errcode.get(0), "create octree buffer");

            // Upload the ESVT tree
            IntBuffer esvtBuffer = MemoryUtil.memAllocInt(esvtData.length);
            esvtBuffer.put(esvtData).flip();
            long clEsvtBuffer = clCreateBuffer(clContext, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                esvtBuffer, errcode);
            checkError(errcode.get(0), "create ESVT buffer");

            // Create result buffers
            long clResultBuffer = clCreateBuffer(clContext, CL_MEM_WRITE_ONLY,
                (long) rayCount * 16, errcode); // float4 per ray
            long clNormalBuffer = clCreateBuffer(clContext, CL_MEM_WRITE_ONLY,
                (long) rayCount * 16, errcode); // float4 per ray

            // Contour buffer (empty for benchmark)
            long clContourBuffer = clCreateBuffer(clContext, CL_MEM_READ_ONLY, 4, errcode);

            long esvoTimeNs = benchmarkKernel(esvoKernel, clRayBuffer, clOctreeBuffer,
                clContourBuffer, clResultBuffer, clNormalBuffer, rayCount, depth, octreeData.length / 2);
            checkResults("ESVO", depth, clResultBuffer, clNormalBuffer, rayCount, esvoReader);

            long esvtTimeNs = benchmarkKernel(esvtKernel, clRayBuffer, clEsvtBuffer,
                clContourBuffer, clResultBuffer, clNormalBuffer, rayCount, depth, -1);
            checkResults("ESVT", depth, clResultBuffer, clNormalBuffer, rayCount, esvtReader);

            // Cleanup
            clReleaseMemObject(clRayBuffer);
            clReleaseMemObject(clOctreeBuffer);
            clReleaseMemObject(clEsvtBuffer);
            clReleaseMemObject(clResultBuffer);
            clReleaseMemObject(clNormalBuffer);
            clReleaseMemObject(clContourBuffer);
            MemoryUtil.memFree(rayBuffer);
            MemoryUtil.memFree(octreeBuffer);
            MemoryUtil.memFree(esvtBuffer);

            return new ComparisonResult(rayCount, depth, octreeData.length / 2, esvtData.length / 2,
                esvoTimeNs, esvtTimeNs);
        }
    }

    /**
     * Every ray ended as a hit or a miss with each hit's distance within the ray, and the first rays ended as the CPU
     * reader has them on the same nodes: {@code reader} holds its distance for each, NaN for a miss. The w of the normal
     * is the status: 0 miss, 1 hit, and for ESVO 2 a stack that overflowed and 3 an index the tree does not have.
     */
    private void checkResults(String name, int depth, long resultBuffer, long normalBuffer, int rayCount,
                              float[] reader) {
        var results = MemoryUtil.memAllocFloat(rayCount * 4);
        var normals = MemoryUtil.memAllocFloat(rayCount * 4);
        try {
            checkError(clEnqueueReadBuffer(clQueue, resultBuffer, true, 0, results, null, null), "read results");
            checkError(clEnqueueReadBuffer(clQueue, normalBuffer, true, 0, normals, null, null), "read normals");
            var context = name + " depth " + depth + ", " + rayCount + " rays";
            int sample = Math.min(rayCount, reader.length);
            int readerHits = 0, hitOrMiss = 0, distance = 0;
            for (int i = 0; i < rayCount; i++) {
                float status = normals.get(i * 4 + 3);
                assertTrue(status == 0.0f || status == 1.0f, context + ": ray " + i + " has status " + status);
                float t = results.get(i * 4 + 3);
                if (status == 1.0f) {
                    assertTrue(t > 0.0f && t <= RAY_T_MAX, context + ": ray " + i + " hit at distance " + t);
                }
                if (i < sample) {
                    boolean expected = !Float.isNaN(reader[i]);
                    readerHits += expected ? 1 : 0;
                    if (expected != (status == 1.0f)) {
                        hitOrMiss++;
                    } else if (expected && Math.abs(t - reader[i]) > T_TOLERANCE) {
                        distance++;
                    }
                }
            }
            log.info("{}: the reader hits {} of {} sampled rays; {} differ in hit or miss, {} in distance", context,
                     readerHits, sample, hitOrMiss, distance);
            assertTrue(readerHits >= MIN_SAMPLE_HITS, context + ": the reader hits only " + readerHits);
            assertEquals(0, hitOrMiss, context + ": rays the kernel and the reader disagree on, hit or miss");
            assertEquals(0, distance, context + ": hits the kernel puts elsewhere than the reader");
        } finally {
            MemoryUtil.memFree(results);
            MemoryUtil.memFree(normals);
        }
    }

    private long benchmarkKernel(long kernel, long rayBuffer, long treeBuffer,
                                  long contourBuffer, long resultBuffer, long normalBuffer,
                                  int rayCount, int depth, int esvoNodeCount) {
        try (var stack = MemoryStack.stackPush()) {
            // Set kernel arguments
            clSetKernelArg1p(kernel, 0, rayBuffer);
            clSetKernelArg1p(kernel, 1, treeBuffer);
            if (esvoNodeCount >= 0) {
                // traverseOctree(rays, octree, farPointers, hitResults, maxDepth, sceneMin, sceneMax, normals, nodeCount, farCount):
                // the 4-byte contour buffer stands for an empty far-pointer table; a float3 argument is 16 bytes
                clSetKernelArg1p(kernel, 2, contourBuffer);
                clSetKernelArg1p(kernel, 3, resultBuffer);
                clSetKernelArg1i(kernel, 4, depth);
                clSetKernelArg(kernel, 5, stack.floats(0, 0, 0, 0));
                clSetKernelArg(kernel, 6, stack.floats(1, 1, 1, 0));
                clSetKernelArg1p(kernel, 7, normalBuffer);
                clSetKernelArg1i(kernel, 8, Math.max(1, esvoNodeCount));
                clSetKernelArg1i(kernel, 9, 0);
            } else {
                // traverseESVT(rays, nodes, farPointers, contours, hitResults, hitNormals, maxDepth, contourCount): the
                // 4-byte buffer stands for an empty far-pointer table and for an empty contour table (count 0, so no
                // leaf has a contour); the tree has no far pointers
                clSetKernelArg1p(kernel, 2, contourBuffer);
                clSetKernelArg1p(kernel, 3, contourBuffer);
                clSetKernelArg1p(kernel, 4, resultBuffer);
                clSetKernelArg1p(kernel, 5, normalBuffer);
                clSetKernelArg1i(kernel, 6, depth);
                clSetKernelArg1i(kernel, 7, 0);
            }

            var globalSize = stack.mallocPointer(1);
            globalSize.put(0, rayCount);

            // Warmup
            for (int i = 0; i < WARMUP_ITERATIONS; i++) {
                int err = clEnqueueNDRangeKernel(clQueue, kernel, 1, null, globalSize, null, null, null);
                checkError(err, "enqueue kernel (a wrong argument list fails here)");
                checkError(clFinish(clQueue), "clFinish");
            }

            // Benchmark
            long totalTimeNs = 0;
            for (int i = 0; i < BENCHMARK_ITERATIONS; i++) {
                long startNs = System.nanoTime();
                int err = clEnqueueNDRangeKernel(clQueue, kernel, 1, null, globalSize, null, null, null);
                checkError(err, "enqueue kernel");
                checkError(clFinish(clQueue), "clFinish");
                long endNs = System.nanoTime();
                totalTimeNs += (endNs - startNs);
            }

            return totalTimeNs / BENCHMARK_ITERATIONS;
        }
    }

    private float[] generateRays(int count) {
        var random = new Random(42);
        float[] rays = new float[count * 8]; // origin(3) + direction(3) + tmin + tmax

        for (int i = 0; i < count; i++) {
            int offset = i * 8;

            // Origin on a sphere around the scene
            float theta = random.nextFloat() * 2 * (float) Math.PI;
            float phi = (float) Math.acos(2 * random.nextFloat() - 1);
            float r = 2.0f;

            rays[offset] = 0.5f + r * (float) (Math.sin(phi) * Math.cos(theta));     // origin.x
            rays[offset + 1] = 0.5f + r * (float) (Math.sin(phi) * Math.sin(theta)); // origin.y
            rays[offset + 2] = 0.5f + r * (float) Math.cos(phi);                     // origin.z

            // Direction toward center with some variation
            float dx = 0.5f - rays[offset] + (random.nextFloat() - 0.5f) * 0.2f;
            float dy = 0.5f - rays[offset + 1] + (random.nextFloat() - 0.5f) * 0.2f;
            float dz = 0.5f - rays[offset + 2] + (random.nextFloat() - 0.5f) * 0.2f;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);

            rays[offset + 3] = dx / len; // direction.x
            rays[offset + 4] = dy / len; // direction.y
            rays[offset + 5] = dz / len; // direction.z
            rays[offset + 6] = 0.0f;     // tmin
            rays[offset + 7] = RAY_T_MAX; // tmax
        }

        return rays;
    }

    /**
     * A node of the tree both formats hold, in level order: its children are the nodes from {@code firstChild} on, one per
     * set bit of {@code childMask}, and {@code leafMask} marks the ones that are leaves.
     */
    private record Shape(int childMask, int leafMask, int firstChild) {}

    /** The tree of the depth: {@code FAN_OUT} children in random slots at every node above it. */
    private static Shape[] shape(int depth) {
        int fanOut = FAN_OUT.get(depth);
        int total = 0;
        for (int level = 0, width = 1; level <= depth; level++, width *= fanOut) {
            total += width;
        }
        var random = new Random(42);
        var shape = new Shape[total];
        Arrays.fill(shape, new Shape(0, 0, 0));
        int levelStart = 0, next = 1;
        for (int level = 0, width = 1; level < depth; level++, width *= fanOut) {
            for (int i = levelStart; i < levelStart + width; i++) {
                int mask = 0;
                while (Integer.bitCount(mask) < fanOut) {
                    mask |= 1 << random.nextInt(8);
                }
                shape[i] = new Shape(mask, level == depth - 1 ? mask : 0, next);
                next += fanOut;
            }
            levelStart += width;
        }
        return shape;
    }

    /** The tree as ESVO nodes, 2 ints each, a leaf as OctreeBuilder writes a voxel. */
    private static int[] esvoWords(Shape[] shape) {
        var words = new int[shape.length * 2];
        for (int i = 0; i < shape.length; i++) {
            var s = shape[i];
            var node = s.childMask() == 0
                       ? new ESVONodeUnified((byte) 0xFF, (byte) 0, false, 0, (byte) 0, 0)
                       : new ESVONodeUnified((byte) s.leafMask(), (byte) s.childMask(), false, s.firstChild() - i,
                                             (byte) 0, 0);
            words[i * 2] = node.getChildDescriptor();
            words[i * 2 + 1] = node.getContourDescriptor();
        }
        return words;
    }

    /** The tree as ESVT nodes under a root of type 0; each child's type follows from its parent's and its slot. */
    private static int[] esvtWords(Shape[] shape) {
        var words = new int[shape.length * 2];
        var types = new byte[shape.length];
        for (int i = 0; i < shape.length; i++) {
            var s = shape[i];
            var node = new ESVTNodeUnified(types[i]);
            if (s.childMask() != 0) {
                node.setChildMask(s.childMask());
                node.setLeafMask(s.leafMask());
                node.setChildPtr(s.firstChild() - i);
                for (int slot = 0, child = s.firstChild(); slot < 8; slot++) {
                    if ((s.childMask() & (1 << slot)) != 0) {
                        types[child++] = node.getChildType(slot);
                    }
                }
            }
            words[i * 2] = node.getChildDescriptor();
            words[i * 2 + 1] = node.getContourDescriptor();
        }
        return words;
    }

    /**
     * Every child the kernel can reach is a node of the tree: the pointers are read as the kernel reads them (14 bits for
     * ESVO, 15 for ESVT, none of them far), each child comes after its parent, and every node but the root is one child.
     */
    private static void checkReadable(String name, int[] words, int pointerMask) {
        int nodes = words.length / 2;
        var claimed = new boolean[nodes];
        for (int i = 0; i < nodes; i++) {
            int childMask = (words[i * 2] >>> 8) & 0xFF;
            if (childMask == 0) {
                continue;
            }
            assertEquals(0, words[i * 2] & 0x10000, name + ": node " + i + " has the far flag");
            int first = i + ((words[i * 2] >>> 17) & pointerMask);
            for (int child = first; child < first + Integer.bitCount(childMask); child++) {
                assertTrue(child > i && child < nodes,
                           name + ": node " + i + " points at node " + child + " of " + nodes);
                assertFalse(claimed[child], name + ": node " + child + " has two parents");
                claimed[child] = true;
            }
        }
        for (int i = 1; i < nodes; i++) {
            assertTrue(claimed[i], name + ": no node points at node " + i);
        }
    }

    /** The distance of the CPU reader's hit for each ray, NaN for a miss. */
    private static float[] readEsvo(int[] words, float[] rays) {
        var nodes = new ESVONodeUnified[words.length / 2];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new ESVONodeUnified(words[i * 2], words[i * 2 + 1]);
        }
        var tree = new ESVOTraversal.Tree(nodes, new int[0]);
        var distances = new float[rays.length / 8];
        for (int i = 0; i < distances.length; i++) {
            int o = i * 8;
            var hit = ESVOTraversal.castRay(new ESVORay(rays[o], rays[o + 1], rays[o + 2], rays[o + 3] * ESVO_SPAN,
                                                        rays[o + 4] * ESVO_SPAN, rays[o + 5] * ESVO_SPAN), tree);
            distances[i] = hit.hit ? hit.t * ESVO_SPAN : Float.NaN;
        }
        return distances;
    }

    /** The distance of the CPU reader's hit for each ray, NaN for a miss. */
    private static float[] readEsvt(int[] words, float[] rays) {
        var nodes = new ESVTNodeUnified[words.length / 2];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new ESVTNodeUnified(words[i * 2], words[i * 2 + 1]);
        }
        var reader = ESVTTraversal.create();
        var distances = new float[rays.length / 8];
        for (int i = 0; i < distances.length; i++) {
            int o = i * 8;
            var hit = reader.castRay(new ESVTRay(rays[o], rays[o + 1], rays[o + 2], rays[o + 3], rays[o + 4],
                                                 rays[o + 5]), nodes, 0);
            distances[i] = hit.hit ? hit.t : Float.NaN;
        }
        return distances;
    }

    private void printResult(ComparisonResult result) {
        double esvoRaysPerMs = result.esvoTimeNs > 0 ?
            (result.rayCount * 1_000_000.0) / result.esvoTimeNs : 0;
        double esvtRaysPerMs = result.esvtTimeNs > 0 ?
            (result.rayCount * 1_000_000.0) / result.esvtTimeNs : 0;

        double ratio = result.esvoTimeNs > 0 && result.esvtTimeNs > 0 ?
            (double) result.esvoTimeNs / result.esvtTimeNs : 0;

        System.out.printf("  %,8d rays | ESVO: %,.0f rays/ms (%,d nodes) | ESVT: %,.0f rays/ms (%,d nodes) | Ratio: %.2fx%n",
            result.rayCount,
            esvoRaysPerMs, result.esvoNodes,
            esvtRaysPerMs, result.esvtNodes,
            ratio);
    }

    private void printSummary(ArrayList<ComparisonResult> results) {
        System.out.println("\n" + "=".repeat(80));
        System.out.println("SUMMARY");
        System.out.println("=".repeat(80));

        if (results.isEmpty()) {
            System.out.println("No results to summarize");
            return;
        }

        // Calculate averages
        double avgRatio = 0;
        int validResults = 0;

        for (var result : results) {
            if (result.esvoTimeNs > 0 && result.esvtTimeNs > 0) {
                avgRatio += (double) result.esvoTimeNs / result.esvtTimeNs;
                validResults++;
            }
        }

        if (validResults > 0) {
            avgRatio /= validResults;
        }

        System.out.printf("Average ESVO/ESVT ratio: %.2fx%n", avgRatio);

        if (avgRatio > 1.0) {
            System.out.printf("ESVT is %.1f%% faster than ESVO on GPU%n", (avgRatio - 1) * 100);
        } else if (avgRatio < 1.0) {
            System.out.printf("ESVO is %.1f%% faster than ESVT on GPU%n", (1 - avgRatio) * 100);
        } else {
            System.out.println("ESVO and ESVT have equivalent GPU performance");
        }

        System.out.println();
        System.out.println("Performance Notes:");
        System.out.println("  - ESVT uses Möller-Trumbore ray-triangle for 4 faces per tet");
        System.out.println("  - ESVO uses slab-based AABB intersection");
        System.out.println("  - ESVT handles 6 tetrahedron types vs ESVO single cube type");
        System.out.println("  - Both use 8-byte node format with contour support");
        System.out.println("=".repeat(80));
    }

    private void checkError(int error, String operation) {
        if (error != CL_SUCCESS) {
            throw new RuntimeException(operation + " failed with error: " + error);
        }
    }

    private record ComparisonResult(
        int rayCount,
        int depth,
        int esvoNodes,
        int esvtNodes,
        long esvoTimeNs,
        long esvtTimeNs
    ) {}
}
