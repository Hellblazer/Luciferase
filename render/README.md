# Render Module

**Last Updated**: 2026-12-18
**Status**: Active
**Owner**: Render module maintainers

Counts in this file were taken from the tree on 2026-12-18: 214 main Java files, 186 test Java files, 178 test classes with `@Test` methods (1,902 `@Test` annotations).

## Overview

The render module holds three sparse-voxel ray-traversal implementations and their GPU back ends:

- ESVO (`com.hellblazer.luciferase.esvo`): Efficient Sparse Voxel Octrees, following the Laine and Karras 2010 node layout. Includes a CPU builder and traversal, a DAG compressor, and an OpenCL renderer.
- ESVT (`com.hellblazer.luciferase.esvt`): the tetrahedral variant. Builds from a `Tetree` and traverses tetrahedra, with an OpenCL renderer and an OpenGL compute renderer.
- Sparse (`com.hellblazer.luciferase.sparse`): shared pieces used by both: the coordinate space and node interfaces, the abstract OpenCL renderer, GPU capability detection, and auto-tuning.

The `render` package holds the tile-based dispatcher, the mesh loader, and the benchmark harness.

GPU code uses LWJGL bindings (`org.lwjgl.opengl`, `org.lwjgl.opencl`, `org.lwjgl.system`). The module has no `java.lang.foreign` (FFM) code in `src/main`.

## Packages

| Package | Contents |
|---------|----------|
| `esvo.core` | `ESVONodeUnified` (8-byte node), `ESVOOctreeData`, `ESVOTraversal`, `ESVOStack`, `OctreeBuilder` (CPU construction from voxels), `CoordinateSpace` |
| `esvo.cpu` | `ESVOCPUTraversal` |
| `esvo.traversal` | Ray traversal variants (`StackBasedRayTraversal`, `DAGTraversalHelper`) |
| `esvo.dag` | `DAGBuilder`, `DAGOctreeData`, hashing, `DAGMetadata`, `CompressionStrategy`, `BuildProgress` |
| `esvo.dag.io`, `esvo.dag.metrics`, `esvo.dag.cache`, `esvo.dag.config`, `esvo.dag.pipeline` | DAG serialization, metrics export, the cache, configuration (including the memory budget and policy), and the compression coordinator |
| `esvo.gpu` | `ESVOOpenCLRenderer`, `DAGOpenCLRenderer`, `GPUVendorDetector`, `VendorKernelConfig`, GPU memory accounting |
| `esvo.gpu.beam` | Beam optimization: `BeamTree`, `BeamTreeBuilder`, `RayCoherenceAnalyzer`, `StreamCActivationDecision`, `BeamOptimizationGate` |
| `esvo.gpu.profiler` | `GPUPerformanceProfiler`, `PerformanceMetrics`, `PerformanceReport`, `CoherenceProfiler` |
| `esvo.io`, `esvo.util` | Serialization, topology helpers |
| `esvo.app` | `ESVOCommandLine` and interactive, build, inspect, ambient, optimize, and benchmark modes |
| `esvt.builder`, `esvt.core`, `esvt.traversal`, `esvt.gpu`, `esvt.io`, `esvt.optimization`, `esvt.validation`, `esvt.util` | ESVT counterparts of the above; `ESVTBuilder` builds from a `Tetree` or from voxels |
| `esvt.app` | `ESVTCommandLine`, `ESVTApplication` |
| `sparse.core`, `sparse.gpu`, `sparse.io`, `sparse.optimization` | Shared coordinate space, `AbstractOpenCLRenderer`, `GPUAutoTuner`, `WorkgroupConfig`, `GPUCapabilities`, `EnhancedOpenCLKernel` |
| `render.tile` | `TileBasedDispatcher`, `HybridTileDispatcher`, `ESVOCPURenderer`, scheduling and coherence metrics |
| `render.mesh`, `render.inspector`, `render.benchmark` | Mesh loading, spatial-data inspection, benchmark scenes and runners |

## Kernels and shaders

OpenCL kernels live in `src/main/resources/kernels/`:

