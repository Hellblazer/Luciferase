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
index.enableDSOC(config, 1280, 720);   // the Z-buffer is 1280 x 720 when it is allocated
index.enableDSOC(config);              // 1024 x 1024
boolean on = index.isDSOCEnabled();
```

The Z-buffer has the requested size, each side limited to 128 to 2048 (`AdaptiveZBufferConfig.forSize`), with pyramid
levels taken from the smaller side (one level per halving down to 16 pixels). A size that matches one of the predefined
configurations (128, 256, 512, 1024, 2048 square) gets that configuration. Once allocated the buffer is not released
when the entity count falls below 50 or the occluders go away; it stays until DSOC is disabled, and `adaptResolution`
may resize it. The width and height are the resolution the Z-buffer tests at, so give the resolution of the view the
cull is for, or less.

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
`w > 0` in front of the camera and NDC z in [-1, 1]. A column-major matrix is read as its transpose. Measured
(`DsocOcclusionCorrectnessTest.aTransposedMatrixIsNotRejectedAndTheResultIsMeasured`, 3 seeds, 12 frames, all three
index types, 5,815 visible and 5,417 hidden entity-frames): in those test scenes the transposed matrices drop no visible
entity and cull no hidden one, because there every occluder projects off the screen or behind the eye and the Z-buffer
proves nothing. That is a property of the scenes, not a guarantee: a transposed matrix is a different camera, and a scene
whose occluders the wrong camera happens to put in view could be culled by it. The
frustum passed to `frustumCullVisible` must describe the same camera; DSOC does not check (the test
`cameraMatricesAgreeWithTheFrustum` checks that the matrices and the frustum of the test scenes agree). The near and far
distances are those of the projection matrix: `HierarchicalZBuffer.updateCamera` takes `nearPlane` and `farPlane`
arguments and does not use them.

Until `updateCamera` has been called (no view or no projection matrix), the controller takes the standard path: it does
not activate the Z-buffer and `frustumCullVisible` returns the standard cull. It used to substitute identity matrices,
which on a unit-scale index drop visible entities.

Call `updateCamera` before the culling call in each frame. `nextFrame` and `getCurrentFrame` are on `AbstractSpatialIndex`.

## Culling

```java
Frustum3D frustum = Frustum3D.createPerspective(
    cameraPosition, lookAt, up, fovy, aspectRatio, nearDistance, farDistance);  // tested: near 1e-4 to 1 of the scene size, at scales 1, 10 and 1000

List<FrustumIntersection<LongEntityID, String>> visible =
    index.frustumCullVisible(frustum, cameraPosition);
