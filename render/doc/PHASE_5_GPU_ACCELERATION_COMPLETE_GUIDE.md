# Phase 5: GPU Acceleration Guide

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

This guide covers the OpenCL ray renderer for DAG octrees (`DAGOpenCLRenderer`), the profiling and beam-activation helpers around it, and the GPU tuning path. Method signatures are in `PHASE_5_TECHNICAL_REFERENCE.md`. Checks were made against the source tree on 2026-12-16.

"Phase 5" is a plan label. The code is organized by function: `esvo.gpu`, `esvo.gpu.beam`, `esvo.gpu.profiler`, `sparse.gpu`.

## Components

| Area | Package | Main types |
|------|---------|-----------|
| Renderer | `esvo.gpu` | `DAGOpenCLRenderer`, `ESVOOpenCLRenderer`, `ESVTOpenCLRenderer` |
| Base class | `sparse.gpu` | `AbstractOpenCLRenderer` (context, buffers, ray generation, kernel launch) |
| Kernel wrapper | `sparse.gpu` | `EnhancedOpenCLKernel` (compile and recompile with build options) |
| Device detection | `esvo.gpu`, `sparse.gpu` | `GPUVendorDetector`, `GPUVendor`, `GPUCapabilities` |
| Vendor flags | `esvo.gpu` | `VendorKernelConfig` |
| Tuning | `sparse.gpu` | `GPUAutoTuner`, `WorkgroupConfig`, `GPUTuningProfileLoader`, `OccupancyCalculator`, `DynamicTuner` |
| Beam (ray batching) | `esvo.gpu.beam` | `RayCoherenceAnalyzer`, `BeamTree`, `BeamTreeBuilder`, `BeamKernelSelector`, `BeamOptimizationGate`, `StreamCActivationDecision` |
| Profiling | `esvo.gpu.profiler` | `GPUPerformanceProfiler`, `PerformanceMetrics`, `PerformanceReport`, `CoherenceProfiler`, `StreamCActivationDecision` |

Two classes are named `StreamCActivationDecision`: one in `esvo.gpu.beam` (a two-threshold evaluator) and one in `esvo.gpu.profiler` (a decision over profiling reports). They are separate classes with separate inputs.

## Rendering

`AbstractOpenCLRenderer` owns the frame lifecycle. `DAGOpenCLRenderer` specializes it.

```java
import com.hellblazer.luciferase.esvo.gpu.DAGOpenCLRenderer;
import javax.vecmath.Vector3f;

if (!AbstractOpenCLRenderer.isOpenCLAvailable()) {
    return;
}

var renderer = new DAGOpenCLRenderer(1024, 768);
renderer.initialize();                              // compiles the kernel, creates buffers
renderer.uploadData(dagOctreeData);                 // a DAGOctreeData
renderer.renderFrame(new Vector3f(0, 0, -2),        // camera position
                     new Vector3f(0, 0, 0),         // look-at point
                     45.0f);                        // field of view, degrees
var image = renderer.getOutputImage();              // ByteBuffer, frame pixels
renderer.dispose();
```

The two-argument constructor caches tuning results in `~/.cache/luciferase/gpu-tuning` (`DAGOpenCLRenderer.java`, line 99). The three-argument constructor `DAGOpenCLRenderer(int width, int height, String cacheDirectory)` takes another directory, and the tests use it. `renderFrame` also has an overload that takes view and projection matrices.

Each frame generates rays on the CPU, uploads them, runs the kernel, and reads back the results. `LOCAL_WORK_SIZE` is 64 and each ray uses 8 floats (`RAY_SIZE_FLOATS`); each result uses 4 floats (`RESULT_SIZE_FLOATS`).

### Kernel selection

Two kernels handle the DAG: the single-ray `rayTraverseDAG` and the batch `rayTraverseDAGBatch`, both in `src/main/resources/kernels/dag_ray_traversal.cl`. `DAGOpenCLRenderer` chooses between them:

1. Every `coherenceSampleInterval` frames, the renderer reads the ray buffer back and builds `ESVORay` and `Ray` arrays.
2. `RayCoherenceAnalyzer.analyzeCoherence(rays, dag)` returns a score.
3. A `BeamTree` is built with a coherence threshold of 0.3. `BeamKernelSelector` returns `BATCH` or `SINGLE_RAY`.
4. If the tree build fails, the renderer falls back to a score of 0.5 or more for `BATCH`.

