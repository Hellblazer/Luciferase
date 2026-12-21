# DSOC (dynamic scene occlusion culling) API

**Last Updated**: 2026-12-20
**Status**: Current
**Owner**: Project Maintainers

## Overview

DSOC culls entities that a closer occluder hides from the camera. Each moving entity can carry a temporal bounding volume
(TBV), a box that is valid for a number of frames, so the occlusion test does not have to run every frame. The public
entry points are on `AbstractSpatialIndex`, so every index type that extends it has them (`Octree`, `Tetree`, `Prism`,
`SFCArrayIndex`, `PyramidIndex`). The machinery is in the `occlusion` package, and `DsocController` ties it together.

## Configuration

`DSOCConfiguration` (package `occlusion`) holds the settings. Its factory methods are:

- `DSOCConfiguration.defaultConfig()`
- `DSOCConfiguration.highPerformance()`
- `DSOCConfiguration.highQuality()`
- `DSOCConfiguration.staticScene()`
- `DSOCConfiguration.dynamicScene()`

Each setting has a `with...` method that returns the configuration, for example `withEnabled(boolean)`,
`withTBVStrategy(TBVStrategy)`, `withMaxTBVsPerEntity(int)`, `withTBVRefreshThreshold(float)`,
`withBatchUpdateSize(int)`, `withUpdateCheckInterval(int)`, `withPredictiveUpdates(boolean)`,
`withPredictiveUpdateLookahead(int)`, `withAggressiveCleanup(boolean)`, `withEnableHierarchicalOcclusion(boolean)` and
`withZPyramidLevels(int)`.

```java
DSOCConfiguration config = DSOCConfiguration.defaultConfig()
    .withEnabled(true)
    .withEnableHierarchicalOcclusion(true)
    .withTBVStrategy(AdaptiveTBVStrategy.defaultStrategy())
    .withUpdateCheckInterval(10);
```

Configuration fields are set in the constructor and the `with` methods. Read `DSOCConfiguration.java` for the defaults;
this document does not repeat them.

## Enabling DSOC

```java
index.enableDSOC(config, 1280, 720);   // width and height are stored; the Z-buffer size is chosen by AdaptiveZBufferConfig
index.enableDSOC(config);
boolean on = index.isDSOCEnabled();
```

Enabling DSOC does not by itself switch the occlusion path on. `frustumCullVisible` runs the standard cull until the
index holds at least 50 entities and a cull returns three or more entities with explicit bounds whose volume is above
`config.getMinOccluderVolume()`; the next call after that takes the occlusion path. Entities inserted without bounds are
never occluders. `minOccluderVolume` is in world units cubed, so the default (100) suits a scene hundreds of units wide
and a smaller value is needed for a scene in the unit cube. The controller switches DSOC off again when it costs more
than 1.2 times the standard cull. See [DSOC_CURRENT_STATUS.md](DSOC_CURRENT_STATUS.md) for what this was measured to
save (nothing).

## Per-frame calls

```java
index.updateCamera(viewMatrix, projectionMatrix, cameraPosition);  // float[] matrices, Point3f position
long frame = index.nextFrame();      // advances the frame counter and returns it
long current = index.getCurrentFrame();
```

The matrices are row-major with GL clip conventions: `m[row * 4 + col]`, the translation in elements 3, 7 and 11,
`w > 0` in front of the camera and NDC z in [-1, 1]. A column-major matrix is read as its transpose, and then nothing is
occluded. The frustum passed to `frustumCullVisible` must describe the same camera; DSOC does not check.

Call `updateCamera` before the culling call in each frame. `nextFrame` and `getCurrentFrame` are on `AbstractSpatialIndex`.

## Culling

```java
Frustum3D frustum = Frustum3D.createPerspective(
    cameraPosition, lookAt, up, fovy, aspectRatio, nearDistance, farDistance);

List<FrustumIntersection<LongEntityID, String>> visible =
    index.frustumCullVisible(frustum, cameraPosition);
```

`frustumCullVisible(Frustum3D, Point3f)` returns `FrustumIntersection` records. Each record has `entityId()`,
`content()`, `distanceFromCamera()`, `closestPoint()`, `visibilityType()` and `bounds()`.
The overload `frustumCullVisible(Frustum3D)` returns a `List<ID>` and takes no camera position.

## Statistics

```java
Map<String, Object> stats = index.getDSOCStatistics();
index.resetDSOCStatistics();
```

When DSOC is enabled, `DsocController.getStatistics()` returns at least these keys: `dsocEnabled`, `currentFrame`,
`dsocFrameCount`, `standardFrameCount`, `shadowSampleCount`, `shadowDsocTotalTime`, `shadowStandardTotalTime` and
`totalEntities`. The visibility manager and the occlusion culler add more keys: `activeTBVs`, `entitiesVisible`,
`entitiesOccluded`, `tbvsTested`, `tbvsExpired`, and the rates `entityOcclusionRate` and `tbvHitRate` (the last two only
once the culler has tested entities). When DSOC is disabled, the map holds `dsocEnabled` set to `false`.

## TBV strategies

`TBVStrategy` is the interface. The implementations in `occlusion` are:

- `AdaptiveTBVStrategy` (constructor takes minimum and maximum validity duration, a velocity threshold, a size influence
  factor, a base expansion factor and an adaptive expansion rate). Factories: `defaultStrategy()`,
  `staticSceneStrategy()`, `dynamicSceneStrategy()`.
- `FixedDurationTBVStrategy` (constructor takes the validity duration in frames, optionally with an expansion factor).
  Factories: `defaultStrategy()`, `conservativeStrategy(int)`, `aggressiveStrategy(int)`.

```java
TBVStrategy strategy = new FixedDurationTBVStrategy(60);   // 60 frames
```

## Forcing an update

The index does not expose a per-entity force-update method. An entity's TBV is refreshed when it moves through
`updateEntity`. `DsocController.getEntitiesNeedingUpdate()` returns the IDs that the controller reports as needing an
update. That method is on `DsocController`, not on the index.

## Example loop

```java
Octree<LongEntityID, String> index = new Octree<>(idGenerator);
index.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true), 1280, 720);

for (int i = 0; i < 1000; i++) {
    index.insert(idGenerator.generateID(), randomPosition(), (byte) 10, "Entity" + i);
}

while (rendering) {
    index.updateCamera(viewMatrix(), projectionMatrix(), cameraPos);
    index.nextFrame();
    List<FrustumIntersection<LongEntityID, String>> visible =
        index.frustumCullVisible(viewFrustum(), cameraPos);
    for (var hit : visible) {
        render(hit.entityId(), hit.content());
    }
    for (LongEntityID id : movingEntities) {
        index.updateEntity(id, nextPosition(id), (byte) 10);
    }
}
```

## Threading

`DsocController` and the index use the index's locks. Calls from a render thread and from an update thread can
interleave. This document does not state a locking guarantee beyond what the code says; read `DsocController` before
relying on one.

## Related

- [DSOC_TESTING_GUIDE.md](DSOC_TESTING_GUIDE.md): tests for this API
- [DSOC_CURRENT_STATUS.md](DSOC_CURRENT_STATUS.md): status of the work
- [FRUSTUM_CULLING_API.md](FRUSTUM_CULLING_API.md): frustum culling without occlusion
