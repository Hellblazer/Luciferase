# SIMD in Sentry

**Last Updated**: 2026-12-16
**Status**: Current

## Summary

At HEAD (2026-12-16), `sentry` has no SIMD code. No Java source in the module uses `jdk.incubator.vector`, and no class implements a SIMD predicate, a predicate factory, or a batch operation.
## What the build still declares

`sentry/pom.xml` has two profiles that refer to SIMD. Neither has code behind it.

- **`simd-preview`**:
  - Sets the property `sentry.enableSIMD` to `true`.
  - Adds `src/main/java-simd` as a source directory through `build-helper-maven-plugin`. That directory does not exist.
  - Sets the surefire `argLine` to `--enable-preview --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Dsentry.enableSIMD=true -Xmx512m -Xms256m`.
- **`benchmark-simd`**: runs `com.hellblazer.sentry.benchmark.SIMDBenchmark` through `exec-maven-plugin`. That class does not exist.

No Java code in `sentry/src/main` or `sentry/src/test` reads `sentry.enableSIMD`. The property has no effect on the code.

The `simd-preview` profile's `argLine` replaces the inherited surefire `argLine` for this profile. Its comment says the flags must match the root `pom.xml`.

## Running the profiles

```bash
mvn -pl sentry -Psimd-preview test
mvn -pl sentry -Psimd-preview test -Dtest=RebuildTest
```

The first command runs the module's tests with the preview and incubator flags. Those flags have no effect on sentry's own code at HEAD.

## If SIMD work resumes

A SIMD predicate would need, at minimum:

1. A scalar implementation kept as the reference, and a test that compares the two on the same inputs.
2. A plan for the `jdk.incubator.vector` status on the target JDK, which is 25 for this repository.
3. A measurement in `doc/perf/` with its commit, JDK, and machine, per `PERFORMANCE_GUIDE.md`.

The predicates in use are `GeometryAdaptive` calls on `Vertex` and `Tetrahedron` (see `DELAUNAY_ALGORITHMS.md`). A batch form would change the ear loop in `MutableGrid.insertCoreWithAllocator`, which currently handles one ear at a time.

Either remove the two profiles or implement the code they expect. Until one of those happens, the profiles are configuration without a feature.
