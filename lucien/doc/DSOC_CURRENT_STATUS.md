# DSOC (dynamic scene occlusion culling): measured status

**Last Updated**: 2026-12-25
**Status**: Current (Luciferase-8znoq.71; cull shares re-read under Luciferase-yzrg0)

This replaces the July 2025 status page, whose "2.0x speedup", "1.5x to 4x improvement by scene size" and "TBV
activation: active when moving entities present" claims are not borne out by anything in the tree. What follows is what
the code does and what the tests measure.

## What DSOC does

With `enableDSOC` and a configuration, `frustumCullVisible(frustum, camera)` runs the standard frustum cull until the
Z-buffer is active, and then the occlusion path. The occlusion path walks the frustum's nodes nearest first (by the distance from the camera to the node's centre, or its centroid; every index type sorts its walk, `DsocTraversalOrderTest`), tests each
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
| slabs, arc camera | 70.0% (2631 of 3757) | 72.0% | 68.9% (2587 of 3757) |
| walls, arc camera | 94.4% (10286 of 10899) | 95.0% | 93.9% (10237 of 10899) |
| slabs, orbiting rolling camera | 45.1% (564 of 1250) | 47.0% | 43.4% (543 of 1250) |
| camera inside | 39.3% (157 of 400) | 39.0% (156 of 400) | 35.0% (140 of 400) |
| near-plane slabs (near plane 0.001, every other slab across it), camera inside | 25.6% (20 of 78) | 25.6% | 26.9% (21 of 78) |
| moving entities, deferred moves | 67.4% | 65.8% | 63.5% |

The table is what `DsocOcclusionCorrectnessTest` printed on 2026-12-25 at commit `e3d7e7c14`, with the scenes on a clock
that advances 16 ms a frame (`DsocOcclusionScene.useFrameClock`), and it prints the same figures each time it is run; the
test asserts the culled counts of the table and that the scenes ran on that clock. Before that the scenes read the system
clock, so a moved entity's speed, and with it which entities held a temporal bounding volume, depended on how long the
run took: the `Prism` slab count came out as 2459 or 2462 of 3757.