- `esvo_ray_traversal.cl`: kernels `traverseOctree` and `traverseBeam`
- `dag_ray_traversal.cl`: kernels `rayTraverseDAG` and `rayTraverseDAGBatch`
- `esvt_ray_traversal.cl`: kernels `traverseESVT` and `traverseESVTBeam`

OpenGL compute shaders live in `src/main/resources/shaders/`: `raycast.comp` and `raycast_esvt.comp`.

Tuning data lives in `src/main/resources/tuning/` (per-vendor JSON profiles for AMD, Apple, Intel, and NVIDIA) and in two JSON files at the top of `src/main/resources/`.

## Quick start

Build and run a DAG renderer. OpenCL must be available; check it first.

```java
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.gpu.DAGOpenCLRenderer;
import com.hellblazer.luciferase.sparse.gpu.AbstractOpenCLRenderer;
import javax.vecmath.Vector3f;

if (!AbstractOpenCLRenderer.isOpenCLAvailable()) {
    throw new IllegalStateException("No OpenCL device");
}

var octree = buildOctree();                       // an ESVOOctreeData, from OctreeBuilder or a file
var dag = DAGBuilder.from(octree).build();

var renderer = new DAGOpenCLRenderer(1024, 768);
renderer.initialize();
renderer.uploadData(dag);
renderer.renderFrame(new Vector3f(0, 0, -2), new Vector3f(0, 0, 0), 45.0f);
var image = renderer.getOutputImage();            // ByteBuffer of the rendered frame
renderer.dispose();
```

`isOpenCLAvailable()` is a static method on `AbstractOpenCLRenderer`. Call it as `AbstractOpenCLRenderer.isOpenCLAvailable()`. The renderer takes `javax.vecmath` vectors.

Command-line entry points (`java` with the module on the classpath):

```
ESVOCommandLine interactive | build <input> <output> | inspect <input>
                | ambient <input> | optimize <input> <output> | benchmark <input>
ESVTCommandLine  (same mode structure, ESVT data)
```

## Dependencies

From `render/pom.xml`:

- `common`, `lucien` (module dependencies in this repository)
- `com.hellblazer.gpu-support:resource` (external; GPU resource management)
- LWJGL (`lwjgl`, `lwjgl-opengl`, `lwjgl-glfw`, `lwjgl-opencl`), `javafx-graphics`, `javax.vecmath`, SLF4J, Jackson
- Test scope: `com.hellblazer.gpu-support:gpu-test-framework`, JUnit 5, `opentest4j`, AssertJ, logback, JMH

`gpu-test-framework` and `resource` are external artifacts from `com.hellblazer.gpu-support`. They are not modules in this repository.

## Testing

```bash
# All render tests (CPU and mock paths; GPU tests skip without hardware or the env gate)
mvn test -pl render

# One class
mvn test -pl render -Dtest=ESVOReferenceValidationTest

# Performance profile (runs the classes tagged performance, except performance-long)
mvn test -pl render -Pperformance
```

GPU tests are gated by environment variables read in the test sources:

- `RUN_GPU_TESTS=true` enables tests annotated `@EnabledIfEnvironmentVariable`.
- `CI=true` disables tests annotated `@DisabledIfEnvironmentVariable(named = "CI")`.
- `GPU_VENDOR` selects the vendor in `DAGOpenCLRendererTest` and `GPUVendorDetectorTest`.

Do not run GPU tests in the sandbox. They need the sandbox disabled and real hardware.

The `gpu-macos` profile in `render/pom.xml` adds `-XstartOnFirstThread` on macOS for GLFW.

Test classes that name guardrail and validation work:

- `esvo/validation/ESVOReferenceValidationTest`: six tests on node layout, child indexing, coordinate system, stack management. See `src/test/java/com/hellblazer/luciferase/esvo/validation/README_ARCHITECTURAL_GUARDRAILS.md`. That file says these tests pass as of September 2025; this revision did not re-run them.
- `esvo/gpu/DAGOpenCLRendererVendorTest`: the vendor test matrix. Its Tier 1 subset is what `.github/workflows/gpu-vendor-tests.yml` runs on CI.

## Current state and open items