`isBeamOptimizationEnabled()` reports whether the batch kernel is in use. `getBeamTree()` and `getBeamKernelMetrics()` expose the last decision.

`StreamCActivationDecision` (the `esvo.gpu.beam` class) is constructed by `initializeCoherenceAnalysis()` but is not consulted in the frame path. `BeamOptimizationGate` is imported but not called from `DAGOpenCLRenderer`. Treat both as available helpers, not as the switch that turns beam mode on.

## Tuning

`DAGOpenCLRenderer.optimizeForDevice()` detects the device and picks a `WorkgroupConfig` in this order:

1. A cached configuration from `GPUAutoTuner.loadFromCache()`.
2. A profile from `GPUTuningProfileLoader.loadProfileForDevice(caps)`. The profiles are JSON files in `src/main/resources/tuning/` (AMD, Apple, Intel, NVIDIA) and `gpu-tuning-profiles.json`. If a profile is found, it is cached.
3. `GPUAutoTuner.selectOptimalConfigFromProfiles()`, then cached.

The result is available from `getTuningConfig()`: a record with `workgroupSize`, `maxTraversalDepth`, `expectedOccupancy`, `expectedThroughput`, and `notes`.

**The tuned configuration is not applied to the kernel.** `optimizeForDevice()` ends with a comment: kernel recompilation with build options "requires gpu-support framework enhancement". The renderer keeps the default kernel build. `buildOptionsForDAGTraversal()` returns the option string a recompile would use (for example `-DDAG_TRAVERSAL=1 -DABSOLUTE_ADDRESSING=1 -DMAX_DEPTH=...`), but nothing compiles with it yet. `EnhancedOpenCLKernel.recompile(source, entryPoint, buildOptions)` is the mechanism, and it is tested, but it is not wired to the renderer.

`GPUAutoTuner.autoTune()` returns an `AutoTuneResult(config, buildOptions)` and `generateBuildOptions(config)` builds the option string. Neither is called from `optimizeForDevice()`.

## Vendors

`GPUVendorDetector` reads the OpenCL device name and vendor string through `getInstance()`, `getVendor()`, `getDeviceName()`, and `getCapabilities()`. `GPUVendor` has five values: `NVIDIA`, `AMD`, `INTEL`, `APPLE`, `UNKNOWN`. Keyword matching is in `GPUVendor.fromString`.

`VendorKernelConfig.forDetectedGPU()` or `forVendor(vendor)` produces `#define` lines, source workarounds, and compiler flags:

- `applyPreprocessorDefinitions(source)` prepends vendor `#define`s.
- `applyWorkarounds(source)` rewrites kernel source for known compiler issues.
- `getCompilerFlags()` returns flags to add to the build.

For Apple, `VendorKernelConfig` adds a preprocessor comment and an `applyWorkarounds` rewrite that replaces `fabs()` with an integer or explicit-sign comparison, because `fabs()` conflicts with the macOS headers. The rewrite is a source transform; no kernel-level flag is involved.

The module has no vendor-specific performance measurements in the repository. Do not treat the presence of a workaround as evidence of a speedup.

## Profiling

`GPUPerformanceProfiler` measures a baseline and an optimized configuration on the same DAG and ray count:

```java
import com.hellblazer.luciferase.esvo.gpu.profiler.GPUPerformanceProfiler;
import com.hellblazer.luciferase.esvo.gpu.profiler.PerformanceComparison;
import com.hellblazer.luciferase.esvo.gpu.profiler.PerformanceMetrics;

var profiler = new GPUPerformanceProfiler();
PerformanceMetrics baseline  = profiler.profileBaseline(dag, 100_000, false);
PerformanceMetrics optimized = profiler.profileOptimized(dag, 100_000, false);

PerformanceComparison cmp = profiler.compare(baseline, optimized);
System.out.printf("Speedup: %.2fx, faster: %b%n", cmp.speedupFactor(), cmp.isFaster());
```

**The profiler does not measure the GPU.** `profileBaseline`, `profileOptimized`, and `profileWithConfig` return model estimates computed from compile-time constants and the DAG's estimated traversal depth (`modelEstimateBaseline` and related methods in `GPUPerformanceProfiler`). The `mockMode` argument is accepted and ignored: both values return the same kind of estimate. The class comment says `mockMode=false` will execute the kernel when a real-GPU path exists; that path is not written.

So the `compare` output above reports the model's ratio, not a measured speedup. Use the profiler to exercise the reporting and decision code. Take timings with your own harness on the target device.

