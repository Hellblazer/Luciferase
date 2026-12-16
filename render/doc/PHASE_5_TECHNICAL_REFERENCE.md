# Phase 5: GPU Technical Reference

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

Signatures for the GPU classes in `render`, checked against the source on 2026-12-16. Usage and rationale are in `PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`. A `…` marks a parameter list left to the source.

## DAGOpenCLRenderer (`esvo.gpu`)

```java
public class DAGOpenCLRenderer extends AbstractOpenCLRenderer<ESVONodeUnified, DAGOctreeData>

public DAGOpenCLRenderer(int width, int height)
public DAGOpenCLRenderer(int width, int height, String cacheDirectory)

public void optimizeForDevice()                 // detect, load or select a tuning config, cache it
public WorkgroupConfig getTuningConfig()
public GPUCapabilities getGPUCapabilities()     // sparse.gpu
public String buildOptionsForDAGTraversal()     // option string; not applied to the kernel
public boolean isBeamOptimizationEnabled()
public BeamTree getBeamTree()                   // esvo.gpu.beam
public BeamKernelSelector.SelectionMetrics getBeamKernelMetrics()
public boolean isBatchKernelAvailable()
public boolean isTileDispatchEnabled()
public TileBasedDispatcher getTileDispatcher()  // render.tile
public ComputeKernel getKernel()                // sparse.gpu
public boolean isInitialized()
```

## AbstractOpenCLRenderer (`sparse.gpu`)

```java
public abstract class AbstractOpenCLRenderer<N extends SparseVoxelNode, D extends SparseVoxelData<N>>

protected AbstractOpenCLRenderer(int frameWidth, int frameHeight)

public static boolean isOpenCLAvailable()
public void initialize()
public void uploadData(D data)
public void renderFrame(Matrix4f viewMatrix, Matrix4f projMatrix, …)
public void renderFrame(Vector3f cameraPosition, Vector3f lookAt, float fovDegrees)
public ByteBuffer getOutputImage()
public int getFrameWidth()
public int getFrameHeight()
public void dispose()
```

Protected constants: `LOCAL_WORK_SIZE = 64`, `RAY_SIZE_FLOATS = 8`, `RESULT_SIZE_FLOATS = 4`. Protected hooks for subclasses include `generateRays`, `uploadRays`, `executeKernel`, `readResults`, `setRawBufferArg`, `setFloat3Arg`, `createRawBuffer`, `createEmptyRawBuffer`.

Vector types are `javax.vecmath`.

## EnhancedOpenCLKernel (`sparse.gpu`)

```java
public class EnhancedOpenCLKernel implements AutoCloseable

public static EnhancedOpenCLKernel create(String name)
public void compile(String source, String entryPoint)
public void compile(String source, String entryPoint, String buildOptions)
public void recompile(String source, String entryPoint, String buildOptions)
public long getKernelHandle()
public long getCommandQueue()
public String getName()
public boolean isCompiled()
public boolean isValid()
public void close()
```

A null `buildOptions` is passed to the compiler as an empty string. Compiling twice is an error; use `recompile`.

## GPU detection and vendors

```java
// esvo.gpu
public enum GPUVendor { NVIDIA, AMD, INTEL, APPLE, UNKNOWN }
public String getIdentifier()
public static GPUVendor fromString(String identifier)
public boolean requiresWorkarounds()

public class GPUVendorDetector
public static GPUVendorDetector getInstance()
public GPUVendor getVendor()
public String getDeviceName()
public GPUCapabilities getCapabilities()
public GPUCapabilities getCapabilitiesForDevice(long device)

public class VendorKernelConfig
public VendorKernelConfig(GPUVendor vendor, GPUCapabilities capabilities)
public static VendorKernelConfig forDetectedGPU()
public static VendorKernelConfig forVendor(GPUVendor vendor)
public String applyPreprocessorDefinitions(String kernelSource)
public String applyWorkarounds(String kernelSource)
public String getCompilerFlags()
```

`GPUCapabilities` (`sparse.gpu`) is a record. Its methods include `maxConcurrentWorkgroups(int ldsPerWorkgroup)`, `totalThreadCapacity(int, int)`, and `optimalWorkgroupSize()`.

`GPUVendor` exists in both `esvo.gpu` and `sparse.gpu`. Check the import.

## Tuning (`sparse.gpu`)

```java
public record WorkgroupConfig(int workgroupSize, int maxTraversalDepth,
                              float expectedOccupancy, float expectedThroughput, String notes)
public int calculateLdsUsage()
public boolean isValidWorkgroupSize()
public boolean isValidDepth()
public static WorkgroupConfig forDevice(GPUCapabilities capabilities)
public static WorkgroupConfig withParameters(…)

public class GPUAutoTuner
public GPUAutoTuner(GPUCapabilities capabilities, String cacheDirectory)
public List<WorkgroupConfig> generateCandidates()
public WorkgroupConfig selectOptimalConfigFromProfiles()
public AutoTuneResult autoTune()                 // record AutoTuneResult(WorkgroupConfig config, String buildOptions)
public String generateBuildOptions(WorkgroupConfig config)
public String getDefaultBuildOptions()
public AutoTuneResult selectOptimalConfigByBenchmark(TuningBenchmark.BenchmarkExecutor executor)
public void cacheConfiguration(WorkgroupConfig config)
public Optional<WorkgroupConfig> loadFromCache()
public static String getCacheFileName(GPUCapabilities caps)

public class GPUTuningProfileLoader
public Optional<WorkgroupConfig> loadProfile(String modelKey)
public Map<String, WorkgroupConfig> loadAllProfiles()
public Optional<WorkgroupConfig> loadProfileForDevice(GPUCapabilities capabilities)
public Optional<VendorTuningProfile> getVendorProfile(GPUVendor vendor)
public List<WorkgroupConfig> getVendorCandidates(GPUCapabilities capabilities)
public String getVendorBuildOptions(GPUVendor vendor)

public class OccupancyCalculator                 // static methods
public static double calculateOccupancy(…)
public static int recommendStackDepth(…)
public static int recommendWorkgroupSize(…)
```

