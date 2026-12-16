# DSOC comprehensive test plan

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Purpose

This plan lists what the DSOC tests in lucien should cover, and which classes hold each area. It gives no speedup or
scene figures. None were measured in this repository.

For the list of test classes, see [DSOC_TESTING_GUIDE.md](DSOC_TESTING_GUIDE.md). For running the performance tests, see
[DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md).

## Components under test

| Component | Package | Role |
| --------- | ------- | ---- |
| `DsocController` | `occlusion` | Entry point. Owns the DSOC state and the frame counter. |
| `DSOCConfiguration` | `occlusion` | Settings and defaults. |
| `TemporalBoundingVolume` | `occlusion` | Per-entity bounding volume valid for a number of frames. |
| `TBVStrategy`, `AdaptiveTBVStrategy`, `FixedDurationTBVStrategy` | `occlusion` | How long a TBV is valid and how large it is. |
| `HierarchicalZBuffer`, `AdaptiveZBufferConfig` | `occlusion` | Depth buffer used for occlusion tests. |
| `HierarchicalOcclusionCuller` | `occlusion` | Runs the occlusion tests and keeps its counters. |
| `VisibilityStateManager` | `occlusion` | Entity visibility states and statistics. |
| `LCAMovementOptimizer` | `occlusion` | Finds the lowest common ancestor of old and new positions so a move updates fewer nodes. |
| `OcclusionAwareSpatialNode` | `occlusion` | Node that carries TBVs. |
| `FrustumGeometry` | `occlusion` | Frustum-to-geometry callback used by the culler. |

## Unit tests

- TBV validity. A TBV holds for its validity duration and no longer. Check the expiry boundary with a fixed frame
  count. Use `TemporalBoundingVolume` and the strategy classes directly.
- TBV coverage. The TBV contains the entity's bounds at the start of its validity period.
- Strategy parameters. `AdaptiveTBVStrategy` and `FixedDurationTBVStrategy` return the parameters their factories
  set. Test each factory method (`defaultStrategy`, `staticSceneStrategy`, `dynamicSceneStrategy`,
  `conservativeStrategy`, `aggressiveStrategy`).
- Configuration. `DSOCConfiguration` defaults, and each `with...` method changes exactly one field.
- Z-buffer sizing. `AdaptiveZBufferConfig` and `HierarchicalZBuffer` size the buffer from the requested width and
  height, within the limits the config sets.
- Visibility states. `VisibilityStateManager` moves entities between states as the culler reports results, and its
  counters match the entity count.

## Integration tests

- Enable DSOC on each index type that extends `AbstractSpatialIndex` (`Octree`, `Tetree`, `Prism`, `SFCArrayIndex`,
  `PyramidIndex`) and cull a fixed scene. Check that the visible set matches the set without DSOC, except for entities
  the culler is allowed to hide.
- Move entities through `updateEntity` and check that the TBV is refreshed when it expires.
- Check that `getDSOCStatistics()` reports `dsocEnabled` as `false` when DSOC is off.
- Run the auto-disable path (`DSOCAutoDisableTest`) and check the index keeps returning correct results after it turns
  DSOC off.

## Correctness checks

- Occlusion is conservative: an entity that is visible without occlusion must not be culled when its occluders are
  static and the TBV is valid. Use a scene where the answer is known by construction.
- For the same camera and frame, a single-threaded and a multi-threaded caller should get the same visible set. No test
  of this exists yet; add one before relying on it. The concurrency tests that exist check counters and stability (for
  example `DsocAutoDisableDeterministicTest.concurrentDsocCullsLoseNoCounts`), not the visible set.
- Frame counters only advance through `nextFrame()`.

## Edge cases

- An empty index and an index with one entity.
- Entities at the boundary of the index bounds, and entities that span several nodes.
- A camera inside an occluder, and a camera looking at no entities.
- The minimum and maximum Z-buffer sizes accepted by the configuration.
- Zero-velocity entities and entities that move on every frame.

## Performance and memory

Performance tests are described in [DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md). Memory
behaviour under load is covered by `DSOCMemoryStressTest`. This plan does not set performance thresholds; a threshold
needs a measured baseline with its host and date.

## Regression

`DSOCPerformanceRegressionTest` holds regression checks. When a check starts to fail, record the host, the commit, and the
measured value before changing the threshold.

## Out of scope

- Comparisons with external implementations or published figures. None are reproduced here.
- Rendering output. The tests check the culled sets, not images.
