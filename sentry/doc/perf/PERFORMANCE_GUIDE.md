# Sentry Performance Guide

**Last Updated**: 2026-12-16
**Status**: Current

This guide covers the performance-related code in `sentry` at HEAD, how to run the performance tests and benchmarks, and which configuration switches exist. It does not give timing or throughput figures.
## Performance-related code

| Area | Code | What it does |
|------|------|--------------|
| Object pooling | `TetrahedronPool`, `PooledAllocator` | Reuses released tetrahedra. Default for `MutableGrid`. |
| Direct allocation | `DirectAllocator` | Allocates each tetrahedron. Used for rebuilds of 256 vertices or fewer, and by `AllocationStrategy.DIRECT`. |
| Thread-local allocator | `TetrahedronPoolContext`, `DeferredReleaseCollector` | Gives flip code the allocator for the current thread and collects releases. |
| Flip batching | `FlipOptimizer` | Inlines `flip2to3` and `flip3to2` for ear processing. Keeps scratch arrays in a `ThreadLocal`. Has a `batchFlip` helper. |
| Point location | `LandmarkIndex` | Gives `MutableGrid.locate` a start tetrahedron near the query. |
| Predicates | `GeometryAdaptive` (module `common`) | Floating-point filter with a double-precision fallback. |

## Configuration

Two system properties are read by `MutableGrid`:

- `sentry.allocation.strategy`: `direct` (case-insensitive) selects `DIRECT`. Any other value, or no value, selects `POOLED`.
- `sentry.rebuild.direct`: `true` makes `rebuild` use direct allocation for any size.

Rebuilds of 256 vertices or fewer use direct allocation regardless of the second property (`MutableGrid.java`, `rebuildOptimized`).

Programmatic selection:

```java
var grid = new MutableGrid(MutableGrid.AllocationStrategy.DIRECT);
```

`MutableGrid.getLandmarkStatistics()` returns a summary of the landmark index. `MutableGrid.getAllocator()` is package-private, so code outside `com.hellblazer.sentry` cannot read the allocator statistics. Inside the package, `TetrahedronAllocator.getStatistics()` returns a summary string.

The property `sentry.enableSIMD` appears in `sentry/pom.xml` but no Java code reads it. See `SIMD_GUIDE.md`.

## Running the performance tests

```bash
# Smoke test (MutableGridTest.smokin)
mvn test -pl sentry -Dtest=MutableGridTest#smokin

# Pool tests
mvn test -pl sentry -Dtest=TetrahedronPoolTest

# Rebuild and allocation performance tests
mvn test -pl sentry -Dtest=RebuildPerformanceTest
mvn test -pl sentry -Dtest=AllocationPerformanceTest
```

The `performance` profile is defined in the root `pom.xml`, not in `sentry/pom.xml`. The sentry module's own profiles are `default`, `simd-preview` and `benchmark-simd`, selected with `-P` on `mvn -pl sentry`.

## Benchmarks

JMH benchmarks and manual runners are in `sentry/src/test/java/com/hellblazer/sentry/benchmark`. See `BENCHMARK_FRAMEWORK.md` for the list and how to run them. The script `sentry/run-baseline-benchmark.sh` runs the baseline benchmarks. Its output goes under `sentry/target/benchmarks/`, which is not committed.

## Reading performance results

A result is only meaningful with these details:

- the commit it was measured on,
- the JDK version and JVM flags (`--enable-preview` and `--add-modules jdk.incubator.vector` if used),
- the machine, and whether other load was present,
- the command that produced it.

Record these next to each figure. A figure without them is not a result.
