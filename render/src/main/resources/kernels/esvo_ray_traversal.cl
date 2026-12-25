// ESVO Ray Traversal Kernel - OpenCL Implementation
//
// Stream A Phase 5 Optimization:
// - MAX_TRAVERSAL_DEPTH: levels of the tree the stack holds [8, 32], default 24 (one frame per level)
// - Configurable via: -D MAX_TRAVERSAL_DEPTH=16
// - Controls occupancy: 4 bytes × depth × threads
// - Override with: -D MAX_TRAVERSAL_DEPTH=24

// Can be overridden at compile time: -D MAX_TRAVERSAL_DEPTH=24; a tree deeper than this is reported (RAY_OVERFLOW)
#ifndef MAX_TRAVERSAL_DEPTH
#define MAX_TRAVERSAL_DEPTH 24    // One frame per level, and the format has 23 levels (CAST_STACK_DEPTH) plus the root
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

// Ray-AABB intersection
bool intersectAABB(Ray ray, AABB box, float* tEntry, float* tExit) {
    // A component of the direction under 2^-23 is taken as 2^-23 with its sign (a zero as +2^-23), as the reader
    // ESVORay.prepareForTraversal does. With a zero the inverse is infinity, and a ray in a plane of the box (its origin
    // on a face plane of a child cell, as on the middle plane of the root cube) gets 0 * infinity = NaN there: min and max
    // drop the NaN, and the ray went into neither of the two cells that share the plane, so a ray along the plane of the
    // middle of the cube missed a block that fills both sides (Luciferase-r8jrw).
    const float EPS_DIR = 1.1920929e-7f;
    float3 dir = ray.direction;
    dir.x = fabs(dir.x) < EPS_DIR ? (dir.x < 0.0f ? -EPS_DIR : EPS_DIR) : dir.x;
    dir.y = fabs(dir.y) < EPS_DIR ? (dir.y < 0.0f ? -EPS_DIR : EPS_DIR) : dir.y;
    dir.z = fabs(dir.z) < EPS_DIR ? (dir.z < 0.0f ? -EPS_DIR : EPS_DIR) : dir.z;
    float3 invDir = 1.0f / dir;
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

// Status of a ray, written in the w component of the normal buffer
#define RAY_MISS       0.0f
#define RAY_HIT        1.0f
// The traversal stack was too small for the tree: the ray is reported as a miss and flagged. The host counts these.
#define RAY_OVERFLOW   2.0f
// The ray met a child index the tree does not have (not a node of octree[], or an entry farPointers[] lacks): the ray is
// reported as a miss and flagged, and nothing is read from beyond the buffers. The host counts these.
#define RAY_INVALID    3.0f

// One frame per level of the tree on the path from the root: the node, where its cell is, and the children of it
// that the ray has not been through yet. The stack is as deep as the tree is, not as wide as it branches.
typedef struct {
    uint childBase;    // index of the first child of the node (absolute)
    uint childMask;    // the children the node has
    uint pending;      // the children the ray has not tried yet
    uint scale;        // level of the node, the root being 0
    float3 pos;        // minimum corner of the cell of the node
} Frame;

// Is the node a voxel? A node with the leaf mask 0xFF is (the convention OctreeBuilder writes, and it writes contour
// pointer 0 on every node), and so is a node with a contour pointer (hand-built trees).
// Luciferase-r8jrw: with the contour pointer as the only test the kernel hit nothing on a builder tree.
inline bool isVoxel(OctreeNode node) {
    uint contourPtr = (node.contourData >> 8) & 0xFFFFFF;
    return ((node.childDescriptor & LEAF_MASK_BITS) == LEAF_MASK_BITS) || contourPtr != 0;
}

// Main ray traversal kernel
//
// Depth first, the children of a node in order of the distance at which the ray enters them: the first voxel the ray
// reaches is the nearest, so it stops the search of everything that enters behind it. The stack holds one frame per
// level (Luciferase-r8jrw: it held every pending child, up to 7 per level, so a tree 6 levels deep could overflow a
// stack of 16 and the children that did not fit were dropped without a word).
__kernel void traverseOctree(
    __global const float* rays,   // tightly packed, RAY_STRIDE floats per ray
    __global const OctreeNode* octree,
    __global const int* farPointers,  // far-pointer indirection table (may be empty)
    __global float4* hitResults,  // xyz = hit point, w = distance
    const uint maxDepth,
    const float3 sceneMin,
    const float3 sceneMax,
    __global float4* normals,     // xyz = normal of the nearest face of the voxel, w = RAY_MISS / RAY_HIT / RAY_OVERFLOW / RAY_INVALID
    const uint nodeCount,         // nodes in octree[]
    const uint farCount,          // entries in farPointers[]
    const uint rayCount)          // rays in rays[] and entries in hitResults[] and normals[]
{
    int gid = get_global_id(0);
    // The global size is rounded up to the work group size: a work item past the last ray has nothing to read or write
    if ((uint) gid >= rayCount) {
        return;
    }
    Ray ray = loadRayFromBuffer(rays, gid);

    // Initialize result (distance < 0 means no hit)
    hitResults[gid] = (float4)(0.0f, 0.0f, 0.0f, -1.0f);
    normals[gid] = (float4)(0.0f, 0.0f, 0.0f, RAY_MISS);

    // Check scene bounds
    float tEntry, tExit;
    AABB sceneBounds = { sceneMin, sceneMax };
    if (!intersectAABB(ray, sceneBounds, &tEntry, &tExit)) {
        return;
    }

    // PRIVATE (per work-item), NOT __local: a __local array here is shared by the whole workgroup
    // (LOCAL_WORK_SIZE=64) with no per-thread offset, a data race that corrupts every traversal.
    // Fix: Luciferase-gva5z (Luciferase-0bn1q).
    Frame stack[MAX_TRAVERSAL_DEPTH];
    int stackPtr = 0;
    bool overflowed = false;
    bool invalid = false;     // an index the tree does not have: nothing is read from beyond octree[] or farPointers[]

    float closestHit = ray.tMax;
    bool found = false;
    float3 hitPoint = (float3)(0.0f);
    float3 hitNormal = (float3)(0.0f);

    // The node being entered: the root first, then each child the ray goes into
    uint nodeIdx = 0;
    uint scale = 0;
    float3 cellMin = sceneMin;
    float3 cellSize3 = sceneMax - sceneMin;
    float cellTEntry = tEntry;
    bool entering = true;

    while (true) {
        if (entering) {
            entering = false;
            if (nodeIdx >= nodeCount) {
                invalid = true;
                break;
            }
            OctreeNode node = octree[nodeIdx];
            uint childMask = (node.childDescriptor >> 8) & 0xFF;

            if (childMask == 0 || scale >= maxDepth) {
                // A leaf: a hit when the node is a voxel. The root is the cube itself and is never a voxel: a voxel is a
                // child of a node, as the reader ESVOTraversal has it.
                if (scale > 0 && isVoxel(node) && cellTEntry < closestHit) {
                    closestHit = cellTEntry;
                    found = true;
                    hitPoint = ray.origin + ray.direction * cellTEntry;
                    // The normal of the face of the voxel the hit point is nearest to, by the rule of ESVOTraversal
                    float3 toHit = hitPoint - (cellMin + cellSize3 * 0.5f);
                    float3 a = fabs(toHit);
                    if (a.x > a.y && a.x > a.z) {
                        hitNormal = (float3)(toHit.x < 0.0f ? -1.0f : 1.0f, 0.0f, 0.0f);
                    } else if (a.y > a.z) {
                        hitNormal = (float3)(0.0f, toHit.y < 0.0f ? -1.0f : 1.0f, 0.0f);
                    } else {
                        hitNormal = (float3)(0.0f, 0.0f, toHit.z < 0.0f ? -1.0f : 1.0f);
                    }
                }
            } else {
                if (stackPtr >= MAX_TRAVERSAL_DEPTH) {
                    overflowed = true;
                    break;
                }
                // Child pointer: relative to the node, through the far-pointer table when the node has the far flag
                //   Near: childBase = nodeIdx + childPtr
                //   Far:  childBase = nodeIdx + farPointers[childPtr]
                // Fix: Luciferase-04ubq (Luciferase-0bn1q).
                uint rawChildPtr = (node.childDescriptor >> 17) & 0x3FFF;
                uint base;
                if (node.childDescriptor & FAR_FLAG_BIT) {
                    if (rawChildPtr >= farCount) {
                        invalid = true;
                        break;
                    }
                    base = nodeIdx + (uint) farPointers[rawChildPtr];
                } else {
                    base = nodeIdx + rawChildPtr;
                }
                stack[stackPtr].childBase = base;
                stack[stackPtr].childMask = childMask;
                stack[stackPtr].pending = childMask;
                stack[stackPtr].scale = scale;
                stack[stackPtr].pos = cellMin;
                stackPtr++;
            }
        }

        if (stackPtr == 0) {
            break;
        }

        // The pending child of the top frame the ray enters first
        int top = stackPtr - 1;
        float3 half3 = (sceneMax - sceneMin) / (float) (2u << stack[top].scale);   // size of a child cell
        int best = -1;
        float bestEntry = INFINITY;
        float bestExit = 0.0f;
        for (int i = 0; i < 8; i++) {
            if (!(stack[top].pending & (1u << i))) {
                continue;
            }
            float3 childMin = stack[top].pos + (float3)((i & 1) ? half3.x : 0.0f, (i & 2) ? half3.y : 0.0f, (i & 4) ? half3.z : 0.0f);
            AABB childBox = { childMin, childMin + half3 };
            float childEntry, childExit;
            if (intersectAABB(ray, childBox, &childEntry, &childExit) && childEntry < closestHit) {
                if (childEntry < bestEntry) {
                    best = i;
                    bestEntry = childEntry;
                    bestExit = childExit;
                }
            } else {
                stack[top].pending &= ~(1u << i);   // the ray does not go into it, or goes in behind the hit
            }
        }
        if (best < 0) {
            stackPtr--;
            continue;
        }
        stack[top].pending &= ~(1u << best);

        nodeIdx = stack[top].childBase + popcount(stack[top].childMask & ((1u << best) - 1u));
        scale = stack[top].scale + 1;
        cellSize3 = half3;
        cellMin = stack[top].pos + (float3)((best & 1) ? half3.x : 0.0f, (best & 2) ? half3.y : 0.0f, (best & 4) ? half3.z : 0.0f);
        cellTEntry = bestEntry;
        entering = true;
    }

    if (overflowed) {
        normals[gid] = (float4)(0.0f, 0.0f, 0.0f, RAY_OVERFLOW);
        return;
    }
    if (invalid) {
        normals[gid] = (float4)(0.0f, 0.0f, 0.0f, RAY_INVALID);
        return;
    }
    if (found) {
        hitResults[gid] = (float4)(hitPoint.x, hitPoint.y, hitPoint.z, closestHit);
        normals[gid] = (float4)(hitNormal.x, hitNormal.y, hitNormal.z, RAY_HIT);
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