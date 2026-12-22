/**
 * F3.1: DAG Ray Traversal Kernel
 *
 * GPU-accelerated ray traversal for Sparse Voxel DAGs
 * Uses absolute addressing for child node lookups: the child of a node in slot s is
 * childPointers[childPtr + popcount(childMask & ((1 << s) - 1))], where childPtr is the 14-bit field of the node
 * (Luciferase-r8jrw: the kernel decoded the descriptor as the 8-bit mask and 24-bit pointer of an older format, took
 * childPtr + octant as the child, never read childPointers and read rays and results with a struct stride the host
 * does not write, so it hit nothing right). childPtr is an offset within the page of the node: the children of node n
 * begin at entry pageBases[n >> DAG_PAGE_SHIFT] + childPtr, so the table can have any number of entries; there is no
 * far flag in a DAG.
 *
 * Phase 3 GPU Acceleration Implementation
 * Target: 10x-25x speedup over CPU DAG traversal
 *
 * Tuning Parameters (can be overridden at compile time):
 * - MAX_TRAVERSAL_DEPTH: levels of the tree the stack holds [8, 32], default 24 (one frame per level, the format has
 *   23 levels at most). A tree deeper than the stack is reported (the result distance is -2), not drawn wrong.
 *   - Override with: -D MAX_TRAVERSAL_DEPTH=24
 */

// ==================== Constants ====================

// Can be overridden at compile time: -D MAX_TRAVERSAL_DEPTH=24
#ifndef MAX_TRAVERSAL_DEPTH
#define MAX_TRAVERSAL_DEPTH 24    // One frame per level of the tree; the format has 23 levels
#endif

// Vendor-configurable epsilon: Intel GPUs need relaxed precision (1e-5f)
// VendorKernelConfig prepends #define RAY_EPSILON 1e-5f for Intel
#ifdef RAY_EPSILON
#define EPSILON RAY_EPSILON
#else
#define EPSILON 1e-6f  // Default for NVIDIA/AMD/Apple
#endif
#define INFINITY 1e30f

// Stream A: Shared memory cache configuration
#define CACHE_SIZE 1024           // Cache entries (16KB shared memory)
#define CACHE_INVALID 0xFFFFFFFF  // Invalid cache entry marker

// A page of nodes: the children of the node n begin at the entry pageBases[n >> DAG_PAGE_SHIFT] + childPtr of childPointers
#define DAG_PAGE_SHIFT 11
#define DAG_PAGE_NODES (1u << DAG_PAGE_SHIFT)

// ==================== Data Structures ====================

/**
 * DAG Node Structure (matches ESVONodeUnified)
 * Total: 8 bytes per node
 */
typedef struct {
    uint childDescriptor;    // leaf mask bits 0-7, child mask bits 8-15, far flag bit 16 (never set), childPtr bits 17-30 (14 bits: an offset within the page of the node), valid bit 31
    uint attributes;         // Material/voxel data
} DAGNode;

/**
 * Stream A: Cache Entry for Shared Memory
 * Total: 16 bytes per entry
 */
typedef struct {
    DAGNode node;            // Cached node data (8 bytes)
    uint globalIdx;          // Global nodePool index (4 bytes)
    uint valid;              // Valid flag: 1 = valid, 0 = invalid (4 bytes)
} CacheEntry;

/**
 * Ray Structure for GPU Traversal
 */
typedef struct {
    float3 origin;
    float3 direction;
    float tMin;
    float tMax;
} Ray;

/**
 * Traversal Result Structure
 */
typedef struct {
    int hit;                 // 0 = miss, 1 = hit
    float t;                 // Distance along ray
    float3 normal;           // Surface normal (computed)
    uint voxelValue;         // Voxel data from attributes
    uint nodeIndex;          // Index of hit node
    uint iterations;         // Traversal iterations (for profiling)
    int overflow;            // Stream A: 1 = stack overflow occurred (depth limit reached)
    int invalid;             // 1 = the ray met a child that is no node, or a child-pointer entry the table lacks
} IntersectionResult;

// ==================== Utility Functions ====================

/**
 * The layout of ESVONodeUnified: bits 0-7 leaf mask (a set bit is a leaf voxel), 8-15 child mask, 16 far flag,
 * 17-30 child pointer (here an index into the child-pointer array), 31 valid.
 */
