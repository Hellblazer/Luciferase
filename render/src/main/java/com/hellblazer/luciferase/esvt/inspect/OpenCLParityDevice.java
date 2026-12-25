// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.gpu.ESVTOpenCLRenderer;
import com.hellblazer.luciferase.resource.compute.opencl.OpenCLContext;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.lwjgl.opencl.CL10.CL_DEVICE_NAME;
import static org.lwjgl.opencl.CL10.clGetDeviceInfo;
import static org.lwjgl.system.MemoryUtil.memUTF8;

/** The OpenCL kernel esvt_ray_traversal.cl, run without a window. */
public final class OpenCLParityDevice implements ParityDevice {

    /** The renderer's frame width, and the kernel's work group size: the ray count is a multiple of it. */
    private static final int ROW = 64;

    @Override
    public Cast cast(ESVTData data, float[] rays) {
        if (!ESVTOpenCLRenderer.isOpenCLAvailable()) {
            throw new IllegalStateException("no OpenCL device");
        }
        int count = rays.length / 6;
        int rows = (count + ROW - 1) / ROW;
        // the last row is filled with copies of the last ray: the kernel writes a result for every slot
        var padded = Arrays.copyOf(rays, rows * ROW * 6);
        for (int i = count; i < rows * ROW; i++) {
            System.arraycopy(rays, (count - 1) * 6, padded, i * 6, 6);
        }
        try (var renderer = new ESVTOpenCLRenderer(ROW, rows)) {
            renderer.initialize();
            renderer.uploadData(data);
            renderer.traceRays(padded);
            var results = renderer.hitResults();
            var normals = renderer.hitNormals();
            var hit = new boolean[count];
            var distance = new float[count];
            var points = new float[count * 3];
            var normal = new float[count * 3];
            for (int i = 0; i < count; i++) {
                hit[i] = normals[i * 4 + 3] > 0.5f;
                System.arraycopy(results, i * 4, points, i * 3, 3);
                System.arraycopy(normals, i * 4, normal, i * 3, 3);
                distance[i] = results[i * 4 + 3];
            }
            return new Cast(deviceName(), hit, distance, points, normal);
        }
    }

    private static String deviceName() {
        var context = OpenCLContext.getInstance();
        context.acquire();
        try (var stack = MemoryStack.stackPush()) {
            PointerBuffer size = stack.mallocPointer(1);
            clGetDeviceInfo(context.getDevice(), CL_DEVICE_NAME, (ByteBuffer) null, size);
            var name = stack.malloc((int) size.get(0));
            clGetDeviceInfo(context.getDevice(), CL_DEVICE_NAME, name, null);
            return memUTF8(name, Math.max(0, (int) size.get(0) - 1));
        } finally {
            context.release();
        }
    }
}
