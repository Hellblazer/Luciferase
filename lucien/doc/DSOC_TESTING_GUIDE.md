# DSOC testing guide

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This guide lists the DSOC test classes, how to run them, and what each group covers. The test sources are in
`lucien/src/test/java/com/hellblazer/luciferase/lucien/occlusion/` and `.../benchmark/`.

## Test documents

- [DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md): the disabled performance tests and the JMH
  benchmark, with how to run them.
- [DSOC_TESTING_COMPREHENSIVE.md](DSOC_TESTING_COMPREHENSIVE.md): the wider test plan. Check it against the test sources
  before relying on it.

## Test classes

Classes in `occlusion` (names as in the source tree, 2026-12-16):

| Class | Covers |
| ----- | ------ |
| `DSOCIntegrationTest` | DSOC inside an index (integration) |
| `DSOCAwareSpatialIndexTest` | index-level DSOC behavior |
| `DSOCAutoDisableTest` | the auto-disable path |
| `DSOCConfigurationTest` | `DSOCConfiguration` defaults and `with...` methods |
| `DSOCEdgeCaseTest` | edge cases |
| `DSOCMemoryStressTest` | DSOC under entity churn, many frames and entities, configuration changes and eight threads: counts and bookkeeping (default build), heap bounds (`performance`) |
| `DsocEntityStateLifecycleTest` | what DSOC keeps per entity is dropped with the entity |
| `DsocConcurrentCullTest` | two threads culling two cameras at once |
| `DsocCullLockOrderTest` | an occlusion cull under the index's read or write lock, with a writer and another cull queued: no cycle |
| `DsocFramePoolTest` | the Z-buffer frames: how many cull at once, a frame returned when a cull fails to set up, the wait for a frame not charged to the auto-disable valve (one time source), memory reported as the sum of the buffers, frames following the buffer's size, the older culler methods not disturbing a frame, camera arguments with DSOC off |
| `EntityManagerBoundsFlagTest` | every way to give an entity bounds goes through the manager, which sets the flag the standard cull reads |
| `DsocTraversalOrderTest` | the occlusion walk goes nearest node first on every index type |
| `StandardCullNarrowFrustumTimingTest` | what the standard cull costs on narrow frustums (`performance`) |
| `DSOCPerformanceRegressionTest` | regression checks |
| `DSOCZBufferAdaptationTest` | Z-buffer sizing |
| `DSOCPerformanceTest` | performance, disabled by default |

Other occlusion tests in the same package cover the culler and the other index types (for example `CrossIndexDSOCTest`,
`HierarchicalOcclusionCullerTest` and `PrismDSOCTest`).

## Running

```bash
mvn test -Dtest='DSOC*Test'
mvn test -Dtest=DSOCIntegrationTest
```

The performance and benchmark classes are `@Disabled`. Run them as described in
[DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md).

## What the tests should cover

- Temporal bounding volume creation and expiry, through the `occlusion` classes.
- Z-buffer sizing, through `DSOCZBufferAdaptationTest` and `HierarchicalZBuffer`.
- Configuration defaults and validation, through `DSOCConfigurationTest`.
- Auto-disable when DSOC costs more than it saves, through `DSOCAutoDisableTest`.
- Memory growth under many entities, through `DSOCMemoryStressTest` (the heap bounds are `@Tag("performance")`; the rest checks counts and runs in the default build).
- Culling results for occluded and visible entities, through the integration tests.

## Practice

- Run the same scene with DSOC disabled and enabled before trusting a result.
- Use fixed seeds and fixed clocks so a failure can be reproduced. Inject a `Clock` rather than reading system time.
- Use dynamic ports if a test starts a server.
