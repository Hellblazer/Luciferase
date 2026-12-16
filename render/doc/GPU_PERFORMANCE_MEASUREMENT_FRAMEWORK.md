# GPU Performance Measurement Framework

**Last Updated**: 2026-12-16
**Status**: Active; the profiler currently returns model estimates, not measurements
**Owner**: Render module maintainers

This document describes the metrics that `esvo.gpu.profiler` produces, how to read them, and what the code does and does not measure. It gives no sample results or latency figures. The profiler's estimates come from a model with compile-time constants.

## What the profiler does today

`GPUPerformanceProfiler` (`render/src/main/java/com/hellblazer/luciferase/esvo/gpu/profiler/GPUPerformanceProfiler.java`) has four public entry points:

```java
public PerformanceMetrics profileBaseline(DAGOctreeData dag, int rayCount, boolean mockMode)
public PerformanceMetrics profileOptimized(DAGOctreeData dag, int rayCount, boolean mockMode)
public PerformanceMetrics profileWithConfig(DAGOctreeData dag, ProfilerConfig config, boolean mockMode)
public PerformanceComparison compare(PerformanceMetrics baseline, PerformanceMetrics optimized)
```

Each `profile*` method calls a private `modelEstimate*` method. Those methods take the DAG's estimated traversal depth and a latency constant scaled by ray count, then add a small random jitter. **No kernel is launched, and `mockMode` is ignored.** The class comment says a real-GPU path will use `mockMode=false` when it exists.

Use the profiler to test reporting and decision code. Do not use its numbers as GPU measurements.

## Metric fields

`PerformanceMetrics` is a record:

| Field | Meaning |
|-------|---------|
| `scenario` | label for the run |
| `rayCount` | rays in the batch |
| `latencyMicroseconds` | time for the batch |
| `throughputRaysPerMicrosecond` | rays per microsecond |
| `gpuOccupancyPercent` | occupancy, as a percentage |
| `averageTraversalDepth` | mean depth reached per ray |
| `cacheHitRate` | cache hits over lookups, for the shared-memory cache path |
| `timestamp` | from the injected `Clock` |

Derived methods:

- `compareToBaseline(baseline)`: `(baseline latency - this latency) / baseline latency * 100`. A positive value means faster. Returns 0 when the baseline latency is 0.
- `speedupFactor(baseline)`: `baseline latency / this latency`. Returns 0 when this latency is 0.
- `meetsTarget(targetMicros)`: true when this latency is below the target.

`PerformanceComparison` wraps a baseline and an optimized record and exposes `speedupFactor()`, `isFaster()`, and `meetsTarget(double)`.

`CoherenceMetrics` (from `CoherenceProfiler.analyzeDetailed`) adds the ray-coherence score, upper-level sharing percentage, depth distribution, and unique and total node visit counts.

## Reading a report

`PerformanceReport(baseline, optimized[, coherence])` formats the comparison and gives `generateReport()` and `getRecommendation()`. `StreamCActivationDecision` in the profiler package turns a report pair plus a `MultiVendorConsistencyReport` into an `ActivationRecommendation`.

Because the inputs are model estimates today, the recommendation reflects the model's constants. Treat it as a test of the decision logic only.

## Taking real measurements

No code path in the repository times the kernel. To measure:

1. Build the DAG with `DAGBuilder` and upload it through a `DAGOpenCLRenderer`.
2. Time `renderFrame` (or a batch of kernel launches) with `System.nanoTime()` in your harness, outside the profiler. Synchronize the queue before stopping the clock.
3. Record the device (`GPUVendorDetector.getDeviceName()`), driver, ray count, scene, and date with each number.
4. Repeat enough times to report the spread, not one run.

If you add a real path to `GPUPerformanceProfiler`, update this file and replace the model-estimate note.

## Coherence

`RayCoherenceAnalyzer.analyzeCoherence(ESVORay[], DAGOctreeData)` returns a score between 0 and 1. `DAGOpenCLRenderer` uses it, along with a `BeamTree`, to choose between the single-ray and batch kernels (the threshold is 0.3 for the tree build). The score is computed from the ray buffer; it is not a timing.

## Limits

- The profiler's random jitter makes two runs with the same inputs differ slightly. Tests that assert exact values will be flaky. Use `setClock` for timestamps only.
- The GPU tests that would produce real numbers are gated by `RUN_GPU_TESTS=true` and need hardware.

## Related

- `PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`
- `PHASE_5_TECHNICAL_REFERENCE.md`
- `MULTI_VENDOR_GPU_TESTING_GUIDE.md`