`PerformanceMetrics` is a record with `scenario`, `rayCount`, `latencyMicroseconds`, `throughputRaysPerMicrosecond`, `gpuOccupancyPercent`, `averageTraversalDepth`, `cacheHitRate`, and `timestamp`. `PerformanceReport(baseline, optimized[, coherence])` formats both and gives `generateReport()` and `getRecommendation()`.

The profiler's clock is injectable through `setClock`. Timing tests should inject a fixed clock.

No timing figures are given in this guide. Measure on the target GPU and record the device, driver, and date with the numbers.

## Beam activation

`BeamOptimizationGate(latencyThreshold, coherenceThreshold)` and `shouldEnableBeam(latency, coherence)` return a yes or no. `StreamCActivationDecision` in `esvo.gpu.beam` has a `Decision` enum with `SKIP_BEAM`, `ENABLE_BEAM`, and `INVESTIGATE_ALTERNATIVES` and an `evaluate(PerformanceMetrics, CoherenceMetrics)` method. The profiler package's `StreamCActivationDecision.decide(...)` returns an `ActivationRecommendation` with an `ActivationState` (`ENABLE`, `ENABLE_CONDITIONAL`, `SKIP`, `MONITOR`).

The beam package's `StreamCActivationDecision` applies these rules in order (`StreamCActivationDecision.java`, lines 32 to 43 and `evaluate`). The defaults are a latency target of 500 µs for 100K rays and a coherence threshold of 0.5.

1. If latency is at or below the target, return `SKIP_BEAM`.
2. Otherwise, if the coherence score is at or above the threshold, return `ENABLE_BEAM`.
3. Otherwise return `INVESTIGATE_ALTERNATIVES`.

The constructor rejects a latency target of zero or less and a coherence threshold outside [0, 1]. `DAGOpenCLRenderer` creates this object in `initializeCoherenceAnalysis()` but never calls `evaluate`. The rule therefore does not turn beam mode on in the frame path (checked 2026-12-16 by search of `DAGOpenCLRenderer.java`).

`CoherenceProfiler` (extends `RayCoherenceAnalyzer`) adds `analyzeDetailed(rays, dag)`, which returns a `CoherenceMetrics` record with the score, upper-level sharing percentage, depth distribution, and visit counts.

## Mock and real GPU

Every profiler method returns model estimates regardless of `mockMode` (see Profiling). The renderer itself does run on the GPU. The GPU tests in `render/src/test` are gated by `RUN_GPU_TESTS=true` (`@EnabledIfEnvironmentVariable`) and need the sandbox disabled and real OpenCL hardware. The CI workflow does not run them on hosted runners.

The test classes for this area: `esvo/gpu/DAGOpenCLRendererTest`, `esvo/gpu/DAGOpenCLRendererVendorTest`, `sparse/gpu/EnhancedOpenCLKernelTest`, `sparse/gpu/GPUAutoTunerTest`, `sparse/gpu/CrossStreamIntegrationTest`, and the profiler and beam tests under `esvo/gpu`.

## Troubleshooting

**`isOpenCLAvailable()` returns false.** No OpenCL platform is visible. On Linux, check the driver with `clinfo`. On macOS, the OpenCL platform ships with the OS.

**Renderer is slow at the default kernel.** The tuned configuration is not applied (see Tuning). Call `getTuningConfig()` to see what was chosen, then compare `isBeamOptimizationEnabled()` for the frame in question.

**The DAG does not render.** `DAGOctreeData.getAddressingMode()` is `ABSOLUTE`. The DAG kernels read child pointers as absolute indices into the node pool. Pass a DAG built by `DAGBuilder`, not a raw `ESVOOctreeData`.

**Vendor tests skip.** Set `RUN_GPU_TESTS=true` and `GPU_VENDOR` where the test reads it (`DAGOpenCLRendererTest`, `GPUVendorDetectorTest`). See `MULTI_VENDOR_GPU_TESTING_GUIDE.md`.

## Related

- `PHASE_5_TECHNICAL_REFERENCE.md`: signatures for everything named here
- `GPU_PERFORMANCE_MEASUREMENT_FRAMEWORK.md`: what the profiler metrics mean
- `MULTI_VENDOR_GPU_TESTING_GUIDE.md`: test tiers
- `P4_KERNEL_RECOMPILATION_FRAMEWORK.md`: the build-options path that is not yet wired
- `DAG_INTEGRATION_GUIDE.md`: building the DAG this renderer reads