#define LEAF_MASK_BITS 0xFFu

/**
 * Extract child mask from node descriptor (bits 8-15)
 */
uint getChildMask(uint descriptor) {
    return (descriptor >> 8) & 0xFF;
}

/**
 * Extract child pointer from node descriptor (bits 17-30): the offset from the base of the page of the node to the entry of the child-pointer array where its children begin
 */
uint getChildPtr(uint descriptor) {
    return (descriptor >> 17) & 0x3FFF;
}

/**
 * Extract the far flag (bit 16): a DAG does not set it (the page base table does what the far table of an ESVO tree
 * does), and a node that has it flags the ray
 */
bool isFar(uint descriptor) {
    return ((descriptor >> 16) & 1u) != 0u;
}

/**
 * A node with no children and the leaf mask 0xFF is a voxel (what OctreeBuilder writes, and DAGBuilder keeps), and so
 * is one with a contour pointer in its attributes (bits 8-31, the pointer of ESVONodeUnified's contour word).
 */
bool isVoxelNode(DAGNode node) {
    return ((node.childDescriptor & LEAF_MASK_BITS) == LEAF_MASK_BITS) || ((node.attributes >> 8) & 0xFFFFFFu) != 0;
}

/**
 * Check if child exists at octant
 */
bool hasChild(uint childMask, uint octant) {
    return (childMask & (1u << octant)) != 0;
}

/**
 * Get octant from ray relative to node center
 * Returns octant 0-7 based on ray direction signs
 */
uint getOctant(float3 rayOrigin, float3 nodeCenter, float3 rayDir) {
    uint octant = 0;

    // Determine which octant ray would hit
    // Octant bits: x | (y << 1) | (z << 2)
    if (rayOrigin.x > nodeCenter.x) octant |= 1u;
    if (rayOrigin.y > nodeCenter.y) octant |= 2u;
    if (rayOrigin.z > nodeCenter.z) octant |= 4u;

    return octant;
}

// ==================== Stream A: Shared Memory Cache ====================

/**
 * Simple hash function for cache indexing
 * Maps nodeIdx to cache slot using modulo
 */
uint hashNodeIdx(uint nodeIdx) {
    return nodeIdx % CACHE_SIZE;
}

/**
 * Load node from cache with fallback to global memory
 * Uses hash-based O(1) lookup with linear probing on collision
 *
 * Returns node from cache if hit, otherwise loads from global memory
 */
DAGNode loadNodeCached(
    __global const DAGNode* nodePool,
    __local CacheEntry* nodeCache,
    uint nodeIdx
) {
    // Compute cache slot using hash
    uint slot = hashNodeIdx(nodeIdx);

    // Check if cache hit (slot is valid and matches nodeIdx)
    if (nodeCache[slot].valid == 1 && nodeCache[slot].globalIdx == nodeIdx) {
        // Cache hit: return cached node
        return nodeCache[slot].node;
    }

    // Cache miss: load from global memory
    return nodePool[nodeIdx];
}

// ==================== Ray-AABB Intersection ====================

/**
 * Compute intersection of ray with axis-aligned bounding box
 * Returns true if intersection exists, updates tMin and tMax
 */
bool rayAABBIntersection(Ray ray, float3 boxMin, float3 boxMax, float* tMin, float* tMax) {
    // The direction clamp of the CPU reader ESVORay.prepareForTraversal, which the DAG is checked against: a component
    // under 2^-23 becomes 2^-23 with its sign (a zero as +2^-23). A component of 0 would divide by 0, and 0 * infinity
    // is NaN on a box face. It was 1e-9 for any component under 1e-9, whatever its sign, which dropped the sign of a tiny
    // negative one (Luciferase-r8jrw).
    const float EPS_DIR = 1.1920929e-7f;
    float3 dir = ray.direction;
    dir.x = fabs(dir.x) < EPS_DIR ? (dir.x < 0.0f ? -EPS_DIR : EPS_DIR) : dir.x;
    dir.y = fabs(dir.y) < EPS_DIR ? (dir.y < 0.0f ? -EPS_DIR : EPS_DIR) : dir.y;
    dir.z = fabs(dir.z) < EPS_DIR ? (dir.z < 0.0f ? -EPS_DIR : EPS_DIR) : dir.z;
    float3 inv_dir = 1.0f / dir;

    float3 t0 = (boxMin - ray.origin) * inv_dir;
    float3 t1 = (boxMax - ray.origin) * inv_dir;

    float3 tmin_vals = min(t0, t1);
    float3 tmax_vals = max(t0, t1);

    float tmin = max(max(tmin_vals.x, tmin_vals.y), tmin_vals.z);
    float tmax = min(min(tmax_vals.x, tmax_vals.y), tmax_vals.z);

    if (tmin > tmax || tmax < ray.tMin || tmin > ray.tMax) {
        return false;
    }

    *tMin = max(tmin, ray.tMin);
    *tMax = min(tmax, ray.tMax);
    return true;
}

