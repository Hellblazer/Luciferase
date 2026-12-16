# SIMD Infrastructure

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

## Overview

Lucien has an opt-in SIMD layer built on the JDK Vector API (`jdk.incubator.vector`). It has three parts: runtime detection and an enable switch in `VectorAPISupport`, a Maven profile that puts the incubator module on the compile and test classpath, and a Morton encoder in `SIMDMortonEncoder`. SIMD is off unless the Vector API is on the classpath and SIMD is enabled.

Performance figures are not kept in this file. The Morton encoding figures and their benchmark sources are in `PERFORMANCE_METRICS_MASTER.md`.

## Runtime detection: VectorAPISupport

Source: `lucien/src/main/java/com/hellblazer/luciferase/lucien/internal/VectorAPISupport.java`

- `isVectorAPIPresent()` is true when `jdk.incubator.vector.Vector` can be loaded.
- `isAvailable()` is true when the Vector API is present and SIMD is enabled.
- `setEnabled(boolean)` returns the resulting state. Enabling returns false, and logs a warning, when the Vector API is absent.
- `getCPUCapability()` returns a `VectorCapability`, and `getStatus()` returns a readable status line.
- At class load, SIMD is enabled when the system property `lucien.enableSIMD` is `true` and the Vector API is present.

```java
if (VectorAPISupport.isAvailable()) {
    // SIMD path
} else {
    // scalar path
}
```

### CPU capability

`VectorCapability` has four values, with the lane count for 64-bit elements:

| Value | Description | Lanes |
|-------|-------------|-------|
| `AVX2` | x86_64, 256-bit | 4 |
| `AVX512` | 512-bit. Declared, but detection never returns it | 8 |
| `ARM_NEON` | ARM64, 128-bit | 2 |
| `SCALAR` | Unknown architecture | 1 |

Detection reads the `os.arch` system property. It reads `java.vm.name` only to log a GraalVM case, which still gives `AVX2`. An `aarch64` or `arm64` value gives `ARM_NEON`. An `amd64` or `x86_64` value gives `AVX2`, even on AVX-512 hardware. Nothing returns `AVX512` today. Any other value gives `SCALAR`. No CPU instruction set is probed at run time.

## Morton encoding: SIMDMortonEncoder

Source: `lucien/src/main/java/com/hellblazer/luciferase/lucien/simd/SIMDMortonEncoder.java`

Public methods: `encode(int x, int y, int z)`, `encodeBatch(int[] x, int[] y, int[] z, long[] output, int count)`, `getBatchSize()`, and `isSIMDAvailable()`. The vector species is `LongVector.SPECIES_PREFERRED` and `IntVector.SPECIES_PREFERRED`, so the lane count depends on the JVM and CPU.

As of 2026-12-16 no class in `src/main` other than `simd/` and `VectorAPISupport` refers to the encoder. `MortonKey` does not call it.

## Maven profile: simd-preview

Source: `lucien/pom.xml`, profile `simd-preview`.

- Sets the property `lucien.enableSIMD` to `true`.
- Adds `--add-modules jdk.incubator.vector` to the compiler arguments.
- Appends `-Dlucien.enableSIMD=true` to the surefire `argLine`, which starts from `${lucien.surefire.argLine.base}`. The base sets `--enable-preview`, `--add-modules jdk.incubator.vector`, `--enable-native-access=ALL-UNNAMED`, `-Xmx8g` and `-XX:MaxMetaspaceSize=512m`.

The release level is `java.target.version` in the root `pom.xml`, which is 25.

## Building and testing

```bash
# Default build; SIMD disabled at run time
mvn clean install

# SIMD profile on
mvn clean install -Psimd-preview
mvn test -Psimd-preview -Dtest=VectorAPISupportTest
```

Test classes:

- `lucien/src/test/java/com/hellblazer/luciferase/lucien/internal/VectorAPISupportTest.java`
- `lucien/src/test/java/com/hellblazer/luciferase/lucien/simd/SIMDMortonEncoderTest.java`
- `lucien/src/test/java/com/hellblazer/luciferase/lucien/simd/SIMDMortonIntegrationTest.java`
- `lucien/src/test/java/com/hellblazer/luciferase/lucien/simd/SIMDMortonPerformanceTest.java`
- `lucien/src/test/java/com/hellblazer/luciferase/lucien/simd/MortonEncodingSIMDBenchmark.java`

## Benchmark harness

Source: `lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/simd/SIMDMortonBenchmarkHarness.java`

This is a JMH class with `@Benchmark` methods and a `main` method. It has no JUnit `@Test` methods, so `mvn test -Dtest=SIMDMortonBenchmarkHarness` does not run it as a test. Run it through its `main` method on the test classpath. The SIMD arm needs the `jdk.incubator.vector` module flag that `simd-preview` sets.

- Parameters: `level` in {10, 15, 20}, and `useSIMD` in {false, true}.
- Benchmark methods: `benchmarkMortonEncode`, `benchmarkCalculateMortonIndex`, `benchmarkMortonDecode`, `benchmarkMortonRoundTrip`, `benchmarkBatchEncode`.

Follow `PERFORMANCE_TESTING_PROCESS.md` for how results are recorded.

## Troubleshooting

Vector API not detected. The log shows that the Vector API is not present. Add `--add-modules jdk.incubator.vector` to the JVM arguments, or use `-Psimd-preview` for Maven.

SIMD requested but not active. The log line is "SIMD requested but Vector API not available". Check that the JDK is 25 or later and that the module flag is set. Both checks apply at class load, so set the flags before the first use of `VectorAPISupport`.

Incubator warning. `WARNING: Using incubator modules: jdk.incubator.vector` is expected.

## IDE configuration

Give the IDE the same VM options as the test runs: `--add-modules jdk.incubator.vector` and `-Dlucien.enableSIMD=true`. In IntelliJ IDEA, the Maven profile `simd-preview` can be checked in the Maven tool window.
