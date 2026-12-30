# Prism Spatial Index API Documentation

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Project Maintainers

## Overview

The Prism spatial index (package `com.hellblazer.luciferase.lucien.prism`) subdivides space into prism cells. Each cell is
the product of a triangle in the xy plane and a vertical interval on the z axis, and both parts share one subdivision
level. A triangle splits into 4 children and an interval into 2, so a prism splits into 8 children.

The index covers the full cube `[0, worldSize)^3`. It does not restrict entities to a triangular region. The triangles
are the two halves of each square cell in the xy plane, which is what makes the cube fully covered.

## Table of contents

1. [Domain and coordinates](#domain-and-coordinates)
2. [Core classes](#core-classes)
3. [Spatial index operations](#spatial-index-operations)
4. [Prism-specific queries](#prism-specific-queries)
5. [Neighbor finding](#neighbor-finding)
6. [Ray intersection](#ray-intersection)
7. [Collision detection](#collision-detection)
8. [Performance](#performance)
9. [Examples](#examples)

## Domain and coordinates

### World space

`Prism.calculateSpatialIndex` rejects any coordinate outside `[0, worldSize)` on any axis with an
`IllegalArgumentException`. Points are normalized by dividing by `worldSize`, so the internal space is `[0,1)^3`.

The triangle and line are built from the normalized coordinates. `Triangle.contains(x, y)` and `Triangle.getWorldBounds()`
use normalized coordinates, and the same is true of `Triangle.fromWorldCoordinate`. The `minZ` and `maxZ` arguments of the
prism-specific queries are world coordinates; the code divides them by `worldSize` internally.

### The two triangle families

Each square cell in the xy plane is split along its main diagonal into two triangles. The `half` bit of `Triangle`
tells them apart:

- half 0 (S0) is the lower-right triangle, `y <= x`.
- half 1 (S1) is the upper-left triangle, `y >= x`, which is the reflection of S0 across `y = x`.

The diagonal belongs to S0. `Triangle.contains` rejects points with `x == y` for half 1, so each point has exactly one
owner. `PrismKey` covers the full cube with both families, and `Triangle.getHalf()` returns the bit.

## Core classes

### Prism

`Prism<ID extends EntityID, Content>` extends `AbstractSpatialIndex<PrismKey, ID, Content>`.

Constructors, all in `Prism.java`:

```java
// worldSize 1.0, maxLevel Prism.MAX_LEVEL (21), balanced subdivision strategy
public Prism(EntityIDGenerator<ID> idGenerator)

// balanced subdivision strategy
public Prism(EntityIDGenerator<ID> idGenerator, float worldSize, int maxLevel)

// explicit subdivision strategy
public Prism(EntityIDGenerator<ID> idGenerator, float worldSize, int maxLevel,
             PrismSubdivisionStrategy<ID, Content> strategy)
```

`PrismSubdivisionStrategy` offers the factories `balanced()`, `forTerrainData()`, `forVolumetricData()` and
`forColumnarData()`. `getSubdivisionStrategy()` returns the strategy in use.

`getCellSizeAtLevelFloat(byte level)` returns `worldSize / 2^level`.

### PrismKey

`PrismKey` is a final class implementing `SpatialKey<PrismKey>`. It holds a `Triangle` and a `Line`, which must be at the
same level. `CHILDREN` is 8.

| Method | Purpose |
|--------|---------|
| `fromWorldCoordinates(float x, float y, float z, int level)` | Key for a normalized point at a level |
| `createRoot()`, `createRootS1()` | Root keys for the S0 and S1 families |
| `consecutiveIndex()` | Per-level index used for ordering |
| `getLevel()`, `isValid()` | Level and validity |
| `parent()`, `root()`, `child(int)`, `getChildIndex()` | Hierarchy; `child` takes 0-7 |
| `contains(float x, float y, float z)` | Containment test on normalized coordinates |
| `getCentroid()`, `getVolume()`, `getWorldBounds()` | Geometry |
| `estimateDistanceTo(float x, float y, float z)` | Distance estimate. k-NN does not use it: it prunes cells by the distance to their bounding boxes |
| `getTriangle()`, `getLine()` | Components |

`compareTo` orders all S0 keys before all S1 keys, so a full-cube range query reads two contiguous blocks.

### Triangle

`Triangle` is the xy component. Its constants are `MAX_LEVEL` 21, `CHILDREN` 4, `TYPES` 2 and `EDGES` 3.

| Method | Purpose |
|--------|---------|
| `fromWorldCoordinate(float x, float y, int level)` | Triangle containing a normalized point |
| `getLevel()`, `getType()`, `getHalf()`, `getX()`, `getY()` | Level, orientation type (0 or 1), root half, cell index |
| `child(int)`, `parent()`, `getChildIndex()` | Hierarchy; `child` takes 0-3 |
| `contains(float x, float y)` | Containment on normalized coordinates |
| `neighbors()`, `neighbor(int edge)`, `faceNeighbor(int face)` | Adjacency |
| `getWorldBounds()`, `getCentroidWorldCoordinates()`, `getVertices()` | Geometry |
| `consecutiveIndex()` | Per-level index |

### Line

`Line` is the z component. Its constants are `MAX_LEVEL` 21 and `CHILDREN` 2.

| Method | Purpose |
|--------|---------|
| `fromWorldCoordinate(float z, int level)` | Interval containing a normalized z value |
| `child(int)`, `parent()`, `getChildIndex()` | Hierarchy; `child` takes 0-1 |
| `contains(float z)` | Containment |
| `neighbors()`, `neighbor(int direction)` | Adjacent intervals; `direction` is -1 (below) or 1 (above), and any other value throws `IllegalArgumentException`. Returns `null` at the boundary. |
| `getWorldBounds()`, `getCentroidWorldCoordinate()`, `getLevel()`, `getZ()` | Geometry |

### PrismGeometry

Static helpers in `PrismGeometry`:

- `computeCentroid(PrismKey)` and `computeBoundingBox(PrismKey)`
- `getVertices(PrismKey)` returns six `Point3f`. The three vertices of the triangle at `minZ` come first, then the same
  three at `maxZ`.
- `contains(PrismKey, Point3f)` and `computeVolume(PrismKey)`
- `getVerticesAsFloatArray(PrismKey)`

## Spatial index operations

`Prism` inherits the operations of `SpatialIndex` through `AbstractSpatialIndex`. The main ones are:

```java
ID insert(Point3f position, byte level, Content content)
void insert(ID entityId, Point3f position, byte level, Content content)
void insert(ID entityId, Point3f position, byte level, Content content, EntityBounds bounds)
List<ID> insertBatch(List<Point3f> positions, List<Content> contents, byte level)

Content getEntity(ID entityId)
List<Content> getEntities(List<ID> entityIds)
Point3f getEntityPosition(ID entityId)
boolean containsEntity(ID entityId)
void updateEntity(ID entityId, Point3f newPosition, byte level)
boolean removeEntity(ID entityId)

List<ID> lookup(Point3f position, byte level)
List<ID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance)
List<ID> entitiesInRegion(Spatial.Cube region)
Stream<SpatialNode<PrismKey, ID>> bounding(Spatial volume)
Stream<SpatialNode<PrismKey, ID>> nodes()
```

Frustum queries are `frustumCullVisible(Frustum3D, Point3f)`, `frustumCullInside`, `frustumCullIntersecting` and
`frustumCullWithinDistance`, all declared on `AbstractSpatialIndex`. Ray queries are described in
[Ray intersection](#ray-intersection).

An entity with bounds is filed in every prism its box reaches (spanning is on). It is filed at the level asked for, or
at the finest coarser level at which it takes at most 4 prisms (`Prism.MOST_PRISMS_PER_BOX`), but it is made no coarser
than two levels past its size level (`Prism.LEVELS_PAST_BOX_SIZE`), the finest level, up to the one asked for, whose
cells are at least as wide on each axis as the box. At that floor it takes the prisms it reaches, at most 12
(`Prism.MOST_PRISMS_AT_THE_FLOOR`): a cell there is at least four times as wide as the box, which meets at most six
prisms of a layer of cells and two layers. A policy whose `getMaxSpanNodes()` is lower than what a box would take is
obeyed at every level. `lookup` at a point inside the box reports it from the prisms it is filed in and, for a box filed
coarser, at the level asked for. The other indices, with spanning on, take up to `getMaxSpanNodes()` cells, 1000 by
default.

### The limit on prisms per box

Without the floor, a box that crosses the middle of the world in x and in y crosses a cell face at every level, so it is
made coarser until it is filed in the two root prisms, however small it is. The floor, at two levels past the size level
(an owner decision of 2026-12-26), ends that. `PrismBoxLimitTimingTest` (`lucien/src/test/.../occlusion/`), a test
tagged `performance`, files the same boxes under the shipped rule, under limits of 2, 4, 8 and 16 with no floor, and
under 4 with the floor at the size level ("floor 0" below):

```bash
./mvnw test -pl lucien -Dtest=PrismBoxLimitTimingTest -DenableAssertions=false
```

The figures are of commit `e3d7e7c14` on 2026-12-25, on an Apple M4 Max laptop (16 cores, Java 25, assertions off) with
other work on it, at a one-minute load average of 6 when the run started and 4 when it ended. Each index held 10,000
boxed entities at random points. A large world is 65,536 wide with entities inserted at level 5 (a cell 2,048 wide),
with box half-widths 1 to 100 or 1 to 1,000. A small world is 1 wide with level 10 (a cell about 0.001 wide), with
half-widths 0.0001 to 0.0004 or 0.003 to 0.01. The other four scenes are in the large world with half-widths up to
1,000: flat boxes (a hundredth of the width in z, from 100 up), long boxes (a hundredth in x and y, from 100 up), boxes
whose x and y are within a half-width of the middle of the world (the central axis), and boxes with one coordinate within
a half-width of the middle (the mid-planes). A region is a cube a twentieth of the world wide, a frustum 12 degrees wide,
k is 10, and the collision queries are those of one entity and of a region. The occlusion cull's camera is 30 degrees
wide and stands one and a half world widths in front of the world, and 12 thin slabs stand among the nearer entities, so
that there is something to hide: the slab centres are at 0.05 to 0.30 of the world in z and the entities at 0.02 to 0.98,
so about 16% of the entities are in front of the average slab. Every rule ran in every round, in rotating order; each
figure is the median of three passes, and a pass is the median of 9 rounds after 2 warm-up rounds. Each pass asks queries
of its own, except the occlusion cull, which has one camera. Times are microseconds per operation. Between two runs of
this test the ratio of two rules that file the boxes nearly alike moved by up to about 20% (the shipped rule against 4,
small boxes in the large world), so a difference of that size in one operation says nothing.

| Boxes | Operation | 4 | 8 | 16 | floor 0 | **shipped** | 2 |
|-------|-----------|--:|--:|--:|--------:|------------:|--:|
| large world, small boxes | insert | 0.84 | 0.84 | 0.84 | 0.84 | 0.85 | 0.83 |
| large world, small boxes | region | 151 | 162 | 163 | 149 | 173 | 150 |
| large world, small boxes | frustum cull | 198 | 229 | 223 | 196 | 225 | 223 |
| large world, small boxes | ray | 155 | 169 | 169 | 154 | 169 | 152 |
| large world, small boxes | k-nearest | 173 | 188 | 186 | 172 | 187 | 169 |
| large world, small boxes | collisions of one entity | 404 | 401 | 393 | 408 | 413 | 387 |
| large world, small boxes | collisions in a region | 419 | 424 | 424 | 431 | 427 | 424 |
| large world, small boxes | occlusion cull | 4,365 | 3,713 | 3,881 | 3,798 | 4,419 | 3,862 |
| large world, large boxes | insert | 1.43 | 1.97 | 2.68 | 2.67 | 1.48 | 1.10 |
| large world, large boxes | region | 243 | 394 | 502 | 550 | 228 | 151 |
| large world, large boxes | frustum cull | 357 | 505 | 578 | 667 | 304 | 236 |
| large world, large boxes | ray | 283 | 449 | 550 | 658 | 248 | 180 |
| large world, large boxes | k-nearest | 315 | 494 | 614 | 677 | 278 | 162 |
| large world, large boxes | collisions of one entity | 524 | 654 | 745 | 793 | 519 | 435 |
| large world, large boxes | collisions in a region | 709 | 824 | 918 | 1,052 | 683 | 561 |
| large world, large boxes | occlusion cull | 5,733 | 7,666 | 10,130 | 10,265 | 5,535 | 3,803 |
| small world, small boxes | insert | 1.81 | 2.67 | 3.44 | 3.40 | 1.97 | 1.25 |
| small world, small boxes | region | 387 | 738 | 1,144 | 754 | 448 | 205 |
| small world, small boxes | frustum cull | 441 | 776 | 1,157 | 671 | 481 | 271 |
| small world, small boxes | ray | 753 | 1,185 | 1,729 | 1,385 | 816 | 441 |
| small world, small boxes | k-nearest | 449 | 740 | 1,037 | 849 | 482 | 255 |
| small world, small boxes | collisions of one entity | 640 | 817 | 1,036 | 915 | 637 | 502 |
| small world, small boxes | collisions in a region | 686 | 927 | 1,209 | 904 | 659 | 506 |
| small world, small boxes | occlusion cull | 5,816 | 8,420 | 10,840 | 10,607 | 6,152 | 4,167 |
| small world, large boxes | insert | 1.63 | 2.59 | 5.90 | 4.40 | 1.75 | 1.06 |
| small world, large boxes | region | 311 | 594 | 1,745 | 1,085 | 331 | 173 |
| small world, large boxes | frustum cull | 409 | 690 | 1,839 | 1,172 | 398 | 248 |
| small world, large boxes | ray | 783 | 1,387 | 3,574 | 2,503 | 821 | 441 |
| small world, large boxes | k-nearest | 411 | 750 | 2,129 | 1,397 | 404 | 185 |
| small world, large boxes | collisions of one entity | 609 | 845 | 1,810 | 1,299 | 656 | 474 |
| small world, large boxes | collisions in a region | 655 | 952 | 2,163 | 1,536 | 681 | 524 |
| small world, large boxes | occlusion cull | 6,351 | 10,220 | 23,911 | 17,032 | 6,747 | 3,824 |
| flat boxes | insert | 1.40 | 1.84 | 1.83 | 1.84 | 1.42 | 1.02 |
| flat boxes | region | 280 | 368 | 433 | 375 | 279 | 163 |
| flat boxes | frustum cull | 393 | 408 | 505 | 404 | 387 | 257 |
| flat boxes | ray | 316 | 381 | 439 | 380 | 305 | 195 |
| flat boxes | k-nearest | 371 | 458 | 532 | 451 | 367 | 196 |
| flat boxes | collisions of one entity | 518 | 599 | 622 | 603 | 509 | 406 |
| flat boxes | collisions in a region | 564 | 647 | 689 | 623 | 567 | 447 |
| flat boxes | occlusion cull | 5,710 | 7,173 | 7,593 | 7,471 | 5,605 | 3,834 |
| long boxes | insert | 0.95 | 0.94 | 0.94 | 0.94 | 0.95 | 0.81 |
| long boxes | region | 188 | 185 | 182 | 189 | 190 | 130 |
| long boxes | frustum cull | 263 | 245 | 245 | 259 | 263 | 210 |
| long boxes | ray | 209 | 197 | 196 | 209 | 210 | 146 |
| long boxes | k-nearest | 262 | 246 | 243 | 255 | 261 | 166 |
| long boxes | collisions of one entity | 439 | 451 | 451 | 439 | 441 | 353 |
| long boxes | collisions in a region | 458 | 452 | 453 | 436 | 446 | 363 |
| long boxes | occlusion cull | 4,309 | 4,259 | 4,237 | 4,237 | 4,319 | 3,319 |
| boxes on the central axis | insert | 32.5 | 2.19 | 4.58 | 4.59 | 8.97 | 32.6 |
| boxes on the central axis | region | 219 | 23.6 | 3.39 | 3.66 | 15.5 | 228 |
| boxes on the central axis | frustum cull | 440 | 104 | 68.9 | 74.6 | 103 | 447 |
| boxes on the central axis | ray | 194 | 51.1 | 19.7 | 17.7 | 65.4 | 208 |
| boxes on the central axis | k-nearest | 175 | 147 | 146 | 151 | 200 | 183 |
| boxes on the central axis | collisions of one entity | 469 | 412 | 405 | 408 | 437 | 490 |
| boxes on the central axis | collisions in a region | 496 | 249 | 237 | 241 | 234 | 536 |
| boxes on the central axis | occlusion cull | 3,206 | 3,306 | 4,589 | 4,723 | 3,847 | 3,223 |
| boxes on the mid-planes | insert | 1.42 | 1.94 | 2.48 | 2.47 | 1.61 | 7.05 |
| boxes on the mid-planes | region | 151 | 179 | 163 | 172 | 121 | 332 |
| boxes on the mid-planes | frustum cull | 223 | 249 | 252 | 221 | 201 | 440 |
| boxes on the mid-planes | ray | 173 | 202 | 191 | 182 | 153 | 249 |
| boxes on the mid-planes | k-nearest | 181 | 244 | 223 | 208 | 176 | 102 |
| boxes on the mid-planes | collisions of one entity | 447 | 485 | 470 | 473 | 438 | 383 |
| boxes on the mid-planes | collisions in a region | 402 | 426 | 425 | 426 | 382 | 604 |
| boxes on the mid-planes | occlusion cull | 4,200 | 5,252 | 5,742 | 5,714 | 4,449 | 2,821 |

| Boxes | What | 4 | 8 | 16 | floor 0 | **shipped** | 2 |
|-------|------|--:|--:|--:|--------:|------------:|--:|
| large world, small boxes | share the occlusion cull hides, of 9,601 in the frustum | 45.3% | 50.9% | 51.2% | 49.1% | 45.4% | 38.1% |
| large world, small boxes | `bounding`, entities returned | 6.2 | 5.6 | 5.6 | 5.6 | 5.8 | 73 |
| large world, small boxes | `enclosing`, entities returned | 0.1 | 0 | 0 | 0 | 0 | 8.7 |
| large world, small boxes | `lookup`, entities returned | 0.1 | 0.2 | 0.2 | 0.2 | 0.1 | 0.1 |
| large world, small boxes | occupied prisms | 11,186 | 11,390 | 11,401 | 11,401 | 11,199 | 9,845 |
| large world, small boxes | most prisms one box is in | 4 | 6 | 12 | 12 | 6 | 2 |
| large world, small boxes | boxes in the root prisms | 0 | 0 | 0 | 0 | 0 | 47 |
| large world, large boxes | share the occlusion cull hides, of 9,684 in the frustum | 42.2% | 47.8% | 48.1% | 46.2% | 42.2% | 35.2% |
| large world, large boxes | `bounding`, entities returned | 66 | 17 | 12 | 12 | 30 | 627 |
| large world, large boxes | `enclosing`, entities returned | 6.7 | 0.3 | 0 | 0 | 0.2 | 80 |
| large world, large boxes | `lookup`, entities returned | 0.2 | 0.4 | 0.9 | 0.9 | 0.2 | 0.1 |
| large world, large boxes | occupied prisms | 16,260 | 27,962 | 38,054 | 38,054 | 16,183 | 7,425 |
| large world, large boxes | most prisms one box is in | 4 | 8 | 14 | 14 | 12 | 2 |
| large world, large boxes | boxes in the root prisms | 15 | 0 | 0 | 0 | 0 | 437 |
| small world, small boxes | share the occlusion cull hides, of 9,590 in the frustum | 45.6% | 51.2% | 51.5% | 49.3% | 45.6% | 38.2% |
| small world, small boxes | `bounding`, entities returned | 1.8 | 1.6 | 1.6 | 1.6 | 1.7 | 25 |
| small world, small boxes | `enclosing`, entities returned | 0 | 0 | 0 | 0 | 0 | 4.0 |
| small world, small boxes | `lookup`, entities returned | 0 | 0 | 0 | 0 | 0 | 0 |
| small world, small boxes | occupied prisms | 24,867 | 40,603 | 56,566 | 56,566 | 26,664 | 13,646 |
| small world, small boxes | most prisms one box is in | 4 | 8 | 14 | 14 | 12 | 2 |
| small world, small boxes | boxes in the root prisms | 0 | 0 | 0 | 0 | 0 | 16 |
| small world, large boxes | share the occlusion cull hides, of 9,672 in the frustum | 42.5% | 48.1% | 48.3% | 46.4% | 42.5% | 35.5% |
| small world, large boxes | `bounding`, entities returned | 43 | 10 | 5.3 | 6.4 | 17 | 547 |
| small world, large boxes | `enclosing`, entities returned | 3.9 | 0.2 | 0 | 0 | 0.06 | 68 |
| small world, large boxes | `lookup`, entities returned | 0.03 | 0.03 | 0.03 | 0.03 | 0.03 | 0.03 |
| small world, large boxes | occupied prisms | 21,729 | 43,163 | 111,520 | 80,370 | 23,215 | 8,339 |
| small world, large boxes | most prisms one box is in | 4 | 8 | 16 | 14 | 12 | 2 |
| small world, large boxes | boxes in the root prisms | 9 | 0 | 0 | 0 | 0 | 380 |
| flat boxes | share the occlusion cull hides, of 9,673 in the frustum | 42.3% | 48.0% | 48.3% | 46.3% | 42.4% | 35.2% |
| flat boxes | `bounding`, entities returned | 32 | 8.5 | 8.5 | 8.5 | 19 | 479 |
| flat boxes | `enclosing`, entities returned | 3.2 | 0 | 0 | 0 | 0.1 | 61 |
| flat boxes | `lookup`, entities returned | 0.2 | 0.6 | 0.6 | 0.6 | 0.2 | 0.03 |
| flat boxes | occupied prisms | 18,958 | 28,745 | 28,835 | 28,835 | 18,978 | 9,022 |
| flat boxes | most prisms one box is in | 4 | 8 | 14 | 14 | 6 | 2 |
| flat boxes | boxes in the root prisms | 3 | 0 | 0 | 0 | 0 | 326 |
| long boxes | share the occlusion cull hides, of 9,616 in the frustum | 44.9% | 50.4% | 50.7% | 48.6% | 44.9% | 37.8% |
| long boxes | `bounding`, entities returned | 6.9 | 6.5 | 6.5 | 6.5 | 6.7 | 251 |
| long boxes | `enclosing`, entities returned | 0.04 | 0 | 0 | 0 | 0 | 29 |
| long boxes | `lookup`, entities returned | 0.2 | 0.2 | 0.2 | 0.2 | 0.2 | 0.07 |
| long boxes | occupied prisms | 13,768 | 13,869 | 13,869 | 13,869 | 13,773 | 7,713 |
| long boxes | most prisms one box is in | 4 | 4 | 4 | 4 | 4 | 2 |
| long boxes | boxes in the root prisms | 0 | 0 | 0 | 0 | 0 | 168 |
| boxes on the central axis | share the occlusion cull hides, of 10,000 in the frustum | 0.0% | 83.9% | 83.9% | 72.5% | 49.5% | 0.0% |
| boxes on the central axis | `bounding`, entities returned | 10,000 | 419 | 15 | 15 | 182 | 10,000 |
| boxes on the central axis | `enclosing`, entities returned | 8,700 | 136 | 0 | 0 | 0 | 8,700 |
| boxes on the central axis | `lookup`, entities returned | 0.4 | 1.9 | 4.5 | 4.5 | 0.4 | 0.4 |
| boxes on the central axis | occupied prisms | 2 | 435 | 256 | 256 | 48 | 2 |
| boxes on the central axis | most prisms one box is in | 2 | 7 | 14 | 14 | 12 | 2 |
| boxes on the central axis | boxes in the root prisms | 10,000 | 165 | 0 | 0 | 0 | 10,000 |
| boxes on the mid-planes | share the occlusion cull hides, of 9,895 in the frustum | 50.5% | 67.4% | 67.3% | 63.0% | 51.5% | 31.8% |
| boxes on the mid-planes | `bounding`, entities returned | 560 | 57 | 17 | 17 | 77 | 10,000 |
| boxes on the mid-planes | `enclosing`, entities returned | 86 | 6.0 | 0 | 0 | 0 | 4,475 |
| boxes on the mid-planes | `lookup`, entities returned | 0.3 | 0.6 | 1.2 | 1.2 | 0.3 | 0.08 |
| boxes on the mid-planes | occupied prisms | 8,412 | 13,022 | 11,268 | 11,268 | 8,376 | 2 |
| boxes on the mid-planes | most prisms one box is in | 4 | 8 | 14 | 14 | 12 | 2 |
| boxes on the mid-planes | boxes in the root prisms | 296 | 6 | 0 | 0 | 0 | 10,000 |

Over 100 queries of each kind in each scene, the region, frustum, ray, k-nearest and entity collision queries reported
the same entities under every rule, and so did the collisions of 10 regions. The region (`entitiesInRegion`, `bounding`,
`boundedBy`), ray, plane, frustum, occlusion and k-nearest queries of a `Prism`, and its collision queries of one
entity or of a region, walk every occupied prism, which is what the filing changes the cost of. `lookup` and `enclosing`
read the cells around a position, and `findAllCollisions`, like the `findIn` queries, goes over every entity. The reads
by prism answer differently: `lookup`, `enclosing`, `bounding` and `boundedBy` report what is filed in a prism, and a
coarser prism holds more.

On the evenly spread, flat and long scenes the shipped rule takes 0.85 to 1.16 times what 4 with no floor takes, and a
second run of the test gave 0.87 to 1.23. The occlusion cull hides the same, `lookup` returns the same and `bounding` and
`enclosing` no more, `bounding` under half as much where large boxes are spread evenly. Part of that range is a real
cost. In the small world the shipped rule occupies 7% more prisms than 4 with no floor (26,664 against 24,867 with small
boxes, 23,215 against 21,729 with large ones), and in both runs inserts cost 6% to 9% more and region, ray and k-nearest
queries mostly 5% to 17% more. The long boxes' collisions in a region (0.97, then 1.18) are spread. The region queries of
small boxes in the large world cost 15% and then 11% more although the two filings differ by 13 prisms in 11,186; why is
not known. With the floor at the size level these scenes cost up to 3.5 times as much, because the floor then stops most
boxes that straddle a face, not only the ones about a face of every level.

The central axis is only partly mended. With every box about it, the shipped rule files the boxes in 48 prisms, not 2:
a region query takes 16 µs (219 with no floor, 3.4 at 16), a frustum cull 103 (440, 69), an insert 9.0 (33, 4.6) and the
occlusion cull hides 49.5% (nothing, 83.9% at 16). A ray query takes 65 µs against 20 at 16, `bounding` returns 182
entities against 15, and k-nearest queries are no faster than with no floor. A limit of 8 with no floor does better than
the shipped rule here on inserts (2.2 µs), rays (51), k-nearest queries (147 against 200) and the occlusion cull (83.9%),
and worse on region queries (24) and `bounding` (419 entities).

A box far taller than it is wide is not helped at all. The size level is set by the widest axis, z included, and a prism
key has one level for its triangle and its line, so a box cannot be made coarser on one of the two and not on the other.
A ninth scene of the harness, not in the tables, has 10,000 boxes 2 wide in x and y and 256 tall in z about the central
axis of a world 1,024 wide, at level 5: their size level is 2, so the floor is the root, and all of them go to the two
root prisms, as they do at 4 or 2 with no floor. At commit `77955417e` on 2026-12-26 (same laptop, one-minute load
falling from 20 to 7) the shipped rule, 8 with no floor and 16 with no floor took 35, 11 and 46 µs to insert, 221, 175
and 77 on a region query, 345, 295 and 215 on a frustum cull, 199, 223 and 186 on a ray and 173, 252 and 454 on a
k-nearest query. `bounding` returned 10,000, 5,567 and 1,392 entities, and the occlusion cull hid nothing, 71.8% and
63.4%.

What the occlusion cull hides goes with the filing because it tests an entity when its walk reaches the first prism that
lists it, against what has been drawn so far, and walks the prisms by the distance of their centres
([DSOC status](DSOC_CURRENT_STATUS.md#node-order)).

A limit of 2 is cheaper than the shipped rule on inserts and most queries of the evenly spread scenes, by about half at
most. The developer's reasoning for not taking it: there `bounding` returns ten times as much or more at 2 as under the
shipped rule, the occlusion cull hides about 7 points less (on six of the eight scenes; 49.5 points less on the central
axis and 19.7 on the mid-planes), and boxes about the central axis go to the root prisms as they do at 4 with no floor.

The cost of filing a box in every prism it reaches was first measured with a limit of 16 and no floor, on the lab host
hellmini (`lab-mac-m`) on 2026-12-23: `main` at `14acc1b8`, which filed a box in one prism and so lost it to queries of
the other prisms, and the tree that made that change, which filed a box in at most 16, run in turn three times in one
job. Each figure is the median of the three passes, and a pass is the median of 9 timed rounds after 3 warm-up rounds,
with Java assertions off.

| Microseconds per insert, box half-widths 1 to 1001, world 65,536, level 5 | one prism | at most 16 |
|----------------------------------------------------------------------------|-------:|----:|
| 10,000 entities, every one boxed | 0.74 | 2.36 |
| 100,000 entities, every one boxed | 0.63 | 2.23 |
| 10,000 entities, one in ten boxed | 0.44 | 0.66 |
| 100,000 entities, one in ten boxed | 0.51 | 0.68 |

A query's cost goes with the number of occupied prisms, so boxes much wider than the cells asked for cost the most. With
400 boxed entities in a world of 1, inserted at level 10 with half-widths 0.003 to 0.01 (a level 10 cell is about 0.001
wide, so each box is filed at a coarser level, in up to 16 prisms at the limit of that day), one `frustumCullVisible` of all of them took 0.07 ms
in one prism each and 0.59 ms in at most 16, and one `entitiesInRegion` that finds 26 of them 0.024 ms and 0.43 ms.
Region and cull times at world 65,536, also at 16, are in
[Ray intersection](RAY_INTERSECTION_API.md#region-and-cull-queries).

`enclosing(Spatial)` returns the smallest occupied prism that holds the whole of the volume's bounding box, or `null`. A
box across the diagonal of the world cube is in neither root prism, so none holds it.

## Prism-specific queries

These three methods take a `Triangle` for the xy region, given in normalized coordinates, and world-coordinate z bounds.

```java
Set<ID> findInTriangularRegion(Triangle searchTriangle, float minZ, float maxZ)
Set<ID> findInVerticalLayer(float minZ, float maxZ)
Set<ID> findInTriangularPrism(Triangle searchTriangle, float minZ, float maxZ)
```

`findInVerticalLayer` returns the entities that meet the layer between `minZ` and `maxZ`, whatever their x and y.
`findInTriangularRegion` returns those that also meet the triangle, and `findInTriangularPrism` is the same query. An
entity with bounds is tested by its box and one without by its position. The region is closed, as in `entitiesInRegion`:
what only touches a face of it is in it. A range with `minZ` above `maxZ` holds nothing. The three test every entity, so
their cost goes with the number of entities and their answers do not depend on the prisms a box is filed in.

## Neighbor finding

`PrismNeighborFinder` provides the following static methods. There are no edge or vertex neighbor methods.

```java
PrismKey findFaceNeighbor(PrismKey prism, int face)      // null at the outer boundary
List<PrismKey> findAllFaceNeighbors(PrismKey prism)      // boundary neighbors are excluded
List<PrismKey> findCrossLevelNeighbors(PrismKey prism, int maxLevelDifference)
int getNeighborFace(int face)
int[] getChildrenAtFace(int face)
```

Face indices run from 0 to `NUM_FACES - 1` (4). The constants are `FACE_QUAD_0`, `FACE_QUAD_1` and `FACE_QUAD_2` (0 to 2),
for the three side faces, `FACE_TRIANGLE_BOTTOM` (3) and `FACE_TRIANGLE_TOP` (4).

## Ray intersection

`PrismRayIntersector` tests a `Ray3D` against one `PrismKey`:

```java
public static IntersectionResult intersectRayPrism(Ray3D ray, PrismKey prism)
public static boolean intersectRayAABB(Ray3D ray, PrismKey prism)
public static float[] findEntryExitPoints(Ray3D ray, PrismKey prism)

public static IntersectionResult intersectRayPrism(Ray3D ray, PrismKey prism, float worldSize)
public static boolean intersectRayAABB(Ray3D ray, PrismKey prism, float worldSize)
public static float[] findEntryExitPoints(Ray3D ray, PrismKey prism, float worldSize)
```

A `PrismKey` describes a cell of the unit cube. The methods without a `worldSize` take a ray in unit cube coordinates
and do not apply the ray's maximum distance. The methods with a `worldSize` take a ray in the coordinates of a `Prism`
of that world size, answer distances and points in them, and report no hit for a prism entered beyond the maximum
distance. Both are `float` tests of the prism alone: a ray in the plane of a face may go either way.

`Prism`'s own ray queries do not use this class. They test each cell's box, widened by four ulps of the world size and
by the point radius of 0.1, and in an index that has held a bounded entity the union of the boxes of each cell's
entities; then they test the entities of the cells the ray reaches by either. A test against the triangle would be
tighter than the entity test, which hits a point from 0.1 away, and would drop hits.

`IntersectionResult` has the fields `hit`, `tNear`, `tFar`, `nearPoint`, `farPoint`, `nearFace` and `farFace`.
`intersectRayAABB` is a cheap bounding-box test to run before `intersectRayPrism`.

```java
Ray3D ray = Ray3D.fromPoints(origin, target);
PrismKey prism = PrismKey.fromWorldCoordinates(0.3f, 0.4f, 0.5f, 10);
if (PrismRayIntersector.intersectRayAABB(ray, prism)) {
    var result = PrismRayIntersector.intersectRayPrism(ray, prism);
    if (result.hit) {
        log.debug("entry t={} face={}", result.tNear, result.nearFace);
    }
}
```

To intersect rays with the entities of an index, use the index methods `rayIntersectAll`, `rayIntersectFirst` and
`rayIntersectWithin`. They return `RayIntersection` records and are documented in [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md).

## Collision detection

`PrismCollisionDetector` tests prisms with a separating-axis approach. It adds the prism face normals and the edge cross
products as candidate axes.

```java
public static CollisionResult testPrismPrismCollision(PrismKey prism1, PrismKey prism2)
public static CollisionResult testPrismSphereCollision(PrismKey prism, Point3f sphereCenter, float sphereRadius)
public static Set<PrismKey> findCollidingPrisms(PrismKey prism, Collection<PrismKey> candidatePrisms)
```

`CollisionResult` has the fields `collides`, `penetrationDepth`, `separationAxis` (a `Vector3f`) and `contactPoint`.

## Performance

Benchmark figures are kept in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md) and are not repeated here.
The benchmark that measures Prism against Octree and Tetree is
`lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/OctreeVsTetreeVsPrismBenchmark.java`.

Two properties of the code are relevant to cost. A `PrismKey` carries both a `Triangle` and a `Line`, so it is larger than
a single-axis key. `PrismKey` caches `consecutiveIndex()` in a volatile field, because `compareTo` runs on the
`ConcurrentSkipListMap` hot path.

## Examples

### Creating an index and inserting an entity

```java
var idGen = new SequentialLongIDGenerator();
var prism = new Prism<LongEntityID, GameObject>(idGen, 1000.0f, 16);

var player = new GameObject("Player");
LongEntityID playerId = prism.insert(new Point3f(100, 200, 50), (byte) 10, player);
```

Coordinates must lie in `[0, 1000)` on each axis. The example point is inside that range.

### Batch insertion

```java
List<Point3f> positions = List.of(p1, p2, p3);
List<Building> contents = List.of(b1, b2, b3);
List<LongEntityID> ids = prism.insertBatch(positions, contents, (byte) 12);
```

### Querying a column and a layer

```java
Triangle area = Triangle.fromWorldCoordinate(0.3f, 0.4f, 8);   // normalized xy
Set<LongEntityID> column = prism.findInTriangularPrism(area, 100.0f, 200.0f);

Set<LongEntityID> layer = prism.findInVerticalLayer(0.0f, 10.0f);
```

### Choosing a level

Each level halves the cell size in all three axes. Pick the level for an entity from its size. A large terrain chunk
belongs at a coarse level and a small object at a fine level. `lookup(position, level)` returns the entities in the
cell that contains a point at that level.

## Related documents

- [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md) for ray queries on any index
- [PLANE_INTERSECTION_API.md](PLANE_INTERSECTION_API.md) for plane queries
- [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md) for benchmark figures