// ==================== DAG Traversal ====================

/**
 * One frame per level of the tree on the path from the root: the node, the children of it the ray has not been through
 * yet, and where its cell is.
 */
typedef struct {
    uint childPtr;     // entry of childPointers where the children of the node begin (far pointer resolved)
    uint childMask;    // the children the node has
    uint pending;      // the children the ray has not tried yet
    uint scale;        // level of the node, the root being 0
    float3 pos;        // minimum corner of the cell of the node
} Frame;

/**
 * Traverse DAG from root to find ray intersection
 *
 * Depth first, the children of a node in the order of the distance at which the ray enters them: the first voxel the ray
 * reaches is the nearest, so it ends the search. The stack holds one frame per level (Luciferase-r8jrw: it held every
 * pending child, and the children that did not fit were dropped, or the ray was taken for a hit, without a word).
 *
 * The child of a node in a slot is childPointers[childPtr + popcount(childMask & ((1 << slot) - 1))]: the pointer is an
 * index into that array and the array holds node indices (absolute addressing, so a node can be the child of many).
 *
 * Stream A: uses shared memory cache for node access optimization
 *
 * nodePool: Array of DAG nodes
 * nodeCache: Shared memory cache for frequently accessed nodes (can be NULL)
 * childPointers: Array of node indices the children of a node are read from
 * nodeCount: Total number of nodes
 * childPointerCount: Entries in childPointers; an entry beyond it, or a child that is no node, flags the ray
 * pageBases: For each page of DAG_PAGE_NODES nodes, the entry of childPointers where the run of its first node begins
 * pageBaseCount: Entries in pageBases; a node whose page is beyond it, or with the far flag, flags the ray
 */
