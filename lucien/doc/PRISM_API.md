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

An entity with bounds is filed in every prism its box reaches (spanning is on), at the level asked for. One entity takes
at most 4 prisms (`Prism.MOST_PRISMS_PER_BOX`), fewer if the policy's `getMaxSpanNodes()` is lower: a box reaching more
is filed at the finest coarser level at which it does not. Four prisms are two squares of the grid, so a box that crosses
cell faces on two axes is filed coarser, and one that crosses, on two axes, a face that every level has, such as the
middle of the world, is filed in the root prisms. `lookup` at a point inside the box reports it from the prisms it is
filed in and, for a box filed coarser, at the level asked for. The other indices, with spanning on, take up to
`getMaxSpanNodes()` cells, 1000 by default.

### The limit on prisms per box

The limit is measured by `PrismBoxLimitTimingTest` (`lucien/src/test/.../occlusion/`), a test tagged `performance`
that files the same boxes at limits of 2, 4, 8 and 16:

```bash
./mvnw test -pl lucien -Dtest=PrismBoxLimitTimingTest -DenableAssertions=false
```

The figures below are of commit `c5e9e988a` on 2026-12-25, on an Apple M4 Max laptop (16 cores, Java 25, assertions
off) with other work on it: the one-minute load average was 30 when the run started and 8 when it ended. Each index held
10,000 boxed entities at random points. A large world is 65,536 wide with entities inserted at level 5 (a cell 2,048
wide), with box half-widths 1 to 100 or 1 to 1,000. A small world is 1 wide with level 10 (a cell about 0.001 wide),
with half-widths 0.0001 to 0.0004 or 0.003 to 0.01. The other four scenes are in the large world with half-widths up to
1,000: flat boxes (a hundredth of the width in z, from 100 up), long boxes (a hundredth in x and y), boxes whose x and y
are within a half-width of the middle of the world (the central axis), and boxes with one coordinate within a half-width
of the middle (the mid-planes). A region is a cube a twentieth of the world wide, a frustum 12 degrees
wide, k is 10, and the collision queries are those of one entity and of a region. The occlusion cull's camera is 30
degrees wide and stands one and a half world widths in front of the world, with 12 thin slabs between it and the
entities, so that there is something to hide. Every limit ran in every round, in rotating
order; each figure is the median of three passes, each with queries of its own, and a pass is the median of 9 rounds
after 2 warm-up rounds. Times are microseconds per operation.