The figures of the next paragraphs, apart from the column of 2026-12-23, and the ones without the node test below are
asserted by `DsocFilingFiguresTest`, committed in `77955417e`. The frame time decides the slab count: with boxes filed in at most 16 prisms the slab scene
culls 2459 with frames of 0, 100 or 1,000 ms and 2462 with frames of 1, 4 or 16 ms, and under the shipped rule it culls
2587 with all of them. The `Prism` column moves with the prisms a box is filed in, here by the shipped rule of
[PRISM_API.md](PRISM_API.md#the-limit-on-prisms-per-box) (at most 4, with a floor two levels past the box's size level).
With a limit of 4 and no floor the walls row reads 94.0% (10242 entity-frames), the moving row 4117 entity-frames against
4113 under the shipped rule, and the others the same; with a limit of 16 the column reads 65.5%, 93.7%, 45.8%, 39.5%,
26.9% and 61.5%, top to bottom. The column of 2026-12-23 (68.0%, 93.8%, 46.2%, 39.3%, 25.6% and 63.8%) was printed by
code that refiled a moved box in the one prism of its position. The paragraphs below compare earlier figures with each
other, as measured then.

### Node order

The order of the walk decides how much is hidden. An entity is tested when the walk reaches the first node that lists
it, against the occluders drawn by then, and the nodes are walked by the distance from the camera to the centre of their
cell. A box filed in coarse cells is therefore tested in the order of those cells and not of the box, and may be tested
before an occluder in front of it is drawn. That is the whole of the difference between the index types in the table and
of what the `Prism` filing rule changes in it: a walk that tests every entity of the admitted nodes nearest box first
(`DsocController.nearestBoxFirst`, set only by `DsocFilingFiguresTest`) gives the same count on `Octree`, `Tetree` and
`Prism`, under the shipped rule and at a limit of 16, in all six scenes, with no visible entity dropped (slabs 68.5%,
walls 94.4%, orbiting 46.2%, camera inside 39.5%, near plane 26.9%, moving 63.9%). The lower `Prism` figures at 4 for the
orbiting camera (43.4%, against 45.8% at 16) and the camera inside (35.0% against 39.5%), which the floor does not change,
come from this. That order is not the one used: it hides less than the node order in the slab scene on `Octree` and
`Tetree` (70.0% and 72.0%), and it would sort every admitted entity on every cull.

Two things moved these figures since the figures at PR 412, and they are separate. The standard cull used to miss visible
entities (below), which changed what is in the result and so the count of hidden entity-frames. And `Prism`'s walk was in
key order, not nearest first: the Z-buffer is built as the walk goes (an entity is culled only by occluders walked before
it), so a walk in key order tests an entity before the occluder in front of it. With the Prism walk sorted nearest first
the Prism rows are close to those of Octree and Tetree (equal in two scenes, within 0.1 to 3.5 points in the others): orbiting 5.2% to 46.2%, camera inside 18.0% to 39.3%, near-plane 17.9% to 25.6%,
slabs 66.2% to 68.5%, walls 89.1% to 94.4%, moving 61.6% to 63.9% (the sort is the only change between those two Prism
columns; `DsocTraversalOrderTest` fails on the unsorted Prism walk and passes on the other two). The near-plane scene is
not the scene of PR 412: its near plane is 0.001 and every other slab straddles it (it was 0.005 with no slab across it,
because `Frustum3D.createPerspective` threw for 0.001). The gaps that remain are not explained: slabs, Prism 68.5% against 69.9% (Octree) and 72.0% (Tetree), and moving entities, 63.9% against 67.2% and 65.8%. Figures from that scene (23.7% on Octree and Tetree, 16.9% on Prism,
and the standard-cull misses in it below) are from the earlier scene and are not comparable with the row above.

Without the node test (`withEnableNodeOcclusion(false)`) the Octree figures are 65.7% (slabs), 93.7% (walls), 44.6%
(orbit), 39.3% (camera inside), 25.6% (near plane) and 63.6% (moving); the Tetree 67.5%, 94.3%, 45.2%, 39.0%, 25.6%
and 63.4%; and `Prism` under the shipped rule 68.0%, 93.8%, 43.4%, 35.0%, 26.9% and 63.2%. Choosing the face turned to the eye rather than the nearer face by depth
changed nothing in the arc, walls and orbit scenes and added 4 entity-frames (14 to 18 of 76) in the earlier near-plane
scene (near plane 0.005; not re-measured on the current one).

**The standard cull used to miss visible entities, and does not now.** Before this change the standard cull missed, over
the 10 seeds and against the oracle: Octree and Tetree 19 in the camera-inside scene (and 67 and 55 in the earlier
near-plane scene, near plane 0.005); Prism 325 (orbiting), 384 (camera inside) and 1120 (earlier near-plane scene); none
in the arc and moving scenes. The cause is one for all three index types, not a fault of any one
`doesFrustumIntersectNode`: an entity is filed under the cell of its position and its box is not limited to that cell
(in the Octree and Tetree scenes a cell is 128 units wide and a box 6 to 20 units, centred anywhere in the cell, so a box
centred within 10 units of a cell face reaches out of it; on Prism a cell is about 0.001 wide and a box 0.006 to 0.02). The cull rejected the cell, and every entity filed in it, when the cell was outside
the frustum, whatever the boxes were doing. Every missed entity was filed in a single cell whose test returned false
while its own box intersected the frustum (all of them, in every scene; the camera being rolled or inside the scene only
made it likely). `Prism.getFrustumTraversalOrder` also filtered nodes by the cell test, so a Prism cell was rejected
twice. Now `Culler.frustumAdmitsNode` is the node test of the standard cull, the occlusion cull and the Prism
walk: the cell test first, and for a cell the test rejects, the union of the filed entities' boxes against the frustum
(entities without a box are points in the cell, which the cell test covers; an index that has never held a box skips the
union). Each entity still gets its exact test afterwards. `DsocOcclusionCorrectnessTest` asserts that the standard cull
returns every entity that has a sample point in the view volume (hidden or not: it does no occlusion), in all six scenes on
all three index types, over 10 seeds and every frame (0 misses; the same assertion on the oracle's visible set failed in 7
of the 18 cases before).

Cost, measured by `StandardCullNarrowFrustumTimingTest` (a `performance` test; Apple M4 Max, Java 25; ms per call, median
of 7 windows of 20 calls, min to max in brackets; "before" is the cell test alone, run on the same tree with the union test
switched off and Prism's cell prefilter back; the run-to-run spread of the 10,000-entity rows is about 25%, so a
difference inside it is not a difference; the two columns are separate runs, and the paragraphs after the table say what that
allows):

| Index | Entities | Frustum | Population | Before ms | Now ms | Returned before to now |
| ----- | -------: | ------: | ---------- | --------: | -----: | ---------------------- |
| Octree | 10,000 | 3 deg | boxed | 0.98 [0.89..1.76] | 1.22 [1.13..2.17] | 1718 to 1738 |
| Octree | 10,000 | 3 deg | points | 0.90 [0.81..1.07] | 0.85 [0.75..1.05] | 1455 to 1455 |
| Octree | 10,000 | 12 deg | boxed | 1.73 [1.56..2.21] | 1.94 [1.81..2.44] | 9690 to 9698 |
| Octree | 10,000 | 12 deg | points | 1.40 [1.28..1.56] | 1.38 [1.32..1.65] | 9592 to 9592 |
| Octree | 10,000 | 40 deg | boxed | 1.75 [1.61..2.21] | 2.05 [1.73..2.27] | 10004 to 10004 |
| Octree | 10,000 | 40 deg | points | 1.42 [1.32..1.64] | 1.52 [1.32..1.88] | 10000 to 10000 |
| Octree | 50,000 | 3 deg | boxed | 8.23 [8.04..8.70] | 10.63 [10.02..13.22] | 8297 to 8677 |
| Octree | 50,000 | 3 deg | points | 8.13 [7.83..8.60] | 8.00 [7.89..8.52] | 7009 to 7009 |
| Octree | 50,000 | 12 deg | boxed | 15.84 [14.89..18.00] | 17.45 [16.24..19.45] | 48385 to 48480 |
| Octree | 50,000 | 12 deg | points | 14.90 [13.79..15.97] | 14.49 [14.29..16.16] | 47923 to 47923 |
| Octree | 50,000 | 40 deg | boxed | 15.86 [15.62..17.85] | 16.87 [15.76..17.78] | 50004 to 50004 |
| Octree | 50,000 | 40 deg | points | 14.76 [14.30..15.89] | 14.99 [14.35..15.53] | 50000 to 50000 |
| Tetree | 10,000 | 3 deg | boxed | 2.68 [2.27..3.22] | 2.89 [2.46..3.26] | 1730 to 1738 |
| Tetree | 10,000 | 3 deg | points | 2.29 [2.21..2.45] | 2.31 [2.27..2.47] | 1455 to 1455 |
| Tetree | 10,000 | 12 deg | boxed | 3.13 [2.99..3.50] | 3.27 [3.12..3.46] | 9694 to 9698 |
| Tetree | 10,000 | 12 deg | points | 2.99 [2.73..4.02] | 2.86 [2.78..3.19] | 9592 to 9592 |
| Tetree | 10,000 | 40 deg | boxed | 3.28 [3.15..3.43] | 3.32 [3.12..3.43] | 10004 to 10004 |
| Tetree | 10,000 | 40 deg | points | 2.87 [2.78..2.94] | 2.96 [2.86..3.09] | 10000 to 10000 |
| Tetree | 50,000 | 3 deg | boxed | 21.28 [21.06..23.92] | 26.98 [25.15..27.30] | 8559 to 8677 |
| Tetree | 50,000 | 3 deg | points | 21.08 [20.59..22.35] | 21.02 [20.53..21.24] | 7009 to 7009 |
| Tetree | 50,000 | 12 deg | boxed | 34.73 [33.02..36.52] | 32.34 [31.32..34.69] | 48444 to 48480 |
| Tetree | 50,000 | 12 deg | points | 28.52 [28.10..29.75] | 29.71 [29.20..31.52] | 47923 to 47923 |
| Tetree | 50,000 | 40 deg | boxed | 32.22 [31.76..33.77] | 35.38 [33.51..38.24] | 50004 to 50004 |
| Tetree | 50,000 | 40 deg | points | 28.79 [27.77..29.02] | 31.34 [30.20..33.25] | 50000 to 50000 |
| Prism | 10,000 | 3 deg | boxed | 1.04 [0.99..1.45] | 1.06 [1.04..1.44] | 1437 to 1738 |
| Prism | 10,000 | 3 deg | points | 1.00 [0.95..1.30] | 0.40 [0.39..0.41] | 1455 to 1455 |
| Prism | 10,000 | 12 deg | boxed | 2.63 [2.55..2.80] | 2.47 [2.29..3.19] | 9590 to 9698 |
| Prism | 10,000 | 12 deg | points | 2.37 [2.31..2.69] | 1.96 [1.85..2.02] | 9592 to 9592 |
| Prism | 10,000 | 40 deg | boxed | 2.91 [2.79..2.97] | 2.43 [2.36..2.64] | 10004 to 10004 |
| Prism | 10,000 | 40 deg | points | 2.47 [2.40..2.62] | 2.02 [1.98..2.14] | 10000 to 10000 |
| Prism | 50,000 | 3 deg | boxed | 6.65 [6.52..7.14] | 5.76 [5.53..7.43] | 7183 to 8677 |
| Prism | 50,000 | 3 deg | points | 6.51 [6.40..7.16] | 3.27 [3.02..4.59] | 7009 to 7009 |
| Prism | 50,000 | 12 deg | boxed | 18.82 [18.44..19.99] | 22.26 [21.19..23.68] | 47965 to 48480 |
| Prism | 50,000 | 12 deg | points | 16.95 [16.49..17.50] | 20.84 [20.05..22.73] | 47923 to 47923 |
| Prism | 50,000 | 40 deg | boxed | 19.78 [18.17..21.89] | 21.51 [19.87..24.64] | 50004 to 50004 |
| Prism | 50,000 | 40 deg | points | 17.40 [16.79..20.78] | 18.66 [18.04..19.59] | 50000 to 50000 |

The `Prism` rows of this table and of the one below it were measured on 2026-12-22, when a `Prism` filed a box in one
prism, that of its position. It now files a box in every prism the box reaches
([PRISM_API.md](PRISM_API.md#the-limit-on-prisms-per-box)), and these rows have not been measured again since.

The "before" and "now" columns are two separate runs, and the machine moved between them: a third run of the same code
as "now", made after it, was 20% to 40% slower at 50,000 entities on every index (Octree points, 3 degrees: 8.00, then
11.22 ms; Tetree points, 40 degrees: 31.34, then 35.82 ms). A difference between two separate runs of under about 40% is
therefore not established by this table. What holds inside one run is the comparison between populations.

In these runs the union test read the bounds of every entity in a rejected node on every cull. It now takes the union the
node keeps, which reads them again only after the node's list or one of its boxes changes; the figures below have not
been measured again. Boxed over points at
50,000 entities and 3 degrees, in the same run: Octree 1.01 before, 1.33 and 1.26 in the two runs of the new code; Tetree
1.01 before, 1.28 and 1.21. So a narrow frustum on a boxed Octree or Tetree costs 20% to 30% more at 50,000 entities;
at 10,000 entities, and with the wider frustums, the differences are inside the spread.

An index of points only does not read boxes: the union test is skipped. Its narrow-frustum rows are flat between "before"
and "now" (Octree 50,000 entities, 3 degrees, 8.13 and 8.00 ms; Tetree 21.08 and 21.02 ms). The wide-frustum points rows
are not all flat:

| Index | Entities | Frustum | Before ms | Now ms | Change |
| ----- | -------: | ------: | --------: | -----: | -----: |
| Prism | 50,000 | 12 deg | 16.95 [16.49..17.50] | 20.84 [20.05..22.73] | +23% (the largest measured) |
| Prism | 50,000 | 40 deg | 17.40 [16.79..20.78] | 18.66 [18.04..19.59] | +7% |
| Tetree | 50,000 | 12 deg | 28.52 [28.10..29.75] | 29.71 [29.20..31.52] | +4% |
| Tetree | 50,000 | 40 deg | 28.79 [27.77..29.02] | 31.34 [30.20..33.25] | +9% |
| Octree | 50,000 | 12 deg | 14.90 [13.79..15.97] | 14.49 [14.29..16.16] | -3% |
| Octree | 50,000 | 40 deg | 14.76 [14.30..15.89] | 14.99 [14.35..15.53] | +2% |

The Prism rows have a cause: Prism's walk now sorts the nodes the frustum can reach, and a wide frustum reaches most of
them, which the key-order walk before did not do. With a narrow frustum few nodes are reached and the walk is cheaper
than before (10,000 boxed entities at 3 degrees 1.04 to 1.06 ms; 50,000 at 3 degrees, boxed 6.65 to 5.76 ms, points 6.51
to 3.27 ms). The size of the wide-frustum cost, +23% at 12 degrees, is a between-run figure and so inside the drift above;
its sign is what the sort predicts. The Tetree points rows (+4% and +9%) have no cause that this change brings: the union
test is skipped, Tetree's walk was already sorted, and what differs from before is one call and one volatile read per
rejected cell. They are inside the drift between runs and I take them as drift, not as a cost. Boxed, with a wide
frustum, Prism is 18% slower at 12 degrees and 9% at 40 degrees (18.82 to 22.26 ms and 19.78 to 21.51 ms), under the same
caveat. The returned counts are higher than before by the entities the cell test missed.

The "before" columns need a source edit to reproduce, and the edit is not in the tree: `Culler.frustumAdmitsNode` returns
after the cell test (the union branch removed), and `Prism.getFrustumTraversalOrder` is the body it had on 6b533cdd (the
nodes in key order, filtered by the cell test, not sorted).

## Node-level occlusion

Node tests were dead: `computeNodeBounds` returned null and no index overrides it. They run now, on a volume that is
sound. For each node the frustum reaches the controller builds the union of the current bounds of the entities filed in
it (the entity's point when it has no bounds), on each cull: one bounds lookup per entity in the node. It builds its
own because it leaves out the entities with a deferred move and those a direct write moved, which it tests where they
are. Which nodes it walks is the standard cull's choice (`Culler.frustumAdmitsNode`), and that does keep a union: a
node holds the union of its entities' boxes until its list or one of the boxes changes, the index hearing of every box
written through the `EntityManager`, and keeps none while it lists an entity whose record no longer names the node, which
only a direct write to the manager or to the entity's record leaves, until the manager records the node again. Every index type's standard cull and occlusion cull use it, as do its ray and
plane queries. The test volume covers every entity of the node, so a node whose union is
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
with a moving camera, walls) measured on an Apple M4 Max, Java 25, in alternating windows (`DsocOcclusionTimingTest`),
re-run on 2026-12-22 on the tree of this change (the 6b533cdd run it replaces had 47 rows over 1.2 times; the runs are
not comparable row by row, since the Prism walk, the standard cull and the node test have changed, and are laptop figures):
the raw occlusion path is faster than the standard cull in 8 of them, by 1.03 to 1.13 at the median, and in 5 of those 8
the smallest paired ratio is below 1.0; in none is it 1.2 times faster. The raw ratio ranges over 0.09 to 0.67 at 1,000
entities, 0.54 to 0.95 at 10,000 and 0.74 to 1.13 at 50,000; the shipped ratio over 0.51 to 1.08. The raw path costs more
than 1.2 times the standard cull (the class's own overhead target, ratio below 0.833) in 51 of the 81 rows.
Ratio is standard over the side, from paired trials, median [minimum..maximum]; above 1.0 the side is faster. "Shipped" is
`frustumCullVisible` with `enableDSOC` alone (activation, skip rule, auto-disable); "raw" is the occlusion path called
directly. The Z-buffer here is 512 x 512. Break-even is the time per entity taken out of the result:
(raw - standard) / entities removed.

| Scene | Index | Entities | Occ. | Standard ms | Raw ms | Raw ratio | Shipped ratio | Entities out | Break-even |
| ----- | ----- | -------: | ---: | ----------: | -----: | --------: | ------------: | ------------ | ---------: |
| slabs | Octree | 1,000 | 16 | 0.153 | 0.381 | 0.40 [0.39..0.42] | 1.02 [0.99..1.06] (auto-disabled) | 1016 to 611 | +0.56 us |
| slabs | Octree | 10,000 | 16 | 1.941 | 2.561 | 0.73 [0.65..0.77] | 0.70 [0.59..0.74] | 10016 to 5916 | +0.15 us |
| slabs | Octree | 50,000 | 4 | 18.185 | 22.470 | 0.87 [0.76..0.94] | 0.83 [0.69..0.84] | 50004 to 41966 | +0.53 us |
| slabs | Octree | 50,000 | 48 | 17.555 | 18.017 | 0.99 [0.93..1.14] | 0.99 [0.79..1.23] | 50048 to 12595 | +0.01 us |
| slabs | Tetree | 50,000 | 48 | 34.763 | 32.511 | 1.09 [0.97..1.26] | 1.01 [0.94..1.13] | 50048 to 12476 | -0.06 us |
| slabs | Prism | 10,000 | 16 | 2.650 | 3.645 | 0.73 [0.62..0.79] | 0.69 [0.61..0.73] | 10016 to 6244 | +0.26 us |
| slabs | Prism | 50,000 | 48 | 21.881 | 26.092 | 0.81 [0.76..0.99] | 0.86 [0.63..0.95] | 50048 to 12830 | +0.11 us |
| slabs, moving camera | Octree | 50,000 | 48 | 19.784 | 19.145 | 1.03 [0.93..1.21] | 1.08 [0.85..1.24] | 50048 to 12581 | -0.02 us |
| slabs, moving camera | Tetree | 50,000 | 48 | 34.648 | 32.153 | 1.08 [1.04..1.14] | 1.04 [0.85..1.14] | 50048 to 12499 | -0.07 us |
| walls | Octree | 1,000 | 16 | 0.158 | 0.901 | 0.17 [0.17..0.18] | 1.00 [0.95..1.05] | 1016 to 243 | +0.96 us |
| walls | Octree | 10,000 | 48 | 1.906 | 3.304 | 0.57 [0.51..0.65] | 0.55 [0.48..0.64] | 10048 to 1259 | +0.16 us |
| walls | Octree | 50,000 | 48 | 18.869 | 16.877 | 1.08 [0.99..1.15] | 1.01 [0.88..1.16] | 50048 to 6265 | -0.05 us |
| walls | Tetree | 50,000 | 48 | 36.700 | 33.689 | 1.10 [1.04..1.12] | 1.01 [0.95..1.10] | 50048 to 6211 | -0.07 us |
| walls | Prism | 10,000 | 48 | 2.624 | 4.835 | 0.54 [0.48..0.58] | 0.51 [0.47..0.55] | 10048 to 1303 | +0.25 us |

The 27 `Prism` rows of the 81, those shown here among them, are of 2026-12-22, from before a `Prism` filed a box in
every prism the box reaches, and have not been measured since. The totals over all 81 rows above and below ("8 of",
"51 of", "71 of", the 2.09 microseconds) count them.

The other 67 rows are in the output of the test. Below 10,000 entities the safety valve switches DSOC off within a few
hundred frames and the shipped path is the standard cull (ratio 1.00; 15 of the 81 rows were auto-disabled at the end of
their run). The shipped path costs more than the raw path when the valve has not switched DSOC off, because on one frame in 16 it runs
the standard cull as well to feed the valve. Break-even is under 1 microsecond per entity removed in 71 of the 81 rows
(2.09 microseconds in the worst, slabs with a moving camera and 4 occluders on 50,000 Prism entities: 31.865 ms raw
against 22.654 ms standard, 45,601 entities out of 50,004 removed, which is 2.09 microseconds each; read from this run's
output, and the same figure as the 6b533cdd run's worst row, which was a different row, walls with 48 occluders on 1,000
entities), and negative (a net saving, 0.01 to 0.12 microseconds per entity) in the 8 rows where the raw path is faster.

The activation scan (the standard cull's result scanned for occluders while the Z-buffer is inactive) on a scene with
no occluder: shipped over standard 0.96 to 1.03 at the median on all three index types at 1,000, 10,000 and 50,000
entities, trial ranges 0.76 to 1.21: no cost distinguishable from noise.

Where the time goes (Octree, 10,000 entities, 16 occluders, from a sampling profile of the occlusion path before the
bookkeeping fast path): 38% in `VisibilityStateManager.updateVisibility` (a `ConcurrentHashMap.compute` per entity per
frame), 6.5% in the Z-buffer test, the rest in the traversal the standard cull also does. Timed on their own, for 10,000
boxes: the frustum test 0.08 to 0.1 ms, the Z-buffer clear (0.04 to 0.1 ms at 128 to 1024 on a side, measured on 2026-12-22; the buffer size of the earlier 0.007 ms figure was not recorded), rendering 16 occluders 0.04 to 0.17 ms, the occlusion
test 0.43 to 0.58 ms, against a standard cull of 1.8 to 3.6 ms.

What these scenes show: the Z-buffer is not the cost. The occlusion path still reads the bounds and position of every
entity in every node the frustum reaches (to build the node's test volume and to test the entities of nodes that are
not occluded), so culling a node saves the frustum test, the result record and the occlusion test, not the lookups.
The union of the bounds of a node's entities is also large, so few nodes are wholly hidden outside the walls scenes. DSOC
returns fewer entities at the same speed; it does not return them faster, except on Octree and Tetree at 50,000
entities (8 rows, 1.03 to 1.13 at the median, 5 of them with a smallest paired ratio below 1.0), and never on Prism. These scenes do not show a configuration where it saves time in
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
  that sets its own. Each occlusion cull works in a Z-buffer frame of its own from a pool of at most four (the buffer,
  its camera, its scratch and its occluder count; the culler's own buffer, used only by its older methods, makes five
  buffers held in all, and `getMemoryUsage()` reports their sum); culls run side by side and a fifth waits. A cull takes the index's read
  lock before its frame (so a thread that holds either lock may cull). Standard culls use no frame. First version of this
  change serialised occlusion culls on one lock, taken before the read lock; it could deadlock with a queued writer and a
  thread that held the read lock (`DsocCullLockOrderTest`, 6 of 6 hung on it). Cost of a frame, measured on the Apple M4
  Max (median of 9 runs): allocating and initialising a buffer 0.045 ms at 128 x 128, 0.09 ms at 512 x 512, 0.32 ms at
  1024 x 1024 and 1.35 ms at 2048 x 2048; clearing one 0.04, 0.10, 0.10 and 0.38 ms; memory 84 KB, 1.4 MB, 5.5 MB and 22
  MB. Against a cull of 2.5 to 33 ms (10,000 and 50,000 entities, 16 occluders) a reused frame costs its clear, 0.1 ms at 512 x
  512 (4% of the shortest cull), and a new one about 0.2 ms (8%). Throughput of the occlusion path alone (`frustumCullVisibleWithDSOC`, 40 culls per thread, ms per cull, one frame,
  that is serialised, against four): Octree 10,000 entities, 4 threads 2.26 against 0.73; Octree 50,000, 2 threads 19.2
  against 11.7 and 4 threads 18.9 against 7.0; Tetree 50,000, 4 threads 33.2 against 10.2; Prism 50,000, 4 threads 27.2
  against 9.4. (An ad hoc run of 2026-12-22, not in the tree; the `Prism` figure is from before a `Prism` filed a box
  in every prism it reaches.)
  `DsocConcurrentCullTest`: two threads, two cameras, 150 culls each, each result equal to the single-threaded one and
  holding every entity the oracle sees. With one shared buffer instead of a frame each, all six cases fail (up to 33
  visible entities missing).

## Related

- [DSOC_API.md](DSOC_API.md)
- [DSOC_TESTING_GUIDE.md](DSOC_TESTING_GUIDE.md)
