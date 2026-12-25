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
package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOResult;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.gpu.ESVOKernels;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.gpu.test.opencl.ESVODataStructures;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Random;

import static org.lwjgl.opencl.CL10.*;

/**
 * The ESVO OpenCL kernel {@code traverseOctree} as the ESVO benchmarks dispatch it: trees from {@link OctreeBuilder}
 * in the node format the kernel reads, every OpenCL return code checked, and the results read back and compared with
 * the CPU reader {@link ESVOTraversal}, so that no time is reported for a dispatch that did not do the work.
 */
final class ESVOKernelHarness implements AutoCloseable {

    /** Floats a ray: origin, unit direction, tmin, tmax. */
    static final int RAY_STRIDE = 8;

    /** How far a ray is cast, by the kernel (tmax) and by the reader (the length of its direction). */
    private static final float SPAN = 8.0f;

    /** Deeper than any tree built here; the kernel stops at a node of no children well before. */
    private static final int MAX_DEPTH = 24;

    /**
     * The most a hit point, a distance or a normal may differ from the reader's. Over the trees built here the kernel
     * and the reader differ by about a millionth.
     */
    private static final float TOLERANCE = 1e-4f;

    private static final float RAY_HIT  = 1.0f;
    private static final float RAY_MISS = 0.0f;

    /** How many of the sampled rays hit, and the largest differences between kernel and reader over them. */
    record Parity(int sampled, int hits, float worstPoint, float worstDistance, float worstNormal) {
    }

    private long context;
    private long queue;
    private long program;
    private long kernel;
    private long rayBuffer;
    private long nodeBuffer;
    private long farBuffer;
    private long hitBuffer;
    private long normalBuffer;
    private int  rayCount;

