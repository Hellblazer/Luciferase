# Tetree benchmarks

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This directory has two JMH (Java Microbenchmark Harness) benchmarks for the Tetree caches in `lucien/src/main/java/com/hellblazer/luciferase/lucien/tetree/TetreeLevelCache.java`. The benchmarks do not produce any measured figures in this file. Run them to get numbers, and record the date, host and JVM with any result you keep.

## Benchmark files

### TetreeLevelCacheBenchmark.java

Compares level extraction from SFC indices. Each operation has a `cached*` method, which calls `TetreeLevelCache.getLevelFromIndex`, and an `original*` method, which calls the pre-cache implementation kept in the benchmark. The methods cover single lookups and small, medium and large batches, plus the index arrays used for each size.

### TetreeParentChainBenchmark.java

Measures parent-chain traversal and type computation on deep and shallow Tet chains. The class defines six methods, all named `original*`: `originalDeepParentChain`, `originalMediumParentChain`, `originalShallowParentChain`, `originalSingleParent`, `originalTypeComputation` and `originalWorstCase`. It has no `cached*` counterpart, so it does not compare the cache against a baseline.

## Running the benchmarks

Both classes declare a `main` method, and that is the supported way to run them. Each `@Benchmark` method is measured by JMH with the annotations in the class: two forks with a 2 GB heap, 5 warmup iterations and 10 measurement iterations for the level-cache benchmark.

```bash
java -cp target/test-classes:target/classes:target/dependency/* \
     com.hellblazer.luciferase.lucien.tetree.benchmark.TetreeLevelCacheBenchmark
```

The classpath needs `target/dependency/`, which the lucien build does not create by default. Populate it first with the Maven dependency plugin's `copy-dependencies` goal. To pick benchmarks by regex and set JMH options, use the JMH runner:

```bash
java -cp target/test-classes:target/classes:target/dependency/* \
     org.openjdk.jmh.Main ".*TetreeLevelCache.*" -f 1 -wi 3 -i 5 -t 1
```

Both classes check `CIEnvironmentCheck.isRunningInCI()` in `main` and print a skip message instead of running in CI.

These benchmark classes have no JUnit `@Test` methods. `mvn test -Dtest=<BenchmarkClass>` therefore does not run the JMH methods. The root `pom.xml` excludes `**/*Benchmark*.java` from the default surefire run (line 577).

## Dependencies

The JMH dependencies are already in `lucien/pom.xml`: `jmh-core` and `jmh-generator-annprocess`, both at `${jmh.version}`, which the root `pom.xml` sets to 1.37. Nothing needs to be added to run these benchmarks.

## Interpreting results

- Throughput benchmarks (`@BenchmarkMode(Mode.Throughput)`) report operations per millisecond. Higher is better.
- Average-time benchmarks report nanoseconds per operation. Lower is better.
- Compare each `cached*` method with its `original*` partner at the same batch size.
- Check the scaling across small, medium and large batches. A cache that helps only at one size is not a general win.
- Keep parent-chain results separate from level-cache results. The parent-chain class has no baseline pair.

## Caches under test

`TetreeLevelCache` holds these tables, all in `TetreeLevelCache.java`:

- `HIGH_BIT_TO_LEVEL` and `SMALL_INDEX_TO_LEVEL`: lookup tables for level extraction.
- `TYPE_TRANSITION_CACHE`: a flat table of 6 types by 256 by 256 levels.
- `PARENT_CHAIN_CACHE`: per-entry holders of parent chains.

The `cacheIndex`, `cacheParent`, `cacheParentChain`, `cacheParentType` and `cacheTetreeKey` methods fill the caches, and `clearCaches()` empties them. `getCacheHitRate()` reports the hit rate.

## Best practices

1. Run with the warmup iterations the class declares. Do not cut them to save time.
2. `TetreeLevelCacheBenchmark` seeds its random inputs (`new Random(42)`), so runs compare the same inputs.
3. Run on an idle host. On the shared lab hosts, run through `lab-run` so the scheduler sees the load.
4. Record the date, the host, the JVM and the exact command with any result you keep.
