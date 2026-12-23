package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.gpu.ESVOKernels;
import com.hellblazer.luciferase.gpu.test.support.TestSupportMatrix;
import com.hellblazer.luciferase.gpu.test.opencl.ESVODataStructures;
import com.hellblazer.luciferase.gpu.test.opencl.ESVODataStructures.*;
import org.junit.jupiter.api.*;
import org.lwjgl.opencl.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Performance benchmarks comparing CPU vs GPU implementations of ESVO algorithms.
 * 
 * Tests various workload sizes to identify the crossover point where GPU becomes beneficial.
 *
 * <p>With no OpenCL GPU only the CPU half runs, unless {@code RUN_GPU_TESTS=true} promises one (the weekly GPU job does):
 * then the class fails. With a device, a kernel that does not compile, a call that fails or a tree the kernel cannot
 * read fails the class: it used to log "GPU Available: false" and pass (Luciferase-8znoq.71). The CPU half
 * is a simplified stand-in that follows one branch, so the speedup is not a like-for-like comparison.
 */
@Tag("performance")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ESVOPerformanceBenchmark {
    private static final Logger log = LoggerFactory.getLogger(ESVOPerformanceBenchmark.class);
    
    // Benchmark parameters
    private static final int[] RAY_COUNTS = {100, 1_000, 10_000, 100_000, 1_000_000};
    private static final int[] OCTREE_DEPTHS = {4, 6, 8, 10};
    private static final int WARMUP_ITERATIONS = 5;
    private static final int BENCHMARK_ITERATIONS = 20;
    
    private TestSupportMatrix supportMatrix;
    private long clContext;
    private long clQueue;
    private long clProgram;
    private long clKernel;
    private boolean gpuAvailable;
    
    @BeforeAll
    void setup() {
        supportMatrix = new TestSupportMatrix();
        gpuAvailable = initializeGPU();
        requireDeviceIfPromised(gpuAvailable, System.getenv("RUN_GPU_TESTS"));
        
        if (!gpuAvailable) {
            log.warn("GPU not available, will only run CPU benchmarks");
        }
    }
    
    @AfterAll
    void cleanup() {
        if (gpuAvailable && clKernel != 0) {
            CL10.clReleaseKernel(clKernel);
            CL10.clReleaseProgram(clProgram);
            CL10.clReleaseCommandQueue(clQueue);
            CL10.clReleaseContext(clContext);
        }
    }
    
    /** @return false when there is no OpenCL GPU; anything that fails once there is one is thrown. */
    private boolean initializeGPU() {
        if (supportMatrix.getBackendSupport(TestSupportMatrix.Backend.OPENCL)
            == TestSupportMatrix.SupportLevel.NOT_AVAILABLE) {
            return false;
        }
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.mallocInt(1);
            var platforms = stack.mallocPointer(1);
            if (CL10.clGetPlatformIDs(platforms, count) != CL10.CL_SUCCESS || count.get(0) == 0) {
                return false;
            }
            long platform = platforms.get(0);
            var devices = stack.mallocPointer(1);
            if (CL10.clGetDeviceIDs(platform, CL10.CL_DEVICE_TYPE_GPU, devices, count) != CL10.CL_SUCCESS
            || count.get(0) == 0) {
                return false;
            }
            long device = devices.get(0);

            var errcode = stack.mallocInt(1);
            var contextProps = stack.mallocPointer(3);
            contextProps.put(CL10.CL_CONTEXT_PLATFORM).put(platform).put(0);
            contextProps.flip();
            clContext = CL10.clCreateContext(contextProps, device, null, 0, errcode);
            checkError(errcode.get(0), "clCreateContext");
            clQueue = CL10.clCreateCommandQueue(clContext, device, 0, errcode);
            checkError(errcode.get(0), "clCreateCommandQueue");

            // LWJGL takes the byte length of the UTF-8 source. ESVODataStructures.BufferUtils.compileProgram passes the
            // character count, which cuts the end off a source that has a character outside ASCII
            clProgram = CL10.clCreateProgramWithSource(clContext, ESVOKernels.getOpenCLKernel(), errcode);
            checkError(errcode.get(0), "clCreateProgramWithSource");
            int built = CL10.clBuildProgram(clProgram, device, "", null, 0);
            if (built != CL10.CL_SUCCESS) {
                var size = stack.mallocPointer(1);
                CL10.clGetProgramBuildInfo(clProgram, device, CL10.CL_PROGRAM_BUILD_LOG, (ByteBuffer) null, size);
                var buildLog = MemoryUtil.memAlloc((int) size.get(0));
                try {
                    CL10.clGetProgramBuildInfo(clProgram, device, CL10.CL_PROGRAM_BUILD_LOG, buildLog, null);
                    fail("the ESVO kernel does not compile (" + built + "): " + MemoryUtil.memUTF8(buildLog));
                } finally {
                    MemoryUtil.memFree(buildLog);
                }
            }
            clKernel = CL10.clCreateKernel(clProgram, "traverseOctree", errcode);
            checkError(errcode.get(0), "clCreateKernel");
            return true;
        }
    }
    
    private void checkError(int error, String operation) {
        if (error != CL10.CL_SUCCESS) {
            throw new RuntimeException(operation + " failed with error: " + error);
        }
    }
    
    @Test
    @DisplayName("Benchmark ray traversal performance")
    void benchmarkRayTraversal() {
        log.info("Starting ESVO performance benchmarks");
        log.info("Ray counts: {}", RAY_COUNTS);
        log.info("Octree depths: {}", OCTREE_DEPTHS);
        
        List<BenchmarkResult> results = new ArrayList<>();
        
        for (int depth : OCTREE_DEPTHS) {
            OctreeNode[] octree = generateOctree(depth);
            log.info("Generated octree with depth {} ({} nodes)", depth, octree.length);
            var kernelTree = KernelTree.of(octree);
            checkReadable(kernelTree);
            
            for (int rayCount : RAY_COUNTS) {
                Ray[] rays = generateRays(rayCount);
                
                // CPU benchmark
                long cpuTime = benchmarkCPU(rays, octree);
                
                // GPU benchmark (if available)
                long gpuTime = gpuAvailable ? benchmarkGPU(rays, kernelTree) : -1;
                
                var result = new BenchmarkResult(
                    rayCount, depth, octree.length, cpuTime, gpuTime
                );
                results.add(result);
                
                log.info("Rays: {}, Depth: {}, CPU: {}ms, GPU: {}ms, Speedup: {}x",
                    rayCount, depth, 
                    TimeUnit.NANOSECONDS.toMillis(cpuTime),
                    gpuTime > 0 ? TimeUnit.NANOSECONDS.toMillis(gpuTime) : "N/A",
                    result.getSpeedup()
                );
            }
        }
        
        // Print summary
        printBenchmarkSummary(results);
    }
    
    private long benchmarkCPU(Ray[] rays, OctreeNode[] octree) {
        // Warmup
        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            traverseCPU(rays, octree);
        }
        
        // Benchmark
        long totalTime = 0;
        for (int i = 0; i < BENCHMARK_ITERATIONS; i++) {
            long start = System.nanoTime();
            var results = traverseCPU(rays, octree);
            long end = System.nanoTime();
            totalTime += (end - start);
            
            // Verify some results to prevent optimization
            assertTrue(results.length == rays.length);
        }
        
        return totalTime / BENCHMARK_ITERATIONS;
    }
    
    /** The tree in the node layout the kernel reads ({@link ESVONodeUnified}), with its far-pointer table. */
    private record KernelTree(ESVONodeUnified[] nodes, int[] farPointers) {
        static KernelTree of(OctreeNode[] octree) {
            var nodes = new ESVONodeUnified[octree.length];
            var far = new ArrayList<Integer>();
            for (int i = 0; i < octree.length; i++) {
                var node = new ESVONodeUnified();
                node.setValid(true);
                if ((octree[i].childDescriptor & 0x80000000) != 0) {
                    node.setLeafMask(octree[i].attributes != 0 ? 0xFF : 0);
                } else {
                    node.setChildMask(0xFF);
                    int offset = octree[i].childDescriptor - i;
                    if (offset < 1 << 14) {
                        node.setChildPtr(offset);
                    } else {
                        node.setFar(true);
                        node.setChildPtr(far.size());
                        far.add(offset);
                    }
                }
                nodes[i] = node;
            }
            return new KernelTree(nodes, far.stream().mapToInt(Integer::intValue).toArray());
        }
    }

    /** Every child of every node is a node of the tree, by the CPU reader's rule, far pointers included. */
    private static void checkReadable(KernelTree tree) {
        var reader = new ESVOTraversal.Tree(tree.nodes(), tree.farPointers());
        for (int i = 0; i < tree.nodes().length; i++) {
            for (int slot = 0; slot < 8; slot++) {
                if (tree.nodes()[i].hasChild(slot)) {
                    assertTrue(reader.childOf(i, slot) >= 0,
                               "node " + i + " of " + tree.nodes().length + ": slot " + slot + " is outside the tree");
                }
            }
        }
    }

    /** The weekly GPU job sets RUN_GPU_TESTS=true, which promises a device: without one the class must not pass. */
    static void requireDeviceIfPromised(boolean found, String runGpuTests) {
        if (!found && "true".equals(runGpuTests)) {
            fail("RUN_GPU_TESTS=true and no OpenCL GPU: the GPU half of the benchmark cannot run");
        }
    }

    @Test
    @DisplayName("A missing device fails the class when RUN_GPU_TESTS promises one")
    void aMissingDeviceFailsWhenOneIsPromised() {
        assertThrows(AssertionError.class, () -> requireDeviceIfPromised(false, "true"));
        assertDoesNotThrow(() -> requireDeviceIfPromised(false, null));
        assertDoesNotThrow(() -> requireDeviceIfPromised(false, "false"));
        assertDoesNotThrow(() -> requireDeviceIfPromised(true, "true"));
    }

    private long createBuffer(ByteBuffer data) {
        var errcode = new int[1];
        long buffer = CL10.clCreateBuffer(clContext, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR, data, errcode);
        checkError(errcode[0], "clCreateBuffer");
        return buffer;
    }

    private long createBuffer(long bytes) {
        try (var stack = MemoryStack.stackPush()) {
            var errcode = stack.mallocInt(1);
            long buffer = CL10.clCreateBuffer(clContext, CL10.CL_MEM_WRITE_ONLY, bytes, errcode);
            checkError(errcode.get(0), "clCreateBuffer");
            return buffer;
        }
    }

    private long benchmarkGPU(Ray[] rays, KernelTree tree) {
        var nodeData = MemoryUtil.memAlloc(tree.nodes().length * ESVONodeUnified.SIZE_BYTES);
        var farData = MemoryUtil.memCalloc(Math.max(1, tree.farPointers().length) * Integer.BYTES);
        try (var stack = MemoryStack.stackPush()) {
            for (var node : tree.nodes()) {
                node.writeTo(nodeData);
            }
            nodeData.flip();
            farData.asIntBuffer().put(tree.farPointers());

            long rayBuffer = ESVODataStructures.BufferUtils.createRayBuffer(
                clContext, rays, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR
            );
            long octreeBuffer = createBuffer(nodeData);
            long farBuffer = createBuffer(farData);
            long resultBuffer = createBuffer(rays.length * 16L); // float4 per ray
            long normalBuffer = createBuffer(rays.length * 16L); // float4 per ray, the status in w
            
            // traverseOctree(rays, octree, farPointers, hitResults, maxDepth, sceneMin, sceneMax, normals, nodeCount, farCount)
            checkError(CL10.clSetKernelArg(clKernel, 0, stack.pointers(rayBuffer)), "rays");
            checkError(CL10.clSetKernelArg(clKernel, 1, stack.pointers(octreeBuffer)), "octree");
            checkError(CL10.clSetKernelArg(clKernel, 2, stack.pointers(farBuffer)), "farPointers");
            checkError(CL10.clSetKernelArg(clKernel, 3, stack.pointers(resultBuffer)), "hitResults");
            checkError(CL10.clSetKernelArg(clKernel, 4, stack.ints(10)), "maxDepth");
            checkError(CL10.clSetKernelArg(clKernel, 5, stack.floats(0, 0, 0, 0)), "sceneMin"); // a float3 is 16 bytes
            checkError(CL10.clSetKernelArg(clKernel, 6, stack.floats(1, 1, 1, 0)), "sceneMax");
            checkError(CL10.clSetKernelArg(clKernel, 7, stack.pointers(normalBuffer)), "normals");
            checkError(CL10.clSetKernelArg(clKernel, 8, stack.ints(tree.nodes().length)), "nodeCount");
            checkError(CL10.clSetKernelArg(clKernel, 9, stack.ints(tree.farPointers().length)), "farCount");

            var global = stack.pointers(rays.length);
            // Warmup
            for (int i = 0; i < WARMUP_ITERATIONS; i++) {
                checkError(CL10.clEnqueueNDRangeKernel(clQueue, clKernel, 1, null, global, null, null, null), "enqueue");
                checkError(CL10.clFinish(clQueue), "clFinish");
            }
            
            // Benchmark
            long totalTime = 0;
            for (int i = 0; i < BENCHMARK_ITERATIONS; i++) {
                long start = System.nanoTime();
                checkError(CL10.clEnqueueNDRangeKernel(clQueue, clKernel, 1, null, global, null, null, null), "enqueue");
                checkError(CL10.clFinish(clQueue), "clFinish");
                totalTime += System.nanoTime() - start;
            }

            // Every ray ended as a hit or a miss: a tree the kernel cannot read shows as RAY_INVALID or RAY_OVERFLOW
            var normals = MemoryUtil.memAllocFloat(rays.length * 4);
            try {
                checkError(CL10.clEnqueueReadBuffer(clQueue, normalBuffer, true, 0, normals, null, null), "read");
                int hits = 0;
                for (int i = 0; i < rays.length; i++) {
                    float status = normals.get(i * 4 + 3);
                    assertTrue(status == 0.0f || status == 1.0f, "ray " + i + " of " + rays.length + ": status " + status);
                    hits += status == 1.0f ? 1 : 0;
                }
                assertTrue(hits > 0, "none of " + rays.length + " rays hit the tree");
            } finally {
                MemoryUtil.memFree(normals);
            }
            
            // Cleanup
            CL10.clReleaseMemObject(rayBuffer);
            CL10.clReleaseMemObject(octreeBuffer);
            CL10.clReleaseMemObject(farBuffer);
            CL10.clReleaseMemObject(resultBuffer);
            CL10.clReleaseMemObject(normalBuffer);
            
            return totalTime / BENCHMARK_ITERATIONS;
        } finally {
            MemoryUtil.memFree(nodeData);
            MemoryUtil.memFree(farData);
        }
    }
    
    private IntersectionResult[] traverseCPU(Ray[] rays, OctreeNode[] octree) {
        var results = new IntersectionResult[rays.length];
        
        for (int i = 0; i < rays.length; i++) {
            results[i] = traverseSingleRayCPU(rays[i], octree);
        }
        
        return results;
    }
    
    private IntersectionResult traverseSingleRayCPU(Ray ray, OctreeNode[] octree) {
        // Simplified CPU ray traversal implementation
        var result = new IntersectionResult();
        result.hit = 0;
        result.t = Float.MAX_VALUE;
        
        // Basic AABB intersection test with root
        if (!intersectAABB(ray, 0, 0, 0, 1, 1, 1)) {
            return result;
        }
        
        // Traverse octree (simplified)
        int currentNode = 0;
        int maxDepth = 10;
        
        for (int depth = 0; depth < maxDepth; depth++) {
            if (currentNode >= octree.length) break;
            
            var node = octree[currentNode];
            boolean isLeaf = (node.childDescriptor & 0x80000000) != 0;
            
            if (isLeaf) {
                if (node.attributes != 0) {
                    // Found hit
                    result.hit = 1;
                    result.t = ray.tMin;
                    result.normalX = 0;
                    result.normalY = 1;
                    result.normalZ = 0;
                    result.voxelValue = node.attributes;
                    result.nodeIndex = currentNode;
                    result.iterations = depth;
                    return result;
                }
                break;
            }
            
            // Find next child to traverse (simplified)
            currentNode = node.childDescriptor & 0x7FFFFFFF;
        }
        
        return result;
    }
    
    private boolean intersectAABB(Ray ray, float minX, float minY, float minZ,
                                  float maxX, float maxY, float maxZ) {
        float tmin = (minX - ray.originX) / ray.directionX;
        float tmax = (maxX - ray.originX) / ray.directionX;
        
        if (tmin > tmax) {
            float temp = tmin;
            tmin = tmax;
            tmax = temp;
        }
        
        float tymin = (minY - ray.originY) / ray.directionY;
        float tymax = (maxY - ray.originY) / ray.directionY;
        
        if (tymin > tymax) {
            float temp = tymin;
            tymin = tymax;
            tymax = temp;
        }
        
        if ((tmin > tymax) || (tymin > tmax)) return false;
        
        if (tymin > tmin) tmin = tymin;
        if (tymax < tmax) tmax = tymax;
        
        float tzmin = (minZ - ray.originZ) / ray.directionZ;
        float tzmax = (maxZ - ray.originZ) / ray.directionZ;
        
        if (tzmin > tzmax) {
            float temp = tzmin;
            tzmin = tzmax;
            tzmax = temp;
        }
        
        return !((tmin > tzmax) || (tzmin > tmax));
    }
    
    private Ray[] generateRays(int count) {
        var rays = new Ray[count];
        var random = new Random(42); // Fixed seed for reproducibility
        
        for (int i = 0; i < count; i++) {
            rays[i] = new Ray();
            rays[i].originX = random.nextFloat() * 2 - 1;
            rays[i].originY = random.nextFloat() * 2 - 1;
            rays[i].originZ = random.nextFloat() * 2 - 1;
            
            rays[i].directionX = random.nextFloat() * 2 - 1;
            rays[i].directionY = random.nextFloat() * 2 - 1;
            rays[i].directionZ = random.nextFloat() * 2 - 1;
            
            // Normalize direction
            float len = (float)Math.sqrt(
                rays[i].directionX * rays[i].directionX +
                rays[i].directionY * rays[i].directionY +
                rays[i].directionZ * rays[i].directionZ
            );
            rays[i].directionX /= len;
            rays[i].directionY /= len;
            rays[i].directionZ /= len;
            
            rays[i].tMin = 0;
            rays[i].tMax = Float.MAX_VALUE;
        }
        
        return rays;
    }
    
    private OctreeNode[] generateOctree(int maxDepth) {
        // Generate a densely-packed octree with no null entries
        // Use a list to build nodes, then convert to array
        var nodeList = new ArrayList<OctreeNode>();
        var random = new Random(42);

        // Root node - will update child pointer later
        var root = new OctreeNode();
        root.minValue = 0;
        root.maxValue = 1;
        nodeList.add(root);

        // Queue of (nodeIndex, depth) pairs to process
        var queue = new ArrayList<int[]>();
        queue.add(new int[]{0, 0});

        int maxNodes = 100_000; // Cap for memory

        while (!queue.isEmpty() && nodeList.size() < maxNodes) {
            var entry = queue.remove(0);
            int nodeIndex = entry[0];
            int depth = entry[1];

            var node = nodeList.get(nodeIndex);

            // Decide if this should be a leaf
            boolean makeLeaf = depth >= maxDepth ||
                               random.nextFloat() > 0.8 ||
                               nodeList.size() + 8 > maxNodes;

            if (makeLeaf) {
                // Mark as leaf with random attributes
                node.childDescriptor = 0x80000000;
                node.attributes = random.nextFloat() > 0.3 ? random.nextInt(255) + 1 : 0;
            } else {
                // Create 8 children
                int firstChildIndex = nodeList.size();
                node.childDescriptor = firstChildIndex;

                for (int j = 0; j < 8; j++) {
                    var child = new OctreeNode();
                    child.minValue = 0;
                    child.maxValue = 1;
                    nodeList.add(child);

                    // Add to queue for further processing
                    queue.add(new int[]{firstChildIndex + j, depth + 1});
                }
            }
        }

        // Mark any remaining queued nodes as leaves
        for (var entry : queue) {
            var node = nodeList.get(entry[0]);
            if ((node.childDescriptor & 0x80000000) == 0 && node.childDescriptor == 0) {
                node.childDescriptor = 0x80000000;
                node.attributes = random.nextFloat() > 0.3 ? random.nextInt(255) + 1 : 0;
            }
        }

        return nodeList.toArray(new OctreeNode[0]);
    }
    
    private void printBenchmarkSummary(List<BenchmarkResult> results) {
        log.info("\n========== PERFORMANCE BENCHMARK SUMMARY ==========");
        log.info("Platform: {}", supportMatrix.getCurrentPlatform());
        log.info("GPU Available: {}", gpuAvailable);
        
        if (gpuAvailable) {
            // Find crossover point where GPU becomes beneficial
            int crossoverRays = -1;
            for (var result : results) {
                if (result.gpuTime > 0 && result.getSpeedup() > 1.0) {
                    crossoverRays = result.rayCount;
                    break;
                }
            }
            
            if (crossoverRays > 0) {
                log.info("GPU becomes beneficial at {} rays", crossoverRays);
            } else {
                log.info("GPU did not show performance benefit in tested range");
            }
            
            // Show best speedup
            double bestSpeedup = results.stream()
                .mapToDouble(BenchmarkResult::getSpeedup)
                .filter(s -> s > 0)
                .max()
                .orElse(0);
            
            log.info("Best GPU speedup: {}x", String.format("%.2f", bestSpeedup));
        }
        
        log.info("====================================================\n");
    }
    
    private static class BenchmarkResult {
        final int rayCount;
        final int octreeDepth;
        final int nodeCount;
        final long cpuTime;
        final long gpuTime;
        
        BenchmarkResult(int rayCount, int octreeDepth, int nodeCount, 
                       long cpuTime, long gpuTime) {
            this.rayCount = rayCount;
            this.octreeDepth = octreeDepth;
            this.nodeCount = nodeCount;
            this.cpuTime = cpuTime;
            this.gpuTime = gpuTime;
        }
        
        double getSpeedup() {
            if (gpuTime <= 0) return 0;
            return (double)cpuTime / gpuTime;
        }
    }
    
}
