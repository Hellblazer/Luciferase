# DSOC (dynamic scene occlusion culling): measured status

**Last Updated**: 2026-12-20
**Status**: Current (Luciferase-8znoq.71)

This replaces the July 2025 status page, whose "2.0x speedup", "1.5x to 4x improvement by scene size" and "TBV
activation: active when moving entities present" claims are not borne out by anything in the tree. What follows is what
the code does and what the tests measure.

## What DSOC does

With `enableDSOC` and a configuration, `frustumCullVisible(frustum, camera)` runs the standard frustum cull until the
Z-buffer is active, and then the occlusion path. The occlusion path walks the frustum's nodes front to back, tests each
entity's box against a hierarchical Z-buffer, drops the entities that are provably behind what is already in the buffer,
and renders each surviving entity above the occluder volume into the buffer as an occluder. Everything below was
checked against `DsocOcclusionCorrectnessTest` and `DsocOcclusionTimingTest`.

## Activation

Before 2026-12-20 nothing turned DSOC on. The Z-buffer was meant to be allocated lazily "when 3+ occluders are
present", but the occluders were counted only inside the occlusion path, and that path returns the standard cull until
the Z-buffer is active. With `enableDSOC` alone, 300 culls gave `dsocFrameCount` 0 and `occludersRendered` 0. Only the
test hook `forceZBufferActivation()` started it.

Now, while the Z-buffer is inactive and the index holds at least 50 entities, `DsocController.frustumCullVisible` scans
the standard cull's result. When three or more visible entities have explicit bounds with a volume above
`DSOCConfiguration.minOccluderVolume`, it allocates the Z-buffer, and the next frame takes the occlusion path
(`DsocActivationTest`). Fewer than three occluders, or fewer than 50 entities, leave DSOC off. The auto-disable safety
valve is unchanged: on one in 16 occlusion frames it also runs the standard cull on the same query and switches DSOC
off when the occlusion path costs more than 1.2 times as much.

The Z-buffer size is chosen by `AdaptiveZBufferConfig.calculateOptimalDimensions` (128x128 or 256x256 for the
activation inputs the culler passes); the width and height given to `enableDSOC` are stored and not used.

## Correctness

The Z-buffer used to drop entities that can be seen. It wrote the box's nearest corner depth over the whole screen
rectangle of an occluder, which marks the rectangle's corners (outside the box) and the deep part of a slanted face as
covered at the nearest depth. On the seeded test scene (600 small entities, 16 slab occluders) that dropped 8 of the
roughly 290 visible entities on the first frame, on all three index types. It now renders, for each axis, the face of the box nearest the camera: the pixels
that lie wholly inside the face's screen quadrilateral get the face's deepest corner depth, so a stored depth is a depth
the box certainly covers. An entity is hidden only when its nearest corner is deeper than every stored depth under its
screen rectangle by more than `1e-5`. A corner at or behind the eye plane, a face nearer than the near plane, and an
uncovered pixel all fall back to "not hidden".

`DsocOcclusionCorrectnessTest` compares the result with an oracle that shares no code with the Z-buffer: an entity is
visible when its box meets the frustum and some sample point on a camera-facing face is inside the frustum with the
segment to the camera clear of every occluder box. Over 40 frames, with entities and one occluder moving every frame
and the camera drifting, on Octree, Tetree and Prism, over two scenes (slabs the size of a node and walls several nodes
wide), no oracle-visible entity is dropped, and DSOC culls 62% to 65% (slabs) and 88% to 90% (walls) of the entities
the oracle calls hidden.

## What does not run

- **Node-level occlusion and nodes as occluders.** `AbstractSpatialIndex.computeNodeBounds` returns null and no index
  overrides it, so `isNodeOccluded` is never called (0 nodes tested in every run) and `renderNodesAsOccluders` renders
  nothing. All culling is per entity. Giving nodes bounds is not enough: a cell is not solid, so rendering it as an
  occluder hides entities behind a sparse cell (an experiment with cell bounds dropped 126 to 201 visible entities on
  the first frame), and an entity can reach out of the cell it is filed in.
- **Temporal bounding volumes.** `VisibilityStateManager.createTBV` is called only from
  `DsocController.tryDeferUpdate`, and only after `getTBV` returned a TBV, so the first TBV is never created. The
  after 40 frames of the correctness scene no entity has a TBV, and an entity update is never deferred.

