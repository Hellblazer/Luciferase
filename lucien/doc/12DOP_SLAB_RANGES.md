# 12-DOP slab ranges for the six tetrahedron types

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This note derives the difference-axis slab ranges that `Tet` uses for 12-DOP intersection tests. The code is in `lucien/src/main/java/com/hellblazer/luciferase/lucien/tetree/Tet.java`: `contains12DOP` (line 1082), `mayIntersectTet12DOP` (1150), `slabBounds12DOP` (1183), `intersects12DOP` (1223) and `intersects12DOPStatic` (1279). Line numbers are from origin/main (a4ce3b2e).

## Type numbering

Tet type numbers are the t8code dtet numbers (RDR-010).

## Derivation

Each tetrahedron has four vertices. Project them onto the three difference axes:

- `d_xy = u - v` (x-y axis)
- `d_xz = u - w` (x-z axis)
- `d_yz = v - w` (y-z axis)

where `u = px - anchor_x`, `v = py - anchor_y`, `w = pz - anchor_z`, and `h = cellSize`.

### Vertex projections

| Vertex | (u, v, w) | d_xy | d_xz | d_yz |
|--------|-----------|------|------|------|
| V0 | (0, 0, 0) | 0 | 0 | 0 |
| V1 | (h, 0, 0) | h | h | 0 |
| V2 | (0, h, 0) | -h | 0 | h |
| V3 | (h, h, 0) | 0 | h | h |
| V4 | (0, 0, h) | 0 | -h | -h |
| V5 | (h, 0, h) | h | 0 | -h |
| V6 | (0, h, h) | -h | -h | 0 |
| V7 | (h, h, h) | 0 | 0 | 0 |

V0 and V7 project to the origin on all three difference axes, so every type contains the cube diagonal V0-V7.

## Slab table

Each type's slab on a difference axis is `[0, h]` (sign +) or `[-h, 0]` (sign -). The sign is the result of comparing the two coordinates in the type's interior ordering, as `contains12DOP` does.

| Type | Ordering (contains12DOP) | d_xy | d_xz | d_yz | Vertices (from coordinates()) |
|------|--------------------------|------|------|------|-------------------------------|
| t0 | x ≥ z ≥ y | + | + | - | V0, V1, V5, V7 |
| t1 | x ≥ y ≥ z | + | + | + | V0, V1, V3, V7 |
| t2 | y ≥ x ≥ z | - | + | + | V0, V2, V3, V7 |
| t3 | y ≥ z ≥ x | - | - | + | V0, V2, V6, V7 |
| t4 | z ≥ y ≥ x | - | - | - | V0, V4, V6, V7 |
| t5 | z ≥ x ≥ y | + | - | - | V0, V4, V5, V7 |

The sign of each slab follows from its ordering: `+` means the first coordinate is at least the second, `-` means it is at most the second. The vertex column is the vertex set `coordinates()` returns for each type, and it agrees with the Kuhn vertex sets in the derivation.

## Sign encoding

Encode each type's three signs as three bits, with 0 for `+` and 1 for `-`, d_xy as the high bit:

| Type | d_xy | d_xz | d_yz | Bits |
|------|------|------|------|------|
| t0 | + | + | - | 001 |
| t1 | + | + | + | 000 |
| t2 | - | + | + | 100 |
| t3 | - | - | + | 110 |
| t4 | - | - | - | 111 |
| t5 | + | - | - | 011 |

The complementary pairs, with all three signs flipped, are t1/t4, t2/t5 and t0/t3.

## AABB-vs-tet intersection (intersects12DOP)

For an entity AABB `[ex_min, ex_max] x [ey_min, ey_max] x [ez_min, ez_max]`:

### Step 1: AABB overlap (6 comparisons)

```
if (ex_max < anchor_x || ex_min > anchor_x + h) return false;
if (ey_max < anchor_y || ey_min > anchor_y + h) return false;
if (ez_max < anchor_z || ez_min > anchor_z + h) return false;
```

### Step 2: Project the AABB onto the difference axes (6 subtractions)

```
float dxy_min = ex_min - ey_max;  float dxy_max = ex_max - ey_min;
float dxz_min = ex_min - ez_max;  float dxz_max = ex_max - ez_min;
float dyz_min = ey_min - ez_max;  float dyz_max = ey_max - ez_min;
```

### Step 3: Check overlap with the type's slab (6 comparisons)

The slab is shifted by the anchor difference. Let `a_xy = anchor_x - anchor_y` (and likewise `a_xz`, `a_yz`). For a `+` slab the overlap test is `dxy_max >= a_xy && dxy_min <= a_xy + h`. For a `-` slab it is `dxy_max >= a_xy - h && dxy_min <= a_xy`.

### Branchless form

Write each slab as `lo = a - s*h` and `hi = a + (1 - s)*h`, where `s` is the sign bit (0 for `+`, 1 for `-`):

```java
int lo_xy = a_xy - s_xy * h;  int hi_xy = a_xy + (1 - s_xy) * h;
int lo_xz = a_xz - s_xz * h;  int hi_xz = a_xz + (1 - s_xz) * h;
int lo_yz = a_yz - s_yz * h;  int hi_yz = a_yz + (1 - s_yz) * h;
return dxy_max >= lo_xy && dxy_min <= hi_xy
    && dxz_max >= lo_xz && dxz_min <= hi_xz
    && dyz_max >= lo_yz && dyz_min <= hi_yz;
```

### Operation count

Counted from `intersects12DOP` (Tet.java lines 1195-1230): 12 comparisons (6 in step 1, 6 in step 3) and 9 subtractions (6 in step 2, 3 anchor differences), 21 in total. Additions of `h` are not counted.

