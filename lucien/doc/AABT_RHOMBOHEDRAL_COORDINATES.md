# Axis-Aligned Bounding Tetrahedra via Rhombohedral Coordinates

**Last Updated**: 2026-12-16
**Status**: Refuted (research record)
**Owner**: Project Maintainers

This is a record of an explored approach. The approach was refuted, and no code in lucien implements it. The `AABR`
record shown below does not exist in the source tree (checked 2026-12-16). The type numbering in the code is the t8code
dtet numbering; see [AABT_12DOP_EXACT_CONTAINMENT.md](AABT_12DOP_EXACT_CONTAINMENT.md).

## Motivation

RDR-001 reported that exact tetrahedral geometry (SAT intersection) is slower than AABB comparisons and that the candidate reduction did not pay for it. Its figures (a 10-100x slowdown, a 50-80% candidate reduction) were never measured; `AABTvAABBBenchmark` on 2026-12-20 measured 50% fewer candidates for a half-cell tet query and none for queries of 2 cells or more (see `PERFORMANCE_METRICS_MASTER.md`, "AABT traversal"). The per-test cost of SAT (~100 ops) is the reason to look for a cheaper test.

This document explores an alternative: work in a **tetrahedral coordinate system** where bounding volumes are "axis-aligned" — meaning they reduce to simple min/max comparisons, exactly like AABBs in orthogonal coordinates.

## The Tetrahedral Coordinate System

