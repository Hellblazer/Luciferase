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

- ESVT contours are empty. `ESVTBuilder` does not emit contour data. `ESVTComputeRenderer` binds a 4-byte placeholder in its contour buffer until a producer exists (`ESVTComputeRenderer.java`, comment at line 209). Bead `Luciferase-r8jrw`. A producer is not written because the consumers and the input leave three points open: (1) `ESVTTraversal` and `raycast_esvt.comp` intersect a contour with the ray's absolute origin and the plane position scaled by the node's size, while `ESVTContour.intersectRay` documents a ray origin relative to the tetrahedron center, so the frame a contour plane lives in is not fixed; with the absolute frame a plane at the encoded range (about plus or minus 48 times the node size) cannot reach a deep leaf away from the world origin; (2) `ESVTBuilder` takes binary voxels or a `Tetree` of entities, so no surface normal exists to encode, and the ESVO side (`ESVOBuildMode.generateContourMask`) only sets a mask on every third leaf with no contour stream; (3) which of the four faces get a contour and what the plane bounds are for a voxel leaf.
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