```

`frustumCullVisible(Frustum3D, Point3f)` returns `FrustumIntersection` records. Each record has `entityId()`,
`content()`, `distanceFromCamera()`, `closestPoint()`, `visibilityType()` and `bounds()`.
The overload `frustumCullVisible(Frustum3D)` returns a `List<ID>` and takes no camera position.

### What the occlusion path does

The occlusion path walks the frustum's nodes front to back. For each node it builds a test volume that covers every
entity filed in the node: the union of the entities' current bounds, a point for an entity without bounds. It is
computed on each cull from the entities' bounds as they are then, so there is nothing to invalidate; the cost is one
bounds lookup per entity of each node the frustum reaches. If the Z-buffer says the volume is hidden, the node's
entities are skipped. Otherwise each entity is tested on its own: an entity with bounds by its box, an entity without
bounds by its position, the same as the standard cull tests it, and a visible entity with bounds above
`minOccluderVolume` is rendered into the Z-buffer as an occluder. A node is never rendered as an occluder (neither its
cell nor the union of its entities' bounds is solid), and `DSOCConfiguration.renderNodesAsOccluders` has no effect.

Moves of hidden entities can be deferred. An entity found hidden that was visible before gets a temporal bounding
volume when it has dynamics (a velocity above `velocityThreshold`, or `alwaysCreateTbv`). While it holds a valid TBV
whose quality is above `tbvRefreshThreshold`, `updateEntity` is not applied: the index keeps the entity at the position
it had and the controller keeps where it is going. The occlusion path tests such an entity at its new position on every
cull; when it is visible there, it is returned (with the new position), marked visible and flagged in
`getEntitiesNeedingUpdate()`.

The deferral ends, and the move is applied through the index's own update path under its write lock, when

- the entity is found visible at its new position (the move is applied right after that cull returns);
- its TBV expires or its quality falls below `tbvRefreshThreshold` (at `nextFrame()`, or when a cull finds it);
- DSOC is auto-disabled by the overhead valve, is replaced by another `enableDSOC` call, or a cull takes the standard
  path (the skip rule, an inactive Z-buffer, no camera matrices);
- the entity is updated again.

A pending move is dropped, not applied, when the entity is removed, inserted again (also with the same id into
another tree) or the index is cleared, and a stored position that has changed since the deferral voids it too. The
rule for every other query: k-NN, range, ray, collision and `getEntityPosition` see the old position of an entity only
while it is hidden behind a valid TBV and its move is deferred. One limit: a thread that holds the index's read lock
cannot take the write lock, so a move that ends during a call made under the read lock is applied by the next call that
is not. The DSOC cull's result records (distance, closest point, visibility type, bounds) are the standard cull's
records for the same entity.

Limits of deferral. Only the newest destination is kept, but every deferred call gives the entity's dynamics (when
auto-dynamics is on and the entity has them) its position at the time of the call, and applying the move later gives
them nothing: the velocity they estimate is the speed between the deferred samples, not an average over the deferral.
A pending move is applied under the write lock with its check and its update
inside one critical section, so a newer `updateEntity` is never overtaken by an older destination. The box tested at a
pending destination is the entity's current box (bounds or collision shape changed while pending) translated by the
move. `enableDSOC` takes the index's write lock for the swap (it applies the previous controller's pending moves,
builds and publishes the new one under it) and throws `IllegalStateException` on a thread that holds the read lock; a
cull or `nextFrame()` on such a thread does not block and leaves the move pending.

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
interleave.

An occlusion cull writes a Z-buffer, the camera matrices it projects through and an occluder count. Each cull works in
a frame of its own: a buffer from a small pool (at most four frames at once), cleared and set to the cull's camera. The
culler also keeps its own Z-buffer, which only its older methods use (`beginFrame`, `endFrame`, `isNodeOccluded`,
`isEntityOccluded`, `renderOccluder`, `isTBVVisible`; for one thread at a time, and a begin-to-end span of them does not
touch an open frame). So at most five buffers are held: 7 MB at 512 x 512 (1.4 MB each), 27 MB at 1024 x 1024, 109 MB at
2048 x 2048. `HierarchicalOcclusionCuller.getMemoryUsage()` reports the sum of the buffers held, idle or in use. A frame's
buffer has the size of the culler's own buffer when it is taken; buffers made at another size (after `resizeBuffers` or
`adaptResolution`) are dropped when next taken. Occlusion culls run side by side, and a fifth waits for a frame to close.
Standard culls use no frame. A cull takes the index's
read lock first and then its frame, so a thread that holds the read lock or the write lock may cull, and a writer
queued behind readers cannot block a cull (`DsocCullLockOrderTest`). The wait for a frame is not counted as the occlusion
path's time by the auto-disable check.

The camera set by `updateCamera` is one per index. Threads that cull different cameras at once call
`index.frustumCullVisible(frustum, cameraPosition, viewMatrix, projectionMatrix)`, which takes the camera as an argument
and leaves the index's camera alone; with DSOC off the matrices are not read. `DsocConcurrentCullTest` checks that each of
two such threads gets the result it would get alone, and that the occlusion path (not the standard cull) answered.

DSOC holds a visibility state, a TBV and an update flag per entity; all three are dropped when the entity is removed,
inserted again or the index is cleared.

## Related

- [DSOC_TESTING_GUIDE.md](DSOC_TESTING_GUIDE.md): tests for this API
- [DSOC_CURRENT_STATUS.md](DSOC_CURRENT_STATUS.md): status of the work
- [FRUSTUM_CULLING_API.md](FRUSTUM_CULLING_API.md): frustum culling without occlusion
