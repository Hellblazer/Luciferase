package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.gpu.ESVOKernels;
import com.hellblazer.luciferase.gpu.test.support.TestSupportMatrix;
import com.hellblazer.luciferase.gpu.test.opencl.ESVODataStructures;
import com.hellblazer.luciferase.gpu.test.opencl.ESVODataStructures.*;
import org.junit.jupiter.api.*;
import org.lwjgl.opencl.*;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Performance benchmarks comparing CPU vs GPU implementations of ESVO algorithms.
 * 
 * Tests various workload sizes to identify the crossover point where GPU becomes beneficial.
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
    
    private boolean initializeGPU() {
        try {
            // Check if OpenCL is available
            if (supportMatrix.getBackendSupport(TestSupportMatrix.Backend.OPENCL)
                == TestSupportMatrix.SupportLevel.NOT_AVAILABLE) {
                return false;
            }
            
            // Initialize OpenCL context
            try (var stack = MemoryStack.stackPush()) {
                IntBuffer errcode = stack.mallocInt(1);
                
                // Get platform and device
                var platforms = stack.mallocPointer(1);
                CL10.clGetPlatformIDs(platforms, (IntBuffer)null);
                long platform = platforms.get(0);
                
                var devices = stack.mallocPointer(1);
                CL10.clGetDeviceIDs(platform, CL10.CL_DEVICE_TYPE_GPU, devices, (IntBuffer)null);
                long device = devices.get(0);
                
                // Create context and queue
                var contextProps = stack.mallocPointer(3);
                contextProps.put(CL10.CL_CONTEXT_PLATFORM).put(platform).put(0);
                contextProps.flip();
                
                clContext = CL10.clCreateContext(
                    contextProps, device, null, 0, errcode
                );
                checkError(errcode.get(0), "clCreateContext");
                
                clQueue = CL10.clCreateCommandQueue(
                    clContext, device, 0, errcode
                );
                checkError(errcode.get(0), "clCreateCommandQueue");
                
                // Compile kernel
                String kernelSource = ESVOKernels.getOpenCLKernel();
                clProgram = ESVODataStructures.BufferUtils.compileProgram(clContext, kernelSource);
                
                clKernel = CL10.clCreateKernel(clProgram, "traverseOctree", errcode);
                checkError(errcode.get(0), "clCreateKernel");
                
                return true;
            }
        } catch (Exception e) {
            log.warn("GPU initialization failed: {}", e.getMessage());
            return false;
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
            
            for (int rayCount : RAY_COUNTS) {
                Ray[] rays = generateRays(rayCount);
                
                // CPU benchmark
                long cpuTime = benchmarkCPU(rays, octree);
                
                // GPU benchmark (if available)
                long gpuTime = gpuAvailable ? benchmarkGPU(rays, octree) : -1;
                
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
    
    private long benchmarkGPU(Ray[] rays, OctreeNode[] octree) {
        try (var stack = MemoryStack.stackPush()) {
            IntBuffer errcode = stack.mallocInt(1);
            
            // Allocate buffers
            long rayBuffer = ESVODataStructures.BufferUtils.createRayBuffer(
                clContext, rays, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR
            );
            
            long octreeBuffer = ESVODataStructures.BufferUtils.createNodeBuffer(
                clContext, octree, CL10.CL_MEM_READ_ONLY | CL10.CL_MEM_COPY_HOST_PTR
            );
            
            long resultBuffer = CL10.clCreateBuffer(
                clContext,
                CL10.CL_MEM_WRITE_ONLY,
                rays.length * 16L, // float4 per ray
                errcode
            );
            checkError(errcode.get(0), "clCreateBuffer results");
            
            // the normal and status of each ray (float4), and a far-pointer table that holds nothing (the kernel takes its size)
            long normalBuffer = CL10.clCreateBuffer(clContext, CL10.CL_MEM_WRITE_ONLY, rays.length * 16L, errcode);
            checkError(errcode.get(0), "clCreateBuffer normals");
            long farBuffer = CL10.clCreateBuffer(clContext, CL10.CL_MEM_READ_ONLY, 4L, errcode);
            checkError(errcode.get(0), "clCreateBuffer far pointers");
            
            // Set kernel arguments
            CL10.clSetKernelArg(clKernel, 0, rayBuffer);
            CL10.clSetKernelArg(clKernel, 1, octreeBuffer);
            // traverseOctree(rays, octree, farPointers, hitResults, maxDepth, sceneMin, sceneMax, normals, nodeCount, farCount)
            CL10.clSetKernelArg(clKernel, 2, farBuffer);
            CL10.clSetKernelArg(clKernel, 3, resultBuffer);
            CL10.clSetKernelArg(clKernel, 4, stack.ints(10)); // max depth
            CL10.clSetKernelArg(clKernel, 5, stack.floats(0, 0, 0, 0)); // scene min (a float3 is 16 bytes)
            CL10.clSetKernelArg(clKernel, 6, stack.floats(1, 1, 1, 0)); // scene max
            CL10.clSetKernelArg(clKernel, 7, normalBuffer);
            CL10.clSetKernelArg(clKernel, 8, stack.ints(Math.max(1, octree.length)));
            CL10.clSetKernelArg(clKernel, 9, stack.ints(0));
            
            // Warmup
            for (int i = 0; i < WARMUP_ITERATIONS; i++) {
                CL10.clEnqueueNDRangeKernel(
                    clQueue, clKernel, 1, null,
                    stack.pointers(rays.length), null,
                    null, null
                );
                CL10.clFinish(clQueue);
            }
            
            // Benchmark
            long totalTime = 0;
            for (int i = 0; i < BENCHMARK_ITERATIONS; i++) {
                long start = System.nanoTime();
                
                CL10.clEnqueueNDRangeKernel(
                    clQueue, clKernel, 1, null,
                    stack.pointers(rays.length), null,
                    null, null
                );
                CL10.clFinish(clQueue);
                
                long end = System.nanoTime();
                totalTime += (end - start);
            }
            
            // Cleanup
            CL10.clReleaseMemObject(rayBuffer);
            CL10.clReleaseMemObject(octreeBuffer);
            CL10.clReleaseMemObject(resultBuffer);
            CL10.clReleaseMemObject(normalBuffer);
            CL10.clReleaseMemObject(farBuffer);
            
            return totalTime / BENCHMARK_ITERATIONS;
            
        } catch (Exception e) {
            log.error("GPU benchmark failed: {}", e.getMessage());
            return -1;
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
