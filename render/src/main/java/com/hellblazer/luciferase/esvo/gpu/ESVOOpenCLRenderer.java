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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.resource.compute.ComputeKernel;
import com.hellblazer.luciferase.sparse.core.CoordinateSpace;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import com.hellblazer.luciferase.resource.compute.opencl.OpenCLBuffer;
import com.hellblazer.luciferase.resource.compute.opencl.OpenCLBuffer.BufferAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * OpenCL-based GPU Renderer for ESVO (Efficient Sparse Voxel Octrees).
 *
 * <p>Extends {@link AbstractOpenCLRenderer} to provide ESVO-specific rendering.
 *
 * <p><b>Key features:</b>
 * <ul>
 *   <li>Stack-based octree ray traversal</li>
 *   <li>Sparse voxel indexing via child masks</li>
 *   <li>Depth-based coloring</li>
 * </ul>
 *
 * <p><b>Far-pointer support:</b> Far pointers (nodes whose child offset exceeds
 * the 14-bit in-band {@code childPtr} field) are fully supported on the GPU path.
 * The {@code esvo_ray_traversal.cl} kernel receives a {@code farPointers[]} buffer
 * (arg 2) and checks {@code FAR_FLAG_BIT} (bit 16) in the traversal loop.
 * When the far flag is set the kernel resolves the child offset via
 * {@code farPointers[childPtr]} instead of using {@code childPtr} directly.
 * A minimal placeholder buffer is always uploaded even when no far pointers exist.
 * See Luciferase-7wzml.222 (wiring) and Luciferase-7wzml.160 (original guard).
 *
 * <p><b>Coordinate Space:</b> [0, 1] normalized voxel space
 *
 * @author hal.hildebrand
 */
public final class ESVOOpenCLRenderer extends AbstractOpenCLRenderer<ESVONodeUnified, ESVOOctreeData> {
    private static final Logger log = LoggerFactory.getLogger(ESVOOpenCLRenderer.class);

    // Raw cl_mem handles for ByteBuffer upload
    private long clNodeBuffer;
    private long clFarPointerBuffer;

    // Normal of the voxel face a ray hit and the status of the ray (see RAY_* in esvo_ray_traversal.cl)
    private static final int NORMAL_SIZE_FLOATS = 4;
    private static final float RAY_OVERFLOW = 2.0f;
    private static final float RAY_INVALID = 3.0f;
    private OpenCLBuffer normalBuffer;
    private FloatBuffer cpuNormalBuffer;
    private final float[] normalData = new float[NORMAL_SIZE_FLOATS];
    private int overflowedRays;
    private int invalidRays;
    private int uploadedFarCount;

    // Scene bounds derived from coordinate space (ESVO now uses [0,1] normalized coordinates)
    private static final CoordinateSpace COORD_SPACE = CoordinateSpace.UNIT_CUBE;
    private final float[] sceneMin = {COORD_SPACE.getMin(), COORD_SPACE.getMin(), COORD_SPACE.getMin()};
    private final float[] sceneMax = {COORD_SPACE.getMax(), COORD_SPACE.getMax(), COORD_SPACE.getMax()};

    /**
     * Create OpenCL renderer with specified output resolution.
     *
     * @param frameWidth  Output width in pixels
     * @param frameHeight Output height in pixels
     */
    public ESVOOpenCLRenderer(int frameWidth, int frameHeight) {
        super(frameWidth, frameHeight);
    }

    @Override
    protected String getRendererName() {
        return "ESVOOpenCLRenderer";
    }

    @Override
    protected String getKernelSource() {
        return ESVOKernels.getOpenCLKernel();
    }

    @Override
    protected String getKernelEntryPoint() {
        return "traverseOctree";
    }

    @Override
    protected boolean hasDataUploaded() {
        return clNodeBuffer != 0;
    }

    @Override
    protected void allocateTypeSpecificBuffers() {
        // Initialize empty node and far-pointer buffers
        clNodeBuffer = 0;
        clFarPointerBuffer = 0;

        cpuNormalBuffer = memAllocFloat(rayCount * NORMAL_SIZE_FLOATS);
        normalBuffer = OpenCLBuffer.create(rayCount * NORMAL_SIZE_FLOATS, BufferAccess.WRITE_ONLY);
    }

    /**
     * The hit results of the last frame, 4 floats per ray: hit point and distance (distance below 0 when the ray hit
     * nothing). The distance is in units of the ray direction, the same t the rays were sent with.
     * <p><b>For testing only.</b>
     */
    public FloatBuffer getResultBufferForTesting() {
        cpuResultBuffer.rewind();
        return cpuResultBuffer;
    }