## Beam (`esvo.gpu.beam`)

```java
public class RayCoherenceAnalyzer
public double analyzeCoherence(ESVORay[] rays, DAGOctreeData dag)
public CoherenceStats getStats(String sceneName)
public void clearStats()

public class BeamOptimizationGate
public BeamOptimizationGate()
public BeamOptimizationGate(double latencyThreshold, double coherenceThreshold)
public boolean shouldEnableBeam(double latency, double coherence)
public String getLastDecisionReason()

public class StreamCActivationDecision          // beam package
public StreamCActivationDecision()
public StreamCActivationDecision(double latencyTarget, double coherenceThreshold)
public Decision evaluate(PerformanceMetrics optimized, CoherenceMetrics coherence)
public String getRationale()
// enum Decision { SKIP_BEAM, ENABLE_BEAM, INVESTIGATE_ALTERNATIVES }
```

`BeamTreeBuilder.from(Ray[])` returns a builder with `withCoherenceThreshold(double)` and `withMaxBatchSize(int)`; `build()` returns a `BeamTree`. `Ray` here is `esvo.gpu.beam.Ray`. `ESVORay` is `esvo.core.ESVORay`, a different class.

## Profiling (`esvo.gpu.profiler`)

```java
public class GPUPerformanceProfiler
public void setClock(Clock clock)
public PerformanceMetrics profileBaseline(DAGOctreeData dag, int rayCount, boolean mockMode)
public PerformanceMetrics profileOptimized(DAGOctreeData dag, int rayCount, boolean mockMode)
public PerformanceMetrics profileWithConfig(DAGOctreeData dag, ProfilerConfig config, boolean mockMode)
public PerformanceComparison compare(PerformanceMetrics baseline, PerformanceMetrics optimized)

public record PerformanceMetrics(String scenario, int rayCount, double latencyMicroseconds,
                                 double throughputRaysPerMicrosecond, float gpuOccupancyPercent,
                                 int averageTraversalDepth, float cacheHitRate, long timestamp)
public double compareToBaseline(PerformanceMetrics baseline)
public double speedupFactor(PerformanceMetrics baseline)
public boolean meetsTarget(double targetLatencyMicros)

public record ProfilerConfig(int rayCount, boolean enableCache, int workgroupSize,
                             int maxTraversalDepth, int iterations)
public static ProfilerConfig baseline(int rayCount)
public static ProfilerConfig optimized(int rayCount)

public record PerformanceComparison(…)   // speedupFactor(), isFaster(), meetsTarget(double)

public class PerformanceReport
public PerformanceReport(PerformanceMetrics baseline, PerformanceMetrics optimized)
public PerformanceReport(PerformanceMetrics baseline, PerformanceMetrics optimized, CoherenceMetrics coherence)
public String generateReport()
public String getRecommendation()
public double getSpeedupFactor()

public record CoherenceMetrics(double coherenceScore, double upperLevelSharingPercent,
                               double[] depthDistribution, int uniqueNodesVisited, int totalNodeVisits)
public double cacheReuseFactor()
public boolean meetsThreshold(double threshold)

public class CoherenceProfiler extends RayCoherenceAnalyzer
public CoherenceMetrics analyzeDetailed(ESVORay[] rays, DAGOctreeData dag)

public class StreamCActivationDecision          // profiler package
public ActivationRecommendation decide(PerformanceReport baselineReport,
                                       PerformanceReport optimizedReport,
                                       MultiVendorConsistencyReport consistencyReport)
// enum ActivationState { ENABLE, ENABLE_CONDITIONAL, SKIP, MONITOR }
```

The `profile*` methods return model estimates; `mockMode` is ignored (see `PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`). `PerformanceMetrics` takes `timestamp` from the clock. For the exact formula behind `compareToBaseline` and `speedupFactor`, read the source before quoting a value.

## Kernel entry points

| File | Kernel | Used by |
|------|--------|---------|
| `esvo_ray_traversal.cl` | `traverseOctree`, `traverseBeam` | `ESVOOpenCLRenderer` |
| `dag_ray_traversal.cl` | `rayTraverseDAG`, `rayTraverseDAGBatch` | `DAGOpenCLRenderer` |
| `esvt_ray_traversal.cl` | `traverseESVT`, `traverseESVTBeam` | `ESVTOpenCLRenderer` |

Kernel arguments are set by the renderer subclasses. Check the renderer's `setKernelArguments` or `uploadDataBuffers` override before changing the argument order.

## Not in this reference

- `ComputeKernel`, `OpenCLBuffer`, and the other `gpu-support` types are external. Their methods are not described here.
