# Plane Intersection API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Overview

Plane queries are available on every spatial index through the public methods of `AbstractSpatialIndex`. They are not
part of the `SpatialIndex` interface, so code that holds a `SpatialIndex` reference cannot call them without a cast.
The query logic is in `Culler`, which the index methods delegate to.

The supporting types are in package `com.hellblazer.luciferase.lucien`:

- `Plane3D`, a record `Plane3D(float a, float b, float c, float d)` for the plane `ax + by + cz + d = 0`
- `PlaneIntersection`, a record that describes one entity's relation to a plane

## Plane3D

Factories:

```java
public static Plane3D fromPointAndNormal(Point3f point, Vector3f normal)
public static Plane3D fromThreePoints(Point3f p1, Point3f p2, Point3f p3)
public static Plane3D parallelToXY(float z)
public static Plane3D parallelToXZ(float y)
public static Plane3D parallelToYZ(float x)
```

Instance methods:

```java
public float distanceToPoint(Point3f point)          // signed; positive on the normal side
public float absoluteDistanceToPoint(Point3f point)
public boolean containsPoint(Point3f point)          // tolerance 1e-6
public boolean containsPoint(Point3f point, float tolerance)
public Vector3f getNormal()
public boolean intersectsAABB(float minX, float minY, float minZ, float maxX, float maxY, float maxZ)
public boolean intersectsCube(Spatial.Cube cube)
```

`Plane3D` is also the plane type of `Frustum3D`, whose fields such as `nearPlane`, `farPlane` and `leftPlane` hold `Plane3D` values.

## PlaneIntersection

```java
public record PlaneIntersection<ID extends EntityID, Content>(
    ID entityId, Content content, float distanceFromPlane,
    Point3f closestPoint, IntersectionType intersectionType, EntityBounds bounds)
implements Comparable<PlaneIntersection<ID, Content>>
```

`IntersectionType` has four values:

- `POSITIVE_SIDE`: the entity lies on the side the normal points to
- `NEGATIVE_SIDE`: the entity lies on the opposite side
- `INTERSECTING`: the entity spans the plane
- `ON_PLANE`: the entity lies on the plane within tolerance

`actuallyIntersects()` returns true for `INTERSECTING` and `ON_PLANE`. `isOnPositiveSide()` and `isOnNegativeSide()`
test the first two values.

## Query methods

Declared on `AbstractSpatialIndex`, each returns `List<PlaneIntersection<ID, Content>>`:

```java
public List<PlaneIntersection<ID, Content>> planeIntersectAll(Plane3D plane)
public List<PlaneIntersection<ID, Content>> planeIntersectAll(Plane3D plane, float tolerance)
public List<PlaneIntersection<ID, Content>> planeIntersectPositiveSide(Plane3D plane)
public List<PlaneIntersection<ID, Content>> planeIntersectNegativeSide(Plane3D plane)
public List<PlaneIntersection<ID, Content>> planeIntersectWithinDistance(Plane3D plane, float maxDistance)
```

Which entities are reported, each once:

- A point is reported when it is within the tolerance of the plane, and always when it is within 1e-6 of it
  (`ON_PLANE`).
- An entity with bounds is reported when the plane crosses or touches its box, or when the whole box is within the
  tolerance. A box the plane crosses is within any tolerance.
- At tolerance 0 (`planeIntersectAll(plane)`) that leaves the points on the plane and the boxes it meets. Nothing off the
  plane is reported.
- The side queries report every entity of their side.

`distanceFromPlane` of an entity whose box crosses the plane is not 0, and not the distance of the box's nearest corner:
it is the signed distance of whichever of its two extreme corners, the farthest behind the plane and the farthest in
front, is nearer to it.

`planeIntersectWithinDistance` with a negative `maxDistance` returns nothing, a box the plane crosses included, as
`rayIntersectWithin` and `frustumCullWithinDistance` do.

Example:

```java
Plane3D ground = Plane3D.parallelToXY(10.0f);
List<PlaneIntersection<LongEntityID, GameObject>> hits = octree.planeIntersectAll(ground, 0.5f);
for (var hit : hits) {
    if (hit.actuallyIntersects()) {
        log.debug("entity {} crosses the plane at {}", hit.entityId(), hit.closestPoint());
    }
}
```

Here `octree` is an `Octree<LongEntityID, GameObject>`. The same calls work on `Tetree`, `SFCArrayIndex` and `Prism`.

## Alternatives for plane-adjacent queries

The methods above cover entities that touch or lie near a plane. To work with a plane region in other ways:

1. Use `entitiesInRegion(Spatial.Cube)` with a cube that brackets the plane. Only cubes are accepted there.
2. Use `rayIntersectAll` with a ray along the plane normal, which returns the entities that the ray meets.
   See [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md).
3. Read the entities through `getEntityPosition` and test each one with `Plane3D.distanceToPoint`.

## Related source

- `lucien/src/main/java/com/hellblazer/luciferase/lucien/Plane3D.java`
- `lucien/src/main/java/com/hellblazer/luciferase/lucien/PlaneIntersection.java`
- `lucien/src/main/java/com/hellblazer/luciferase/lucien/AbstractSpatialIndex.java` (the public plane methods)
- `lucien/src/main/java/com/hellblazer/luciferase/lucien/cull/Culler.java` (the query logic)
- `lucien/src/test/java/com/hellblazer/luciferase/lucien/Plane3DTest.java`