    /**
     * The normals of the last frame, 4 floats per ray: the normal of the face of the voxel the ray hit and the status
     * of the ray (0 miss, 1 hit, 2 the traversal stack was too small, 3 the ray met an index the tree does not have).
     * <p><b>For testing only.</b>
     */
    public FloatBuffer getNormalBufferForTesting() {
        cpuNormalBuffer.rewind();
        return cpuNormalBuffer;
    }

    /**
     * How many rays of the last frame the kernel gave up on because its traversal stack was too small for the tree.
     * The stack holds one frame per level of the tree ({@code MAX_TRAVERSAL_DEPTH}, 24 by default, the format has 23
     * levels at most), so this is 0 unless a build option set it lower than the depth of the tree.
     */
    public int overflowedRays() {
        return overflowedRays;
    }

    /**
     * How many rays of the last frame met an index the tree does not have (a child that is no node, a far-pointer entry
     * the table lacks): the kernel flags them and they show no hit. 0 for a tree this renderer accepted.
     */
    public int invalidRays() {
        return invalidRays;
    }

    @Override
    protected void validateData(ESVOOctreeData data) {
        var problem = KernelTreeCheck.problem(data);
        if (problem != null) {
            throw new IllegalArgumentException("The OpenCL kernel cannot walk this tree: " + problem);
        }
    }

    @Override
    protected void uploadDataBuffers(ESVOOctreeData data) {
        // Release old buffers if they exist
        if (clNodeBuffer != 0) {
            clReleaseMemObject(clNodeBuffer);
            untrackRawHandle(clNodeBuffer);
            clNodeBuffer = 0;
        }
        if (clFarPointerBuffer != 0) {
            clReleaseMemObject(clFarPointerBuffer);
            untrackRawHandle(clFarPointerBuffer);
            clFarPointerBuffer = 0;
        }

        // Convert octree data to ByteBuffer
        var nodeData = octreeToByteBuffer(data);
        try {
            // Create buffer with raw OpenCL API for ByteBuffer compatibility.
            // CL_MEM_COPY_HOST_PTR copies the host data at creation time, so we
            // can free the host ByteBuffer immediately after the call returns.
            clNodeBuffer = createRawBuffer(nodeData, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR);
        } finally {
            memFree(nodeData);
        }

        // Upload far-pointer table (kernel always receives the buffer; may be empty)
        var farPointers = data.getFarPointers();
        uploadedFarCount = farPointers == null ? 0 : farPointers.length;
        if (farPointers != null && farPointers.length > 0) {
            log.debug("Uploading {} far pointer(s) to GPU", farPointers.length);
            var fpData = memAlloc(farPointers.length * Integer.BYTES);
            fpData.order(ByteOrder.nativeOrder());
            for (int fp : farPointers) {
                fpData.putInt(fp);
            }
            fpData.flip();
            try {
                clFarPointerBuffer = createRawBuffer(fpData, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR);
            } finally {
                memFree(fpData);
            }
        } else {
            // No far pointers — supply a minimal placeholder buffer so the kernel arg slot is always bound
            clFarPointerBuffer = createEmptyRawBuffer(Integer.BYTES, CL_MEM_READ_ONLY);
        }
    }

    /**
     * Convert ESVOOctreeData to ByteBuffer for GPU upload.
     * Each node is 8 bytes (2 ints: childDescriptor + contourDescriptor).
     *
     * <p>Far pointers are now fully supported: the kernel receives a separate
     * {@code farPointers[]} buffer (arg 2) and resolves far-flagged child offsets
     * via indirection. See Luciferase-7wzml.222.
     */
    private ByteBuffer octreeToByteBuffer(ESVOOctreeData data) {
        // A tree of no node still gets one node of zeros (no children, no voxel): OpenCL refuses a buffer of no bytes,
        // and the kernel reads node 0 first.
        int nodeCount = Math.max(1, data.getNodeCount());
        var buffer = memAlloc(nodeCount * ESVONodeUnified.SIZE_BYTES);
        buffer.order(ByteOrder.nativeOrder());

        // Get sorted node indices
        var indices = data.getNodeIndices();

        for (int idx : indices) {
            var node = data.getNode(idx);
            if (node != null) {
                buffer.putInt(node.getChildDescriptor());
                buffer.putInt(node.getContourDescriptor());
            } else {
                // Empty node
                buffer.putInt(0);
                buffer.putInt(0);
            }
        }

        while (buffer.hasRemaining()) {
            buffer.put((byte) 0);
        }
        buffer.flip();
        return buffer;
    }