| Boxes | Operation | 2 | 4 | 8 | 16 |
|-------|-----------|--:|--:|--:|---:|
| large world, small boxes | insert | 0.84 | 0.85 | 0.84 | 0.85 |
| large world, small boxes | region | 144 | 164 | 156 | 153 |
| large world, small boxes | frustum cull | 220 | 236 | 227 | 226 |
| large world, small boxes | ray | 149 | 163 | 164 | 160 |
| large world, small boxes | k-nearest | 166 | 186 | 185 | 180 |
| large world, small boxes | collisions of one entity | 410 | 423 | 405 | 419 |
| large world, small boxes | collisions in a region | 593 | 565 | 503 | 533 |
| large world, small boxes | occlusion cull | 3,679 | 3,743 | 3,731 | 3,790 |
| large world, large boxes | insert | 1.08 | 1.41 | 1.97 | 2.67 |
| large world, large boxes | region | 147 | 247 | 409 | 544 |
| large world, large boxes | frustum cull | 231 | 371 | 579 | 607 |
| large world, large boxes | ray | 172 | 284 | 455 | 544 |
| large world, large boxes | k-nearest | 161 | 323 | 528 | 639 |
| large world, large boxes | collisions of one entity | 406 | 483 | 623 | 709 |
| large world, large boxes | collisions in a region | 503 | 639 | 739 | 783 |
| large world, large boxes | occlusion cull | 3,626 | 5,302 | 7,617 | 9,898 |
| small world, small boxes | insert | 1.09 | 1.56 | 2.24 | 2.96 |
| small world, small boxes | region | 196 | 342 | 557 | 732 |
| small world, small boxes | frustum cull | 260 | 414 | 609 | 720 |
| small world, small boxes | ray | 436 | 721 | 1,130 | 1,438 |
| small world, small boxes | k-nearest | 260 | 457 | 708 | 925 |
| small world, small boxes | collisions of one entity | 505 | 628 | 820 | 961 |
| small world, small boxes | collisions in a region | 520 | 675 | 911 | 1,003 |
| small world, small boxes | occlusion cull | 4,384 | 6,129 | 8,684 | 11,314 |
| small world, large boxes | insert | 1.09 | 1.76 | 2.75 | 6.23 |
| small world, large boxes | region | 169 | 330 | 702 | 2,051 |
| small world, large boxes | frustum cull | 260 | 460 | 822 | 2,200 |
| small world, large boxes | ray | 421 | 859 | 1,596 | 4,039 |
| small world, large boxes | k-nearest | 187 | 423 | 834 | 2,282 |
| small world, large boxes | collisions of one entity | 490 | 681 | 1,042 | 2,095 |
| small world, large boxes | collisions in a region | 532 | 733 | 1,062 | 2,268 |
| small world, large boxes | occlusion cull | 3,950 | 6,623 | 10,870 | 26,180 |
| flat boxes | insert | 1.08 | 1.48 | 1.94 | 1.96 |
| flat boxes | region | 167 | 291 | 398 | 417 |
| flat boxes | frustum cull | 254 | 411 | 452 | 473 |
| flat boxes | ray | 189 | 324 | 403 | 413 |
| flat boxes | k-nearest | 195 | 383 | 493 | 519 |
| flat boxes | collisions of one entity | 418 | 511 | 626 | 619 |
| flat boxes | collisions in a region | 485 | 627 | 712 | 720 |
| flat boxes | occlusion cull | 3,980 | 5,761 | 7,748 | 7,668 |
| long boxes | insert | 0.84 | 0.99 | 0.98 | 0.97 |
| long boxes | region | 137 | 209 | 208 | 212 |
| long boxes | frustum cull | 195 | 256 | 254 | 257 |
| long boxes | ray | 133 | 204 | 201 | 203 |
| long boxes | k-nearest | 156 | 256 | 249 | 251 |
| long boxes | collisions of one entity | 386 | 437 | 444 | 438 |
| long boxes | collisions in a region | 423 | 463 | 495 | 469 |
| long boxes | occlusion cull | 3,353 | 4,315 | 4,262 | 4,287 |
| boxes on the central axis | insert | 31.4 | 34.2 | 2.44 | 4.97 |
| boxes on the central axis | region | 214 | 238 | 28.9 | 4.95 |
| boxes on the central axis | frustum cull | 448 | 452 | 110 | 74.2 |
| boxes on the central axis | ray | 202 | 223 | 50.5 | 19.1 |
| boxes on the central axis | k-nearest | 177 | 197 | 163 | 158 |
| boxes on the central axis | collisions of one entity | 452 | 512 | 436 | 429 |
| boxes on the central axis | collisions in a region | 573 | 669 | 408 | 428 |
| boxes on the central axis | occlusion cull | 3,374 | 3,461 | 3,742 | 5,148 |
| boxes on the mid-planes | insert | 7.55 | 1.60 | 2.25 | 2.84 |
| boxes on the mid-planes | region | 318 | 171 | 224 | 182 |
| boxes on the mid-planes | frustum cull | 494 | 250 | 331 | 267 |
| boxes on the mid-planes | ray | 262 | 195 | 245 | 203 |
| boxes on the mid-planes | k-nearest | 99.3 | 198 | 288 | 235 |
| boxes on the mid-planes | collisions of one entity | 370 | 470 | 530 | 521 |
| boxes on the mid-planes | collisions in a region | 552 | 436 | 526 | 490 |
| boxes on the mid-planes | occlusion cull | 3,087 | 4,632 | 6,051 | 6,425 |

