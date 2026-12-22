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

`ESVTCommandLine build -i <model> -o <file.esvt> [-d <max depth>] [-g <grid>] [--no-contours]` reads `.obj`, `.ply`, `.vox` or `.binvox` (by extension) and writes an ESVT tree built by `ESVTBuilder.buildFromVoxels` (contours on by default). The readers are in `com.hellblazer.luciferase.render.model` and use only the JDK; their javadoc cites the format sources and lists what each refuses (bad magic, truncated data, overflowing dimensions or runs, a size over the caps of `ModelLimits`: 1 GiB file, 4M vertices, 8M triangles, 2M set voxels, a binvox dimension of 4096). A `.vox` file is also held to 262,144 scene graph nodes (and hidden layers), 65,536 models and 4,194,304 child references, each kept in memory as it is read. A refusal names the file and the byte offset and the command exits 1; an unsupported extension, a model with no voxels, or a tree that fails `ESVTStructureValidator` or is not a tree also exits 1 and writes no file.

- `.obj` and `.ply` (ascii and binary little endian; big endian is refused by name) are triangle meshes, voxelized at `-g/--grid` voxels along the longest side: the bounding box is mapped into the grid with one scale (aspect kept), and every voxel whose closed box a triangle touches is set (Akenine-Moller triangle-box separating axis test, in double precision with a 1e-6 voxel tolerance, so the result is conservative; `TriangleVoxelizerTest` checks it against a Sutherland-Hodgman clip of each triangle by each box, on seeded random triangles, in both directions: 0 missing and 0 extra beyond 1e-4 of a voxel in 400 triangles). A mesh gives a shell: the inside of a closed mesh is not filled. The scan of a triangle runs along each row between the triangle's edges, not over its projected bounding box, and the cells scanned over all triangles are counted against a budget of 200 million, so a mesh of one triangle repeated is refused (naming `-g/--grid`) and not run for as long as the repeats say.
- `.vox` (MagicaVoxel, versions 150 and 200) and `.binvox` (versions 1 and 2) are voxel files and keep their own resolution; `-g/--grid` does not apply to them. A voxel file is a solid, as stored. A `.vox` scene graph (nTRN, nGRP, nSHP, LAYR) is applied for frame 0, hidden transforms and layers skipped; without one, the models are unioned. Color, material and animation frames are ignored.
- No axis conversion is made: the x, y and z of the file are the x, y and z of the tree. Formats and tools differ in which axis is up (MagicaVoxel is z-up, many OBJ files are y-up), so a model comes out in the orientation its coordinates give it.
- `-d/--depth` is the depth you get. Each voxel is a box, and the builder marks every leaf tetrahedron of that depth whose interior meets the box (`ESVTVoxelOverlap`: the 25-axis separating test, in double precision, touching is not meeting, checked against a convex-polytope oracle on 3,000 seeded random cases and on the lattice of real level-1 tetrahedra against boxes that touch them at faces, edges and vertices). The tree is found top down, each node keeping only the voxels that meet it, so the cost is the leaves it makes: a voxel covers a bounded number of tetrahedra at any depth, and a sphere shell at grid 40 gives 5,244 leaves at depth 4 (0.16 s), 26,396 at 5, 161,224 at 6 (0.66 s) and 1,043,672 at 7 (3.1 s), about 6 times more per level; depth 8 is over 3 million. A build that would pass `ESVTBuilder.DEFAULT_MAX_LEAVES` (3,000,000) is built at the deepest depth that fits, and the command says so on standard error, also under `-q` (`esvt build: -d/--depth 12 needs more than 3000000 leaf tetrahedra at grid 40; built at depth 7. A lower -g/--grid lets a deeper tree fit.`). The default depth, 12, is therefore always lowered at the grids a model is voxelized at; `ESVTBuilder.buildFromVoxels` itself throws `TreeTooLargeException` past the budget. Before this the builder put each voxel, as a point, in the one leaf it fell in, and leaves smaller than the voxel spacing left holes (55 percent of the rays through a shell at depth 7); the depth was capped to hide that, and the cap fattened the model (8,768 hits for 6,960 analytic rays).
- Where the model lands: the grid, a cube whose side is the longest side of the model, fills 0.1 to 0.9 of the unit cube, scaled uniformly, and the model sits at the low corner of the grid on every axis (it is not centred on its shorter axes). World coordinate `w` in a model of longest side `L` is `0.1 + 0.8 w / L` on each axis; the ESVO build is simpler: voxel `(i, j, k)` is the box `[i, i + 1] / 2^depth` from the corner of the unit cube, no scaling.
- Measured on a sphere (radius 3, 24 stacks and 48 slices, as a mesh and as the voxels of it), CPU rays from six directions, 48 x 48 each (`ESVTRealBuildTest`; the OBJ, both PLYs, the BINVOX and the VOX give the same tree, node for node): rays through the inscribed ball (0.985 of the radius) that miss: 0 in every case; a hit is never farther from the sphere than `sqrt(3) * (pitch + leaf) + 0.0034` (pitch is the voxel, 0.8 / grid of the cube). Grid 40, depth 6: 161,224 leaves, 8,240 hits for 6,960 analytic ones, farthest hit 0.0517 from the surface (bound 0.0651). Grid 40, depth 5: 26,396 leaves, 8,612 hits, 0.0670 (0.0922). Grid 24, depth 6: 220,620 leaves, 8,680 hits, 0.0651 (0.0882). Grid 24, depth 5: 34,128 leaves, 8,922 hits, 0.0761 (0.1153). A hit is a few pitches past the true surface because a leaf is a tetrahedron of a cell around the voxel box. Contours put the hits 5.3 percent closer to a radius-14 voxel ball on average at depth 5 (0.0193 against 0.0204, leaf 0.031); they were 17 percent closer when the leaf was only the point's.
- An asymmetric solid, hand-computed (`ESVTSolidOracleTest`, `ESVOSolidOracleTest`): two boxes, 10 x 6 x 4 and 2 x 2 x 2 on one end of its top, as a mesh (OBJ, ASCII PLY, binary PLY) and as voxels (BINVOX, VOX 150, and a VOX 200 whose scene graph rotates a stored model with `_r 105` and a translation), through both build commands: 24 rays along all three axes in both directions (16 hits and 8 misses by hand, among them the ray that meets the block's far face at 2 and not the main box's at 10), over 6 inputs, so 144 ray cases for each tool, 0 disagreements. Hits are within one leaf of the stored face (and one voxel for a mesh), and each miss is at least 0.5 units from the edge of the solid.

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
  - What this does and does not do. A tree built from voxels now covers the whole cube. The tree has a cube root at node 0 (type 6, `ESVTNodeUnified.CUBE_ROOT_TYPE`, `ESVTData.rootType() == 6`) whose child slot k is the type-k root tetrahedron, and below that every node is a Bey child; each leaf is the tetrahedron its voxels are in, with its own cell, level and type. Before this, the readers drew only the Bey descendants of the type-0 root simplex (one sixth of the unit cube) and the builder re-located each leaf at its cell anchor, which gave every leaf type 1, so 916 of 956 leaves that hold voxels in the sphere scene (radius 14 on a 64 grid, depth 5) were drawn outside their cell, and 1322 of 1352 in the block scene. The builder log and `ESVTBuilder.leavesDrawnElsewhere()` now report 0 for both. On the sphere scene the CPU reader's hits are within `sqrt(3) * (voxel + leaf edge)` of the analytic sphere from four directions, and contours put the hit points 5.3 percent closer to it on average (0.0193 against 0.0204, leaf edge 0.031; 17 percent before the leaves covered the voxel boxes). The OpenCL kernel reproduces every CPU hit, at the same point, on the voxel-built sphere and block, plain and contoured, from eight cameras, among them three whose centre rays lie in the plane x = z that two root tetrahedra share and one inside the solid, where every ray starts inside a leaf (see `ESVTGPUCPUParityTest`, run with `RUN_GPU_TESTS=true`; before the barycentric bounds got a shared tolerance of 1e-5 the kernel missed 2 to 13 of 116 to 236 CPU hits in each of the views whose centre rays lie in the plane x = z). The CPU reader, the kernel and the shader take a ray that starts inside a tetrahedron as a hit at t = 0, and all three use the same tolerance. `ESVTBuilder.build(Tetree)` writes the cube root too. Files whose node 0 has type 0-5 are the older single-root form: they still load, the CPU reader reads them as before and they still draw only one sixth of the cube. The kernel and the shader now use the CPU reader's Bey vertex order and the real parent vertices, so their pictures of such files change, towards the CPU reader's. A single root of type 1, 3 or 5 takes its vertices from `Constants.SIMPLEX_STANDARD`, which lists them in a different order from `Tet.coordinates()`, so its descendants are not the lucien tetrahedra; the three readers agree with each other on it, and no builder has written one (the older builder always wrote type 0). The file format did not change (the header already stores `rootType`). `ESVTMemoryOptimizer`, `ESVTCoalescingOptimizer`, `ESVTOptimizationPipeline` and the `optimize` command reorder sibling blocks (a node's children, which the format keeps consecutive and in slot order) and rewrite every child pointer, far pointer and per-leaf voxel coordinate to follow its node, so an optimized tree casts the same rays as the input: `ESVTOptimizerPointerTest` casts 9216 rays from four cameras at a voxel sphere (6,871 nodes), a voxel block (12,503 nodes) and a sphere of radius 20 voxels of 134,059 nodes that needs far pointers, through each optimizer and the pipeline, and finds 0 rays that differ in hit, t, point, tetrahedron type, slot, faces, depth or normal; the leaf tetrahedra with their contours and voxels, `ESVTStructureValidator` in strict mode and a serialization round trip agree too. Node 0 stays first, no padding node is added, and input whose pointers do not form a tree is returned as it is. The memory optimizer lays blocks out depth first and the coalescing optimizer breadth first; both keep a block inside one 64 byte line where a ready block can take its place (sphere: 793 of 1,003 blocks across a line in the builder's layout, 164 after the memory optimizer and 124 after the coalescing one; a solid tree is nearly all full 8-node blocks, which can only be exchanged for one another, so the large sphere keeps 7,783 of 18,679 under the memory optimizer and 84 under the coalescing one). The default pipeline (`ESVTOptimizationPipeline.createDefaultPipeline()`, and the `optimize` command) runs coalescing, bandwidth, memory, traversal, so the tree it returns is laid out depth first (the owner's choice of 2026-12-20; each layout stage lays the tree out from its structure, so the last one decides). `createBreadthFirstPipeline()` and `esvt optimize --layout breadth-first` end breadth first. `esvt optimize` exits 1 when any stage failed (the output file is still written, and the failed stage's input went on unchanged). Neither can group nodes by tetrahedron type, which the format forbids. What a layout does to a traversal is measured as the distinct 64 byte lines of the node array that the CPU reader touches per ray (`ESVTLineMeasure`; 4 cameras, 48 x 48 rays each; the far-pointer table is counted apart). Over all rays / over the rays that hit, with the far-table lines per ray in brackets: sphere (6,871 nodes) builder 4.033 / 6.726, depth first 3.812 / 6.956, breadth first 3.395 / 7.002; block (12,503 nodes) builder 3.707 / 6.806, depth first 3.624 / 6.881, breadth first 3.575 / 7.053; large sphere (134,059 nodes) builder 7.210 / 10.474 (0.672), depth first 6.915 / 10.140 (0.675), breadth first 6.704 / 10.455 (0.190; 12,617 far entries against 4). Depth first without the line rule is the builder's layout. So neither layout beats the builder's on every scene: both touch fewer lines over all rays, on the rays that hit the depth-first layout touches 3.4 and 1.1 percent more lines on the sphere and the block and 3.2 percent fewer on the large sphere, and the breadth-first layout touches 4.1 and 3.6 percent more on the sphere and the block and 0.2 percent fewer on the large sphere while reading the far table in 0.28 times as many lines. The CPU reader fetches one child per step, so a block inside one line does not save a fetch by itself, and no GPU measurement of either layout exists. `ESVTBandwidthOptimizer` and `ESVTTraversalOptimizer` leave the nodes as they are. No ESVT optimizer step reports an improvement factor: the pipeline report carries 1.0 for every stage, and the `optimize` command prints the counts and the lines per ray above, before and after, and for each stage whether the layout changed, was left as it is (with the reason: not a tree, far table full) or failed. OpenCL against the CPU reader on the optimized trees (`ESVTGPUCPUParityTest`, `RUN_GPU_TESTS=true`) passes when the kernel reproduces at least 98 percent of the CPU's hits and reports at most 2 percent more (at least 1); on the laptop it reproduced every CPU hit with none extra in 36 of 36 scene, optimizer and camera cases.
  - GLSL. `raycast_esvt.comp` has the same cube root, a private vertex stack that restores the parent's vertices on the way up, and the CPU reader's Bey vertex order. It is compiled by glslang (`validate-shaders`) and by Mesa (the gating `gl-software` step of `mesa-software-test`). The best-effort step of that job runs `ESVTGPUIntegrationTest`, whose `testCubeRootShaderLitPixelsMatchTheCpuReader` renders a voxel-built sphere on llvmpipe (GL 4.5) from five cameras (one in the plane x = z, one inside the sphere) and compares the lit pixels with the CPU reader's hits for the same camera; it passes when the shader misses at most 0.1 percent of the CPU's hits (8 pixels at least) and lights at most as many extra, and logs `SHADER_PARITY` lines with the counts and the maxima over the cameras (0 and 0 on Mesa 26.2.4). `ESVTComputeRenderer` binds its camera block and render-flags block each frame, as `ComputeShaderRenderer` does: they were bound once in `initialize()`, so a renderer created after it redirected its next frame (`ESVTGPUIntegrationTest.testTwoRenderersKeepTheirOwnCameras` draws ESVT, ESVT and ESVO renderers that are alive together; without the rebind the first two lit 0 of 2597 and 0 of 1954 reader hits). Running it found two defects that predate the cube root: `isValid` tested bit 31 of the child descriptor (the top bit of the child pointer), so the shader rejected the root of every builder tree and drew nothing, and `ESVTComputeRenderer` wrote the camera matrices row by row into a column-major `mat4`, so the shader unprojected every pixel to the wrong ray. Both are fixed. The test is not run on this laptop (GL 4.1; the shader needs 4.3). The same test ran in a Linux arm64 container on it, under Mesa 26.2.4 llvmpipe, GL 4.5, and lit every pixel the CPU hits and no other, from all five cameras. The step is best-effort, so a failure there does not fail the build.
- ESVO compute shader, CPU reader and builder (Luciferase-r8jrw). `raycast.comp`, driven by `ComputeShaderRenderer`, drew no picture before this: it had no hit flag and no miss colour, so a miss showed an arbitrary normal, and behind that its traversal was wrong in four places. `t_max` used the entry expression of `t_min` (the exit is at coordinate 0 of the mirrored frame, as in `ESVOTraversal`), so the span was empty for every ray; the stack was written at a depth counter and read at the scale; the POP step ran the CUDA bit tricks on positions in [0,1) where they need [1,2), so a ray that left a voxel lost the voxels behind it; and the ray direction was normalized while the span is clamped to t <= 1, so a camera more than a unit from the octree saw nothing. The ray now runs from the pixel's point on the near plane to its point on the far plane, which is what the clamp assumes. The shader no longer calls `sign()` (it returned 0 for a zero component; the sign is chosen by a ternary), and it has no unused `ray.tmax`. `ComputeShaderRenderer.renderFrame` also binds its own camera block each frame: binding 2 is global GL state, so a second renderer's `initialize()` redirected the first renderer's shader to the second one's camera (found when the 32 x 32 views ran after the 128 x 128 ones).
  - The matrices. `ComputeShaderRenderer.putMatrixInBuffer` wrote vecmath's fields row by row into a column-major std140 `mat4`, so this change alters every ESVO render whose matrices are not symmetric (a view or projection matrix never is). Callers pass vecmath matrices, with the translation in column 3 (`m03`, `m13`, `m23`). Only tests call `ComputeShaderRenderer`; no production code does.
  - The reader. `ESVOTraversal.castRay` reads the `ESVONodeUnified` layout directly: bits 0-7 are the leaf mask (a set bit is a leaf voxel), bits 8-15 the child mask, bit 16 the far flag, bits 17-30 the child pointer (an offset from the node, or an index into the far-pointer table when the far flag is set) and bit 31 the valid flag. The child in slot c is at `node + offset + popcount(childMask & ((1 << c) - 1))`, as `ESVONodeUnified.getChildIndex` computes. It is adapted from `Raycast.inl`, not a line-for-line port: the traversal is in [0,1) where the reference runs in [1,2), the mask polarity is the opposite of the reference's non-leaf mask, and a child slot counts every sibling that exists. `ESVOTraversal.castRay(ray, tree)` takes an `ESVOTraversal.Tree` (`Tree.of(octreeData)` pairs the nodes with the far-pointer table). It had the same POP defect as the shader and no branch that hit a leaf voxel, so it returned 0 hits on the unit cube; both are fixed. Its hit carries the normal of the face the hit point is nearest to, which the shader writes as its colour. `ESVONode.resolveFarPointer` was wrong under any convention and is deleted; the earlier text of this change said the reader followed the CUDA absolute pointers, which was also wrong (the reference's pointers are relative).
  - The builder. `OctreeBuilder` numbered the children of a node in `HashMap` order, so a reader following `ESVONodeUnified.getChildIndex` found 2048 of 4096 block voxels missing and 1848 that were not there. The root is node 0 (the builder throws if no node has key 0), the children of a node take consecutive indices in octant order, and the groups of children are laid out depth first. A level-by-level layout puts a node a whole level's width from its children: a 64 x 64 x 64 block at depth 6 (299593 nodes) then needed 16384 or more far pointers and the builder threw, because the far-pointer index holds 14 bits. The depth-first layout needs 39 for that block (26 for the block [4,60)^3). The limit that remains is 16383 far pointers per tree; a node needs one only when the subtrees of its earlier siblings hold more than 16383 nodes. The builder also sets `maxDepth`, `leafCount` and `internalCount` on the tree it returns: they were 0, which the browser viewer reads as a depth of 0 and draws the region as one box.
  - Tests. `ESVTGPUIntegrationTest.testEsvoShaderLitPixelsMatchTheCpuHits` lives in that class because the best-effort Mesa step selects it. It renders the unit cube, a voxel block, a voxel sphere and a depth-6 block that needs far pointers, from four cameras each (one 4.2 from the target; three for the far block), the sphere also at 32 x 32 and 16 x 16 where a pixel is wider than a leaf voxel and the size stop acts, and from cameras inside the octree (in empty space and inside the solid). It compares the lit pixels and the colour of each with the reader's hits and normals, and in the views whose pixels are narrower than a voxel with an analytic ray-box test; it passes when the shader misses at most 0.1 percent of the reader's hits (8 pixels at least), lights at most as many extra, and the colours and the reader's normals differ on at most as many, and logs `ESVO_PARITY` lines with the maxima over the 23 views (on Mesa 26.2.4: 0 hits missed, 0 extra, 2 colours differing, 0 reader normals off the analytic face, 0 reader hits off the boxes). The two pixels whose colours differ enter 0.000005 voxel from a voxel edge, where the nearest face of the voxel is a tie. The reader used to clamp the hit point by EPSILON before it took the nearest face and the shader does not; the reader takes the normal from the unclamped point now, which cleared the five pixels the earlier threshold of 2 percent hid. `ESVOTraversalLeafHitTest` and `ESVOModesTreeTest` cover the reader on hand-built nodes (a far pointer through the table, a far pointer the table does not have) and on builder trees; `OctreeBuilderLayoutTest` decodes builder trees, one with far pointers, through `getChildIndex`. The step is best-effort, as for ESVT.
  - Consumers of the builder and the reader. `RegionBuilder` (simulation) and `ESVOBridge` (portal) call `OctreeBuilder.buildFromVoxels`; the browser viewer's ESVO path (`voxel-renderer.js` over `frame-parser.js`) reads the payload `SerializationUtils.serializeESVO` writes; `DAGBuilder` decodes with `getChildIndex`, so it read wrong children of a builder tree before; `ESVOBenchmarkMode` and `ESVOAmbientMode` call `ESVOTraversal.castRay`. The benchmark mode converted nodes with a layout of its own and the ambient-occlusion mode used eight nodes with child mask 0, so every AO ray hit at the root; both now read a tree in the one layout (the AO mode builds it with `OctreeBuilder` from the voxels its triangles' vertices fall in), and `ESVOModesTreeTest` checks that a ray missing the octree misses in each. An ESVO file serialized before this change holds the old numbering and must be rebuilt; nothing detects one.
  - Second pass (Luciferase-r8jrw). Ambient occlusion: `ESVOAmbientMode` started every ray inside the voxel of its own vertex, so every value was 0. A ray now starts one voxel diagonal from the vertex along its direction and ends at the radius; the value is 1 minus the share of the cosine-weighted hemisphere rays that meet a voxel of the tree (level 3 here, built from the voxels the triangles' vertices fall in). A radius no longer than the diagonal (0.2165 at level 3) leaves no ray and gives 1, and the mode prints a warning. The default radius is 0.5 now (`ESVOAmbientMode`, `ESVOCommandLine`; it was 0.1, which is less than the diagonal and would give 1 everywhere). `ESVOModesTreeTest` checks the values against a hand count: a vertex at x = 0.25 beside a wall at x = 0.5, four rays, radius 0.4, gives 0.5. `ESVOTraversal` throws `IllegalStateException` naming the node and the slot when a child index is out of the array, not after its parent, or a far-table entry is negative, as `ESVTTraversal` does. `OctreeBuilder.buildFromVoxels(voxels, depth)` takes the far-pointer cap from `MAX_FAR_POINTERS` (16383; no tree that needs that many has been built, and the overflow message is tested with a smaller cap through the package-private overload).
  - The other readers of the builder's layout. `StackBasedRayTraversal.traverse` (the portal's `ESVOBridge.castRay`, used by `OctreeInspectorApp`) read a builder tree wrongly: it took a node's children at `8 * node + 1 + rank` whatever its child pointer said, counted a node with no children as a hit, and took the octant at every depth against the centre of the unit cube. A `MultiLevelOctree` made from `ESVOOctreeData` now keeps its `ESVOTraversal.Tree` and `traverse` casts through the reader above (an empty tree is a miss; node indices with gaps keep the old model; the synthetic `MultiLevelOctree(int)` is unchanged). `StackBasedRayTraversalBuilderTreeTest` and three `ESVOBridgeTest` cases check hits, distances and entry faces against the analytic box, with and without far pointers. `esvo_ray_traversal.cl` read the child pointer, the far table and the masks as the builder writes them, but counted a node a hit only when its contour pointer was not 0, and the builder writes contour pointer 0 on every node: it hit nothing (0 of 2604 to 4096 reader hits in each of 6 views). It treats a node with no children and the leaf mask 0xFF as a voxel now; `ESVOOpenCLRendererBuilderTreeTest` (`RUN_GPU_TESTS=true`) renders a block, a block with 26 far pointers and a sphere from three cameras each on the laptop's OpenCL device and reproduces every reader hit with none extra (9 of 9 views). `ESVOCPUTraversal` (package `esvo.cpu`) reads another layout: its own `OctreeNode` with the child mask in bits 0-7 and the child pointer in bits 8-31 of the descriptor, no far table, and a node with no children as a leaf. It does not read `OctreeBuilder` trees, and nothing in `src/main` builds its nodes from one; it is left as it is.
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
