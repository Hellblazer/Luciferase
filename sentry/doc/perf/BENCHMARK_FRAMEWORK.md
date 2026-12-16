# Sentry Benchmark Framework

**Last Updated**: 2026-12-16
**Status**: Current

This describes the benchmarks that exist in `sentry/src/test/java/com/hellblazer/sentry/benchmark` at HEAD, how they run, and what the baseline script does. Counts were taken on 2026-12-16.
## Two kinds of benchmark

**JMH benchmarks** have `@Benchmark` methods. Three classes have them:

| Class | `@Benchmark` methods | Measures |
|-------|----------------------|----------|
| `DataStructureBenchmark` | 13 | Collection choices (`LinkedList` and `ArrayList` access patterns) |
| `FlipOperationBenchmark` | 5 | `OrientedFace.flip` and the ear-count cases |
| `GeometricPredicateBenchmark` | 6 | Predicate cost, including `Vertex.inSphere` |

**Manual benchmarks** are classes with a `main` method. They are not JMH. There are nine: `AlternativeOptimizationBenchmark`, `CachedAdjacentVertexBenchmark`, `EarlyExitOptimizationBenchmark`, `LandmarkIndexBenchmark`, `ManualBenchmarkRunner`, `ObjectPoolBenchmark`, `OptimizedBenchmarkRunner`, `PatchOptimizationBenchmark`, and `SimpleOrdinalBenchmark`. `WalkingDistanceBenchmark` is a `main` class in the parent test package, not in `benchmark`.

`BenchmarkRunner` is a JMH launcher. It includes `FlipOperationBenchmark` by name.

## Running

### Baseline script

`sentry/run-baseline-benchmark.sh` must be run from the repository root. It:

1. runs `mvn -f sentry/pom.xml clean compile test-compile`,
2. creates `sentry/target/benchmarks/`,
3. runs `org.openjdk.jmh.Main` on `com.hellblazer.sentry.benchmark.*`, with one fork, three warmup iterations of 1 s, and five measurement iterations of 1 s,
4. writes `baseline-<timestamp>.json` and `baseline-<timestamp>.txt` under `sentry/target/benchmarks/`.

The script covers the JMH classes only. Manual `main` classes are not run by it.

### Single JMH class

```bash
mvn -f sentry/pom.xml clean test-compile
java -cp "sentry/target/test-classes:sentry/target/classes:$(mvn -f sentry/pom.xml dependency:build-classpath -q -DincludeScope=test -Dmdep.outputFile=/dev/stdout)" \
    org.openjdk.jmh.Main FlipOperationBenchmark
```

### Manual classes

```bash
java -cp "<same classpath>" com.hellblazer.sentry.benchmark.ObjectPoolBenchmark
```

## Build configuration

`sentry/pom.xml` declares `jmh-core` and `jmh-generator-annprocess` in test scope. The `benchmark-simd` profile runs `com.hellblazer.sentry.benchmark.SIMDBenchmark` through `exec-maven-plugin`, but that class does not exist (see `SIMD_GUIDE.md`).

The root `pom.xml` has a `performance` profile. Its contents were not reviewed for this document.

## Recording results

Each run writes its output under `sentry/target/benchmarks/`. The directory is in the build output, so results are not committed. Keep a result with the commit, the JDK version, the machine, and the command. See `PERFORMANCE_GUIDE.md`.