    @Override
    protected void setKernelArguments() {
        // arg 0: rays — set by base class (AbstractOpenCLRenderer.executeKernel)
        // arg 1: octree node buffer
        setRawBufferArg(1, clNodeBuffer);

        // arg 2: far-pointer indirection table (always bound; may be a 4-byte stub when no far pointers)
        setRawBufferArg(2, clFarPointerBuffer);

        // arg 3: hit-result buffer (write)
        kernel.setBufferArg(3, resultBuffer, ComputeKernel.BufferAccess.WRITE);

        // arg 4: maxDepth
        kernel.setIntArg(4, maxDepth);

        // args 5, 6: scene bounds
        setFloat3Arg(5, sceneMin[0], sceneMin[1], sceneMin[2]);
        setFloat3Arg(6, sceneMax[0], sceneMax[1], sceneMax[2]);

        // arg 7: normal and status of each ray (write)
        kernel.setBufferArg(7, normalBuffer, ComputeKernel.BufferAccess.WRITE);

        // args 8, 9: the sizes of the node buffer and the far-pointer table, so the kernel reads nothing outside them
        // (a tree of no node is uploaded as one node of zeros)
        kernel.setIntArg(8, Math.max(1, nodeCount));
        kernel.setIntArg(9, uploadedFarCount);
    }

    @Override
    protected void readTypeSpecificResults() {
        cpuNormalBuffer.clear();
        normalBuffer.download(cpuNormalBuffer);
        cpuNormalBuffer.rewind();
        int overflowed = 0, invalid = 0;
        for (int i = 0; i < rayCount; i++) {
            float status = cpuNormalBuffer.get(i * NORMAL_SIZE_FLOATS + 3);
            if (status == RAY_OVERFLOW) {
                overflowed++;
            } else if (status == RAY_INVALID) {
                invalid++;
            }
        }
        overflowedRays = overflowed;
        invalidRays = invalid;
        if (invalid > 0) {
            log.error("{} of {} rays met a child index that is no node of the tree; those rays show no hit", invalid, rayCount);
        }
        if (overflowed > 0) {
            log.error("{} of {} rays ran out of traversal stack: the tree is deeper than MAX_TRAVERSAL_DEPTH; those rays show no hit",
                      overflowed, rayCount);
        }
    }

    @Override
    protected float[] readPixelExtraData() {
        for (int i = 0; i < NORMAL_SIZE_FLOATS; i++) {
            normalData[i] = cpuNormalBuffer.get();
        }
        return normalData;
    }

    @Override
    protected int computePixelColor(float hitX, float hitY, float hitZ,
                                     float distance, float[] extraData) {
        if (distance > 0 && distance < 100.0f) {
            // Hit - compute color based on depth/distance
            // Use depth coloring: close = red, far = blue
            float normalizedDist = Math.min(1.0f, distance / 2.0f);
            int r = (int) (255 * (1.0f - normalizedDist));
            int g = (int) (100 * (1.0f - normalizedDist * 0.5f));
            int b = (int) (255 * normalizedDist);
            return (r << 24) | (g << 16) | (b << 8) | 255;
        } else {
            // Miss - background color
            return (20 << 24) | (20 << 16) | (30 << 8) | 255;
        }
    }

    /**
     * Build OpenCL options for ESVO traversal kernel.
     *
     * Returns preprocessor defines and compiler flags optimized for ESVO relative addressing:
     * - ESVO_MODE=1 (enables ESVO-specific code paths in kernel)
     * - RELATIVE_ADDRESSING=1 (uses childPtr relative to parent node index)
     * - MAX_DEPTH=maxDepth (configures stack depth for relative addressing)
     * - Vendor-specific compiler flags for GPU optimization
     *
     * @return OpenCL build options string for ESVO-optimized kernel
     */
    public String buildOptionsForESVOTraversal() {
        var options = new StringBuilder();

        // ESVO-specific defines
        options.append("-DESVO_MODE=1 ");
        options.append("-DRELATIVE_ADDRESSING=1 ");
        options.append("-DMAX_DEPTH=").append(maxDepth).append(" ");

        // Add vendor-specific compiler flags for GPU optimization
        // (No tuning config in ESVO renderer currently, just vendor-specific)
        options.append("-cl-fast-relaxed-math ");

        return options.toString().trim();
    }

    @Override
    protected String getBuildOptions() {
        return buildOptionsForESVOTraversal();
    }

    @Override
    protected void disposeTypeSpecificBuffers() {
        if (normalBuffer != null) {
            normalBuffer.close();
            normalBuffer = null;
        }
        if (cpuNormalBuffer != null) {
            memFree(cpuNormalBuffer);
            cpuNormalBuffer = null;
        }
        if (clNodeBuffer != 0) {
            clReleaseMemObject(clNodeBuffer);
            untrackRawHandle(clNodeBuffer);
            clNodeBuffer = 0;
        }
        if (clFarPointerBuffer != 0) {
            clReleaseMemObject(clFarPointerBuffer);
            untrackRawHandle(clFarPointerBuffer);
            clFarPointerBuffer = 0;
        }
    }
}
