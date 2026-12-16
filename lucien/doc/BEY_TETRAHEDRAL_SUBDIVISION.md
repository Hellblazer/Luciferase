# Bey tetrahedral subdivision

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

## Purpose

This document describes how `BeySubdivision` (package `tetree`) splits a `Tet` into eight children, and how the child
types and orders are defined. It covers the public methods and the tables they use.

## The algorithm

Bey refinement splits a tetrahedron by its edge midpoints. Given vertices V0..V3 of the parent:

- Six edge midpoints: M01, M02, M03, M12, M13, M23, where Mij = (Vi + Vj) / 2.
- Four corner children, one at each original vertex:
  - T0 = [V0, M01, M02, M03]
  - T1 = [M01, V1, M12, M13]
  - T2 = [M02, M12, V2, M23]
  - T3 = [M03, M13, M23, V3]
- Four interior children from the octahedron formed by the midpoints. The octahedron is split along one of its three
  diagonals, and the choice of diagonal is part of the per-type tables below.

The children tile the parent with no gaps or overlaps.

## Vertex geometry

`BeySubdivision` takes parent vertices from `Tet.coordinates()`. That method returns the Kuhn-simplex vertices of the
type, following t8code dtet geometry (RDR-010, Luciferase-4pd). `Tet.subdivisionCoordinates()` is a different
vertex convention (V3 = anchor + (h, h, h)) that still exists. Subdivision code does not use it.

Midpoints are computed from actual tetrahedron vertices. They are not grid positions. Cube coordinates must not be used
for tetrahedral operations.

## Public methods

All are static methods on `BeySubdivision` except where noted.

| Method | Returns | Use |
| ------ | ------- | --- |
| `subdivide(Tet parent)` | `Tet[8]` in TM order | All children, for bulk work or visualization |
| `getBeyChild(Tet parent, int beyIndex)` | one `Tet` | One child in Bey numbering (0-7), no other children computed |
| `getTMChild(Tet parent, int tmIndex)` | one `Tet` | One child in TM order, the order used by the space-filling curve |
| `getMortonChild(Tet parent, int mortonIndex)` | one `Tet` | One child in Morton order, via `TetreeConnectivity.getBeyChildId` |

Instance methods on `Tet` that use these:

- `Tet.child(int)` calls `BeySubdivision.getMortonChild`. It throws `IllegalArgumentException` for an index outside
  0-7 and `IllegalStateException` at the maximum level. A child of a tet with a tet ancestor keeps that ancestor's
  `minTetLevel`.
- `Tet.geometricSubdivide()` calls `BeySubdivision.subdivide`.

`getBeyChild` computes only the midpoints that the requested child needs. Its result matches the corresponding entry of
`subdivide`.

## Tables

The tables are in `BeySubdivision.java`. Their values are the t8code tables for the current type numbering.

Child type for each parent type, Bey-indexed (`CHILD_TYPES`). Corner children 0-3 keep the parent type:

| Parent | T0 | T1 | T2 | T3 | T4 | T5 | T6 | T7 |
| ------ | -- | -- | -- | -- | -- | -- | -- | -- |
| 0 | 0 | 0 | 0 | 0 | 4 | 5 | 2 | 1 |
| 1 | 1 | 1 | 1 | 1 | 3 | 2 | 5 | 0 |
| 2 | 2 | 2 | 2 | 2 | 0 | 1 | 4 | 3 |
| 3 | 3 | 3 | 3 | 3 | 5 | 4 | 1 | 2 |
| 4 | 4 | 4 | 4 | 4 | 2 | 3 | 0 | 5 |
| 5 | 5 | 5 | 5 | 5 | 1 | 0 | 3 | 4 |

This table matches `TetreeConnectivity.PARENT_TYPE_TO_CHILD_TYPE`, which the code names as the canonical source.

Bey order to TM order (`TM_ORDER`). Each row lists the Bey child index placed at TM positions 0-7:

| Parent | TM 0 | TM 1 | TM 2 | TM 3 | TM 4 | TM 5 | TM 6 | TM 7 |
| ------ | ---- | ---- | ---- | ---- | ---- | ---- | ---- | ---- |
| 0 | 0 | 1 | 4 | 7 | 2 | 3 | 6 | 5 |
| 1 | 0 | 1 | 5 | 7 | 2 | 3 | 6 | 4 |
| 2 | 0 | 3 | 4 | 7 | 1 | 2 | 6 | 5 |
| 3 | 0 | 1 | 6 | 7 | 2 | 3 | 4 | 5 |
| 4 | 0 | 3 | 5 | 7 | 1 | 2 | 4 | 6 |
| 5 | 0 | 3 | 6 | 7 | 2 | 1 | 4 | 5 |

`BEY_ORDER` is the inverse of `TM_ORDER`, computed in a static initializer.

## Usage

```java
Tet parent = new Tet(0, 0, 0, (byte) 3, (byte) 0);

// All eight children, TM order
Tet[] children = parent.geometricSubdivide();

// One child, TM order (used by spatial index traversal)
Tet child = BeySubdivision.getTMChild(parent, 3);

// One child, Morton order (used with t8code connectivity)
Tet mortonChild = BeySubdivision.getMortonChild(parent, 3);
```

## Design notes

- Subdivision takes its vertices from `coordinates()`, the same geometry `contains12DOP()` tests against. The code
  comments give this as the reason for the choice.
- Single-child computation avoids building the other seven children. The code comments say it is faster than the
  previous `child()` implementation; this document does not quote a timing, because no current benchmark is linked.
- A child keeps the parent's `minTetLevel` when the parent has a tet ancestor (`Tet.child`).

## Coordinate system

`getBeyChild` and `subdivide` use `coordinates()`. `subdivisionCoordinates()` differs from `coordinates()` for five of the
six types, and parent-child pairs built from it fail `contains12DOP()`. The interior child types follow the current
numbering. See
[AABT_12DOP_EXACT_CONTAINMENT.md](AABT_12DOP_EXACT_CONTAINMENT.md) for the containment test.

## References

- Bey, J. (1995). Tetrahedral grid refinement. (Not checked against the paper for this document.)
- t8code dtet connectivity tables, which the child-type and order tables follow.
