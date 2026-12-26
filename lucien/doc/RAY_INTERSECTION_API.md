# Ray Intersection API Documentation

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Project Maintainers

## Overview

Ray queries are available on every spatial index that extends `AbstractSpatialIndex`: `Octree`, `Tetree`,
`SFCArrayIndex` and `Prism`. The query methods are public on `AbstractSpatialIndex` and delegate to `Culler`
(`lucien/src/main/java/com/hellblazer/luciferase/lucien/cull/Culler.java`). They are also declared on the `SpatialIndex`
interface.

Use these queries for line-of-sight checks, visibility tests, and projectile impacts.

## Core concepts

### Ray3D

`Ray3D` is a record `Ray3D(Point3f origin, Vector3f direction, float maxDistance)` in package
`com.hellblazer.luciferase.lucien`.

- Origin: any point in 3D space. Negative coordinates are allowed for the ray. Only entities stored in an index
  must have non-negative coordinates.
- Direction: normalized by the constructor. A zero vector throws `IllegalArgumentException`.
- Max distance: a positive value or `Ray3D.UNBOUNDED`. Zero or a negative value throws `IllegalArgumentException`.

```java
// Bounded ray with a maximum distance
Ray3D ray = new Ray3D(origin, direction, maxDistance);

// Unbounded ray (maxDistance is Ray3D.UNBOUNDED)
Ray3D unboundedRay = new Ray3D(origin, direction);

// Ray from origin toward target, bounded at the distance to target
Ray3D segment = Ray3D.fromPoints(origin, target);

// Ray from origin through target, not bounded
Ray3D line = Ray3D.fromPointsUnbounded(origin, target);
```

Other methods: `getPointAt(float t)` (also `pointAt`), `isUnbounded()`, `isWithinDistance(float)`, `unbounded()` and
`withMaxDistance(float)`.

### RayIntersection

`RayIntersection<ID extends EntityID, Content>` is a record with these components:

- `entityId()`: the ID of the intersected entity
- `content()`: the entity's content
- `distance()`: distance from the ray origin to the intersection
- `intersectionPoint()`: the 3D point of intersection
- `normal()`: the surface normal at the intersection
- `bounds()`: the entity's `EntityBounds`, when the entity has bounds

It implements `Comparable` by distance.

## API methods

All three methods are on `SpatialIndex` and `AbstractSpatialIndex`.

```java
List<RayIntersection<ID, Content>> rayIntersectAll(Ray3D ray)
Optional<RayIntersection<ID, Content>> rayIntersectFirst(Ray3D ray)
List<RayIntersection<ID, Content>> rayIntersectWithin(Ray3D ray, float maxDistance)
```

- `rayIntersectAll` returns every intersected entity, sorted by distance.
- `rayIntersectFirst` returns the closest intersected entity, or an empty `Optional`.
- `rayIntersectWithin` returns the intersected entities up to `maxDistance`, sorted by distance.

Example:

```java
SpatialIndex<MortonKey, LongEntityID, String> index = ...;
Ray3D ray = Ray3D.fromPointsUnbounded(new Point3f(0, 0, 0), new Point3f(100, 100, 100));

for (var hit : index.rayIntersectAll(ray)) {
    System.out.println("Hit entity " + hit.entityId() + " at distance " + hit.distance());
}

index.rayIntersectFirst(ray).ifPresent(hit ->
    System.out.println("First hit at distance " + hit.distance()));

var nearHits = index.rayIntersectWithin(ray, 100.0f);
```

`Tetree` uses `TetreeKey` and `Prism` uses `PrismKey` in place of `MortonKey`.

## Intersection rules

### Point entities

An entity stored without bounds is tested as a sphere of radius 0.1 around its position (`Culler`, `raySphereIntersection`).

- If the ray origin lies inside the sphere, the distance is 0.
- Otherwise the distance is the distance along the ray to the sphere surface.

### Bounded entities

