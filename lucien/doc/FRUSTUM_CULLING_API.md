# Frustum culling API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

Frustum culling returns the entities that lie inside or intersect a view frustum. The methods are on `SpatialIndex` and
are implemented by `AbstractSpatialIndex`, which delegates to the `cull` package (`Culler`).

## Frustum3D

`com.hellblazer.luciferase.lucien.Frustum3D` is defined by six `Plane3D` planes. A `Plane3D` is a record of four floats,
`(a, b, c, d)`, for the plane `ax + by + cz + d = 0`.

```java
// Six planes in order: near, far, left, right, top, bottom
Frustum3D frustum = new Frustum3D(nearPlane, farPlane, leftPlane, rightPlane, topPlane, bottomPlane);
```

Factories build the frustum from a camera:

- `Frustum3D.createPerspective(Point3f cameraPosition, Point3f lookAt, Vector3f up, float fovy, float aspectRatio,
  float nearDistance, float farDistance)`
- `Frustum3D.createOrthographic(Point3f cameraPosition, Point3f lookAt, Vector3f up, float left, ...)`

`Plane3D` has factories `fromPointAndNormal(Point3f, Vector3f)`, `fromThreePoints(Point3f, Point3f, Point3f)`,
`parallelToXY(float z)`, `parallelToXZ(float y)` and `parallelToYZ(float x)`.

The frustum answers point, AABB and cube tests: `containsPoint`, `containsAABB`, `containsCube`, `intersectsAABB`
and `intersectsCube`.

## Methods

These are on `SpatialIndex`. The return types are as declared there.

| Method | Returns | DSOC routing |
| ------ | ------- | ------------ |
| `frustumCullVisible(Frustum3D)` | `List<ID>` | No. It always runs the standard path (`Culler.frustumCullVisibleIds`). |
| `frustumCullVisible(Frustum3D, Point3f cameraPosition)` | `List<FrustumIntersection<ID, Content>>` | Yes, when DSOC is enabled. |
| `frustumCullInside(Frustum3D, Point3f)` | `List<FrustumIntersection<ID, Content>>` | Through `frustumCullVisible(frustum, camera)`. |
| `frustumCullIntersecting(Frustum3D, Point3f)` | `List<FrustumIntersection<ID, Content>>` | Through `frustumCullVisible(frustum, camera)`. |
| `frustumCullWithinDistance(...)` | `List<FrustumIntersection<ID, Content>>` | Through `frustumCullVisible(frustum, camera)`. |

`FrustumIntersection` is a record with `entityId()`, `content()`, `distanceFromCamera()`, `closestPoint()`,
`visibilityType()` and `bounds()`. It is `Comparable` by distance from the camera.

The ID-only method does not sort and does not use DSOC. It tests the box of an entity that has bounds and the position of
one that has none, as the two-argument form does. Use the two-argument form when you need distances or visibility types.

Lookups after culling:

- `getEntities(List<ID>)` returns the content for the given IDs.
- `getEntity(ID)` returns the content for one ID.
- `getEntitiesWithPositions()` returns a `Map<ID, Point3f>`.
- `getEntityPosition(ID)` returns one position.

## Example

```java
Frustum3D frustum = Frustum3D.createPerspective(
    cameraPos, lookAt, up, (float) Math.toRadians(60), aspect, 0.1f, 1000f);

List<ID> visibleIds = index.frustumCullVisible(frustum);
List<Content> visible = index.getEntities(visibleIds);

for (int i = 0; i < visibleIds.size(); i++) {
    if (visible.get(i) != null) {
        render(visibleIds.get(i), visible.get(i));
    }
}
```

With distances:

```java
List<FrustumIntersection<ID, Content>> hits =
    index.frustumCullVisible(frustum, cameraPos);
hits.sort(null);   // nearest first, per FrustumIntersection.compareTo
```

## DSOC

When occlusion culling is enabled on the index, the two-argument `frustumCullVisible` and the methods built on it
consult the DSOC controller first. The one-argument form does not. See [DSOC_API.md](DSOC_API.md).

## Tests

Frustum tests live under `lucien/src/test/java`. Find them with a search for `frustumCull`. This document does not
list them, because the list changes with the tree.

## See also

- [DSOC_API.md](DSOC_API.md)
- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md)
- [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md)
