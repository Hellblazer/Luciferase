// ESVO Ray Traversal Kernel - OpenCL Implementation
//
// Stream A Phase 5 Optimization:
// - MAX_TRAVERSAL_DEPTH: Stack depth [8, 32], default 16
// - Configurable via: -D MAX_TRAVERSAL_DEPTH=16
// - Controls occupancy: 4 bytes × depth × threads
// - Override with: -D MAX_TRAVERSAL_DEPTH=24

// Can be overridden at compile time: -D MAX_TRAVERSAL_DEPTH=16
#ifndef MAX_TRAVERSAL_DEPTH
#define MAX_TRAVERSAL_DEPTH 16    // Default: Stream A optimized for occupancy
#endif

// Ray data is read from a raw float buffer, NOT a struct pointer.
// The host (AbstractOpenCLRenderer) packs rays tightly at 8 floats / 32 bytes
// (RAY_SIZE_FLOATS = 8); an OpenCL struct with float3 members would have
// 16-byte member alignment (48-byte stride) and read garbage for gid >= 1.
// Same pattern as esvt_ray_traversal.cl. Fix: Luciferase-gva5z (Luciferase-0bn1q).
//
// Layout per ray (8 floats = 32 bytes):
//   [0] origin.x, [1] origin.y, [2] origin.z
//   [3] direction.x, [4] direction.y, [5] direction.z
//   [6] tmin, [7] tmax
#define RAY_STRIDE 8

typedef struct {
    float3 origin;
    float3 direction;
    float tMin;
    float tMax;
} Ray;

// Helper to extract ray data from the raw float buffer
inline Ray loadRayFromBuffer(__global const float* rays, int rayIdx) {
    int base = rayIdx * RAY_STRIDE;
    Ray ray;
    ray.origin    = (float3)(rays[base + 0], rays[base + 1], rays[base + 2]);
    ray.direction = (float3)(rays[base + 3], rays[base + 4], rays[base + 5]);
    ray.tMin = rays[base + 6];
    ray.tMax = rays[base + 7];
    return ray;
}

// UNIFIED ESVO Node Structure - Matches CUDA Reference Implementation
// This structure MUST be identical to ESVONodeUnified.java
typedef struct {
    uint childDescriptor;  // [valid(1)|childptr(14)|far(1)|childmask(8)|leafmask(8)]
    uint contourData;      // [contour_ptr(24)|contour_mask(8)]
} OctreeNode;

// Bit mask definitions - MUST match ESVONodeUnified.java
#define LEAF_MASK_BITS     0xFF        // Bits 0-7: leafmask
#define CHILD_MASK_BITS    0xFF00      // Bits 8-15: childmask  
#define CHILD_MASK_SHIFT   8
#define FAR_FLAG_BIT       0x10000     // Bit 16: far flag
#define CHILD_PTR_MASK     0x7FFE0000  // Bits 17-30: childptr (14 bits)
#define CHILD_PTR_SHIFT    17
#define VALID_FLAG_BIT     0x80000000  // Bit 31: valid flag
#define CONTOUR_MASK_BITS  0xFF        // Bits 0-7 of contourData
#define CONTOUR_PTR_MASK   0xFFFFFF00  // Bits 8-31 of contourData
#define CONTOUR_PTR_SHIFT  8

typedef struct {
    float3 min;
    float3 max;
} AABB;

typedef struct {
    uint nodeIdx;
    float tEntry;
    float tExit;
    uint scale;
    float3 pos;
} StackEntry;

// Ray-AABB intersection
bool intersectAABB(Ray ray, AABB box, float* tEntry, float* tExit) {
    float3 invDir = 1.0f / ray.direction;
    float3 t0 = (box.min - ray.origin) * invDir;
    float3 t1 = (box.max - ray.origin) * invDir;
    
    float3 tMin = min(t0, t1);
    float3 tMax = max(t0, t1);
    
    *tEntry = max(max(tMin.x, tMin.y), max(tMin.z, ray.tMin));
    *tExit = min(min(tMax.x, tMax.y), min(tMax.z, ray.tMax));
    
    return *tEntry <= *tExit && *tExit >= 0.0f;
}