## Does it save time?

No. On a scene with real occluders (seeded slabs between the camera and the entities), measured on an Apple M4 Max,
Java 25, in alternating windows with medians (`DsocOcclusionTimingTest`), ms per cull; ratio is standard over the side,
and above 1.0 means the side is faster. "Shipped" is `frustumCullVisible` with `enableDSOC` alone (activation, skip
rule, auto-disable); "raw" is the occlusion path called directly.

| Index | Entities | Occluders | Standard | Shipped | Ratio | Raw DSOC | Ratio |
| ----- | -------: | --------: | -------: | ------: | ----: | -------: | ----: |
| Octree | 1,000 | 16 | 0.127 | 0.127 (auto-disabled) | 1.00 | 0.160 | 0.79 |
| Octree | 10,000 | 4 | 1.848 | 2.179 | 0.85 | 1.965 | 0.94 |
| Octree | 10,000 | 48 | 1.862 | 2.103 | 0.89 | 2.051 | 0.91 |
| Octree | 50,000 | 4 | 17.371 | 20.474 | 0.85 | 17.555 | 0.99 |
| Octree | 50,000 | 48 | 16.790 | 17.761 | 0.95 | 16.938 | 0.99 |
| Tetree | 10,000 | 16 | 3.604 | 3.948 | 0.91 | 3.625 | 0.99 |
| Tetree | 50,000 | 4 | 35.666 | 39.401 | 0.91 | 35.349 | 1.01 |
| Tetree | 50,000 | 48 | 35.452 | 36.044 | 0.98 | 34.182 | 1.04 |
| Prism | 10,000 | 16 | 2.974 | 3.309 | 0.90 | 3.058 | 0.97 |
| Prism | 50,000 | 48 | 21.737 | 21.671 | 1.00 | 21.555 | 1.01 |

The full table (27 rows) is printed by `DsocOcclusionTimingTest`. Across it the raw occlusion path runs between 0.72 and
1.04 times the speed of the standard cull; the 1.04 is inside the measurement noise (about 5%). The shipped path is
slower than the raw path because of the shadow baseline (the standard cull runs again on one in 16 frames, about 6%).
Below about 1,000 entities the safety valve switches DSOC off after a few hundred frames.

Where the time goes (Octree, 10,000 entities, 16 occluders, a sampling profile of the occlusion path before the
bookkeeping change below): 38% in `VisibilityStateManager.updateVisibility` (a `ConcurrentHashMap.compute` per entity
per frame), 6.5% in the Z-buffer test, the rest in the traversal the standard cull also does (sorting the node order,
skip-list lookups, the entity position cache). Timed on their own, for 10,000 boxes: the frustum test 0.09 ms, the
Z-buffer clear 0.007 ms, rendering 16 occluders 0.04 to 0.2 ms, the occlusion test 0.5 ms, against a standard cull of
1.8 to 3.6 ms. The bookkeeping fast path (a read for the two steady states) took the raw path from 0.75 to 0.90 of the
standard cull's speed to 0.91 to 1.04.

The Z-buffer does not cost much. The occlusion path still frustum-tests, looks up and sorts every entity in the
frustum, so an occluded entity saves only its result record. For DSOC to win, occluded nodes have to be skipped before
their entities are touched, which needs node bounds that cover the entities filed in the node, and an occluder rule
that does not treat a sparse cell as solid. With cell bounds and no other change the Octree at 50,000 entities ran
1.7 to 1.9 times faster than the standard cull, and returned wrong results (above).

## Settings that matter

- `minOccluderVolume` is in world units cubed. The default, 100, is too large for a scene in the unit cube and too small
  for one in a 1,000-unit cube. Entities without explicit bounds are never occluders.
- The camera matrices given to `updateCamera` are **row-major** with GL clip conventions (`m[row * 4 + col]`,
  `w > 0` in front of the camera, NDC z in [-1, 1]). A column-major matrix (the usual OpenGL memory layout, and what
  several older tests built) is read as its transpose and nothing occludes. See `DsocOcclusionScene.viewMatrix` and
  `perspective` for the pair this documentation was tested with.
- The frustum used for the cull and the matrices given to `updateCamera` must describe the same camera. DSOC does not
  check that they agree.

## Related

- [DSOC_API.md](DSOC_API.md)
- [DSOC_TESTING_GUIDE.md](DSOC_TESTING_GUIDE.md)