An entity stored with `EntityBounds` is tested as an axis-aligned box (`SpatialDistanceCalculator.rayIntersectsAABB`).
The distance is to the face where the ray enters the box. The normal of a hit, for a box or a sphere, points from the hit
back to the ray's origin, and against the ray's direction for a hit at the origin itself.

## Behavior

- Results are sorted by distance (`Collections.sort` in `Culler`).
- `rayIntersectFirst` stops the traversal once a closest hit is found.
- A query tests the entities of the nodes of the index's `getRayTraversalOrder`, and the entities a direct write moved.
  One pass over the index picks those nodes: the ray meets the node's cell (`getRayNodeIntersectionDistance`), or the
  union of the bounds of its entities, each grown by the point radius of 0.1. A point is hit from outside its cell, and
  a box is not limited to the cell it is filed in. A Tetree cell is its tetrahedron; a Prism or pyramid cell is the box
  around it.
- A node keeps the union of its entities' bounds until its entities or their bounds change. An index that has never held
  a bounded entity does not compute it.
- An Octree that has never held a bounded entity does not look at every node. It follows the ray down from the root
  cell and leaves out a cell the ray misses together with all the cells in it. A Tetree descends too (below). The other
  indices, and an Octree with a box in it, test every node.
- A Tetree starts at the 48 level 1 cells of its six root trees and follows the eight children of each tetrahedron,
  which lie inside it. It leaves a cell, with everything in it, when the ray does not come near the cell or the index has
  no key below it; on each level the keys below a cell are one range of the key order, so that is one lookup per level
  with a node. The level 0 node is tested on its own. The nodes and their order are those of a test of every node.
  With boxes in the index, the nodes holding one are also tested on the union of their entities' bounds, wherever the
  descent went; finding them costs time linear in the entities with bounds and the cells they are filed in. Once those
  (each counted once for each cell) pass one for every 32 nodes, the query tests every node instead, as before the
  descent. A small tree of deep nodes is the other case where the descent loses: one node at level 21 takes about 208
  cell tests, 6 µs a ray against 0.3 µs for the test of the one node (laptop), and the two break even between 100 and
  1,000 nodes.

Measured on the lab host hellmini (`lab-mac-m`) on 2026-12-23, `main` at `14acc1b8` and the tree that made this change
run in turn three times in one job. Each figure is the median of the three passes, and a pass is the median of 9 timed
rounds of 100 `rayIntersectAll` calls after 3 warm-up rounds, with Java assertions off. Entities are random points in a
cube of side 60,000, filed at level 10 (`Prism` level 5, world size 65,536); the boxed rows give one entity in ten a box
of half-width 1 to 1001. Each ray starts at a random point moved to z = 0 and points at another random point of the cube.

| Microseconds per ray | Octree main | Octree | Tetree main | Tetree | Prism main | Prism |
|----------------------|------------:|-------:|------------:|-------:|-----------:|------:|
| 10,000 points | 99 | 21 | 593 | 240 | 144 | 118 |
| 100,000 points | 241 | 57 | 4582 | 2013 | 1736 | 925 |
| 10,000, one in ten boxed | 115 | 103 | 656 | 265 | 173 | 185 |
| 100,000, one in ten boxed | 342 | 443 | 4607 | 2233 | 2217 | 1336 |

