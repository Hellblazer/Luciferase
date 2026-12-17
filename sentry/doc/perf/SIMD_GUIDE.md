# SIMD in Sentry

**Last Updated**: 2026-12-16
**Status**: Current

## Summary

At HEAD (2026-12-16), `sentry` has no SIMD code. No Java source in the module uses `jdk.incubator.vector`, and no class implements a SIMD predicate, a predicate factory, or a batch operation.
## Build configuration

`sentry/pom.xml` defines no profiles. It used to carry `simd-preview` and `benchmark-simd` profiles and a `sentry.enableSIMD` property. The profiles pointed at a missing `src/main/java-simd` directory and a missing `SIMDBenchmark` class, and no code read the property. They were removed in Luciferase-8znoq.16.

## If SIMD work resumes

A SIMD predicate would need, at minimum:

1. A scalar implementation kept as the reference, and a test that compares the two on the same inputs.
2. A plan for the `jdk.incubator.vector` status on the target JDK, which is 25 for this repository.
3. A measurement in `doc/perf/` with its commit, JDK, and machine, per `PERFORMANCE_GUIDE.md`.

The predicates in use are `GeometryAdaptive` calls on `Vertex` and `Tetrahedron` (see `DELAUNAY_ALGORITHMS.md`). A batch form would change the ear loop in `MutableGrid.insertCoreWithAllocator`, which currently handles one ear at a time.
