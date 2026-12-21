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

`ESVTCommandLine build -i <model> -o <file.esvt> [-d <max depth>] [-g <grid>] [--no-contours]` reads `.obj`, `.ply`, `.vox` or `.binvox` (by extension) and writes an ESVT tree built by `ESVTBuilder.buildFromVoxels` (contours on by default). The readers are in `com.hellblazer.luciferase.render.model` and use only the JDK; their javadoc cites the format sources and lists what each refuses (bad magic, truncated data, overflowing dimensions or runs, a size over the caps of `ModelLimits`: 1 GiB file, 4M vertices, 8M triangles, 2M set voxels, a binvox dimension of 4096). A refusal names the file and the byte offset and the command exits 1; an unsupported extension, a model with no voxels, or a tree that fails `ESVTStructureValidator` or is not a tree also exits 1 and writes no file.

- `.obj` and `.ply` (ascii and binary little endian; big endian is refused by name) are triangle meshes, voxelized at `--grid-resolution` voxels along the longest side: the bounding box is mapped into the grid with one scale (aspect kept), and every voxel whose closed box a triangle touches is set (Akenine-Moller triangle-box separating axis test, in double precision with a 1e-6 voxel tolerance, so the result is conservative). Surface only: the inside of a closed mesh is not filled.
- `.vox` (MagicaVoxel, versions 150 and 200) and `.binvox` (versions 1 and 2) are voxel files and keep their own resolution; `--grid-resolution` does not apply to them. A `.vox` scene graph (nTRN, nGRP, nSHP, LAYR) is applied for frame 0, hidden transforms and layers skipped; without one, the models are unioned. Color, material and animation frames are ignored.
- `--max-depth` is a maximum. The builder puts each voxel, as a point, in the one leaf it falls in, so a leaf much smaller than the voxel spacing leaves holes that rays pass through (a sphere shell at grid 40 loses 55 percent of the rays through it at depth 7, 12 at depth 6, 1 at depth 5, none at depth 4). The build uses the smaller of `--max-depth` and the deepest level whose leaf is at least two voxel spacings wide (`ESVTBuildMode.effectiveDepth`: 4 at grid 40, 5 at 64, 7 at 256), and prints when it lowered the depth.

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
  - What this does and does not do. A tree built from voxels now covers the whole cube. The tree has a cube root at node 0 (type 6, `ESVTNodeUnified.CUBE_ROOT_TYPE`, `ESVTData.rootType() == 6`) whose child slot k is the type-k root tetrahedron, and below that every node is a Bey child; each leaf is the tetrahedron its voxels are in, with its own cell, level and type. Before this, the readers drew only the Bey descendants of the type-0 root simplex (one sixth of the unit cube) and the builder re-located each leaf at its cell anchor, which gave every leaf type 1, so 916 of 956 leaves that hold voxels in the sphere scene (radius 14 on a 64 grid, depth 5) were drawn outside their cell, and 1322 of 1352 in the block scene. The builder log and `ESVTBuilder.leavesDrawnElsewhere()` now report 0 for both. On the sphere scene the CPU reader's hits are within 1.5 leaf edges of the analytic sphere from five directions, and contours put the hit points 17 percent closer to it on average (0.0071 against 0.0086, leaf edge 0.031). The OpenCL kernel reproduces every CPU hit, at the same point, on the voxel-built sphere and block, plain and contoured, from eight cameras, among them three whose centre rays lie in the plane x = z that two root tetrahedra share and one inside the solid, where every ray starts inside a leaf (see `ESVTGPUCPUParityTest`, run with `RUN_GPU_TESTS=true`; before the barycentric bounds got a shared tolerance of 1e-5 the kernel missed 2 to 13 of 116 to 236 CPU hits in the plane views). The CPU reader, the kernel and the shader take a ray that starts inside a tetrahedron as a hit at t = 0, and all three use the same tolerance. `ESVTBuilder.build(Tetree)` writes the cube root too. Files whose node 0 has type 0-5 are the older single-root form: they still load, the CPU reader reads them as before and they still draw only one sixth of the cube. The kernel and the shader now use the CPU reader's Bey vertex order and the real parent vertices, so their pictures of such files change, towards the CPU reader's. A single root of type 1, 3 or 5 takes its vertices from `Constants.SIMPLEX_STANDARD`, which lists them in a different order from `Tet.coordinates()`, so its descendants are not the lucien tetrahedra; the three readers agree with each other on it, and no builder has written one (the older builder always wrote type 0). The file format did not change (the header already stores `rootType`). `ESVTMemoryOptimizer`, `ESVTCoalescingOptimizer`, `ESVTOptimizationPipeline` and the `optimize` command reorder sibling blocks (a node's children, which the format keeps consecutive and in slot order) and rewrite every child pointer, far pointer and per-leaf voxel coordinate to follow its node, so an optimized tree casts the same rays as the input: `ESVTOptimizerPointerTest` casts 9216 rays from four cameras at a voxel sphere (5,511 nodes), a voxel block (8,574 nodes) and a block of 219,406 nodes that needs far pointers, through each optimizer and the pipeline, and finds 0 rays that differ in hit, t, point, tetrahedron type, slot, faces, depth or normal; the leaf tetrahedra with their contours and voxels, `ESVTStructureValidator` in strict mode and a serialization round trip agree too. Node 0 stays first, no padding node is added, and input whose pointers do not form a tree is returned as it is. The memory optimizer lays blocks out depth first and the coalescing optimizer breadth first; both keep a block inside one 64 byte line where a ready block can take its place (sphere: 576 of 958 blocks across a line in the builder's layout, 27 after the memory optimizer and 48 after the coalescing one). The default pipeline (`ESVTOptimizationPipeline.createDefaultPipeline()`, and the `optimize` command) runs coalescing, bandwidth, memory, traversal, so the tree it returns is laid out depth first (the owner's choice of 2026-12-20; each layout stage lays the tree out from its structure, so the last one decides). `createBreadthFirstPipeline()` and `esvt optimize --layout breadth-first` end breadth first. `esvt optimize` exits 1 when any stage failed (the output file is still written, and the failed stage's input went on unchanged). Neither can group nodes by tetrahedron type, which the format forbids. What a layout does to a traversal is measured as the distinct 64 byte lines of the node array that the CPU reader touches per ray (`ESVTLineMeasure`; 4 cameras, 48 x 48 rays each; the far-pointer table is counted apart). Over all rays / over the rays that hit, with the far-table lines per ray in brackets: sphere (5,511 nodes) builder 4.115 / 7.217, depth first 3.512 / 7.317, breadth first 3.510 / 7.574; block (8,574 nodes) builder 3.502 / 6.804, depth first 3.454 / 6.892, breadth first 3.332 / 7.069; large block (219,406 nodes) builder 18.235 / 32.929 (0.822), depth first 17.018 / 31.048 (0.710), breadth first 17.135 / 32.171 (2.347; 14,491 far entries against 16). Depth first without the line rule is the builder's layout. So neither layout beats the builder's on every scene: both touch fewer lines over all rays, on the rays that hit the depth-first layout touches 1.4 and 1.3 percent more lines on the sphere and the block and 5.7 percent fewer on the large block, and the breadth-first layout touches 4.9 and 3.9 percent more on the sphere and the block and 2.3 percent fewer on the large block while reading the far table in 2.9 times as many lines. The CPU reader fetches one child per step, so a block inside one line does not save a fetch by itself, and no GPU measurement of either layout exists. `ESVTBandwidthOptimizer` and `ESVTTraversalOptimizer` leave the nodes as they are. No ESVT optimizer step reports an improvement factor: the pipeline report carries 1.0 for every stage, and the `optimize` command prints the counts and the lines per ray above, before and after, and for each stage whether the layout changed, was left as it is (with the reason: not a tree, far table full) or failed. OpenCL against the CPU reader on the optimized trees (`ESVTGPUCPUParityTest`, `RUN_GPU_TESTS=true`) passes when the kernel reproduces at least 98 percent of the CPU's hits and reports at most 2 percent more (at least 1); on the laptop it reproduced every CPU hit with none extra in 36 of 36 scene, optimizer and camera cases.
  - GLSL. `raycast_esvt.comp` has the same cube root, a private vertex stack that restores the parent's vertices on the way up, and the CPU reader's Bey vertex order. It is compiled by glslang (`validate-shaders`) and by Mesa (the gating `gl-software` step of `mesa-software-test`). The best-effort step of that job runs `ESVTGPUIntegrationTest`, whose `testCubeRootShaderLitPixelsMatchTheCpuReader` renders a voxel-built sphere on llvmpipe (GL 4.5) from five cameras (one in the plane x = z, one inside the sphere) and compares the lit pixels with the CPU reader's hits for the same camera; it passes when the shader lights at least 98 percent of the CPU's hits and no more than 2 percent extra, and logs `SHADER_PARITY` lines with the counts. Running it found two defects that predate the cube root: `isValid` tested bit 31 of the child descriptor (the top bit of the child pointer), so the shader rejected the root of every builder tree and drew nothing, and `ESVTComputeRenderer` wrote the camera matrices row by row into a column-major `mat4`, so the shader unprojected every pixel to the wrong ray. Both are fixed. The test is not run on this laptop (GL 4.1; the shader needs 4.3). The same test ran in a Linux arm64 container on it, under Mesa 26.2.4 llvmpipe, GL 4.5, and lit every pixel the CPU hits and no other, from all five cameras. The step is best-effort, so a failure there does not fail the build.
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
