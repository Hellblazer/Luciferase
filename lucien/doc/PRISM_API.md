# Prism Spatial Index API Documentation

**Last Updated**: 2026-12-23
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

An entity with bounds is filed in every prism its box reaches (spanning is on). One entity spans at most the policy's
`getMaxSpanNodes()` prisms, 1000 by default: a box reaching more is filed in the prisms of a coarser level. The same
limit holds on the other indices when spanning is on. `lookup` at a point inside the box reports it at any level.

Filing a box in every prism it reaches makes a bounded insert 3.5 to 4.8 times as slow as filing it in one prism, which
is what the index did before and which lost the box to queries of the other prisms. Measured on the lab host hellmini
(`lab-mac-m`) on 2026-12-23, each figure the median of 9 timed rounds after 3 warm-up rounds, with box half-widths of 1
to 1001 in a world of 65,536 at level 5, about 5.8 prisms per box: with every entity boxed, 0.5 to 2.4 µs per insert at
10,000 entities and 0.6 to 2.1 µs at 100,000; with one entity in ten boxed, 0.4 to 0.6 µs and 0.5 to 0.7 µs.

`enclosing(Spatial)` returns the smallest occupied prism that holds the whole of the volume's bounding box, or `null`. A
box across the diagonal of the world cube is in neither root prism, so none holds it.

## Prism-specific queries

These three methods take a `Triangle` for the xy region, given in normalized coordinates, and world-coordinate z bounds.

```java
Set<ID> findInTriangularRegion(Triangle searchTriangle, float minZ, float maxZ)
Set<ID> findInVerticalLayer(float minZ, float maxZ)
Set<ID> findInTriangularPrism(Triangle searchTriangle, float minZ, float maxZ)
```

`findInVerticalLayer` ignores the xy position and returns entities whose z falls in the range.
`findInTriangularPrism` is the intersection of the two.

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
