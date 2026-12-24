# ESVT scripted inspection, schema 1

```
esvt inspect --spec spec.json --out report.json [--png frame.png]
```

Exit 0: every action passed. Exit 1: an action or assertion failed, and the report says which. Exit 2: no report
(the spec is not readable or not runnable, or a file could not be written).

The records are in `com.hellblazer.luciferase.esvt.inspect`; `InspectionJson` reads specs and writes reports.
Coordinates are the unit cube's. The report holds no clock reading: the same spec on the same build and host gives the
same bytes.

## Spec

`{"schema": 1, "actions": [...]}`; `schema` may be left out. Actions run in order. An unknown action or field is
refused. Any action may carry an `id`, and ids are unique.

| `action` | Fields (default) | Does |
| --- | --- | --- |
| `scene` | `type` (`spheres` or `scatter`), `seed`, `grid` (32), `depth` (5), `count` (4), `contours` (true) | builds the structure from seeded voxels |
| `camera` | `position`, `lookAt`, `fovDegrees` (60), `width` (64), `height` (64) | sets the camera |
| `raycast` | `origin` and `direction`, or `pixel` `[x, y]` | casts one ray on the CPU reader |
| `explain` | as `raycast` | casts it and records every traversal step |
| `render` | | draws the camera's frame on the CPU reader, counting hit pixels |
| `parity` | `source` (`seeded` or `camera`), `rays` (4096) and `seed` for seeded, `maxMismatches` (5) | casts the same rays on the CPU reader and the OpenCL kernel |
| `assert` | `check`, `of` (an id), and the check's fields | see below |

| `check` | `of` a | Passes when |
| --- | --- | --- |
| `hit` | raycast or explain | it hit, or did not, as `expected` says |
| `distance` | raycast or explain | it hit within `tolerance` (1e-5) of `value` |
| `parityMismatches` | parity | at most `max` rays differ; fails if no ray hit |
| `frameNonEmpty` | render | at least `min` (1) pixels hit |

A `parity` action passes whenever it could run; only an `assert` judges the count. With no OpenCL device it fails.

## Report

```
{"schema": 1, "verdict": "pass" | "fail",
 "actions": [{"index": 0, "input": <the action>, "status": "pass" | "fail", "error": "...", "result": {"type": ...}}]}
```

`error` is present only when the action could not run, and then there is no `result`.

A `hit` is `{hit, distance, point, normal, node, parentNode, childSlot, tetType, level, iterations}`. `level` counts
from node 0 (node 0 is the cube root, so the leaves of a depth-5 scene are at level 6). `normal` is the CPU reader's contour normal, null for a hit without one.

An explain result lists `steps`: `{event, nodeIndex, level, childMask, leafMask, childSlot, childNodeIndex, tetType,
tEntry, tExit}`. The events, and so the reasons a child is skipped, are those of `ESVTTraversalSink.Event`. The child
tests are Moller-Trumbore tetrahedron intersections; the only box test is the unit cube. Neither reader culls by a
ray range, so there is no out-of-range reason.

A parity result has counts (`cpuHits`, `deviceHits`, `bothHit`, `hitMissMismatches`, `distanceMismatches`,
`pointMismatches`, `mismatches`), the worst distance and point differences with their ray numbers, and the first
mismatched rays, each with both answers and the CPU reader's steps. A distance may differ by the larger of `tolerance`
(1e-5) and 4 ulps of itself, a point by `tolerance`; the reasons are in `RayParity`. The kernel does not report the node
it hit, so nodes are not compared (`hitNodeCompared` is false).
