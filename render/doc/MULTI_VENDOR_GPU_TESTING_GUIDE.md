# Multi-Vendor GPU Testing Guide

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

This guide covers the vendor test suite for the DAG OpenCL renderer: which tests run where, how vendor is selected, and what the vendor-specific code paths are. Counts were taken from `render/src/test/java/com/hellblazer/luciferase/esvo/gpu` on 2026-12-16.

## Test classes

| Class | `@Test` methods | Purpose |
|-------|-----------------|---------|
| `esvo/gpu/DAGOpenCLRendererVendorTest` | 34 | Kernel compilation per vendor, execution on named device models, vendor workarounds |
| `esvo/gpu/GPUVendorDetectorTest` | see source | Vendor detection |
| `esvo/gpu/DAGOpenCLRendererTest` | see source | Renderer behavior, reads `GPU_VENDOR` |
| `esvo/gpu/MultiVendorConsistencyTest`, `MultiVendorConsistencyReportTest` | see source | Cross-vendor consistency checks and the report class |

The vendor test class's Javadoc describes three tiers (4, 9 and 29+ tests). Those numbers are the author's counts at one point; the source has 34 `@Test` methods. Use the method names to decide what runs.

## Tiers

| Tier | Runs when | Contents |
|------|-----------|----------|
| 1 (CI) | every push and PR touching `esvo/gpu`, `kernels`, or the workflow | Kernel compilation tests for NVIDIA, AMD, Intel, Apple: `testNvidiaKernelCompilation`, `testAmdKernelCompilation`, `testIntelKernelCompilation`, `testAppleKernelCompilation` |
| 2 (local GPU) | `RUN_GPU_TESTS=true` | Execution tests such as `testNvidiaRTX4090Execution`, `testAmdRX6900XTExecution`, `testIntelArcA770Execution`, `testAppleM2MaxExecution`, and `testDetectedGPUExecutionWithWorkarounds` |
| 3 (vendor matrix) | `GPU_VENDOR=<vendor>` with `RUN_GPU_TESTS=true` | Vendor-specific tests: atomics, precision, shared memory, fabs workaround, and similar |

Tier 1 is gated by the workflow's `-Dtest=` list, not by an environment variable. Tiers 2 and 3 use `@EnabledIfEnvironmentVariable` on `RUN_GPU_TESTS`.

## Running

```bash
# Tier 1 (no GPU)
mvn test -pl render -Dtest=DAGOpenCLRendererVendorTest#testNvidiaKernelCompilation+testAmdKernelCompilation+testIntelKernelCompilation+testAppleKernelCompilation

# Tiers 2 and 3 (GPU present; sandbox disabled)
RUN_GPU_TESTS=true mvn test -pl render -Dtest=DAGOpenCLRendererVendorTest

# One vendor matrix
GPU_VENDOR=AMD RUN_GPU_TESTS=true mvn test -pl render -Dtest=DAGOpenCLRendererVendorTest
```

Do not run GPU tests inside the sandbox.

## CI workflow

`.github/workflows/gpu-vendor-tests.yml` runs on push to `main` and on PRs that touch the GPU sources. Its jobs:

- A CI job on `ubuntu-latest` runs the Tier 1 compile tests and `GPUVendorDetectorTest`, `MultiVendorConsistencyTest`, and `MultiVendorConsistencyReportTest`.
- Per-vendor GPU jobs are commented out. They need self-hosted runners labelled `gpu-nvidia`, `gpu-amd`, `gpu-intel`, and `gpu-apple`.
- Path-filtered push and pull request triggers and a `workflow_dispatch` input are present in the file. The nightly schedule was removed on 2026-12-20 (Luciferase-8znoq.62): it re-tested an unchanged tree every day.

## Vendor detection

`GPUVendor` has five values: `NVIDIA`, `AMD`, `INTEL`, `APPLE`, `UNKNOWN`. `GPUVendor.fromString` matches keywords in the device name or vendor string: `nvidia`, `geforce`, `quadro`, `tesla` for NVIDIA; `amd`, `radeon` for AMD; `intel`, `iris`, `uhd`, `arc` for Intel; `apple`, `metal` for Apple.

`GPUVendorDetector` reads the device through OpenCL. `getInstance()`, `getVendor()`, `getDeviceName()`, and `getCapabilities()` are its entry points. `GPU_VENDOR` is read only by the tests, to pick a matrix row; the detector does not read it.

`VendorKernelConfig.forDetectedGPU()` or `forVendor(vendor)` produces the vendor-specific source changes. See `PHASE_5_TECHNICAL_REFERENCE.md`.

## Vendor code paths

These are what `VendorKernelConfig` actually does. The test names say what each test checks; the repository has no measured results per vendor.

- NVIDIA is the baseline: `requiresWorkarounds()` returns false.
- AMD, Intel, Apple return true from `requiresWorkarounds()`.
- Apple `fabs()`: `applyWorkarounds` replaces `fabs()` in kernel source with a sign check, because `fabs()` conflicts with macOS headers.
- Compiler flags come from `getCompilerFlags()`. Read that method for the list; this guide does not copy it.

This guide gives no CUDA architecture numbers, wave sizes, shared-memory sizes or consistency percentages: none come from the repository.

## Consistency

`MultiVendorConsistencyReport` collects per-vendor metrics and formats a report. Its thresholds and pass criteria are in the class and its test. No consistency percentage is recorded in this repository.

## Checklist before a vendor-sensitive change

- Tier 1 passes on CI.
- For each vendor you can reach, Tier 2 passes with `RUN_GPU_TESTS=true`.
- `MultiVendorConsistencyReportTest` passes.
- Any new workaround has a test in `DAGOpenCLRendererVendorTest` and a note in `VendorKernelConfig`.