- ESVT contours (Luciferase-r8jrw). `ESVTBuilder.buildFromVoxels` writes them, `build(Tetree)` does not. A contour is a plane in the frame of the leaf tetrahedron: measured from its anchor vertex, in units of its size (see the `ESVTNodeUnified` javadoc). The CPU reader, `raycast_esvt.comp` and `esvt_ray_traversal.cl` all subtract the anchor, and none of them discards a hit for a contour: a ray parallel to the plane keeps its entry hit. Surface leaves only, the same slab in all four face slots (leaves with the same slab share one block), skipped when the slab trims less than `contourError` (default 0.1, on for every `buildFromVoxels` caller) or lies outside the encodable range (plus or minus 48 normal units; the builder logs both counts). Normals come from a `buildFromVoxels` overload that takes one per voxel, else from the occupancy gradient.
  - What this does and does not do. A tree built from voxels now covers the whole cube. The tree has a cube root at node 0 (type 6, `ESVTNodeUnified.CUBE_ROOT_TYPE`, `ESVTData.rootType() == 6`) whose child slot k is the type-k root tetrahedron, and below that every node is a Bey child; each leaf is the tetrahedron its voxels are in, with its own cell, level and type. Before this, the readers drew only the Bey descendants of the type-0 root simplex (one sixth of the unit cube) and the builder re-located each leaf at its cell anchor, which gave every leaf type 1, so 916 of 956 leaves that hold voxels in the sphere scene (radius 14 on a 64 grid, depth 5) were drawn outside their cell, and 1322 of 1352 in the block scene. The builder log and `ESVTBuilder.leavesDrawnElsewhere()` now report 0 for both. On the sphere scene the CPU reader's hits are within 1.5 leaf edges of the analytic sphere from five directions, and contours put the hit points 17 percent closer to it on average (0.0071 against 0.0086, leaf edge 0.031). The OpenCL kernel reproduces every CPU hit, at the same point, on the voxel-built sphere and block, plain and contoured, from eight cameras, among them three whose centre rays lie in the plane x = z that two root tetrahedra share and one inside the solid, where every ray starts inside a leaf (see `ESVTGPUCPUParityTest`, run with `RUN_GPU_TESTS=true`; before the barycentric bounds got a shared tolerance of 1e-5 the kernel missed 2 to 13 of 116 to 236 CPU hits in each of the views whose centre rays lie in the plane x = z). The CPU reader, the kernel and the shader take a ray that starts inside a tetrahedron as a hit at t = 0, and all three use the same tolerance. `ESVTBuilder.build(Tetree)` writes the cube root too. Files whose node 0 has type 0-5 are the older single-root form: they still load, the CPU reader reads them as before and they still draw only one sixth of the cube. The kernel and the shader now use the CPU reader's Bey vertex order and the real parent vertices, so their pictures of such files change, towards the CPU reader's. A single root of type 1, 3 or 5 takes its vertices from `Constants.SIMPLEX_STANDARD`, which lists them in a different order from `Tet.coordinates()`, so its descendants are not the lucien tetrahedra; the three readers agree with each other on it, and no builder has written one (the older builder always wrote type 0). The file format did not change (the header already stores `rootType`). `ESVTMemoryOptimizer`, `ESVTCoalescingOptimizer`, `ESVTOptimizationPipeline` and the `optimize` command reorder sibling blocks (a node's children, which the format keeps consecutive and in slot order) and rewrite every child pointer, far pointer and per-leaf voxel coordinate to follow its node, so an optimized tree casts the same rays as the input: `ESVTOptimizerPointerTest` casts 9216 rays from four cameras at a voxel sphere (5,511 nodes), a voxel block (8,574 nodes) and a block of 219,406 nodes that needs far pointers, through each optimizer and the pipeline, and finds 0 rays that differ in hit, t, point, tetrahedron type, slot, faces, depth or normal; the leaf tetrahedra with their contours and voxels, `ESVTStructureValidator` in strict mode and a serialization round trip agree too. Node 0 stays first, no padding node is added, and input whose pointers do not form a tree is returned as it is. The memory optimizer lays blocks out depth first and the coalescing optimizer breadth first; both keep a block inside one 64 byte line where a ready block can take its place (sphere: 576 of 958 blocks across a line in the builder's layout, 27 after the memory optimizer and 48 after the coalescing one). Neither can group nodes by tetrahedron type, which the format forbids. What a layout does to a traversal is measured as the distinct 64 byte lines of the node array that the CPU reader touches per ray (`ESVTLineMeasure`; 4 cameras, 48 x 48 rays each; the far-pointer table is counted apart). Over all rays / over the rays that hit, with the far-table lines per ray in brackets: sphere (5,511 nodes) builder 4.115 / 7.217, depth first 3.512 / 7.317, breadth first 3.510 / 7.574; block (8,574 nodes) builder 3.502 / 6.804, depth first 3.454 / 6.892, breadth first 3.332 / 7.069; large block (219,406 nodes) builder 18.235 / 32.929 (0.822), depth first 17.018 / 31.048 (0.710), breadth first 17.135 / 32.171 (2.347; 14,491 far entries against 16). Depth first without the line rule is the builder's layout. So neither layout beats the builder's on every scene: both touch fewer lines over all rays, on the rays that hit the depth-first layout touches 1.4 and 1.3 percent more lines on the sphere and the block and 5.7 percent fewer on the large block, and the breadth-first layout touches 4.9 and 3.9 percent more on the sphere and the block and 2.3 percent fewer on the large block while reading the far table in 2.9 times as many lines. The CPU reader fetches one child per step, so a block inside one line does not save a fetch by itself, and no GPU measurement of either layout exists. `ESVTBandwidthOptimizer` and `ESVTTraversalOptimizer` leave the nodes as they are. No ESVT optimizer step reports an improvement factor: the pipeline report carries 1.0 for every stage, and the `optimize` command prints the counts and the lines per ray above, before and after, and for each stage whether the layout changed, was left as it is (with the reason: not a tree, far table full) or failed. OpenCL against the CPU reader on the optimized trees (`ESVTGPUCPUParityTest`, `RUN_GPU_TESTS=true`) passes when the kernel reproduces at least 98 percent of the CPU's hits and reports at most 2 percent more (at least 1); on the laptop it reproduced every CPU hit with none extra in 36 of 36 scene, optimizer and camera cases.
  - GLSL. `raycast_esvt.comp` has the same cube root, a private vertex stack that restores the parent's vertices on the way up, and the CPU reader's Bey vertex order. It is compiled by glslang (`validate-shaders`) and by Mesa (the gating `gl-software` step of `mesa-software-test`). The best-effort step of that job runs `ESVTGPUIntegrationTest`, whose `testCubeRootShaderLitPixelsMatchTheCpuReader` renders a voxel-built sphere on llvmpipe (GL 4.5) from five cameras (one in the plane x = z, one inside the sphere) and compares the lit pixels with the CPU reader's hits for the same camera; it passes when the shader misses at most 0.1 percent of the CPU's hits (8 pixels at least) and lights at most as many extra, and logs `SHADER_PARITY` lines with the counts and the maxima over the cameras (0 and 0 on Mesa 26.2.4). `ESVTComputeRenderer` binds its camera block and render-flags block each frame, as `ComputeShaderRenderer` does: they were bound once in `initialize()`, so a renderer created after it redirected its next frame (`ESVTGPUIntegrationTest.testTwoRenderersKeepTheirOwnCameras` draws ESVT, ESVT and ESVO renderers that are alive together; without the rebind the first two lit 0 of 2597 and 0 of 1954 reader hits). Running it found two defects that predate the cube root: `isValid` tested bit 31 of the child descriptor (the top bit of the child pointer), so the shader rejected the root of every builder tree and drew nothing, and `ESVTComputeRenderer` wrote the camera matrices row by row into a column-major `mat4`, so the shader unprojected every pixel to the wrong ray. Both are fixed. The test is not run on this laptop (GL 4.1; the shader needs 4.3). The same test ran in a Linux arm64 container on it, under Mesa 26.2.4 llvmpipe, GL 4.5, and lit every pixel the CPU hits and no other, from all five cameras. The step is best-effort, so a failure there does not fail the build.
- ESVO compute shader, CPU reader and builder (Luciferase-r8jrw). `raycast.comp`, driven by `ComputeShaderRenderer`, drew no picture before this: it had no hit flag and no miss colour, so a miss showed an arbitrary normal, and behind that its traversal was wrong in four places. `t_max` used the entry expression of `t_min` (the exit is at coordinate 0 of the mirrored frame, as in `ESVOTraversal`), so the span was empty for every ray; the stack was written at a depth counter and read at the scale; the POP step ran the CUDA bit tricks on positions in [0,1) where they need [1,2), so a ray that left a voxel lost the voxels behind it; and the ray direction was normalized while the span is clamped to t <= 1, so a camera more than a unit from the octree saw nothing. The ray now runs from the pixel's point on the near plane to its point on the far plane, which is what the clamp assumes. The shader no longer calls `sign()` (it returned 0 for a zero component; the sign is chosen by a ternary), and it has no unused `ray.tmax`. `ComputeShaderRenderer.renderFrame` also binds its own camera block each frame: binding 2 is global GL state, so a second renderer's `initialize()` redirected the first renderer's shader to the second one's camera (found when the 32 x 32 views ran after the 128 x 128 ones).
  - The matrices. `ComputeShaderRenderer.putMatrixInBuffer` wrote vecmath's fields row by row into a column-major std140 `mat4`, so this change alters every ESVO render whose matrices are not symmetric (a view or projection matrix never is). Callers pass vecmath matrices, with the translation in column 3 (`m03`, `m13`, `m23`). Only tests call `ComputeShaderRenderer`; no production code does.
  - The reader. `ESVOTraversal.castRay` reads the `ESVONodeUnified` layout directly: bits 0-7 are the leaf mask (a set bit is a leaf voxel), bits 8-15 the child mask, bit 16 the far flag, bits 17-30 the child pointer (an offset from the node, or an index into the far-pointer table when the far flag is set) and bit 31 the valid flag. The child in slot c is at `node + offset + popcount(childMask & ((1 << c) - 1))`, as `ESVONodeUnified.getChildIndex` computes. It is adapted from `Raycast.inl`, not a line-for-line port: the traversal is in [0,1) where the reference runs in [1,2), the mask polarity is the opposite of the reference's non-leaf mask, and a child slot counts every sibling that exists. `ESVOTraversal.castRay(ray, tree)` takes an `ESVOTraversal.Tree` (`Tree.of(octreeData)` pairs the nodes with the far-pointer table). It had the same POP defect as the shader and no branch that hit a leaf voxel, so it returned 0 hits on the unit cube; both are fixed. Its hit carries the normal of the face the hit point is nearest to, which the shader writes as its colour. `ESVONode.resolveFarPointer` was wrong under any convention and is deleted; the earlier text of this change said the reader followed the CUDA absolute pointers, which was also wrong (the reference's pointers are relative).
  - The builder. `OctreeBuilder` numbered the children of a node in `HashMap` order, so a reader following `ESVONodeUnified.getChildIndex` found 2048 of 4096 block voxels missing and 1848 that were not there. The root is node 0 (the builder throws if no node has key 0), the children of a node take consecutive indices in octant order, and the groups of children are laid out depth first. A level-by-level layout puts a node a whole level's width from its children: a 64 x 64 x 64 block at depth 6 (299593 nodes) then needed 16384 or more far pointers and the builder threw, because the far-pointer index holds 14 bits. The depth-first layout needs 39 for that block (26 for the block [4,60)^3). The limit that remains is 16383 far pointers per tree; a node needs one only when the subtrees of its earlier siblings hold more than 16383 nodes. The builder also sets `maxDepth`, `leafCount` and `internalCount` on the tree it returns: they were 0, which the browser viewer reads as a depth of 0 and draws the region as one box.
  - Tests. `ESVTGPUIntegrationTest.testEsvoShaderLitPixelsMatchTheCpuHits` lives in that class because the best-effort Mesa step selects it. It renders the unit cube, a voxel block, a voxel sphere and a depth-6 block that needs far pointers, from four cameras each (one 4.2 from the target; three for the far block), the sphere also at 32 x 32 and 16 x 16 where a pixel is wider than a leaf voxel and the size stop acts, and from cameras inside the octree (in empty space and inside the solid). It compares the lit pixels and the colour of each with the reader's hits and normals, and in the views whose pixels are narrower than a voxel with an analytic ray-box test; it passes when the shader misses none of the reader's hits, lights none more, and the reader's hits differ from the analytic ray-box test on none; the one count with a tie in it, the pixels where the shader and the reader colour a hit differently, may be 5 percent of the pixels compared, at most 8 (`allowedDifferences`), and a pixel counts as a tie when its entry point is within 1e-4 voxel of a voxel edge (`TIE_VOXELS`; it was 2 percent of the hits and a tie rule of 1e-3 before, which hid every difference under 2 percent). It logs `ESVO_PARITY` lines with the maxima over the 23 views (on Mesa 26.2.4: 0 hits missed, 0 extra, 2 colours differing, 0 reader normals off the analytic face, 0 reader hits off the boxes). The two pixels whose colours differ enter 0.000005 voxel from a voxel edge, where the nearest face of the voxel is a tie. The reader used to clamp the hit point by EPSILON before it took the nearest face and the shader does not; the reader takes the normal from the unclamped point now, which cleared the five pixels the earlier threshold of 2 percent hid. `ESVOTraversalLeafHitTest` and `ESVOModesTreeTest` cover the reader on hand-built nodes (a far pointer through the table, a far pointer the table does not have) and on builder trees; `OctreeBuilderLayoutTest` decodes builder trees, one with far pointers, through `getChildIndex`. The step is best-effort, as for ESVT.
  - Consumers of the builder and the reader. `RegionBuilder` (simulation) and `ESVOBridge` (portal) call `OctreeBuilder.buildFromVoxels`; the browser viewer's ESVO path (`voxel-renderer.js` over `frame-parser.js`) reads the payload `SerializationUtils.serializeESVO` writes; `DAGBuilder` decodes with `getChildIndex`, so it read wrong children of a builder tree before; `ESVOBenchmarkMode` and `ESVOAmbientMode` call `ESVOTraversal.castRay`. The benchmark mode converted nodes with a layout of its own and the ambient-occlusion mode used eight nodes with child mask 0, so every AO ray hit at the root; both now read a tree in the one layout (the AO mode builds it with `OctreeBuilder` from the voxels its triangles' vertices fall in), and `ESVOModesTreeTest` checks that a ray missing the octree misses in each. An ESVO file serialized before this change holds the old numbering and must be rebuilt; nothing detects one.
  - Second pass (Luciferase-r8jrw). Ambient occlusion: `ESVOAmbientMode` started every ray inside the voxel of its own vertex, so every value was 0. A ray now starts one voxel diagonal from the vertex along its direction and ends at the radius; the value is 1 minus the share of the cosine-weighted hemisphere rays that meet a voxel of the tree (level 3 here, built from the voxels the triangles' vertices fall in). A radius no longer than the diagonal (0.2165 at level 3) leaves no ray and gives 1, and the mode prints a warning. The default radius is 0.5 now (`ESVOAmbientMode`, `ESVOCommandLine`; it was 0.1, which is less than the diagonal and would give 1 everywhere). `ESVOModesTreeTest` checks the values against a hand count: a vertex at x = 0.25 beside a wall at x = 0.5, four rays, radius 0.4, gives 0.5. `ESVOTraversal` throws `IllegalStateException` naming the node and the slot when a child index is out of the array, not after its parent, or a far-table entry is negative, as `ESVTTraversal` does. `OctreeBuilder.buildFromVoxels(voxels, depth)` takes the far-pointer cap from `MAX_FAR_POINTERS` (16383; no tree that needs that many has been built, and the overflow message is tested with a smaller cap through the package-private overload).
  - The other readers of the builder's layout. `StackBasedRayTraversal.traverse` (the portal's `ESVOBridge.castRay`, used by `OctreeInspectorApp`) read a builder tree wrongly: it took a node's children at `8 * node + 1 + rank` whatever its child pointer said, counted a node with no children as a hit, and took the octant at every depth against the centre of the unit cube. A `MultiLevelOctree` made from `ESVOOctreeData` now keeps its `ESVOTraversal.Tree` and `traverse` casts through the reader above (an empty tree is a miss; node data with gaps, which no builder writes, is refused with an `IllegalArgumentException`; the synthetic `MultiLevelOctree(int)` keeps its own `8 * node + 1 + rank` model, which is not the builder's layout and is used by `StackBasedRayTraversalClockTest` only). `StackBasedRayTraversalBuilderTreeTest` and three `ESVOBridgeTest` cases check hits, distances and entry faces against the analytic box, with and without far pointers. `esvo_ray_traversal.cl` read the child pointer, the far table and the masks as the builder writes them, but counted a node a hit only when its contour pointer was not 0, and the builder writes contour pointer 0 on every node: it hit nothing (0 of 2604 to 4096 reader hits in each of 6 views). It treats a node with no children and the leaf mask 0xFF as a voxel now, and its stack holds one frame per level (the old one held every pending child, 16 of them, and dropped the rest without a word: 47 rays of 18 views overflowed on the laptop, 33 of them at depth 10; the new kernel reports an overflowed ray in the alpha of the normal and the host counts it, `overflowedRays()`). `ESVOOpenCLRendererBuilderTreeTest` (`RUN_GPU_TESTS=true`) renders blocks, a sphere and scatters of hollow spheres at depths 5 to 10 (up to 1,596,951 nodes, 150 far pointers) from three cameras each and compares, ray by ray, the lit pixels, the hit point, the distance and the face normal with the reader (ties excluded), and that no ray overflowed; it also renders an empty tree, a root-only tree, a tree of one voxel and a deserialized sparse tree of depth 12. On the laptop's OpenCL device: 18 views, worst pixel difference 0, worst hit point and distance 6.4e-6, 0 normals off, 0 overflowed rays. `ESVOBridge.castRay` (portal) keeps the traversal tree it builds from an `ESVOOctreeData` per data object (identity, node count, far count and depth), so a view of many rays builds it once; its distance is in the units of the unit cube, the side being 1 and the direction normalized. `leafNode` is the index of the voxel's node and `traversalDepth` its level, the root's children being level 1; an octree whose node indices have gaps is refused. `ESVOCPUTraversal` (package `esvo.cpu`) reads another layout: its own `OctreeNode` with the child mask in bits 0-7 and the child pointer in bits 8-31 of the descriptor, no far table, and a node with no children as a leaf. It does not read `OctreeBuilder` trees, and nothing in `src/main` builds its nodes from one; it is left as it is.
  - Readers closeout (Luciferase-r8jrw). `ESVOOptimizeMode` and `ESVOInspectMode` read a node as `ESVONodeUnified` lays it out (leaf mask in bits 0-7, child mask in 8-15, far flag, 14-bit child pointer, far table of relative offsets). Optimize drops nodes no walk from the root reaches and lays the rest out depth first, rewriting every pointer and the far table to follow its node (it does not consolidate or merge, and says so), and returns the input, with the reason printed, when it cannot (not a tree, far table full); `ESVOOptimizeModeTest` casts 3,000 rays at a block, a sphere and a block with far pointers before and after, and after a file round trip, and finds 0 rays that differ in hit, distance, point or normal. Before, it collapsed a 4,689-node block to 1 node and reported "child index out of bounds". Inspect counts nodes, reachable nodes, interior nodes, voxels and depth by walking from the root (`ESVOTreeShape`) and `ESVOInspectModeTreeTest` compares them with the counts of the input voxels; it reported 4,688 of 4,689 nodes orphaned and 8 invalid pointers on a builder tree before. `ESVOOctreeData.updateStatistics` takes `maxDepth` from that walk (it was ceil(log8 of the node count): 6 for a 200 x 200 x 2 plate of depth 12, which the OpenCL renderer then used as its depth), and the deserializer calls it. `ESVOBuildMode` is not changed here. The kernel `esvo_ray_traversal.cl` keeps one frame per level, enters the pending child the ray reaches first and stops at the nearest voxel; it reports a ray that runs out of stack, where the old stack of 16 pending children dropped them (47 of the rays in the 18 laptop views). `ESVOAmbientMode`: a hit within one voxel diagonal of the vertex's own tangent plane belongs to the vertex's own layer and is skipped, so a flat surface reads 1.0 and a ceiling above it 0.5; `numLevels` below 1 is refused with a message, and a failure in a vertex's computation fails the whole computation (`computeInParallel`) instead of leaving a 0. `DAGBuilder` output is checked against its source tree (`DAGBuilderTreeTest`: the voxels decoded through the child-pointer array are the input voxels, and 4,000 rays per scene cast through a plain front-to-back descent agree with `ESVOTraversal`), and `dag_ray_traversal.cl` was rewritten for the DAG layout: it had decoded the descriptor as an 8-bit mask and a 24-bit pointer, taken `childPtr + octant` as the child with a dummy child-pointer buffer, read rays and wrote results with another stride than the host uses, and returned the first leaf found with t = tMin; `DAGOpenCLRendererBuilderTreeTest` (`RUN_GPU_TESTS=true`) matches the reader on a DAG of a block, a far-pointer block and a sphere from three cameras each (worst hit point 3.0e-6, 0 pixels differ, 0 overflowed). A DAG whose child-pointer array needs more than 16384 entries is refused by `DAGBuilder` with a message naming the 14-bit limit. The browser viewer's two readers run under node on frames built from `OctreeBuilder` and `ESVTBuilder` (`ViewerReadersTreeTest`, `simulation/src/test/resources/web-check/check-viewer.mjs`; skipped, and listed in `.github/ci-gated-tests.json`, where node is not on the PATH): for ESVO the boxes drawn are exactly the input voxels (4,096, 20,000 with far pointers, and 65,536 of 175,616 where the viewer's cap of voxels per region stops it), every node parses to the fields of the Java node, and for ESVT the boxes number the leaves. No case has a non-far child offset of 8192 or more, so the 14-bit width of the ESVO child pointer in `frame-parser.js` is not exercised at its edge. The ESVT readers draw the tetrahedra as octants of their cell, so what the viewer draws for ESVT is a count and a cube, not a surface. The beam path of `raycast_esvt.comp` (`renderFrameWithBeamOptimization`) is approximate: it starts each ray at a conservative distance taken from a coarse grid, and on Mesa it misses 1 of 2,597 and 3 of 1,954 of the reader's hits in the two beam frames of `testTwoRenderersKeepTheirOwnCameras`, which the test allows at 5 percent of the hits (8 at most) and never lights a pixel the reader misses.
- Kernel recompilation with build options is not wired. `DAGOpenCLRenderer.optimizeForDevice()` loads or generates a `WorkgroupConfig` and caches it. It does not recompile the kernel; the call is commented out. `EnhancedOpenCLKernel` supports `compile` and `recompile` with build options, but no renderer uses it yet.
- Beam optimization is in `esvo.gpu.beam`. `StreamCActivationDecision` and `BeamOptimizationGate` decide whether to enable it from a latency and a coherence value. No benchmark result in the repository supports a specific speedup, so this README states none.
- Performance numbers. This README does not quote throughput or speedup figures. The measurement framework (`doc/GPU_PERFORMANCE_MEASUREMENT_FRAMEWORK.md`) describes how to take them.

## Documentation

See `doc/INDEX.md` for the list of documents in `render/doc/`. The main ones:

- `doc/DAG_INTEGRATION_GUIDE.md`: using DAG compression
- `doc/DAG_API_REFERENCE.md`: DAG package API
- `doc/ESVO_DAG_COMPRESSION.md`: design of the DAG compressor
- `doc/PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`: GPU renderer, profiling, and tuning
- `doc/MULTI_VENDOR_GPU_TESTING_GUIDE.md`: vendor test tiers

## References

- Laine and Karras, "Efficient Sparse Voxel Octrees", 2010 (node layout and traversal model)
- Kämpe, Sintorn, Assarsson, "High Resolution Sparse Voxel DAGs", 2013 (DAG compression)

## License

Licensed under AGPL v3.0.
