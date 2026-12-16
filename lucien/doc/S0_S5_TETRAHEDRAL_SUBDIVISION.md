# Tetrahedral Subdivision of a Cube

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

## Overview

A cube splits into six tetrahedra that tile it with no gaps or overlaps. Each tetrahedron is a Kuhn simplex: it contains the cube's anchor corner v0 and its opposite corner v3, and its two middle vertices step along the three axes in a fixed order. The Tetree uses these six shapes as its cell types.

Luciferase `Tet` type k is the t8code dtet type k, in both geometry and connectivity (RDR-010, Luciferase-4pd). The S0-S5 labels and the `T8_TO_LUC` / `LUC_TO_T8` translation tables are not in the code. Code and tests use the numeric types. The S0-S5 names appear only in the History section.

## Vertices by type

`Tet.coordinates()` (tetree/Tet.java) computes the vertices from the type. With `ei = type / 2` and `ej = (ei + (type % 2 == 0 ? 2 : 1)) % 3`, v1 is the anchor plus h along ei, v2 is v1 plus h along ej, and v3 is the opposite cube corner. For a cell of edge h at the anchor (x, y, z):

| Type | v0 | v1 | v2 | v3 | Interior ordering (local u, v, w) |
|------|----|----|----|----|-----------------------------------|
| 0 | (0,0,0) | (h,0,0) | (h,0,h) | (h,h,h) | u >= w >= v |
| 1 | (0,0,0) | (h,0,0) | (h,h,0) | (h,h,h) | u >= v >= w |
| 2 | (0,0,0) | (0,h,0) | (h,h,0) | (h,h,h) | v >= u >= w |
| 3 | (0,0,0) | (0,h,0) | (0,h,h) | (h,h,h) | v >= w >= u |
| 4 | (0,0,0) | (0,0,h) | (0,h,h) | (h,h,h) | w >= v >= u |
| 5 | (0,0,0) | (0,0,h) | (h,0,h) | (h,h,h) | w >= u >= v |

The ordering column is the condition for a point at local offset (u, v, w) from the anchor to lie in that type. It is the same ordering `Tet.contains12DOP` tests.

## Containment

`Tet.contains12DOP(float px, float py, float pz)` first rejects points outside the cell's axis-aligned box (six comparisons). It then applies the type's ordering test, which is two comparisons in a switch on the type. The test is closed: a point on a shared face or edge counts as inside for both tetrahedra that share it.

Tetrahedron-against-box and tetrahedron-against-tetrahedron tests use the 12-DOP slab method: `Tet.intersects12DOP(6 floats)`, the static `Tet.intersects12DOPStatic(...)`, and `Tet.mayIntersectTet12DOP(Tet)`, which is conservative. The derivation is in `AABT_12DOP_EXACT_CONTAINMENT.md` and `12DOP_SLAB_RANGES.md` in this directory.

## Point classification

`Tet.locatePointS0Tree(float px, float py, float pz, byte targetLevel)` returns the tetrahedron at a target level that contains a point. The method name is historical. It takes the point's offset inside its grid cell and picks the type with the private helper `typeForOrdering`, which checks the orderings above in branch order. Points on a shared boundary can satisfy two orderings. The helper returns one of them, so boundary points get a single deterministic type.

Deeper types come from an upward walk through `TetreeConnectivity.CID_TYPE_TO_PARENTTYPE[cubeId][type]`. Do not replace this with a top-down trace through the Bey table. That version mis-indexed the table by parent type and produced wrong types at depth 2 and below.

## Children and parents

`BeySubdivision.subdivide(Tet)` returns the eight children of a tetrahedron. The Tet types of children follow `TetreeConnectivity.PARENT_TYPE_TO_CHILD_TYPE`. See `BEY_TETRAHEDRAL_SUBDIVISION.md` for the refinement itself.

## Geometric properties

- Each type has volume h³/6, so the six together have volume h³.
- All six contain the diagonal from v0 to v3.

## Tests

`T8codeDtetOracleTest` (lucien/src/test/java/com/hellblazer/luciferase/lucien/tetree/) checks coordinates, child and parent relations against an independent port of t8code over a depth-first walk. `Tet12DOPBeyContainmentTest` and `TetGeometricSubdivisionTest` in the same package cover containment and subdivision.

## History

The July 2025 record reports a containment rate of about 35% for the earlier ei/ej vertex formula, and 100% after the S0-S5 split. The S0-S5 types were defined by ordering. A determinant-based containment test was replaced by the ordering test, and in the RDR-002 revision (March 2026) `contains12DOP` replaced `containsUltraFast`.

Under RDR-010 the numbering moved to t8code. Old S-label to new type, matched by ordering: S0 is type 1, S1 is type 2, S2 is type 5, S3 is type 4, S4 is type 0, and S5 is type 3. Records written before the change use the S-labels. The earlier `classifyPointInCube` helper described in those records is no longer in the tree.
