# Kernel Recompilation with Build Options

**Last Updated**: 2026-12-16
**Status**: Partly implemented. The compile API exists and is tested. The renderer does not call it yet.
**Owner**: Render module maintainers

This document describes `EnhancedOpenCLKernel`, which compiles an OpenCL kernel with `-D` build options, and where it fits in the DAG renderer. It replaces the January 2026 implementation note, which stated that recompilation was wired into `optimizeForDevice()`. The code does not do that.

## What exists

`EnhancedOpenCLKernel` (`render/src/main/java/com/hellblazer/luciferase/sparse/gpu/EnhancedOpenCLKernel.java`):

```java
public static EnhancedOpenCLKernel create(String name)
public void compile(String source, String entryPoint)
public void compile(String source, String entryPoint, String buildOptions)
public void recompile(String source, String entryPoint, String buildOptions)
public long getKernelHandle()
public boolean isCompiled()
public void close()
```

- A null `buildOptions` becomes an empty string before `clBuildProgram`.
- Compiling an already compiled kernel is an error; `recompile` is the path for a second build.
- The class is an adapter around the OpenCL calls. It does not replace `OpenCLKernel` from the external `gpu-support` library, which `AbstractOpenCLRenderer` still uses for execution.

Test: `render/src/test/java/com/hellblazer/luciferase/sparse/gpu/EnhancedOpenCLKernelTest.java`. Run it with `mvn test -pl render -Dtest=EnhancedOpenCLKernelTest`. Whether it needs an OpenCL device is decided by the test's own gating; check the annotations before running it on a host without one.

## What is not wired

`DAGOpenCLRenderer.optimizeForDevice()` (`render/src/main/java/com/hellblazer/luciferase/esvo/gpu/DAGOpenCLRenderer.java`) detects the device, loads or generates a `WorkgroupConfig`, and caches it. The step that would recompile the kernel is a comment:

```java
// NOTE: Kernel recompilation with build options would happen here
// Example: recompileKernelWithParameters(tuningConfig);
// Requires gpu-support framework enhancement
```

So:

- There is no `recompileKernelWithParameters` method.
- The renderer keeps the kernel it compiled at `initialize()`.
- No `enhancedKernel` field exists in `DAGOpenCLRenderer`.
- `buildOptionsForDAGTraversal()` returns the option string that a recompile would use. Nothing passes it to a compile.

## Build options in use

The option string from `buildOptionsForDAGTraversal()` and `GPUAutoTuner.generateBuildOptions(config)` has the form:

```
-DDAG_TRAVERSAL=1 -DABSOLUTE_ADDRESSING=1 -DMAX_DEPTH=<depth> -DWORKGROUP_SIZE=<size>
```

`<depth>` and `<size>` come from a `WorkgroupConfig`. Read the methods for the exact option names before relying on one; the list above is the current shape, not a contract.

`compile` passes `-cl-fast-relaxed-math`, `-cl-mad-enable` and the other OpenCL options through to `clBuildProgram`; OpenCL has no `-O2`, and Apple's compiler fails a build that passes it. Which of them to use per vendor is set by `VendorKernelConfig.getCompilerFlags()`, not by this class.

## Open work

1. Decide whether `optimizeForDevice()` should call `EnhancedOpenCLKernel.recompile` with `buildOptionsForDAGTraversal()`. If it does, the renderer needs a second kernel handle, because `AbstractOpenCLRenderer` owns the one it executes.
2. Add a GPU test that compares results before and after a recompile on the same DAG, bit for bit or within a stated tolerance.
3. Measure the effect with `GPUPerformanceProfiler` on named hardware. No effect size is recorded in this repository, so none is quoted here.
4. Check the `gpu-support` library for a native build-option path. If it has one, drop `EnhancedOpenCLKernel`.

Item 1 is an implementation change and is not done.

## Related

- `PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md`: the renderer and tuning path
- `PHASE_5_TECHNICAL_REFERENCE.md`: signatures
- `KERNEL_ARCHITECTURE_ANALYSIS.md`: kernel data layout
