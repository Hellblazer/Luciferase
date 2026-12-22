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

The Z-buffer has the size given to `enableDSOC(config, width, height)` (each side limited to 128 to 2048, levels from
the smaller side). `enableDSOC(config)` gives 1024 x 1024. Until 2026-12-20 the size was ignored and the buffer was 128 or
256 square. Once allocated the buffer stays until DSOC is disabled; it is not released when the entity count falls.
While no camera matrices have been given (`updateCamera` not yet called) the controller takes the standard path and does
not activate: it used to substitute identity matrices, which drop visible entities on a unit-scale index.

## Correctness

The Z-buffer used to drop entities that can be seen. It wrote the box's nearest corner depth over the whole screen
rectangle of an occluder, which marks the rectangle's corners (outside the box) and the deep part of a slanted face as
covered at the nearest depth. On the seeded test scene (600 small entities, 16 slab occluders) that dropped 8 of the
roughly 290 visible entities on the first frame, on all three index types. It now renders, for each axis, the face of
the box turned to the eye: the pixels that lie wholly inside the face's screen quadrilateral (inset by a rounding slack
of at least 1e-3 pixel and at least 8 ulps of the largest coordinate) get the face's deepest corner depth, so a stored
depth is a depth the box certainly covers. An entity is hidden only when its nearest corner is deeper than every stored
depth under its screen rectangle (widened by the same slack) by more than `1e-5`. A corner at or behind the eye plane, a
face nearer than the near plane, coordinates beyond 1e6 pixels and an uncovered pixel all fall back to "not hidden".

