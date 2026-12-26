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

The limit was measured on an Apple M4 Max laptop (16 cores, Java 25, assertions off) on 2026-12-25, with a load average
from other work between 5 and 23. Each index held 10,000 boxed entities. A large world is 65,536 wide with entities
inserted at level 5 (a cell 2,048 wide), with box half-widths 1 to 100 or 1 to 1,000. A small world is 1 wide with level
10 (a cell about 0.001 wide), with half-widths 0.0001 to 0.0004 or 0.003 to 0.01. A region is a cube a twentieth of the
world wide, a frustum 12 degrees wide, k is 10, and the occlusion cull sees the whole world from outside it. Every
limit ran in every round, in rotating order; each figure is the median of three passes, and a pass is the median of 15
rounds after 3 warm-up rounds. Times are microseconds per operation.

| Boxes | Operation | 2 | 4 | 8 | 16 |
|-------|-----------|--:|--:|--:|---:|
| large world, small | insert | 0.88 | 0.88 | 0.90 | 0.88 |
| large world, small | region | 1,010 | 1,130 | 1,100 | 1,190 |
| large world, small | frustum cull | 337 | 362 | 363 | 365 |
| large world, small | ray | 156 | 167 | 163 | 157 |
| large world, small | k-nearest | 195 | 211 | 207 | 202 |
| large world, small | occlusion cull | 4,870 | 5,260 | 5,290 | 5,270 |
| large world, large | insert | 1.12 | 1.45 | 2.01 | 2.72 |
| large world, large | region | 746 | 1,670 | 3,010 | 4,240 |
| large world, large | frustum cull | 374 | 627 | 970 | 1,200 |
| large world, large | ray | 192 | 268 | 431 | 570 |
| large world, large | k-nearest | 182 | 326 | 525 | 672 |
| large world, large | occlusion cull | 7,560 | 11,800 | 16,400 | 20,800 |
| small world, small | insert | 1.14 | 1.67 | 2.38 | 3.17 |
| small world, small | region | 1,400 | 2,740 | 4,570 | 6,550 |
| small world, small | frustum cull | 438 | 742 | 1,080 | 1,310 |
| small world, small | ray | 470 | 788 | 1,230 | 1,530 |
| small world, small | k-nearest | 257 | 465 | 754 | 922 |
| small world, small | occlusion cull | 6,240 | 9,500 | 13,700 | 18,400 |
| small world, large | insert | 1.12 | 1.74 | 2.81 | 6.36 |
| small world, large | region | 835 | 2,260 | 4,810 | 13,100 |
| small world, large | frustum cull | 369 | 681 | 1,190 | 2,410 |
| small world, large | ray | 401 | 801 | 1,460 | 3,410 |
| small world, large | k-nearest | 187 | 422 | 811 | 1,950 |
| small world, large | occlusion cull | 6,780 | 11,800 | 19,500 | 49,900 |

A query of a `Prism` walks every occupied prism, and a lower limit leaves fewer: in the small world with large boxes,
21,729 at 4, 43,163 at 8 and 111,520 at 16. Where boxes are far smaller than a cell the limit makes no difference. Over
200 queries of each kind in each of the four cases, the region, frustum, ray and k-nearest queries reported the same
entities at 2, 4, 8 and 16.

The reads by prism do not: `lookup`, `enclosing` and `bounding` report what is filed in a prism, and a coarser prism
holds more. With large boxes in the large world, `bounding` of a region cube returned 615, 62, 16 and 11 entities on
average at 2, 4, 8 and 16, and `enclosing` of it 69, 5.7, 0.2 and 0. That is why 2 is not offered, though its entity
queries were the cheapest: it filed 437 of those 10,000 boxes in the root prisms, where 4 filed 15.

The cost of filing a box in every prism it reaches was measured before the limit was lowered from 16, on the lab host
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
wide, so each box is filed at a coarser level, in up to 16 prisms), one `frustumCullVisible` of all of them took 0.07 ms
in one prism each and 0.59 ms in at most 16, and one `entitiesInRegion` that finds 26 of them 0.024 ms and 0.43 ms. Region and cull times
at world 65,536 are in [Ray intersection](RAY_INTERSECTION_API.md#region-and-cull-queries).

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