// Get child index from position within parent
uint getChildIndex(float3 pos, float3 center) {
    uint idx = 0;
    if (pos.x >= center.x) idx |= 1;
    if (pos.y >= center.y) idx |= 2;
    if (pos.z >= center.z) idx |= 4;
    return idx;
}

// Main ray traversal kernel
__kernel void traverseOctree(
    __global const float* rays,   // tightly packed, RAY_STRIDE floats per ray
    __global const OctreeNode* octree,
    __global const int* farPointers,  // far-pointer indirection table (may be empty)
    __global float4* hitResults,  // xyz = hit point, w = distance
    const uint maxDepth,
    const float3 sceneMin,
    const float3 sceneMax)
{
    int gid = get_global_id(0);
    Ray ray = loadRayFromBuffer(rays, gid);

    // Initialize result (distance < 0 means no hit)
    hitResults[gid] = (float4)(0.0f, 0.0f, 0.0f, -1.0f);
    
    // Check scene bounds
    float tEntry, tExit;
    AABB sceneBounds = { sceneMin, sceneMax };
    if (!intersectAABB(ray, sceneBounds, &tEntry, &tExit)) {
        return;
    }

    // Stack for traversal - size configurable via MAX_TRAVERSAL_DEPTH
    // Reduced from hardcoded 32 for occupancy optimization (Stream A Phase 5)
    // PRIVATE (per work-item), NOT __local: a __local array here is shared by the
    // whole workgroup (LOCAL_WORK_SIZE=64) with no per-thread offset — a data race
    // that corrupts every traversal. Same as esvt_ray_traversal.cl's private stack.
    // Fix: Luciferase-gva5z (Luciferase-0bn1q).
    StackEntry stack[MAX_TRAVERSAL_DEPTH];
    int stackPtr = 0;

    // Track stack overflow (graceful termination on overflow)
    bool stackOverflowed = false;
    
    // Initialize root
    stack[0].nodeIdx = 0;
    stack[0].tEntry = tEntry;
    stack[0].tExit = tExit;
    stack[0].scale = 0;
    stack[0].pos = sceneMin;
    stackPtr = 1;
    
    float closestHit = ray.tMax;
    uint hitVoxel = 0;
    float3 hitPoint = (float3)(0.0f);
    
    // Traverse octree
    while (stackPtr > 0) {
        StackEntry current = stack[--stackPtr];
        
        // Skip if beyond closest hit
        if (current.tEntry > closestHit) {
            continue;
        }
        
        OctreeNode node = octree[current.nodeIdx];
        
        // Extract child mask from packed descriptor
        uint childMask = (node.childDescriptor >> 8) & 0xFF;
        
        // Leaf node - check for voxel
        if (childMask == 0 || current.scale >= maxDepth) {
            // A voxel is a node with the leaf mask 0xFF (the convention OctreeBuilder writes, and it writes
            // contour pointer 0 on every node) or a node with a contour pointer (hand-built trees).
            // Luciferase-r8jrw: with the contour pointer as the only test the kernel hit nothing on a builder tree.
            uint contourPtr = (node.contourData >> 8) & 0xFFFFFF;
            bool isVoxel = ((node.childDescriptor & LEAF_MASK_BITS) == LEAF_MASK_BITS) || contourPtr != 0;
            if (isVoxel && current.tEntry < closestHit) {
                closestHit = current.tEntry;
                hitVoxel = contourPtr != 0 ? contourPtr : 1u;  // Contour pointer as voxel data when there is one
                hitPoint = ray.origin + ray.direction * closestHit;
            }
            continue;
        }
        
        // Internal node - traverse children
        float nodeSize = (sceneMax.x - sceneMin.x) / (1 << (current.scale + 1));
        float3 center = current.pos + nodeSize;
        
        // Determine traversal order based on ray direction
        uint firstChild = getChildIndex(
            ray.origin + ray.direction * current.tEntry, 
            center);
        
        // Extract child pointer from packed descriptor.
        //
        // ENCODING CONVENTION (mirrors ESVONodeUnified.getChildIndex / OctreeBuilder):
        //   Near (far flag clear): childPtr is a RELATIVE offset from the current node index.
        //     Correct child index = current.nodeIdx + childPtr + popcount(sparse-offset)
        //   Far (far flag set):    childPtr is an index into farPointers[]; farPointers[childPtr]
        //     is likewise a RELATIVE offset from the current node index.
        //     Correct child index = current.nodeIdx + farPointers[childPtr] + popcount(sparse-offset)
        //
        // Both paths add current.nodeIdx to convert the stored relative offset to an absolute
        // array index — matching the CPU reference ESVONodeUnified.getChildIndex.
        // Fix: Luciferase-04ubq (Luciferase-0bn1q).
        uint rawChildPtr = (node.childDescriptor >> 17) & 0x3FFF;
        uint childPtr;
        if (node.childDescriptor & FAR_FLAG_BIT) {
            // Far case: dereference the far-pointer table to get the relative offset,
            // then add the current node index so the result is an absolute array index.
            // This matches CPU: currentNodeIdx + farPointers[childPtr] + getChildOffset(childIdx)
            childPtr = current.nodeIdx + (uint) farPointers[rawChildPtr];
        } else {
            // Near case: add current.nodeIdx to convert relative offset to absolute index.
            // This matches CPU: currentNodeIdx + rawChildPtr + getChildOffset(childIdx)
            childPtr = current.nodeIdx + rawChildPtr;
        }

        // Add children to stack in reverse order for correct traversal
        for (int i = 7; i >= 0; i--) {
            if (!(childMask & (1 << i))) {
                continue;
            }

            // Calculate child bounds
            float3 childMin = current.pos;
            float3 childMax = current.pos + nodeSize * 2.0f;

            if (i & 1) childMin.x += nodeSize;
            else childMax.x -= nodeSize;
            if (i & 2) childMin.y += nodeSize;
            else childMax.y -= nodeSize;
            if (i & 4) childMin.z += nodeSize;
            else childMax.z -= nodeSize;

            AABB childBox = { childMin, childMax };
            float childTEntry, childTExit;

            if (intersectAABB(ray, childBox, &childTEntry, &childTExit)) {
                if (childTEntry < closestHit) {
                    // Check for stack overflow - graceful termination if depth exceeded
                    if (stackPtr >= MAX_TRAVERSAL_DEPTH - 1) {
                        stackOverflowed = true;
                        // Continue ray traversal with best hit found so far
                        // This prevents crashes and allows graceful degradation
                        continue;
                    }
                    // Sparse indexing: base ptr + popcount(child_mask & ((1 << i) - 1))
                    uint childIdx = childPtr + popcount(childMask & ((1 << i) - 1));
                    stack[stackPtr].nodeIdx = childIdx;
                    stack[stackPtr].tEntry = childTEntry;
                    stack[stackPtr].tExit = childTExit;
                    stack[stackPtr].scale = current.scale + 1;
                    stack[stackPtr].pos = childMin;
                    stackPtr++;
                }
            }
        }
    }
    
    // Write results (if we hit something, closestHit < ray.tMax)
    if (hitVoxel != 0 && closestHit < ray.tMax) {
        hitResults[gid] = (float4)(hitPoint.x, hitPoint.y, hitPoint.z, closestHit);
    }
}

// Optimized beam traversal for coherent rays
__kernel void traverseBeam(
    __global const float* rays,   // tightly packed, RAY_STRIDE floats per ray
    __global const OctreeNode* octree,
    __global float4* hitResults,
    const uint raysPerBeam,
    const uint maxDepth,
    const float3 sceneMin,
    const float3 sceneMax)
{
    int beamId = get_global_id(0);
    int firstRay = beamId * raysPerBeam;

    // Compute beam frustum from ray bundle
    float3 frustumMin = (float3)(INFINITY);
    float3 frustumMax = (float3)(-INFINITY);

    for (uint i = 0; i < raysPerBeam; i++) {
        Ray ray = loadRayFromBuffer(rays, firstRay + (int) i);
        float3 nearPoint = ray.origin + ray.direction * ray.tMin;
        float3 farPoint = ray.origin + ray.direction * ray.tMax;
        
        frustumMin = min(frustumMin, min(nearPoint, farPoint));
        frustumMax = max(frustumMax, max(nearPoint, farPoint));
    }
    
    // Traverse using beam frustum for early rejection
    // ... beam-specific traversal logic ...
}