Source: [paniq's rhombohedral lattice gist](https://gist.github.com/paniq/3afdb420b5d94bf99e36) (indexed in T3)

### Conversion Formulas

**Cartesian → Tetrahedral** (integer-exact):
```
tx = y + z
ty = z + x
tz = x + y
```

**Tetrahedral → Cartesian** (integer-exact):
```
x = (-tx + ty + tz) / 2
y = ( tx - ty + tz) / 2
z = ( tx + ty - tz) / 2
```

The transform matrix has determinant 2 (non-singular, invertible). For unit-preserving conversions, multiply by `D = sqrt(2)/2`.

### Properties

- Linear bijection — translations and uniform scale preserved
- Integer-exact for grid operations (no floating point needed)
- 12-point vertex neighborhood maps to FCC lattice diagonals
- Rotations require tetrahedral dot/cross products (not preserved by simple rotation matrices)

## Key Insight: "Axis-Aligned" in Tet Coords → Rhombohedron

In orthogonal coordinates, "axis-aligned" means bounded by planes perpendicular to X, Y, Z. The region `minX ≤ x ≤ maxX, minY ≤ y ≤ maxY, minZ ≤ z ≤ maxZ` is a **box** (6 rectangular faces).

In tetrahedral coordinates, the same construction — `minTx ≤ tx ≤ maxTx, minTy ≤ ty ≤ maxTy, minTz ≤ tz ≤ maxTz` — produces a **rhombohedron** in Cartesian space (6 rhombus faces). This is NOT a tetrahedron, but it IS the natural "axis-aligned bounding shape" in this coordinate system.

The rhombohedron is to tetrahedral coordinates what the box is to orthogonal coordinates.

## Operations — All O(1), Same Cost as AABB

### Representation

```
record AABR(float minTx, float minTy, float minTz, float maxTx, float maxTy, float maxTz)
```

6 floats — identical to AABB. ("AABR" = Axis-Aligned Bounding Rhombohedron, or we may continue calling it "AABT" since it's the natural bounding volume in tetrahedral space.)

### Point Containment

Convert point (px, py, pz) to tetrahedral coordinates:
```
tx = py + pz
ty = pz + px
tz = px + py
```

Then test:
```
minTx ≤ tx ≤ maxTx && minTy ≤ ty ≤ maxTy && minTz ≤ tz ≤ maxTz
```

**Cost: 3 additions + 6 comparisons** — comparable to AABB (6 comparisons, no additions needed since point is already in the right coords).

### Intersection Test

Two AABRs intersect iff their intervals overlap on all three tetrahedral axes:
```
!(a.maxTx < b.minTx || a.minTx > b.maxTx ||
  a.maxTy < b.minTy || a.minTy > b.maxTy ||
  a.maxTz < b.minTz || a.minTz > b.maxTz)
```

**Cost: 6 comparisons** — identical to AABB.

### Containment Test (A contains B)

```
a.minTx ≤ b.minTx && b.maxTx ≤ a.maxTx &&
a.minTy ≤ b.minTy && b.maxTy ≤ a.maxTy &&
a.minTz ≤ b.minTz && b.maxTz ≤ a.maxTz
```

**Cost: 6 comparisons** — identical to AABB.

## Tightness: Rhombohedron vs AABB vs Tetrahedron

### Volume Ratios (to be benchmarked empirically)

For a single type-0 tetrahedron within its enclosing cube (the values below were predictions, not measurements):

| Bounding Volume | Relative Volume | Containment Cost |
|----------------|----------------|-----------------|
| AABB (cube) | 1.0 (baseline) | 6 comparisons |
| Rhombohedron (AABR) | TBD — expected ~0.5-0.7 | 6 comparisons + 3 additions |
| Exact tetrahedron | 1/6 ≈ 0.167 | 4 determinants (~84 ops) |

The prediction at the time was that the rhombohedron would be tighter than the AABB at the same cost. The refutation in the Status section shows that prediction was wrong for the FCC transform.

## Relationship to the Kuhn decomposition

The six Kuhn tetrahedra are defined by orderings of rescaled coordinates (u, v, w) within a cube cell:

The table below is the ordering of the six Kuhn tetrahedra in the t8code numbering used by the code today. It replaces
the S0-S5 labels this record used when it was written.

| Type | Ordering of (u, v, w) |
|------|----------|
| 0 | u ≥ w ≥ v |
| 1 | u ≥ v ≥ w |
| 2 | v ≥ u ≥ w |
| 3 | v ≥ w ≥ u |
| 4 | w ≥ v ≥ u |
| 5 | w ≥ u ≥ v |

Each tetrahedron sits inside its enclosing cube. The rhombohedron (AABR) of a tet in tetrahedral coordinates is tighter than the cube's AABB because the tetrahedral axes are aligned with the tetrahedron's natural geometry.

**The AABR of type 0**: convert all four vertices of a type-0 tet to tetrahedral coordinates and take min and max on each axis. The hypothesis was that this bound is tighter than the AABB at the same test cost. The refutation above says it is not.

## Conversion to/from Current Tet Representation

A `Tet(x, y, z, level, type)` can compute its AABR by:
1. Get the 4 vertices via `coordinates()`
2. Convert each vertex to tetrahedral coordinates: `(vy+vz, vz+vx, vx+vy)`
3. Take min/max across all 4 vertices on each tetrahedral axis

This is a one-time O(1) computation (4 vertices × 3 additions + 3 min/max passes).

## Status: REFUTED

The paniq FCC transform produces identical AABR bounds for all six types within a cube, so it gives no tightening over
the AABB. The corner vertices V0 and V7, which every type shares, set the min and max on all three tetrahedral axes.
The rhombohedron is larger than the cube in Cartesian volume. The volume ratio is not measured in this record; the
critique that found the refutation is not kept in the repository.

The FCC transform may still be useful for **neighbor-finding** (ghost-layer construction in the Forest module), but NOT for bounding volumes.

**Next direction**: Type-specific difference coordinates and/or k-DOP. See follow-up analysis.

## Open questions (moot, hypothesis refuted)

1. Exact tightness ratio: the volume of the rhombohedron against the AABB for each type. Not computed.
2. Entity bounds: Can entity bounds (currently AABB) be expressed as AABR for tighter Tetree queries?
3. Mixed queries: When the query is a Cartesian AABB and the tree uses AABR, is the intersection test still O(1)?
4. Integration with existing code: Can the current `aabt` interface be backed by AABR instead of exact Tet geometry?

## References

- paniq's gist: https://gist.github.com/paniq/3afdb420b5d94bf99e36 (T3: `8aacbffc2832d10e`)
- RDR-001: `docs/rdr/RDR-001-axis-aligned-bounding-tetrahedra.md` (repository root)
- RDR-001 post-mortem: `docs/rdr/post-mortem/001-axis-aligned-bounding-tetrahedra.md`
- `Tet.java` (`tetree/`): `coordinates()` and `contains12DOP()`. `containsUltraFast()` is no longer in the source.