The `Prism` columns of this table and of the next were measured when a `Prism` filed a box in at most 16 prisms (rows
without boxes are not affected by that limit). It files a box by another rule now (a limit of 4 with a floor, see
[PRISM_API.md](PRISM_API.md#the-limit-on-prisms-per-box), which has what the rule changes, measured on 2026-12-25), and
these columns have not been taken again.

The `Tetree` columns were measured before `Tetree` descended, and no ray figure above has been taken again since. On a
laptop on 2026-12-25, with 100,000 points in a cube of side 1000 filed at level 15 (23,704 nodes) and 1000 random rays,
`rayIntersectAll` took 1.28 to 1.54 ms a ray testing every node and 0.17 to 0.19 ms descending (two passes of one run).
A ray that meets nothing costs about 1 µs and 3 KB of allocation at 200,000 nodes, against 16 ms and 45 MB testing
every node.

With boxes, `main` returns fewer of them: 4.36 hits per ray on `Octree` and 2.84 on `Tetree` at 100,000 entities, against
5.67 for all three indices here. The passes of one row differ by up to 2 times. No benchmark of ray queries is in the
tree; figures for the other index operations are in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md).

### Region and cull queries

The same job, host, entities and method, with 20 calls in a round. A region is a cube of side 3000 with its corner at a
random point. A cull is `frustumCullVisible` with a 12 degree perspective frustum looking along z at such a point from
30,000 away. Each cell is `main` then the changed tree.

| Query and index | 10,000 points | 100,000 points | 10,000, one in ten boxed | 100,000, one in ten boxed |
|-----------------|--------------:|---------------:|-------------------------:|--------------------------:|
| `entitiesInRegion`, µs, `Octree` | 216 / 219 | 665 / 947 | 174 / 212 | 678 / 578 |
| `entitiesInRegion`, µs, `Tetree` | 467 / 441 | 1661 / 1694 | 261 / 327 | 1682 / 2127 |
| `entitiesInRegion`, µs, `SFCArrayIndex` | 164 / 162 | 655 / 668 | 152 / 240 | 652 / 710 |
| `entitiesInRegion`, µs, `PyramidIndex` | 345 / 328 | 1500 / 1464 | 238 / 372 | 1456 / 1581 |
| `entitiesInRegion`, µs, `Prism` | 1211 / 1102 | 6637 / 4513 | 1125 / 1385 | 6838 / 5432 |
| `bounding`, µs, `Octree` | 133 / 189 | 189 / 399 | 146 / 191 | 398 / 323 |
| `bounding`, µs, `Tetree` | 214 / 222 | 1653 / 1696 | 197 / 246 | 1691 / 2011 |
| `bounding`, µs, `SFCArrayIndex` | 147 / 140 | 390 / 379 | 133 / 244 | 386 / 445 |
| `bounding`, µs, `PyramidIndex` | 221 / 233 | 1281 / 1259 | 205 / 235 | 1243 / 1327 |
| `bounding`, µs, `Prism` | 853 / 870 | 4622 / 4494 | 870 / 1300 | 4575 / 5433 |
| cull, ms, `Octree` | 2.89 / 2.78 | 11.3 / 10.9 | 3.12 / 3.06 | 14.3 / 14.0 |
| cull, ms, `Tetree` | 8.76 / 8.75 | 85.2 / 86.4 | 9.10 / 9.07 | 95.1 / 95.4 |
| cull, ms, `SFCArrayIndex` | 2.84 / 2.96 | 11.3 / 11.6 | 2.97 / 3.12 | 14.1 / 16.2 |
| cull, ms, `PyramidIndex` | 3.13 / 3.21 | 16.2 / 18.4 | 3.37 / 3.24 | 20.1 / 20.0 |
| cull, ms, `Prism` | 0.28 / 0.26 | 1.06 / 1.01 | 0.44 / 0.35 | 2.52 / 3.83 |

Read the table with these in mind.

- `main` did not find everything. Its `PyramidIndex` culls returned nothing on point entities and 103 of 160 on the
  10,000 boxed population, and with boxes its `entitiesInRegion` returned a little less on `Octree`, `Tetree`,
  `SFCArrayIndex` and `PyramidIndex`. A higher time here is partly the price of the answer.
- With one in ten boxed, `entitiesInRegion` takes 1.2 to 1.6 times `main`'s time at 10,000 entities on all five
  indices. At 100,000 it takes 1.3 times on `Tetree`, 1.1 on `SFCArrayIndex` and `PyramidIndex`, and less than `main`
  on `Octree` and `Prism`. `bounding` takes up to 1.8 times (`SFCArrayIndex` at 10,000; `Prism` 1.5), and a `Prism` cull
  at 100,000 takes 1.5 times, where a box is now filed in several prisms. A `Prism` filed a box in at most 16 when this
  was measured; it takes at most 4, or 12 at its floor, now (see
  [PRISM_API.md](PRISM_API.md#the-limit-on-prisms-per-box)).
- The three passes of a row differ by less than 2 times in most rows and by up to 6 times in a few. `bounding` on
  `Octree` with point entities falls into two groups, near 190 and near 400 µs, on `main` as well as here, so its two
  figures without boxes do not show a difference between the trees.

## Usage patterns

### Line-of-sight check

```java
public boolean hasLineOfSight(Point3f from, Point3f to, ID excludeEntity) {
    Ray3D ray = Ray3D.fromPoints(from, to);
    Optional<RayIntersection<ID, Content>> hit = spatialIndex.rayIntersectFirst(ray);
    return hit.isEmpty() || hit.get().entityId().equals(excludeEntity);
}
```

`fromPoints` bounds the ray at `to`, so a blocker beyond the target is not reported. A call with equal `from` and `to`
throws, because the direction is zero.

### Projectile impact

```java
public void simulateProjectile(Point3f origin, Vector3f velocity, float maxRange) {
    Ray3D trajectory = new Ray3D(origin, velocity, maxRange);
    spatialIndex.rayIntersectFirst(trajectory).ifPresent(impact -> {
        Point3f impactPoint = impact.intersectionPoint();
        Vector3f impactNormal = impact.normal();
        // handle the impact at impactPoint
    });
}
```

### Cone scan

Build several rays from the apex and collect the distinct entities that they meet. `generateConeDirections` is
application code, not part of the library.

```java
public List<ID> scanCone(Point3f apex, Vector3f direction, float angle, float range) {
    List<ID> entitiesInCone = new ArrayList<>();
    for (Vector3f rayDir : generateConeDirections(direction, angle)) {
        Ray3D scanRay = new Ray3D(apex, rayDir, range);
        for (var hit : spatialIndex.rayIntersectAll(scanRay)) {
            entitiesInCone.add(hit.entityId());
        }
    }
    return entitiesInCone.stream().distinct().collect(Collectors.toList());
}
```

## Best practices

1. Bound rays where possible. An unbounded ray visits every node along its length.
2. Store entities with `EntityBounds` when the shape matters. Without bounds, an entity is treated as a point with radius 0.1.
3. Use `rayIntersectFirst` when only the closest hit is needed. It stops early.

## Errors

- `IllegalArgumentException`: a zero direction vector, or a max distance that is zero or negative and not `UNBOUNDED`.
- Empty results: `rayIntersectAll` and `rayIntersectWithin` return an empty list, and `rayIntersectFirst` returns an empty `Optional`.

## Thread safety

`AbstractSpatialIndex` guards its state with a `ReentrantReadWriteLock`, the same lock that its other read paths use.

## Integration example

```java
public class VisibilitySystem {
    private final SpatialIndex<MortonKey, LongEntityID, GameObject> spatialIndex;

    public Set<LongEntityID> getVisibleEntities(Point3f viewerPos, Vector3f viewDir,
                                                float fov, float viewDistance) {
        Set<LongEntityID> visible = new HashSet<>();
        int raysPerDimension = 10;
        for (int i = 0; i < raysPerDimension; i++) {
            for (int j = 0; j < raysPerDimension; j++) {
                Vector3f rayDir = calculateRayDirection(viewDir, fov, i, j, raysPerDimension);
                Ray3D viewRay = new Ray3D(viewerPos, rayDir, viewDistance);
                for (var hit : spatialIndex.rayIntersectAll(viewRay)) {
                    visible.add(hit.entityId());
                }
            }
        }
        return visible;
    }
}
```

`calculateRayDirection` is application code. For frustum-based visibility, use the frustum queries on
`AbstractSpatialIndex` instead of a ray grid.
