# Kernel Architecture: ESVO, ESVT, and DAG Ray Traversal

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

This document compares the three OpenCL ray-traversal kernels in `render/src/main/resources/kernels/` and records the data layouts they read. It was first written in January 2026 as a design analysis. This revision checks it against the kernel sources and the Java classes that feed them, as of 2026-12-16.

## Kernel files

| File | Kernels | Java host |
|------|---------|-----------|
| `esvo_ray_traversal.cl` | `traverseOctree`, `traverseBeam` | `ESVOOpenCLRenderer` |
| `dag_ray_traversal.cl` | `rayTraverseDAG`, `rayTraverseDAGBatch` | `DAGOpenCLRenderer` |
| `esvt_ray_traversal.cl` | `traverseESVT`, `traverseESVTBeam` | `ESVTOpenCLRenderer` |

The DAG kernel described as "proposed" in the January text now exists. Its host is `DAGOpenCLRenderer`, which extends `AbstractOpenCLRenderer`.

## Ray and result layout

`AbstractOpenCLRenderer` uploads rays as 8 floats each (`RAY_SIZE_FLOATS = 8`): origin, direction, `tMin`, `tMax`. It reads back 4 floats per result (`RESULT_SIZE_FLOATS = 4`). Both DAG and ESVO kernels use the `Ray` struct with that order.

The DAG kernel's `IntersectionResult` holds `hit`, `t`, `normal`, and `voxelValue`. The Java side reads results through the buffer layout in `AbstractOpenCLRenderer.readResults()`, which is the authority for the 4-float packing.

## ESVO kernel (`esvo_ray_traversal.cl`)

- Node. 8 bytes: `childDescriptor` holds the leaf mask (bits 0 to 7), child mask (8 to 15), far flag (16), child pointer (17 to 30), and valid flag (31). `contourDescriptor` holds the contour mask and pointer. The Java type is `ESVONodeUnified`.
- Addressing. Relative. A child is at the parent index plus the number of set child-mask bits below the octant, found with a population count.
- Depth. The stack holds `MAX_DEPTH` levels. The renderers pass it to the OpenCL build as `-DMAX_DEPTH=<maxDepth>`.
- Traversal. Stack-based depth-first, one ray per work item. `traverseBeam` takes a ray batch that the host has grouped.

## DAG kernel (`dag_ray_traversal.cl`)

Signature of `rayTraverseDAG` (Luciferase-r8jrw: `rays` is a `float` buffer and `results` a `float4` buffer, laid out as the host writes them; the page base table is new):

```c
__kernel void rayTraverseDAG(
    __global const DAGNode* nodePool,
    __global const uint* childPointers,
    const uint nodeCount,
    __global const float* rays,
    const uint rayCount,
    __global float4* results,
    const uint childPointerCount,
    __global const uint* pageBases,
    const uint pageBaseCount)
```

`rayTraverseDAGBatch` adds `const uint raysPerItem` after `rayCount`. A ray whose node index is outside `nodeCount`, whose entry is outside `childPointerCount`, whose page is outside `pageBaseCount`, or whose node has the far flag, is flagged invalid (`invalidRays()` on the host).

- Node. `DAGNode` is 8 bytes and has the `ESVONodeUnified` layout: `childDescriptor` holds the leaf mask (bits 0 to 7), child mask (8 to 15), far flag (16, never set in a DAG), child pointer (17 to 30) and valid flag (31); the second word is the contour descriptor. The child pointer is a 14-bit offset within the page of 2048 nodes the node is in.
- Addressing. Absolute, through pages. The children of node `n` begin at entry `pageBases[n >> 11] + childPtr` of `childPointers`; the child in a slot is the entry at that start plus the number of set child-mask bits below the slot. `DAGOctreeData.getAddressingMode()` returns `ABSOLUTE`.
- Cache. The kernel declares a workgroup-local cache of `CacheEntry` items (node, global index, valid flag), 16 bytes each. `CACHE_SIZE` is defined as 1024 entries in the file (`#define CACHE_SIZE 1024`).

## ESVT kernel (`esvt_ray_traversal.cl`)

The tetrahedral kernel traverses ESVT nodes. It uses in-place intersection helpers (`intersectTetrahedronInplace`, `intersectUnitCubeInplace`) and recomputes child vertices from the parent with `getChildVertices`. Entry-face and contour refinement are in `refineHitWithContoursInplace`.

Contours: `ESVTBuilder.buildFromVoxels` writes contour data (`build(Tetree)` does not), and the kernel reads each contour in the leaf tetrahedron's anchor frame (`ESVTNodeUnified` javadoc). The kernel was run against the CPU reader on hand-built leaves for all eight Morton children; see `render/README.md` (bead `Luciferase-r8jrw`).

## Vendor workarounds in source

`VendorKernelConfig.applyWorkarounds` rewrites kernel source for vendors. The Apple case replaces `fabs()`, because the macOS headers conflict with it. The January text listed workarounds for `fabs()`, conditional equality, and struct returns. Only the `fabs()` rewrite is present in `VendorKernelConfig`; the others are not verified here, so they are not listed as current.

## Host lifecycle

`AbstractOpenCLRenderer`:

1. Construct with width and height.
2. `initialize()`: create the context, compile the kernel, allocate buffers.
3. `uploadData(data)`: upload the node pool and child-pointer array.
4. `renderFrame(...)`: generate rays, upload them, run the kernel, read results.
5. `dispose()`: release buffers.

Protected hooks subclasses override: `getKernelSource`-style source selection, `uploadDataBuffers`, and the kernel-argument setup.

## Open points

- Whether the DAG node layout should be unified with the ESVO layout. Doing so would let one traversal function read both, at the cost of changing the DAG builder's output.
- Whether the builder's tree geometry should change so contours matter on voxel-built scenes (`render/README.md`, bead `Luciferase-r8jrw`).
- Measured GPU throughput for any of the three kernels is not in the repository. The January performance targets were not measured and are not restated here.

## Related

- `ESVO_DAG_COMPRESSION.md`: how the DAG is built
- `PHASE_5_TECHNICAL_REFERENCE.md`: host classes and signatures
- `P4_KERNEL_RECOMPILATION_FRAMEWORK.md`: build options
