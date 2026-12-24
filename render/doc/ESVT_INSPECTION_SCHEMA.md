# ESVT scripted inspection, schema 1

A spec (JSON) names actions: build a scene from a seed, cast and explain rays on the CPU reader, draw a frame, compare
the CPU reader with the OpenCL kernel on the same rays, and assert on the results. The answer is a report (JSON).

## Running

```
esvt inspect --spec spec.json --out report.json [--png frame.png]
```

`esvt` is the main class `com.hellblazer.luciferase.esvt.app.ESVTCommandLine`; the repository has no launcher script, and
the `exec:java` goal of the `render` module is fixed to the JMH runner. Run the class with the module's class path, from
the repository root:

```
./mvnw install -DskipTests
./mvnw -q -pl render dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java -cp "render/target/classes:$(cat render/target/classpath.txt)" \
    com.hellblazer.luciferase.esvt.app.ESVTCommandLine inspect --spec spec.json --out report.json
```

Only a `parity` action needs an OpenCL device; no action needs a window.

| Exit | Meaning |
| --- | --- |
| 0 | every action passed; the report is written |
| 1 | the report is written, and says which action failed |
| 2 | there is no report: the command line did not parse (a bad number) or was refused (no `--out`, no spec file, `--png` with no value, equal to `--out` or a directory, `--png` without a `scene` and a `camera` action), the spec could not be read or run (bad JSON, `null`, an unknown action or field, another schema, no action, a repeated `id`), a file could not be written, or the run itself died |

The `--out` and `--png` files are deleted before anything else is done, so a file found after a run is that run's.
Neither may be the spec, and a directory is never deleted. Missing parent directories of both are created. A frame is
not written when the scene or the camera failed (exit 1).

## Coordinates

Rays, cameras and hit points are in the unit cube's coordinates. A scene's voxel grid is mapped to 0.1 to 0.9 of the
cube along each axis: voxel `i` of a grid of `grid` starts at `0.1 + 0.8 i / grid`. Pixel `[0, 0]` is the top left of
the frame. Distances are along the ray's unit direction from its origin.

## Spec

`{"schema": 1, "actions": [...]}`. `actions` is required and not empty; `schema` may be left out and is 1. Actions run
in order. An unknown action or field is refused. Any action may carry an `id` (a string), ids are unique, and `assert`
names a result by it. A field out of its range fails that action.

| `action` | Field | Required | Default | Range |
| --- | --- | --- | --- | --- |
| `scene` | `type` | yes | | `spheres` (the union of `count` balls) or `scatter` (`count` single voxels) |
| | `seed` | yes | | a 64-bit integer |
| | `grid` | | 32 | 4-256 |
| | `depth` | | 5 | 1-21 |
| | `count` | | 4 | `spheres` 1-64, `scatter` 1-100000 |
| | `contours` | | true | true or false |
| `camera` | `position`, `lookAt` | yes | | `[x, y, z]`, finite, not the same point |
| | `fovDegrees` | | 60 | over 0 and under 180, the vertical angle |
| | `width`, `height` | | 64 | at least 1, `width * height` at most 16777216 |
| `raycast` | `origin` and `direction` | one of the two forms | | `[x, y, z]`, finite; `direction` not zero |
| | `pixel` | | | `[x, y]` inside the camera's frame |
| `explain` | as `raycast` | | | |
| `render` | | | | needs a scene and a camera |
| `parity` | `source` | | `seeded` | `seeded`, `grazing`, `camera` or `rays` |
| | `seed` | for `seeded`, `grazing` | | a 64-bit integer |
| | `rays` | | 4096 | 1-1000000; `seeded` and `grazing` only |
| | `pairs` | for `rays` | | 1-10000 of `{"origin": [x, y, z], "direction": [x, y, z]}` |
| | `maxMismatches` | | 5 | 0-100: how many mismatched rays the report describes |
| | `toleratedMismatches` | | 0 | 0 to the number of rays |
| | `minHits` | | one ray in 100, rounded up | 1 to the number of rays |
| `assert` | `check`, `of` | yes | | see the checks below; `of` is the `id` of an earlier action |

A scene's `depth` is accepted up to 21. Two things limit what a deep one is good for: the rays lost at depth 20 and 21
(see "Errors parity cannot see"), and the builder's budget of 3000000 leaves, past which the `scene` action fails.

A `direction` whose squared length is within 1e-6 of 1 is taken bit for bit, any other is normalised; so a mismatch's `input`
pasted into `pairs` replays the same ray.

