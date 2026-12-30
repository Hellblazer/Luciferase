# 12-DOP exact containment for Kuhn tetrahedra

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Summary

The six axes {x, y, z, x-y, x-z, y-z} define a 12-DOP (six slabs, twelve half-spaces). For each tetrahedron type in
`Tet`, this 12-DOP equals the tetrahedron, so point containment is exact. The test is a three-way coordinate ordering
plus the cell bounds. It uses subtractions and comparisons only, and it needs no stored data beyond the `Tet` fields
(anchor, level, type).

Operation counts below are hand counts of the code, not measurements. A count is the number of comparisons plus the
subtractions that form difference coordinates. Additions of the cell size `h` are not counted.

Only the point test and the box test are exact. The tet-versus-tet test is conservative: it never misses an
intersection, but it can report two disjoint tetrahedra as intersecting. See `12DOP_SLAB_RANGES.md`.

## Type numbering

`Tet` type numbering is aligned to the t8code dtet numbering (RDR-010, Luciferase-4pd). Type k is the same tetrahedron
as t8code dtet type k. The per-type interior ordering, from `Tet.contains12DOP` and `Tet.coordinates()`, is:

| Type | Ordering of local coordinates (u, v, w) = (x, y, z) minus anchor |
| ---- | --------------------------------------------------------------- |
| 0 | x >= z >= y |
| 1 | x >= y >= z |
| 2 | y >= x >= z |
| 3 | y >= z >= x |
| 4 | z >= y >= x |
| 5 | z >= x >= y |

The six orderings are the six chambers of the braid arrangement x = y, x = z, y = z. Within one grid cell, each
chamber is one tetrahedron.

## Point containment

From `Tet.contains12DOP(float, float, float)` in `tetree/Tet.java`:

```java
public boolean contains12DOP(float px, float py, float pz) {
    final int h = 1 << (Constants.getMaxRefinementLevel() - l);
    // AABB early-out (6 comparisons)
    if (px < x || px > x + h || py < y || py > y + h || pz < z || pz > z + h)
        return false;
    // Local coordinates (3 subtractions)
    float u = px - x, v = py - y, w = pz - z;
    // Ordering test (2 comparisons)
    return switch (type) {
        case 0 -> u >= w && w >= v;  // x >= z >= y
        case 1 -> u >= v && v >= w;  // x >= y >= z
        case 2 -> v >= u && u >= w;  // y >= x >= z
        case 3 -> v >= w && w >= u;  // y >= z >= x
        case 4 -> w >= v && v >= u;  // z >= y >= x
        case 5 -> w >= u && u >= v;  // z >= x >= y
        default -> throw new IllegalStateException("Invalid type: " + type);
    };
}
```

The test uses inclusive comparisons. A point on a shared face can satisfy the ordering of two types. Which child claims
such a point is decided by the SFC locate path, not by this method.

## Tetrahedron against box

`Tet.intersects12DOP(exMin, eyMin, ezMin, exMax, eyMax, ezMax)` tests an axis-aligned box against the tet. It runs the
AABB overlap check first, then projects the box onto the three difference axes and compares each projection with the
slab for the tet's type. This test is exact (argument in `12DOP_SLAB_RANGES.md`). Each type's difference-axis slab is
`[0, h]` or `[-h, 0]`, shifted by the anchor differences; `Tet.slabBounds12DOP` computes it. The box's differences are
taken in `double`: in `float` a large coordinate less a fraction rounds, and a box short of a face reads as touching it.

`Tet.mayIntersectTet12DOP(Tet)` applies the same six axes to two tetrahedra. It is conservative, not exact.

Tests that exercise these methods include `Tet12DOPBeyContainmentTest`, `Tet12DOPPartitioningTest`,
`Tet12DOPTetIntersectionTest`, `Tet12DOPTetVsTetCorrectnessTest` and `TetreeIntersectsBoundsFallbackTest`, all under
`lucien/src/test/java/com/hellblazer/luciferase/lucien/tetree/`.

## Why the 12-DOP is exact

Each tetrahedron is its cell box intersected with the two ordering inequalities of its type. Its six slabs (the three
axes and the three differences) cut out exactly that set, so the 12-DOP equals the tetrahedron and point containment is
exact. The four face normals of each tetrahedron are among the six directions
{(1,0,0), (0,1,0), (0,0,1), (1,-1,0), (1,0,-1), (0,1,-1)}. For box-versus-tet overlap this is enough, because the
edge-edge axes of a box and a tetrahedron also reduce to these six directions. For two tetrahedra it is not enough, as
`12DOP_SLAB_RANGES.md` shows with a counterexample.

The partitioning tests listed above cover the tiling of a cell by the six types. This document does not restate their
results.

## Comparison

| Method | Point test | Box test | Tet-versus-tet test | Exact for Kuhn tets | Extra storage |
| ------ | ---------- | -------- | ------------------- | ------------------- | ------------- |
| AABB only | 6 comparisons | 6 comparisons | 6 comparisons | No (admits points outside the tet) | none |
| 12-DOP | `contains12DOP`: 11 operations | `intersects12DOP`: 21 operations | `mayIntersectTet12DOP`: 18 operations | Point and box tests: yes. Tet-versus-tet: no, conservative | none |

No false-positive rate is quoted here. A rate would need a measurement with a stated source.

## Refuted approaches

- Rhombohedral bounds from the FCC transform (see [AABT_RHOMBOHEDRAL_COORDINATES.md](AABT_RHOMBOHEDRAL_COORDINATES.md)).
  The corner vertices dominate every tet-coordinate axis, so all types get the same bounds and the box is four times the
  AABB volume with no tightening.
- Type-specific difference coordinates (a = u, b = u - v, c = v - w). The transform has determinant 1, so each
  tetrahedron maps to another tetrahedron with the same AABB in the new space. No tightening.

## Relation to RDR-001

This method replaces the SAT-based containment that RDR-001 described. The RDR records are not edited here; see
`docs/rdr/` for the accepted decision.

## Open work

- Tet-versus-tet exactness. Making `mayIntersectTet12DOP` exact needs axes from edge-edge cross products, which the six
  directions do not cover.
- The face-normal and edge-reduction arguments are derivations. No test in the tree recomputes them.

## Formal names

The axes give a 12-DOP in the computational-geometry sense (a discrete oriented polytope). The six chambers are the
chambers of the type-A2 braid arrangement, which is the Weyl chamber decomposition of S3. The cube split into six
simplices by sorting coordinates is the Freudenthal (1942) and Kuhn (1960) decomposition.