IntersectionResult traverseDAG(
    __global const DAGNode* nodePool,
    __local CacheEntry* nodeCache,
    __global const uint* childPointers,
    uint nodeCount,
    uint childPointerCount,
    __global const uint* pageBases,
    uint pageBaseCount,
    Ray ray
) {
    IntersectionResult result;
    result.hit = 0;
    result.t = INFINITY;
    result.iterations = 0;
    result.nodeIndex = 0;
    result.overflow = 0;  // Stream A: No overflow initially
    result.invalid = 0;
    result.normal = (float3)(0.0f, 1.0f, 0.0f);
    result.voxelValue = 0;

    // Early exit for invalid ray
    if (ray.tMax <= ray.tMin || ray.tMax < 0.0f || nodeCount == 0) {
        return result;
    }

    // The ray must enter the unit cube at all
    float cubeEntry, cubeExit;
    if (!rayAABBIntersection(ray, (float3)(0.0f), (float3)(1.0f), &cubeEntry, &cubeExit)) {
        return result;
    }

    // PRIVATE (per work-item) stack of frames, one per level
    Frame stack[MAX_TRAVERSAL_DEPTH];
    int stackPtr = 0;
    float closest = ray.tMax;

    // The node being entered: the root first, then each child the ray goes into
    uint nodeIdx = 0;
    uint scale = 0;
    float3 cellMin = (float3)(0.0f);
    float cellEntry = cubeEntry;
    bool entering = true;

    while (true) {
        if (entering) {
            entering = false;
            result.iterations++;
            if (nodeIdx >= nodeCount) {
                // a child that is no node: the ray is flagged, not read from beyond the buffer
                result.hit = 0;
                result.invalid = 1;
                break;
            } else {
                // Load node - Stream A: Use cached access if cache available
                DAGNode node = (nodeCache != NULL)
                    ? loadNodeCached(nodePool, nodeCache, nodeIdx)
                    : nodePool[nodeIdx];
                uint childMask = getChildMask(node.childDescriptor);

                if (childMask == 0) {
                    // A leaf: a hit when it is a voxel. The root is the cube itself and is never one.
                    if (scale > 0 && isVoxelNode(node) && cellEntry < closest) {
                        closest = cellEntry;
                        result.hit = 1;
                        result.t = cellEntry;
                        result.voxelValue = node.attributes;
                        result.nodeIndex = nodeIdx;
                        // The face of the voxel the hit point is nearest to
                        float cell = 1.0f / (float) (1u << scale);
                        float3 toHit = (ray.origin + ray.direction * cellEntry) - (cellMin + (float3)(cell * 0.5f));
                        float3 a = fabs(toHit);
                        if (a.x > a.y && a.x > a.z) {
                            result.normal = (float3)(toHit.x < 0.0f ? -1.0f : 1.0f, 0.0f, 0.0f);
                        } else if (a.y > a.z) {
                            result.normal = (float3)(0.0f, toHit.y < 0.0f ? -1.0f : 1.0f, 0.0f);
                        } else {
                            result.normal = (float3)(0.0f, 0.0f, toHit.z < 0.0f ? -1.0f : 1.0f);
                        }
                    }
                } else {
                    // Stack limit check: the tree is deeper than the stack. The ray is reported, not drawn wrong.
                    if (stackPtr >= MAX_TRAVERSAL_DEPTH) {
                        result.hit = 0;
                        result.overflow = 1;
                        break;
                    }
                    // the entry of childPointers where the children begin: the base of the page of the node plus its pointer
                    // (a DAG has no far flag)
                    uint page = nodeIdx >> DAG_PAGE_SHIFT;
                    if (isFar(node.childDescriptor) || page >= pageBaseCount) {
                        result.hit = 0;
                        result.invalid = 1;
                        break;
                    }
                    uint start = pageBases[page] + getChildPtr(node.childDescriptor);
                    stack[stackPtr].childPtr = start;
                    stack[stackPtr].childMask = childMask;
                    stack[stackPtr].pending = childMask;
                    stack[stackPtr].scale = scale;
                    stack[stackPtr].pos = cellMin;
                    stackPtr++;
                }
            }
        }

        if (stackPtr == 0) {
            break;
        }

        // The pending child of the top frame the ray enters first
        int top = stackPtr - 1;
        float side = 1.0f / (float) (2u << stack[top].scale);   // side of a child cell
        int best = -1;
        float bestEntry = INFINITY;
        for (int i = 0; i < 8; i++) {
            if (!(stack[top].pending & (1u << i))) {
                continue;
            }
            float3 childMin = stack[top].pos + (float3)((i & 1) ? side : 0.0f, (i & 2) ? side : 0.0f, (i & 4) ? side : 0.0f);
            float childEntry, childExit;
            if (rayAABBIntersection(ray, childMin, childMin + (float3)(side), &childEntry, &childExit) && childEntry < closest) {
                if (childEntry < bestEntry) {
                    best = i;
                    bestEntry = childEntry;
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

        uint entry = stack[top].childPtr + popcount(stack[top].childMask & ((1u << best) - 1u));
        if (entry >= childPointerCount) {
            // an entry the child-pointer table does not have
            result.hit = 0;
            result.invalid = 1;
            break;
        }
        nodeIdx = childPointers[entry];
        scale = stack[top].scale + 1;
        cellMin = stack[top].pos + (float3)((best & 1) ? side : 0.0f, (best & 2) ? side : 0.0f, (best & 4) ? side : 0.0f);
        cellEntry = bestEntry;
        entering = true;
    }

    return result;
}

// ==================== Ray and result buffers ====================

// The host (AbstractOpenCLRenderer) packs rays tightly, 8 floats per ray: origin, direction, tMin, tMax. A struct with
// float3 members has a 48-byte stride, which read garbage for every ray after the first (Luciferase-r8jrw, as
// Luciferase-gva5z found for esvo_ray_traversal.cl).
#define RAY_STRIDE 8

Ray loadRay(__global const float* rays, uint index) {
    uint b = index * RAY_STRIDE;
    Ray ray;
    ray.origin = (float3)(rays[b], rays[b + 1], rays[b + 2]);
    ray.direction = (float3)(rays[b + 3], rays[b + 4], rays[b + 5]);
    ray.tMin = rays[b + 6];
    ray.tMax = rays[b + 7];
    return ray;
}

// The host reads 4 floats per ray: the hit point and the distance. A miss has distance -1; a ray that ran out of
// stack has distance -2, and a ray that met an index the tree does not have -3 (the host counts those).
void storeResult(__global float4* results, uint index, Ray ray, IntersectionResult result) {
    if (result.overflow != 0) {
        results[index] = (float4)(0.0f, 0.0f, 0.0f, -2.0f);
    } else if (result.invalid != 0) {
        results[index] = (float4)(0.0f, 0.0f, 0.0f, -3.0f);
    } else if (result.hit != 0) {
        float3 p = ray.origin + ray.direction * result.t;
        results[index] = (float4)(p.x, p.y, p.z, result.t);
    } else {
        results[index] = (float4)(0.0f, 0.0f, 0.0f, -1.0f);
    }
}

// ==================== Kernel Entry Point ====================

/**
 * Main kernel: Traverse rays through DAG and find intersections
 *
 * Stream A: Now uses shared memory cache for node access optimization
 * Each work item processes one ray, workgroup shares cache
 */
__kernel void rayTraverseDAG(
    __global const DAGNode* nodePool,
    __global const uint* childPointers,
    const uint nodeCount,

    __global const float* rays,
    const uint rayCount,

    __global float4* results,
    const uint childPointerCount,
    __global const uint* pageBases,
    const uint pageBaseCount
) {
    // Stream A: Allocate shared memory cache for this workgroup
    __local CacheEntry nodeCache[CACHE_SIZE];

    uint gid = get_global_id(0);
    uint lid = get_local_id(0);
    uint localSize = get_local_size(0);

    // Stream A: Initialize cache cooperatively (all work items participate)
    // Each work item initializes a portion of the cache
    for (uint i = lid; i < CACHE_SIZE; i += localSize) {
        nodeCache[i].valid = 0;  // Mark all entries as invalid
        nodeCache[i].globalIdx = CACHE_INVALID;
    }

    // Barrier: Ensure cache initialization complete before traversal
    barrier(CLK_LOCAL_MEM_FENCE);

    if (gid >= rayCount) {
        return;
    }

    // Load ray
    Ray ray = loadRay(rays, gid);

    // Traverse DAG with shared memory cache
    IntersectionResult result = traverseDAG(nodePool, nodeCache, childPointers, nodeCount, childPointerCount, pageBases, pageBaseCount, ray);

    // Store result
    storeResult(results, gid, ray, result);
}

/**
 * Batch kernel variant: Process multiple rays per work item for better coherence
 * Stream A: Uses shared memory cache for node access optimization
 */
__kernel void rayTraverseDAGBatch(
    __global const DAGNode* nodePool,
    __global const uint* childPointers,
    const uint nodeCount,

    __global const float* rays,
    const uint rayCount,
    const uint raysPerItem,

    __global float4* results,
    const uint childPointerCount,
    __global const uint* pageBases,
    const uint pageBaseCount
) {
    // Stream A: Allocate shared memory cache for this workgroup
    __local CacheEntry nodeCache[CACHE_SIZE];

    uint gid = get_global_id(0);
    uint lid = get_local_id(0);
    uint localSize = get_local_size(0);

    // Stream A: Initialize cache cooperatively
    for (uint i = lid; i < CACHE_SIZE; i += localSize) {
        nodeCache[i].valid = 0;
        nodeCache[i].globalIdx = CACHE_INVALID;
    }

    barrier(CLK_LOCAL_MEM_FENCE);

    uint rayStart = gid * raysPerItem;
    uint rayEnd = min(rayStart + raysPerItem, rayCount);

    for (uint i = rayStart; i < rayEnd; i++) {
        Ray ray = loadRay(rays, i);
        IntersectionResult result = traverseDAG(nodePool, nodeCache, childPointers, nodeCount, childPointerCount, pageBases, pageBaseCount, ray);
        storeResult(results, i, ray, result);
    }
}