Sources of rays: `seeded` aims at points inside the cube, seven in eight from 2 away from its centre and one in eight
from inside it, and in practice none starts far enough away to be moved before the traversal (`RAY_REORIGINED`,
none in 2000000 sampled): use `camera` or `rays` for that. `grazing` runs rays inside grid planes (`m / 2^k`, k 1-6), along an axis or a diagonal of the plane,
where rounding decides what a ray touches. `camera` casts the camera's rays (at most 1000000). `rays` casts `pairs`.

A `parity` action fails when more than `toleratedMismatches` rays differ, or when fewer than `minHits` rays hit on the
CPU reader (it then compared too little to say anything; `minHits` cannot be 0). It also fails with no OpenCL device.

### Errors parity cannot see

Parity says the two readers agree. It cannot see an error they share. Three are known (the figures are the CPU reader's
against brute force over the leaf tetrahedra, or against the ray's target):

- **The two deepest levels lose some rays.** The distance along a ray is a float, which 2 units from the origin steps by
  2.4e-7, half the edge of a depth-21 leaf, and a cell whose entry and exit round to one distance is not hit. Rays at leaf
  centroids, mostly from 2 away: all hit to depth 19; 13 of 5000 miss at depth 20 and 174 of 5000 at depth 21. Depth is
  the scene's `depth`; a hit's `level` is one more.
- **A face within 1e-7 ahead of the origin is not counted.** A triangle hit at `t <= 1e-7` (in units of the direction's
  length) is dropped, so a ray that starts that close before a cell's entry face can pass the cell by. Rays at leaf
  centroids from 16 leaf edges away: 1 of 5000 missed at depth 16, 37 of 5000 at depth 21, none of 5000 at depths 5, 8
  and 10.
- **A hit can be slightly outside its leaf.** The triangle test takes a point up to about 4e-7 past an edge (0.84 of a
  depth-21 leaf edge), and more on a face met at a slant from a distance: of 18000 rays aimed at leaf vertices on trees
  of depth 5 and 8, 17 report a point over 1e-6 and under 4e-5 outside every leaf.

A ray that only grazes a leaf, at a vertex, along an edge or in a face, may or may not report it.

| `check` | `of` a | Fields | Passes when |
| --- | --- | --- | --- |
| `hit` | raycast or explain | `expected` (required, boolean) | the ray hit, or did not, as `expected` says |
| `distance` | raycast or explain | `value` (required), `tolerance` (1e-5) | it hit within `tolerance` of `value` |
| `parityMismatches` | parity | `max` (required) | at most `max` rays differ; fails if no ray hit |
| `frameNonEmpty` | render | `min` (1, at least 1) | at least `min` pixels hit |

## Report

```
{"schema": 1, "verdict": "pass" | "fail",
 "actions": [{"index": 0, "input": <the action as written>, "status": "pass" | "fail",
              "error": "...", "result": {"type": ..., ...}}]}
```

`verdict` is `fail` when any entry is. An action that could not run has `error` and no `result`; an assertion or a parity
action that ran and failed has its `result` and no `error`. `input` leaves out the fields the spec left out. The report
holds no clock reading: the same spec on the same build, host and device gives the same bytes. A number that is not one
(a device's NaN) is written as the string `"NaN"`.

| `type` | Fields |
| --- | --- |
| `scene` | `voxels`, `nodes`, `leaves`, `contours`, `farPointers`, `maxDepth` |
| `camera` | `width`, `height` |
| `raycast` | `ray` `{origin, direction}`, `hit` |
| `explain` | `ray`, `hit`, `steps` |
| `render` | `width`, `height`, `hitPixels` |
| `parity` | `device`, `source`, `rays` (the number cast), `tolerance` (1e-5), `cpuHits`, `deviceHits`, `bothHit`, `hitMissMismatches`, `distanceMismatches`, `pointMismatches`, `normalMismatches`, `mismatches` (their sum: a ray counts once, under the first that applies), `normalsCompared`, `worstDistanceDifference`, `worstDistanceRay`, `worstPointDifference`, `worstPointRay`, `worstNormalDifference`, `worstNormalRay` (ray numbers are from 0, -1 when no difference was above 0), `toleratedMismatches`, `minHits`, `hitNodeCompared`, `firstMismatches` |
| `assert` | `check`, `of`, `expected`, `actual` (both strings) |

A mismatch is `{ray, kind, input, cpu, device, cpuSteps}`: the ray's number, `hitMiss`, `distance`, `point` or `normal`,
its `{origin, direction}`, both readers' `hit` records, and the CPU reader's `steps`.

### What parity compares

Whether each reader hit; where both did, the distance (within the larger of `tolerance` and 4 ulps of the distance, for
far cameras), the hit point (within `tolerance`), and the normal (within `tolerance`) **only where the CPU reader has
one**, which is where a contour set the hit. A hit without a contour has a null normal on the CPU reader while the
kernel computes the entry face's; that one is not compared. The node, tetrahedron type and level are never compared:
the kernel does not report them (`hitNodeCompared` is false).

### Hit

`{hit, distance, point, normal, node, parentNode, childSlot, tetType, level, iterations}`. A miss has `hit` false and
every other field null, except that a miss from the CPU reader has `iterations`. `normal` is, from the CPU reader, the contour's normal turned against the ray,
and null for a hit without one; from the device it is the contour's or else the entry face's, and `node`, `parentNode`,
`childSlot`, `tetType`, `level` and `iterations` are null. `node` is the leaf's index and `parentNode` the node that
holds it in slot `childSlot` (0-7). `level` is the leaf's depth below node 0. Node 0 is the cube root (`tetType` 6),
whose six children (types 0-5) span the whole cube, so the leaves of a depth-5 scene are at level 6.

### Explain steps

`{event, nodeIndex, level, childMask, leafMask, childSlot, childNodeIndex, tetType, tEntry, tExit, cellMin, cellSize}`,
in the order the CPU reader took the decisions.

- `nodeIndex`, `level`, `childMask`, `leafMask`, `cellMin` and `cellSize` describe a node. In a `CHILD_*` step that is
  the **parent** of the child the step is about, so `level` is the parent's depth: a leaf's `hit.level` is one more.
- `childSlot` and `childNodeIndex` are the child's in a `CHILD_*` step, else -1. `childNodeIndex` is -1 for an empty
  slot.
- `tetType` is the child's in a `CHILD_*` step and the node's otherwise: 0-5, 6 for the cube root, -1 when there is no
  such node.
- `cellMin` `[x, y, z]` and `cellSize` are the cube the node's tetrahedron spans, null when there is no node.
- `tEntry` and `tExit` are distances along the ray or null. `tEntry` is where the ray enters the child's tetrahedron,
  except in `CHILD_HIT` and `CHILD_SKIPPED_NOT_CLOSER`, where it is the hit (a contour can put it past the entry), and
  in `RAY_REORIGINED`, where it is the distance the ray was moved.

| `event` | Meaning |
| --- | --- |
| `TREE_EMPTY` | there are no nodes, or the root index is outside them |
| `ROOT_INVALID` | the root has neither a child nor a leaf |
| `RAY_MISSED_CUBE` | the ray does not cross the unit cube |
| `RAY_REORIGINED` | the ray's entry into the cube is over 2 away, and it was moved along itself to 0.25 before it |
| `NODE_ENTERED` | a node's eight slots are tested and the children the ray crosses are ordered by entry |
| `NODE_RESUMED` | the traversal came back to a node to visit the rest of its ordered children |
| `NODE_SKIPPED_NO_CHILDREN` | a node was descended into and has neither a child nor a leaf |
| `CHILD_ENTERED` | the traversal descends into an internal child |
| `CHILD_HIT` | a leaf the ray meets, nearer than any before; the last one is the result |
| `CHILD_SKIPPED_EMPTY` | the slot has no child |
| `CHILD_SKIPPED_TETRAHEDRON_MISS` | the ray does not cross the child's tetrahedron, or only behind its origin |
| `CHILD_SKIPPED_CONTOUR_MISS` | the ray crosses the leaf but not the contour slab inside it |
| `CHILD_SKIPPED_PRUNED` | the child starts at or beyond the best hit, as do all ordered after it |
| `CHILD_SKIPPED_NOT_CLOSER` | a leaf the ray meets, but no nearer than the best hit |
| `ITERATION_LIMIT` | the traversal gave up after 10000 node visits |

The child tests are Moller-Trumbore ray-tetrahedron intersections; the only box test is the unit cube. Neither reader
culls by a ray range, so there is no out-of-range reason.

## Compatibility

Within schema 1, names are added, never renamed or removed: fields, events, actions, result types, mismatch kinds,
sources and checks. A reader of reports skips a field it does not know and reads an unknown event, action or result type
as null (`InspectionJson.readReport`). A spec is read strictly: an unknown name in it is refused. The Java records are
in `com.hellblazer.luciferase.esvt.inspect`, except the explain steps' `ESVTTraversalSink.Step` and `Event`, in
`com.hellblazer.luciferase.esvt.traversal`.