| Boxes | What | 2 | 4 | 8 | 16 |
|-------|------|--:|--:|--:|---:|
| large world, small boxes | share the occlusion cull hides, of 9,601 in the frustum | 38.1% | 45.3% | 50.9% | 51.2% |
| large world, small boxes | `bounding`, entities returned | 73 | 6.2 | 5.6 | 5.6 |
| large world, small boxes | `enclosing`, entities returned | 8.7 | 0.1 | 0 | 0 |
| large world, small boxes | `lookup`, entities returned | 0.1 | 0.1 | 0.2 | 0.2 |
| large world, small boxes | occupied prisms | 9,845 | 11,186 | 11,390 | 11,401 |
| large world, small boxes | boxes in the root prisms | 47 | 0 | 0 | 0 |
| large world, large boxes | share the occlusion cull hides, of 9,684 in the frustum | 35.2% | 42.2% | 47.8% | 48.1% |
| large world, large boxes | `bounding`, entities returned | 627 | 66 | 17 | 12 |
| large world, large boxes | `enclosing`, entities returned | 80 | 6.7 | 0.3 | 0 |
| large world, large boxes | `lookup`, entities returned | 0.1 | 0.2 | 0.4 | 0.9 |
| large world, large boxes | occupied prisms | 7,425 | 16,260 | 27,962 | 38,054 |
| large world, large boxes | boxes in the root prisms | 437 | 15 | 0 | 0 |
| small world, small boxes | share the occlusion cull hides, of 9,590 in the frustum | 38.2% | 45.6% | 51.2% | 51.5% |
| small world, small boxes | `bounding`, entities returned | 25 | 1.8 | 1.6 | 1.6 |
| small world, small boxes | `enclosing`, entities returned | 4.0 | 0 | 0 | 0 |
| small world, small boxes | `lookup`, entities returned | 0 | 0 | 0 | 0 |
| small world, small boxes | occupied prisms | 13,646 | 24,867 | 40,603 | 56,566 |
| small world, small boxes | boxes in the root prisms | 16 | 0 | 0 | 0 |
| small world, large boxes | share the occlusion cull hides, of 9,672 in the frustum | 35.5% | 42.5% | 48.1% | 48.3% |
| small world, large boxes | `bounding`, entities returned | 547 | 43 | 10 | 5.3 |
| small world, large boxes | `enclosing`, entities returned | 68 | 3.9 | 0.2 | 0 |
| small world, large boxes | `lookup`, entities returned | 0.03 | 0.03 | 0.03 | 0.03 |
| small world, large boxes | occupied prisms | 8,339 | 21,729 | 43,163 | 111,520 |
| small world, large boxes | boxes in the root prisms | 380 | 9 | 0 | 0 |
| flat boxes | share the occlusion cull hides, of 9,673 in the frustum | 35.2% | 42.3% | 48.0% | 48.3% |
| flat boxes | `bounding`, entities returned | 479 | 32 | 8.5 | 8.5 |
| flat boxes | `enclosing`, entities returned | 61 | 3.2 | 0 | 0 |
| flat boxes | `lookup`, entities returned | 0.03 | 0.2 | 0.6 | 0.6 |
| flat boxes | occupied prisms | 9,022 | 18,958 | 28,745 | 28,835 |
| flat boxes | boxes in the root prisms | 326 | 3 | 0 | 0 |
| long boxes | share the occlusion cull hides, of 9,616 in the frustum | 37.8% | 44.9% | 50.4% | 50.7% |
| long boxes | `bounding`, entities returned | 251 | 6.9 | 6.5 | 6.5 |
| long boxes | `enclosing`, entities returned | 29 | 0.04 | 0 | 0 |
| long boxes | `lookup`, entities returned | 0.07 | 0.2 | 0.2 | 0.2 |
| long boxes | occupied prisms | 7,713 | 13,768 | 13,869 | 13,869 |
| long boxes | boxes in the root prisms | 168 | 0 | 0 | 0 |
| boxes on the central axis | share the occlusion cull hides, of 10,000 in the frustum | 0.0% | 0.0% | 83.9% | 83.9% |
| boxes on the central axis | `bounding`, entities returned | 10,000 | 10,000 | 419 | 15 |
| boxes on the central axis | `enclosing`, entities returned | 8,700 | 8,700 | 136 | 0 |
| boxes on the central axis | `lookup`, entities returned | 0.4 | 0.4 | 1.9 | 4.5 |
| boxes on the central axis | occupied prisms | 2 | 2 | 435 | 256 |
| boxes on the central axis | boxes in the root prisms | 10,000 | 10,000 | 165 | 0 |
| boxes on the mid-planes | share the occlusion cull hides, of 9,895 in the frustum | 31.8% | 50.5% | 67.4% | 67.3% |
| boxes on the mid-planes | `bounding`, entities returned | 10,000 | 560 | 57 | 17 |
| boxes on the mid-planes | `enclosing`, entities returned | 4,475 | 86 | 6.0 | 0 |
| boxes on the mid-planes | `lookup`, entities returned | 0.08 | 0.3 | 0.6 | 1.2 |
| boxes on the mid-planes | occupied prisms | 2 | 8,412 | 13,022 | 11,268 |
| boxes on the mid-planes | boxes in the root prisms | 10,000 | 296 | 6 | 0 |

A query of a `Prism` walks every occupied prism, and a lower limit leaves fewer. Where boxes are far smaller than a
cell the limit makes little difference. Over 100 queries of each kind in each scene, the region, frustum, ray,
k-nearest and entity collision queries reported the same entities at every limit, and so did the collisions of 10
regions.

The reads by prism do not: `lookup`, `enclosing`, `bounding` and `boundedBy` report what is filed in a prism, and a
coarser prism holds more.

2 against 4, as measured: on the uniform, flat and long scenes 2 is the cheaper on inserts and on most queries, by up
to half where the boxes are large. There `bounding` returns 10 to 15 times as much at 2 (36 times on long boxes),
`enclosing` more than 10 times as much, and the occlusion cull hides about 7 points less. On the mid-planes 4 takes half
to three quarters of the time of 2 on region, frustum and ray queries and hides 19 points more. The code takes 4.

A limit of 4 has one bad case. A box that crosses the middle of the world in x and in y crosses a cell face at every
level, so it is made coarser until it is filed in the two root prisms, however small it is. With all 10,000 boxes about
the central axis, every one of them is in those two prisms at 2 and at 4: an insert takes 13 to 14 times what it takes
at 8, a region query about 8 times, a frustum cull 4 times, `bounding` returns everything, and the occlusion cull hides
nothing, where at 8 it hides 84%. With boxes on the mid-planes, 4 is the cheaper of 4 and 8 on every query, and the
occlusion cull hides 50% against 67%.

What the occlusion cull hides goes with the filing because it tests an entity when its walk reaches the first prism that
lists it, against what has been drawn so far, and walks the prisms by the distance of their centres
([DSOC status](DSOC_CURRENT_STATUS.md#node-order)).

The cost of filing a box in every prism it reaches was first measured with the limit at 16, on the lab host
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