    /** Whether this host has an OpenCL GPU device. A device that is there and does not work is a failure, not a no. */
    static boolean deviceAvailable() {
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.mallocInt(1);
            if (clGetPlatformIDs(null, count) != CL_SUCCESS || count.get(0) == 0) {
                return false;
            }
            var platforms = stack.mallocPointer(count.get(0));
            check(clGetPlatformIDs(platforms, (IntBuffer) null), "clGetPlatformIDs");
            return clGetDeviceIDs(platforms.get(0), CL_DEVICE_TYPE_GPU, null, count) == CL_SUCCESS && count.get(0) > 0;
        } catch (UnsatisfiedLinkError | ExceptionInInitializerError | NoClassDefFoundError e) {
            return false; // no OpenCL library
        }
    }

    ESVOKernelHarness() {
        try (var stack = MemoryStack.stackPush()) {
            var errcode = stack.mallocInt(1);
            var platforms = stack.mallocPointer(1);
            check(clGetPlatformIDs(platforms, (IntBuffer) null), "clGetPlatformIDs");
            var devices = stack.mallocPointer(1);
            check(clGetDeviceIDs(platforms.get(0), CL_DEVICE_TYPE_GPU, devices, (IntBuffer) null), "clGetDeviceIDs");
            var properties = stack.pointers(CL_CONTEXT_PLATFORM, platforms.get(0), 0);
            context = clCreateContext(properties, devices.get(0), null, 0, errcode);
            check(errcode.get(0), "clCreateContext");
            queue = clCreateCommandQueue(context, devices.get(0), 0, errcode);
            check(errcode.get(0), "clCreateCommandQueue");
            program = ESVODataStructures.BufferUtils.compileProgram(context, ESVOKernels.getOpenCLKernel());
            kernel = clCreateKernel(program, "traverseOctree", errcode);
            check(errcode.get(0), "clCreateKernel traverseOctree");
        }
    }

    /** Upload a tree and the rays to cast through it, and bind the kernel's ten arguments. */
    void load(ESVOOctreeData tree, float[] rays) {
        releaseBuffers();
        rayCount = rays.length / RAY_STRIDE;
        var rayData = MemoryUtil.memAllocFloat(rays.length).put(rays).flip();
        var nodes = tree.nodesToByteBuffer();
        var farPointers = tree.getFarPointers();
        // the kernel takes a far-pointer buffer whether or not the tree has a far pointer
        var farData = MemoryUtil.memCallocInt(Math.max(1, farPointers.length)).put(farPointers).rewind();
        try (var stack = MemoryStack.stackPush()) {
            var errcode = stack.mallocInt(1);
            rayBuffer = clCreateBuffer(context, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, rayData, errcode);
            check(errcode.get(0), "clCreateBuffer rays");
            nodeBuffer = clCreateBuffer(context, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, nodes, errcode);
            check(errcode.get(0), "clCreateBuffer nodes");
            farBuffer = clCreateBuffer(context, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, farData, errcode);
            check(errcode.get(0), "clCreateBuffer far pointers");
            hitBuffer = clCreateBuffer(context, CL_MEM_WRITE_ONLY, rayCount * 16L, errcode);
            check(errcode.get(0), "clCreateBuffer hits");
            normalBuffer = clCreateBuffer(context, CL_MEM_WRITE_ONLY, rayCount * 16L, errcode);
            check(errcode.get(0), "clCreateBuffer normals");

            // traverseOctree(rays, octree, farPointers, hitResults, maxDepth, sceneMin, sceneMax, normals, nodeCount,
            // farCount, rayCount). A cl_mem argument is set with clSetKernelArg1p: clSetKernelArg(kernel, i, long) is the
            // size-only form for a __local argument, and leaves the argument unset. A float3 is 16 bytes.
            check(clSetKernelArg1p(kernel, 0, rayBuffer), "arg 0 rays");
            check(clSetKernelArg1p(kernel, 1, nodeBuffer), "arg 1 octree");
            check(clSetKernelArg1p(kernel, 2, farBuffer), "arg 2 farPointers");
            check(clSetKernelArg1p(kernel, 3, hitBuffer), "arg 3 hitResults");
            check(clSetKernelArg1i(kernel, 4, MAX_DEPTH), "arg 4 maxDepth");
            check(clSetKernelArg4f(kernel, 5, 0, 0, 0, 0), "arg 5 sceneMin");
            check(clSetKernelArg4f(kernel, 6, 1, 1, 1, 0), "arg 6 sceneMax");
            check(clSetKernelArg1p(kernel, 7, normalBuffer), "arg 7 normals");
            check(clSetKernelArg1i(kernel, 8, tree.getNodeCount()), "arg 8 nodeCount");
            check(clSetKernelArg1i(kernel, 9, farPointers.length), "arg 9 farCount");
            check(clSetKernelArg1i(kernel, 10, rayCount), "arg 10 rayCount");
        } finally {
            MemoryUtil.memFree(rayData);
            MemoryUtil.memFree(farData);
        }
    }

    /**
     * One dispatch of one work item per ray, waited for.
     *
     * @return the nanoseconds from the enqueue to the queue being empty
     */
    long dispatch() {
        try (var stack = MemoryStack.stackPush()) {
            var global = stack.pointers(rayCount);
            long start = System.nanoTime();
            int enqueued = clEnqueueNDRangeKernel(queue, kernel, 1, null, global, null, null, null);
            int finished = clFinish(queue);
            long end = System.nanoTime();
            check(enqueued, "clEnqueueNDRangeKernel");
            check(finished, "clFinish");
            return end - start;
        }
    }

    /**
     * Read the results of the last dispatch and compare a sample of them with the reader.
     *
     * @throws AssertionError when they do not agree
     */
    Parity verify(ESVOTraversal.Tree tree, float[] rays, int sample) {
        var hits = MemoryUtil.memAllocFloat(rayCount * 4);
        var normals = MemoryUtil.memAllocFloat(rayCount * 4);
        try {
            check(clEnqueueReadBuffer(queue, hitBuffer, true, 0, hits, null, null), "read hits");
            check(clEnqueueReadBuffer(queue, normalBuffer, true, 0, normals, null, null), "read normals");
            return compare(tree, rays, hits, normals, sample);
        } finally {
            MemoryUtil.memFree(hits);
            MemoryUtil.memFree(normals);
        }
    }

    /**
     * Compare what the kernel wrote for rays spread evenly over {@code rays} with what the reader finds for them: the
     * same hit or miss, and for a hit the same point, distance and normal.
     *
     * @param hits    four floats a ray: hit point, distance
     * @param normals four floats a ray: normal, status
     * @throws AssertionError when a sampled ray differs, or when no sampled ray hits anything
     */
    static Parity compare(ESVOTraversal.Tree tree, float[] rays, FloatBuffer hits, FloatBuffer normals, int sample) {
        int count = rays.length / RAY_STRIDE;
        int stride = Math.max(1, count / sample);
        int sampled = 0, hitCount = 0, differing = 0;
        float worstPoint = 0, worstDistance = 0, worstNormal = 0;
        String first = null;
        for (int i = 0; i < count; i += stride) {
            sampled++;
            var reader = cast(rays, i, tree);
            float status = normals.get(i * 4 + 3);
            boolean same = status == (reader.hit ? RAY_HIT : RAY_MISS);
            if (same && reader.hit) {
                float point = Math.max(Math.abs(hits.get(i * 4) - reader.x),
                                       Math.max(Math.abs(hits.get(i * 4 + 1) - reader.y),
                                                Math.abs(hits.get(i * 4 + 2) - reader.z)));
                float distance = Math.abs(hits.get(i * 4 + 3) - reader.t * SPAN);
                float normal = Math.max(Math.abs(normals.get(i * 4) - reader.nx),
                                        Math.max(Math.abs(normals.get(i * 4 + 1) - reader.ny),
                                                 Math.abs(normals.get(i * 4 + 2) - reader.nz)));
                worstPoint = Math.max(worstPoint, point);
                worstDistance = Math.max(worstDistance, distance);
                worstNormal = Math.max(worstNormal, normal);
                // written as "within", so that a NaN from the kernel differs
                same = point <= TOLERANCE && distance <= TOLERANCE && normal <= TOLERANCE;
            }
            hitCount += reader.hit ? 1 : 0;
            if (!same) {
                differing++;
                if (first == null) {
                    first = "ray " + i + ": reader " + (reader.hit ? "hit at " + reader.t * SPAN : "miss") + ", kernel status "
                            + status + " distance " + hits.get(i * 4 + 3);
                }
            }
        }
        if (differing > 0) {
            throw new AssertionError(differing + " of " + sampled + " sampled rays differ from the CPU reader; " + first);
        }
        if (hitCount == 0) {
            throw new AssertionError("none of the " + sampled + " sampled rays hits, so the comparison shows nothing");
        }
        return new Parity(sampled, hitCount, worstPoint, worstDistance, worstNormal);
    }

    /** What the CPU reader finds for ray {@code i}. */
    static ESVOResult cast(float[] rays, int i, ESVOTraversal.Tree tree) {
        int b = i * RAY_STRIDE;
        return ESVOTraversal.castRay(new ESVORay(rays[b], rays[b + 1], rays[b + 2], rays[b + 3] * SPAN,
                                                 rays[b + 4] * SPAN, rays[b + 5] * SPAN), tree);
    }

    /** 150 hollow spheres scattered over a tree {@code depth} levels deep, from a fixed seed. */
    static ESVOOctreeData tree(int depth) {
        int size = 1 << depth;
        float radius = Math.max(2.0f, size / 48.0f);
        var random = new Random(depth);
        var voxels = new LinkedHashSet<Point3i>();
        for (int i = 0; i < 150; i++) {
            int cx = (int) (radius + 2 + random.nextFloat() * (size - 2 * radius - 4));
            int cy = (int) (radius + 2 + random.nextFloat() * (size - 2 * radius - 4));
            int cz = (int) (radius + 2 + random.nextFloat() * (size - 2 * radius - 4));
            for (var v : ContourFixtures.sphere(cx, cy, cz, radius)) {
                float d = (float) Math.sqrt((v.x - cx) * (v.x - cx) + (v.y - cy) * (v.y - cy) + (v.z - cz) * (v.z - cz));
                if (d > radius - 1.5f) {
                    voxels.add(v);
                }
            }
        }
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(new ArrayList<>(voxels), depth);
        }
    }

    /** Rays from a sphere around the cube toward points near its middle, from a fixed seed. */
    static float[] rays(int count) {
        var random = new Random(42);
        var rays = new float[count * RAY_STRIDE];
        for (int i = 0; i < count; i++) {
            int b = i * RAY_STRIDE;
            float theta = random.nextFloat() * 2 * (float) Math.PI;
            float phi = (float) Math.acos(2 * random.nextFloat() - 1);
            rays[b] = 0.5f + 2.0f * (float) (Math.sin(phi) * Math.cos(theta));
            rays[b + 1] = 0.5f + 2.0f * (float) (Math.sin(phi) * Math.sin(theta));
            rays[b + 2] = 0.5f + 2.0f * (float) Math.cos(phi);
            float dx = 0.5f - rays[b] + (random.nextFloat() - 0.5f) * 0.6f;
            float dy = 0.5f - rays[b + 1] + (random.nextFloat() - 0.5f) * 0.6f;
            float dz = 0.5f - rays[b + 2] + (random.nextFloat() - 0.5f) * 0.6f;
            float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            rays[b + 3] = dx / length;
            rays[b + 4] = dy / length;
            rays[b + 5] = dz / length;
            rays[b + 6] = 0.0f;
            rays[b + 7] = SPAN;
        }
        return rays;
    }

    @Override
    public void close() {
        releaseBuffers();
        if (kernel != 0) {
            check(clReleaseKernel(kernel), "clReleaseKernel");
            kernel = 0;
        }
        if (program != 0) {
            check(clReleaseProgram(program), "clReleaseProgram");
            program = 0;
        }
        if (queue != 0) {
            check(clReleaseCommandQueue(queue), "clReleaseCommandQueue");
            queue = 0;
        }
        if (context != 0) {
            check(clReleaseContext(context), "clReleaseContext");
            context = 0;
        }
    }

    private void releaseBuffers() {
        for (long buffer : new long[] { rayBuffer, nodeBuffer, farBuffer, hitBuffer, normalBuffer }) {
            if (buffer != 0) {
                check(clReleaseMemObject(buffer), "clReleaseMemObject");
            }
        }
        rayBuffer = nodeBuffer = farBuffer = hitBuffer = normalBuffer = 0;
    }

    private static void check(int error, String operation) {
        if (error != CL_SUCCESS) {
            throw new IllegalStateException(operation + " failed with OpenCL error " + error);
        }
    }
}
