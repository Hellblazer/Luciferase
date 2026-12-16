# Sentry Benchmark Suite

**Last Updated**: 2026-12-16
**Status**: Current

This directory holds the benchmarks for the `sentry` module. Three classes are JMH benchmarks. The rest are `main` classes that time code directly. For how the benchmark framework works, see `sentry/doc/perf/BENCHMARK_FRAMEWORK.md`.

## JMH benchmarks

- **FlipOperationBenchmark** (5 `@Benchmark` methods): flip operations over several ear counts.
- **DataStructureBenchmark** (13 `@Benchmark` methods): `LinkedList` and `ArrayList` access and iteration.
- **GeometricPredicateBenchmark** (6 `@Benchmark` methods): the orientation and in-sphere predicates, in their plain and adaptive forms.

## Manual benchmarks

Each class has a `main` method and prints its own results. None of them are JMH benchmarks.

- **ObjectPoolBenchmark**: `TetrahedronPool` insertion time and reuse.
- **LandmarkIndexBenchmark**: `LandmarkIndex` point location.
- **CachedAdjacentVertexBenchmark**: caching of adjacent-vertex lookups.
- **AlternativeOptimizationBenchmark**, **EarlyExitOptimizationBenchmark**, **PatchOptimizationBenchmark**, **SimpleOrdinalBenchmark**: single-technique comparisons.
- **ManualBenchmarkRunner**, **OptimizedBenchmarkRunner**: drivers that run several of the above.

`BenchmarkRunner` is a JMH launcher. Its `main` runs `FlipOperationBenchmark`.

## Running

### Baseline script

Run from the repository root:

```bash
./sentry/run-baseline-benchmark.sh
```

The script compiles the module, runs JMH on `com.hellblazer.sentry.benchmark.*`, and writes JSON and text output to `sentry/target/benchmarks/baseline-<timestamp>.json` and `.txt`. It runs the JMH classes only.

### One JMH class

```bash
mvn -f sentry/pom.xml clean test-compile
java -cp "sentry/target/test-classes:sentry/target/classes:$(mvn -f sentry/pom.xml dependency:build-classpath -q -DincludeScope=test -Dmdep.outputFile=/dev/stdout)" \
    org.openjdk.jmh.Main FlipOperationBenchmark
```

### Manual classes

```bash
java -cp "sentry/target/test-classes:sentry/target/classes:$(mvn -f sentry/pom.xml dependency:build-classpath -q -DincludeScope=test -Dmdep.outputFile=/dev/stdout)" \
    com.hellblazer.sentry.benchmark.ObjectPoolBenchmark
```

Replace the class name to run another manual benchmark.

## Recorded results (July 2025)

These figures come from a July 2025 run. The output files were under `sentry/target/benchmarks/`, which is a build directory, and they are not in the repository. The figures cannot be re-derived from the repository at this revision. They are kept only as a record of that run and should not be compared with a current run.

- LinkedList and ArrayList random access: ArrayList 4.32 times faster.
- Flip operation: 0.05 µs per operation.
- `getAdjacentVertex`: 9.45 ns per call.
- Object pool: average insertion 25.51 µs, reuse rate 2.16 percent over the initial operations, 13.80 MB for 10 grids of 100 vertices.
- Optimized flip with ArrayList ears: 28.03 µs average insertion. Ears-list access improvement by ear count: 1.21 times (10 ears), 1.29 (50), 4.42 (100), 11.66 (200).

The reuse rate of 2.16 percent covers only the first operations of that run.