`contains12DOP` counts the same way: 6 comparisons for the AABB early-out, 3 subtractions for `u`, `v`, `w`, and 2 ordering comparisons, for 11 operations.

## Redundancy note

For point containment, the third difference axis is redundant, because `d_xz = d_xy + d_yz`. For AABB intersection the three axes are not redundant, because the AABB projects independently onto each axis, and the min and max of a sum are not the sums of the min and max. All three axes must be checked to avoid false positives.

## Exactness

**AABB-versus-tet (`intersects12DOP`) is exact.** Two convex polytopes are disjoint if and only if some axis separates their projections. The candidate axes are the face normals of both polytopes and the cross products of an edge of one with an edge of the other. A tetrahedron's face normals are among the six directions of the test (the three axes and the three differences). A box edge is a coordinate axis `e_i`, and crossing it with a tetrahedron edge (a sum of at most three unit vectors) gives either an axis or a difference direction. So the six slab checks cover every candidate axis. The AABB overlap check and the slab check are the exact projection ranges of the box and the tet.

Checked numerically on 2026-12-16 with a script outside the tree: 60,000 random box and tet pairs (levels 0 to 3, degenerate boxes included), compared with an exhaustive separating-axis reference. No mismatches.

Tet-versus-tet (`mayIntersectTet12DOP`) is conservative, not exact. Two tetrahedra have edge-edge axes that the six directions do not cover. Take two type-0 tets at the same level with anchors `(0,0,0)` and `(h,h,0)`. Tet A has vertices `(0,0,0)`, `(h,0,0)`, `(h,0,h)`, `(h,h,h)`, so `x + y - z` ranges over `[0, h]` on A. Tet B has vertices `(h,h,0)`, `(2h,h,0)`, `(2h,h,h)`, `(2h,2h,h)`, so `x + y - z` ranges over `[2h, 3h]` on B. The plane `x + y - z = 1.5h` separates them, and its normal `(1,1,-1)` is not one of the six directions. `mayIntersectTet12DOP` still returns `true` for this pair, because the slab ranges touch on the `x - z` and `y - z` axes. In a same-level check over all 147,456 ordered pairs of the 384 tets in a 4 x 4 x 4 grid of cells, the test gave 432 false positives and no false negatives.

Each slab is the exact projection range of its tet's vertices. If two tets share a point, their projections overlap on every axis. So `mayIntersectTet12DOP` never reports intersecting tets as disjoint. It can report an intersection between disjoint tets.

## Tet-vs-tet filter (mayIntersectTet12DOP)

### Global slabs

For a tet with anchor `(ax, ay, az)`, cell size `h` and type `t`, the global slab on each difference axis is shifted by the anchor difference. For sign `s` (0 for `+`, 1 for `-`):

```
lo = anchor_diff - s * h
hi = anchor_diff + (1 - s) * h
```

Two closed slabs `[lo1, hi1]` and `[lo2, hi2]` overlap iff `lo1 <= hi2 && lo2 <= hi1`. `slabBounds12DOP` returns the six bounds for one tet as `int[6]`.

### Same cube, same level

When two tets share an anchor and a level, the anchor differences cancel, and each axis overlap depends only on the two types' signs. A slab check over all 36 ordered pairs (including each type with itself), run on 2026-12-16, finds every pair overlapping. Every pair also shares the cube diagonal V0-V7, because both vertices belong to every type and any two vertices of a tetrahedron form an edge.

| Pair | Axes that touch at 0 | Shared set |
|------|----------------------|------------|
| t1, t2 | d_xy | Face, triangle V0-V3-V7 |
| t1, t0 | d_yz | Face |
| t2, t3 | d_xz | Face |
| t5, t4 | d_xy | Face |
| t5, t0 | d_xz | Face |
| t4, t3 | d_yz | Face |
| t1, t5 | d_xz, d_yz | Diagonal V0-V7 |
| t1, t4 | d_xy, d_xz, d_yz | Diagonal V0-V7 |
| t1, t3 | d_xy, d_xz | Diagonal V0-V7 |
| t2, t5 | d_xy, d_xz, d_yz | Diagonal V0-V7 |
| t2, t4 | d_xz, d_yz | Diagonal V0-V7 |
| t2, t0 | d_xy, d_yz | Diagonal V0-V7 |
| t5, t3 | d_xy, d_yz | Diagonal V0-V7 |
| t4, t0 | d_xy, d_xz | Diagonal V0-V7 |
| t0, t3 | d_xy, d_xz, d_yz | Diagonal V0-V7 |

Two axes touching at 0 force `u = v = w`, which is the cube diagonal. One axis touching at 0 gives a shared face. The test is closed, so face, edge and diagonal contact all count as intersecting.

### Operation count

`mayIntersectTet12DOP` (Tet.java, line 1150 on origin/main) makes 12 comparisons (6 for the AABB, 6 for the slabs) and 6 subtractions (the three anchor differences in each of the two `slabBounds12DOP` calls), 18 in total.

### Correctness properties

- Closed convention: face-touching tets return `true`. This matches `contains12DOP`.
- Symmetry: `A.mayIntersectTet12DOP(B) == B.mayIntersectTet12DOP(A)`, because overlap is symmetric.
- Same cube: all 36 ordered pairs return `true`, as the table above shows. Every tet in a cell contains the cube diagonal V0-V7, so this is correct.
- Not exact across cells: see Exactness above.
- The AABB check rejects distant tets quickly. The slab check handles nearby tets that are separated on a difference axis.
