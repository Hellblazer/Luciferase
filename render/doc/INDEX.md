# Render Module Documentation Index

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Render module maintainers

This index lists the ten Markdown files in `render/doc/` as of 2026-12-16. Line counts are from that date.

Other render documentation:

- `render/README.md`: module overview, packages, build and test commands
- `render/src/test/java/com/hellblazer/luciferase/esvo/ESVO_COMPLETION_SUMMARY.md`: September 2025 completion report for ESVO (a dated record; the path is inside the test tree, not `render/doc/`)
- `render/src/test/java/com/hellblazer/luciferase/esvo/validation/README_ARCHITECTURAL_GUARDRAILS.md`: what the ESVO reference-validation tests cover

`render/README_UPDATED.md` is a second, older copy of the module overview. Use `render/README.md`.

## DAG compression

| Document | Lines | Purpose | Audience |
|----------|-------|---------|----------|
| [DAG_INTEGRATION_GUIDE.md](DAG_INTEGRATION_GUIDE.md) | 160 | Build, configure, measure, and serialize a DAG | Developers |
| [DAG_API_REFERENCE.md](DAG_API_REFERENCE.md) | 272 | Public types of `esvo.dag` and its subpackages | Developers |
| [ESVO_DAG_COMPRESSION.md](ESVO_DAG_COMPRESSION.md) | 78 | How the DAG compressor works | Developers, architects |

## GPU acceleration

| Document | Lines | Purpose | Audience |
|----------|-------|---------|----------|
| [PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md](PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md) | 148 | GPU renderer, profiling, beam activation, tuning | Developers |
| [PHASE_5_TECHNICAL_REFERENCE.md](PHASE_5_TECHNICAL_REFERENCE.md) | 222 | API reference for the same components | Developers |
| [GPU_PERFORMANCE_MEASUREMENT_FRAMEWORK.md](GPU_PERFORMANCE_MEASUREMENT_FRAMEWORK.md) | 79 | Profiling metrics and how to read them | Performance engineers |
| [MULTI_VENDOR_GPU_TESTING_GUIDE.md](MULTI_VENDOR_GPU_TESTING_GUIDE.md) | 81 | Three test tiers and vendor handling | Test engineers |
| [P4_KERNEL_RECOMPILATION_FRAMEWORK.md](P4_KERNEL_RECOMPILATION_FRAMEWORK.md) | 71 | `EnhancedOpenCLKernel` and build options | GPU developers |
| [KERNEL_ARCHITECTURE_ANALYSIS.md](KERNEL_ARCHITECTURE_ANALYSIS.md) | 84 | Comparison of the ESVO, ESVT, and DAG kernels | GPU developers |

Phase numbers (P1 to P4, Phase 5) come from the project plan. The code does not use them; the classes are named by function.

## Where to start

| Task | Read |
|------|------|
| Compress an octree to a DAG | DAG_INTEGRATION_GUIDE.md |
| Look up a DAG method or exception | DAG_API_REFERENCE.md |
| Render on the GPU | PHASE_5_GPU_ACCELERATION_COMPLETE_GUIDE.md |
| Measure GPU timings | GPU_PERFORMANCE_MEASUREMENT_FRAMEWORK.md |
| Run vendor tests | MULTI_VENDOR_GPU_TESTING_GUIDE.md |
| Understand a kernel's data layout | KERNEL_ARCHITECTURE_ANALYSIS.md |