`DsocOcclusionCorrectnessTest` compares DSOC with an oracle that shares no code with the Z-buffer or with `Frustum3D`. An
entity is visible when it has a sample point (5 x 5 per camera-facing face for the sparse oracle; 33 x 33 per face plus 257
points on each edge for the dense oracle) that the camera matrices put inside the view volume (in double precision, by
the scene's own projection) with the segment to the eye clear of every occluder box. For each of 10 seeds and every
frame it checks that

- DSOC returns nothing the standard cull would not (the standard result comes from an identical seeded twin index with no
  DSOC, since with DSOC enabled `frustumCullVisible` routes to the controller);
- no oracle-visible entity the standard cull returns is missing from DSOC's result;
- no entity DSOC drops, of those the standard cull returns, has a visible point under the dense sampler;
- hidden entities with a temporal bounding volume are not visible to the oracle.

The scenes: slabs and walls with a camera on an arc in front; slabs with a camera that orbits the scene with roll and a
moving target; occluders and entities all round a camera inside the scene (boxes across the eye plane and the near
plane); wide slabs across a near plane at 0.001 of the scene size; and moving entities with deferred moves. One in
eight small entities has no explicit bounds. On Octree, Tetree and Prism: no visible entity is dropped in any scene, seed
or frame. In these scenes a transposed matrix pair (the column-major layout) drops none and culls none (5,815 visible
and 5,417 hidden entity-frames per index type): every occluder of the test scenes then projects off the screen or behind
the eye, so nothing is proven hidden. That says nothing about other scenes; a transposed matrix is a different camera.

The dense sampler has a resolution: a visible sliver of an entity narrower than about 1/32 of a face (33 samples across
a face) is not seen by it, so "no visible point" means no visible part wider than that.

The proof covers two entry points: `frustumCullVisibleWithDSOC` on every scenario (a forced Z-buffer, so every frame is
a DSOC frame), and the shipped `frustumCullVisible` on the moving scenario (activation by the controller, the shadow
cull, the overhead valve, deferral and the application of ended deferrals), in `theShippedCullDropsNothingOnTheMovingScene`.
The other scenarios do not go through the shipped entry point. Both compare the result records with the standard cull's
(distance, closest point, visibility type, bounds), not only the ids.

Share of the hidden entity-frames DSOC culls, against the dense oracle (seed 0):

| Scene | Octree | Tetree | Prism |
| ----- | -----: | -----: | ----: |
| slabs, arc camera | 69.9% (2628 of 3757) | 72.0% | 66.2% |
| walls, arc camera | 94.3% (10279 of 10899) | 95.0% | 89.1% |
| slabs, orbiting rolling camera | 45.1% (564 of 1250) | 47.0% | 5.2% (65 of 1250) |
| camera inside | 39.3% (157 of 400) | 39.0% (156 of 400) | 18.0% (72 of 400) |
| near-plane slabs (near plane 0.001), camera inside | 25.6% (20 of 78) | 25.6% | 17.9% (14 of 78) |
| moving entities, deferred moves | 67.2% | 65.8% | 61.6% |

These figures are for the standard cull after the node-test fix below (an entity the standard cull used to miss is a
visible entity, so it is not in the hidden count; entities it used to leave out of the result are now in it, so the
Prism camera-inside figure went from 1.3% to 18.0%, the near-plane ones changed with the near plane). The Prism figure
for the orbiting scene (5.2%) is the same as before the fix, so the standard cull's misses were not what held it down
there; the reason was not investigated.

Without the node test (`withEnableNodeOcclusion(false)`) the Octree figures are 65.7% (slabs), 93.7% (walls), 44.6%
(orbit), 39.3% (camera inside), 25.6% (near plane) and 63.6% (moving); the Tetree 67.5%, 94.3%, 45.2%, 39.0%, 25.6%
and 63.4%; the Prism figures do not change. Choosing the face turned to the eye rather than the nearer face by depth changes
nothing in the arc, walls and orbit scenes and adds 4 entity-frames (14 to 18 of 76) in the near-plane scene.

**The standard cull used to miss visible entities, and does not now.** Before this change the standard cull missed, over
the 10 seeds and against the oracle: Octree and Tetree 19 in the camera-inside scene (and 67 and 55 in the near-plane
scene); Prism 325 (orbiting), 384 (camera inside) and 1120 (near-plane); none in the arc and moving scenes. The cause is
one for all three index types, not a fault of any one `doesFrustumIntersectNode`: an entity is filed under the cell of its
position and its box is not limited to that cell (a box of the test scenes reaches 80 units out of a 128-unit
cell; on Prism the cell is about 0.001 and the boxes 0.015 and more). The cull rejected the cell, and every entity filed
in it, when the cell was outside the frustum, whatever the boxes were doing. Every missed entity was filed in a single
cell whose test returned false while its own box intersected the frustum (all of them, in every scene; the camera being
rolled or inside the scene only made it likely). `Prism.getFrustumTraversalOrder` also filtered nodes by the cell test,
so a Prism cell was rejected twice. Now `FrustumCullProvider.frustumAdmitsNode` is the node test of both the standard
cull and the occlusion cull: the cell test first, and for a cell the test rejects, the union of the filed entities'
boxes against the frustum (entities without a box are points in the cell, which the cell test covers). Each entity still
gets its exact test afterwards. `DsocOcclusionCorrectnessTest` asserts that the standard cull misses no entity the oracle
sees, in all six scenes on all three index types, over 10 seeds and every frame (0 misses; the same assertion failed in 7
of the 18 cases before). Cost: an entity that was in a rejected cell is now read and tested, so a narrow frustum costs
more. Measured on an Apple M4 Max with a frustum of 3 degrees over 10,000 and 50,000 entities, after also making the
box test allocation-free (`Frustum3D.intersectsAABB` and `intersects(EntityBounds)` built eight `Point3f` per plane):
Octree 0.80 to 0.9-1.0 ms and 12.0 to 10.4-10.9 ms; Tetree 2.5 to 2.4 ms and 21.1 to 22.5-23.2 ms; Prism 0.95 to 1.8-2.4 ms
and 11.5 to 11.9-12.7 ms (the Prism cell is tiny, so the test of the box is the entity's own test, and the cull now
returns 848 entities of 10,000 where it returned 687). With a 12 degree and a 40 degree frustum it is 6% to 27% faster
than before. The 10,000-entity rows vary by about 25% between runs.

## Node-level occlusion

Node tests were dead: `computeNodeBounds` returned null and no index overrides it. They run now, on a volume that is
sound. For each node the frustum reaches the controller builds the union of the current bounds of the entities filed in
it (the entity's point when it has no bounds), on each cull: one bounds lookup per entity in the node, and nothing to
invalidate. A cached volume was rejected because bounds can change without a node operation
(`CollisionEngine.setEntityCollisionShape`). The union covers every entity of the node, so a node whose union is
occluded holds only occluded entities. A node is never rendered as an occluder: neither its cell nor the union is solid
(an experiment that used cell bounds dropped 126 to 201 visible entities on the first frame, and the same experiment on
the strengthened oracle drops visible entities in 14 test cases). `renderNodesAsOccluders` no longer does
anything.

## Temporal bounding volumes and deferred moves

The first TBV was never created (`createTBV` ran only after `getTBV` returned one), so no update was ever deferred. Now an
entity found hidden that was visible before gets a TBV when it has dynamics (a velocity above `velocityThreshold`, or
`alwaysCreateTbv`). While the TBV is valid and its quality is above `tbvRefreshThreshold`, `updateEntity` on the entity is
deferred: the index keeps the old position and the controller keeps the destination. Each occlusion cull tests every
pending entity at its destination; one that is visible there is returned with the new position, marked visible and
flagged in `getEntitiesNeedingUpdate()`. The move is applied (through the index's update path, under its write lock) as
soon as the deferral ends: the entity is visible at its destination, its TBV expires or falls below the quality threshold
(at `nextFrame()` or in a cull), DSOC is auto-disabled or replaced or a cull takes the standard path, or the entity is
updated again; a pending move is dropped when the entity is removed or inserted again (a stale deferral used to hide a
re-inserted entity: it was tested at the old destination) or the index is cleared. The scenario `moving entities,
deferred moves` moves 120 entities a frame over 40 frames with deferral on; no visible entity is dropped and each entity
that holds a TBV after a cull is one the oracle does not see. While a move is deferred, and only then, other index queries
(k-NN, range, ray, collision, `getEntityPosition`) see the old position. The earlier mixing of frame numbers and wall-clock milliseconds in the entity's dynamics, in code that never
ran, is gone. A deferred move gives the entity's dynamics its position at the time of the deferred call
(`EntityManager.recordDynamicsSample`), and applying the move later gives them nothing, so the velocity is the speed
between the deferred samples and not the average over the whole deferral.

## Does it save time?

No. 81 scenes (3 index types, 1,000, 10,000 and 50,000 entities, 4, 16 and 48 occluders, slabs with a fixed camera, slabs
with a moving camera, walls) measured on an Apple M4 Max, Java 25, in alternating windows (`DsocOcclusionTimingTest`):
the raw occlusion path is faster than the standard cull in 9 of them, by 1.01 to 1.10 at the median, and in 5 of those 9 the smallest paired ratio is below 1.0; in none is it 1.2 times
faster. The raw ratio ranges over 0.09 to 0.69 at 1,000 entities, 0.57 to 0.93 at 10,000 and 0.75 to 1.10 at 50,000; the
shipped ratio over 0.54 to 1.04. It costs more than 1.2 times the standard cull (the class's own overhead target, ratio below 0.833) in 47 rows.
Ratio is standard over the side, from paired trials, median [minimum..maximum]; above 1.0 the side is faster. "Shipped" is
`frustumCullVisible` with `enableDSOC` alone (activation, skip rule, auto-disable); "raw" is the occlusion path called
directly. The Z-buffer here is 512 x 512. Break-even is the time per entity taken out of the result:
(raw - standard) / entities removed.

| Scene | Index | Entities | Occ. | Standard ms | Raw ms | Raw ratio | Shipped ratio | Entities out | Break-even |
| ----- | ----- | -------: | ---: | ----------: | -----: | --------: | ------------: | ------------ | ---------: |
| slabs | Octree | 1,000 | 16 | 0.163 | 0.396 | 0.41 [0.38..0.43] | 1.00 [0.89..1.13] (auto-disabled) | 1016 to 611 | +0.58 us |
| slabs | Octree | 10,000 | 16 | 1.791 | 2.246 | 0.83 [0.60..0.91] | 0.76 [0.63..0.98] | 10016 to 5916 | +0.11 us |
| slabs | Octree | 50,000 | 4 | 18.147 | 22.116 | 0.90 [0.82..0.99] | 0.81 [0.70..0.93] | 50004 to 41966 | +0.49 us |
| slabs | Octree | 50,000 | 48 | 18.264 | 16.736 | 1.09 [1.03..1.21] | 0.99 [0.90..1.08] | 50048 to 12595 | -0.04 us |
| slabs | Tetree | 50,000 | 48 | 34.681 | 32.214 | 1.07 [1.02..1.12] | 1.02 [0.91..1.06] | 50048 to 12476 | -0.07 us |
| slabs | Prism | 10,000 | 16 | 2.871 | 3.758 | 0.78 [0.66..0.88] | 0.72 [0.67..0.84] | 10016 to 6502 | +0.25 us |
| slabs | Prism | 50,000 | 48 | 20.086 | 22.805 | 0.92 [0.82..0.97] | 0.85 [0.75..1.02] | 50048 to 14126 | +0.08 us |
| slabs, moving camera | Octree | 50,000 | 48 | 23.251 | 21.627 | 1.06 [0.88..1.31] | 1.02 [0.90..1.13] | 50048 to 12581 | -0.04 us |
| slabs, moving camera | Tetree | 50,000 | 48 | 45.059 | 41.869 | 1.07 [1.03..1.26] | 1.04 [0.91..1.16] | 50048 to 12499 | -0.08 us |
| walls | Octree | 1,000 | 16 | 0.151 | 0.919 | 0.17 [0.14..0.18] | 1.00 [0.86..1.11] | 1016 to 243 | +0.99 us |
| walls | Octree | 10,000 | 48 | 1.830 | 3.230 | 0.57 [0.51..0.70] | 0.55 [0.48..0.61] | 10048 to 1259 | +0.16 us |
| walls | Octree | 50,000 | 48 | 26.212 | 24.549 | 1.01 [0.90..1.12] | 0.91 [0.82..1.22] | 50048 to 6265 | -0.04 us |
| walls | Tetree | 50,000 | 48 | 34.661 | 32.556 | 1.10 [1.00..1.17] | 1.01 [0.89..1.10] | 50048 to 6211 | -0.05 us |
| walls | Prism | 10,000 | 48 | 2.870 | 5.029 | 0.57 [0.48..0.64] | 0.54 [0.47..0.59] | 10048 to 1377 | +0.25 us |

The other 67 rows are in the output of the test. Below 10,000 entities the safety valve switches DSOC off within a few
hundred frames and the shipped path is the standard cull (ratio 1.00). The shipped path costs more than the raw path when the valve has not switched DSOC off, because on one frame in 16 it runs
the standard cull as well to feed the valve. Break-even is under 1 microsecond per entity removed in 73 of the 81 rows
(2.09 microseconds in the worst, walls with 48 occluders on 1,000 entities), and negative (a net saving, 0.03 to 0.08
microseconds per entity) in the 9 rows at 50,000 entities where the raw path is faster.

The activation scan (the standard cull's result scanned for occluders while the Z-buffer is inactive) on a scene with
no occluder: shipped over standard 0.96 to 1.03 at the median on all three index types at 1,000, 10,000 and 50,000
entities, trial ranges 0.76 to 1.21: no cost distinguishable from noise.

Where the time goes (Octree, 10,000 entities, 16 occluders, from a sampling profile of the occlusion path before the
bookkeeping fast path): 38% in `VisibilityStateManager.updateVisibility` (a `ConcurrentHashMap.compute` per entity per
frame), 6.5% in the Z-buffer test, the rest in the traversal the standard cull also does. Timed on their own, for 10,000
boxes: the frustum test 0.08 to 0.1 ms, the Z-buffer clear 0.007 ms, rendering 16 occluders 0.04 to 0.17 ms, the occlusion
test 0.43 to 0.58 ms, against a standard cull of 1.8 to 3.6 ms.

What these scenes show: the Z-buffer is not the cost. The occlusion path still reads the bounds and position of every
entity in every node the frustum reaches (to build the node's test volume and to test the entities of nodes that are
not occluded), so culling a node saves the frustum test, the result record and the occlusion test, not the lookups.
The union of the bounds of a node's entities is also large, so few nodes are wholly hidden outside the walls scenes. DSOC
returns fewer entities at the same speed; it does not return them faster, except at 50,000 entities with 48 occluders
(75% to 88% of the result removed) and the walls scenes at 50,000 entities, by up to 10%. These scenes do not show a configuration where it saves time in
the way the class's earlier documentation claimed.

## Settings that matter

- `minOccluderVolume` is in world units cubed. The default, 100, is too large for a scene in the unit cube and too small
  for one in a 1,000-unit cube. Entities without explicit bounds are never occluders.
- The camera matrices given to `updateCamera` are **row-major** with GL clip conventions (`m[row * 4 + col]`,
  `w > 0` in front of the camera, NDC z in [-1, 1]). A column-major matrix (the usual OpenGL memory layout, and what
  several older tests built) is read as its transpose and nothing is occluded (measured: no visible entity dropped, no hidden one culled). See `DsocOcclusionScene.viewMatrix` and
  `perspective` for the pair this documentation was tested with.
- The frustum used for the cull and the matrices given to `updateCamera` must describe the same camera. DSOC does not
  check that they agree. `HierarchicalZBuffer.updateCamera` takes near and far distances it does not use; the
  projection matrix carries them.
- `Frustum3D.createPerspective` builds its four side planes from the camera axes and the tangent of the half field of
  view (each through the camera), so it does not depend on the near distance. It used to build them from three points on
  the near plane's edges and threw "Points are collinear" for a near plane of about 0.001 of the scene size at unit scale.
  `Frustum3DPerspectiveConstructionTest` covers near planes from 1e-4 to 1 of the scene size at scales 1, 10 and 1000.
- Culls with different cameras at once: use `frustumCullVisible(frustum, cameraPosition, viewMatrix, projectionMatrix)`.
  The camera set by `updateCamera` is one per index, so a thread that sets it and then culls can be overtaken by another
  that sets its own. Occlusion culls take turns on the Z-buffer (one lock, taken for the whole frame); standard culls
  run in parallel. `DsocConcurrentCullTest`: two threads, two cameras, 150 culls each, each result equal to the
  single-threaded one and holding every entity the oracle sees (without the lock all six cases fail, with up to 33
  visible entities missing).

## Related

- [DSOC_API.md](DSOC_API.md)
- [DSOC_TESTING_GUIDE.md](DSOC_TESTING_GUIDE.md)
