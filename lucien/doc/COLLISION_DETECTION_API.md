# Collision detection API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Overview

Collision queries run against a spatial index. The index finds candidate pairs by space, and the collision code tests
each candidate with its shape or bounds. Two layers provide this:

- Queries on the index itself, declared on `SpatialIndex` and implemented by `AbstractSpatialIndex` and the index
  classes. They return `CollisionPair` records.
- `CollisionSystem` (package `collision`), which holds collision shapes, runs the collision pass, and applies a
  response (impulse resolution, listeners, and continuous collision detection for moving shapes).

Both live in `lucien/src/main/java/com/hellblazer/luciferase/lucien/`. The collision code is in the `collision` package.

## The CollisionPair record

`SpatialIndex.CollisionPair<ID, Content>` has these components. Accessors use the component name, with no `get` prefix.

| Component | Meaning |
| --------- | ------- |
| `entityId1`, `entityId2` | IDs of the two entities |
| `content1`, `content2` | Content of the two entities |
| `bounds1`, `bounds2` | `EntityBounds` of the entities (may be null) |
| `contactPoint` | Point of contact |
| `contactNormal` | Normal at the contact |
| `penetrationDepth` | How far the shapes overlap |
| `contactManifold` | List of contact points, when the shape test supplies them |

`CollisionPair` implements `Comparable`. The order puts the deepest penetration first.

## Index query methods

These are declared in `SpatialIndex`.

| Method | Returns |
| ------ | ------- |
| `findAllCollisions()` | `List<CollisionPair<ID, Content>>` |
| `findCollisions(ID entityId)` | `List<CollisionPair<ID, Content>>` for one entity |
| `checkCollision(ID entityId1, ID entityId2)` | `Optional<CollisionPair<ID, Content>>` |
| `findCollisionsInRegion(Spatial region)` | `List<CollisionPair<ID, Content>>` inside a region |
| `setCollisionShape(ID entityId, CollisionShape shape)` | `void` |
| `getCollisionShape(ID entityId)` | `CollisionShape` |

```java
List<CollisionPair<LongEntityID, String>> all = index.findAllCollisions();
for (var pair : all) {
    System.out.println(pair.entityId1() + " and " + pair.entityId2()
                       + " penetrate by " + pair.penetrationDepth());
}

Optional<CollisionPair<LongEntityID, String>> hit = index.checkCollision(id1, id2);
hit.ifPresent(this::handleCollision);

index.setCollisionShape(entityId, new BoxShape(center, halfExtents));
```

Build a shape with its constructor: `new BoxShape(center, halfExtents)`, `new SphereShape(center, radius)` or
`new CapsuleShape(endpoint1, endpoint2, radius)`. The shape classes are listed below.

## Shapes

`CollisionShape` is the base class. Its concrete classes are in `collision`:

- `SphereShape`
- `BoxShape`
- `OrientedBoxShape`
- `CapsuleShape`
- `ConvexHullShape`
- `HeightmapShape`
- `MeshShape`, which holds a `TriangleMeshData` and a `MeshBVH`

Each shape implements `collidesWith(CollisionShape other)`, which calls `CollisionDetector.detectCollision(this, other)`.
`detectCollision` dispatches on the pair of shape types and returns a `CollisionShape.CollisionResult`. A shape also
supplies `getAABB()`, `getSupport(Vector3f)`, `intersectRay(Ray3D)` and `translate(Vector3f)`.

Mesh shapes are built from `TriangleMeshData`:

```java
TriangleMeshData meshData = new TriangleMeshData();
int v0 = meshData.addVertex(new Point3f(0, 0, 0));
int v1 = meshData.addVertex(new Point3f(1, 0, 0));
int v2 = meshData.addVertex(new Point3f(0, 1, 0));
int v3 = meshData.addVertex(new Point3f(0, 0, 1));
meshData.addTriangle(v0, v1, v2);
meshData.addTriangle(v0, v1, v3);
meshData.addTriangle(v0, v2, v3);
meshData.addTriangle(v1, v2, v3);

index.setCollisionShape(entityId, new MeshShape(position, meshData));
```

A sphere, a capsule or a convex hull against a mesh is answered by the triangle it is deepest in, and the order of a
triangle's corners does not matter. The depth of a sphere or a capsule is what its radius reaches past the nearest
point of the triangle; when the centre or the segment meets the triangle, the move is along the triangle's normal, the
shorter way off its plane. For a hull the move is the shortest that takes that one triangle out of the whole hull. Two
meshes answer with the first pair of triangles met, measured against the plane of the second mesh's triangle, so the two
orders can give different depths and directions. A mesh can need more than one move, one for each triangle the shape is
in.

A capsule against a box or an oriented box is answered by the shortest move that takes the two apart. Where the
capsule's segment stays outside the box, that move is away from the box's nearest point, by what the radius reaches past
it, and the point is the contact. Where the segment meets the box, the move takes the segment out and goes the radius
more; the contact is a point of both shapes, out along the move from the deepest part of the segment inside. A capsule
whose segment has no length collides as a sphere does, as deep and the same way, except where two faces of a box are
exactly as near: the two may then go out by different faces, each as deep. At the centre of a cube of half 1, a sphere of
radius 0.5 goes toward -x and such a capsule toward +x, both by 1.5. A sphere with its centre in a box is out by the
nearest face and its radius more; its contact is then its centre, where the capsule's is a point out toward that face.

A capsule whose segment goes into a convex hull leaves it by the shortest move. A shape against a heightmap has the
depth of its deepest corner (a mesh, a hull) or sample point (a box on its bottom, an oriented box on all its faces, a
capsule along its segment), and is met at the middle of the points that deep; a sphere is measured under its centre. A
shape wholly under the ground is in it.

## Phases

- Broad phase: `findAllCollisions()` is one sweep along the x axis over every entity a node holds, whatever nodes and
  levels hold them. It takes each entity's bounds, or its position when it has none, and passes on the pairs that are
  no more than `REACH` (0.1001) apart on each of the three axes. `findCollisions(ID)` applies the same test to the
  entities in the nodes that meet the entity's bounds or position widened by `REACH`, at every level, to all entities
  with bounds, and to entities a direct write has moved away from their nodes.
- Early rejection: `checkCollision` rejects two entities with bounds whose AABBs do not intersect, and two without
  bounds that are more than 0.1 apart. A pair of one of each goes straight to the narrow phase.
- Narrow phase: the shape test runs only when both entities have a collision shape. Otherwise two entities with bounds
  are tested box against box. An entity with bounds and one without collide when the position is inside the box, or,
  for a box of no size, within 0.1 of it. Two entities without bounds collide when their positions are 0.1 or less
  apart.

`checkCollision` and the point check (`checkPointCollision`) both use 0.1. In `collision/CollisionEngine.java` each
holds it in a local variable, `threshold`; no named constant holds 0.1. `REACH`, in the same file, is the slightly
larger figure that the sweep and the search use.

A pair lists the smaller ID as `entityId1`. From a shape test `contactNormal` runs from `entityId1` to `entityId2`.
When no shape test applies, `contactNormal` runs from `entityId1` to
`entityId2`, except in some pairs of one entity with bounds and one without. `findCollisions(ID)` and
`checkCollision` follow the order you ask in: when the first ID you give is the entity without bounds, the normal runs
from `entityId2` to `entityId1`. `findCollisionsInRegion` takes the two in the order it meets them in the nodes, so its
normal for such a pair can run either way. `findAllCollisions()` takes the entity with bounds first, so its normals
run from `entityId1` to `entityId2`.

## CollisionSystem

`CollisionSystem` runs the collision pass over a spatial index. It is the entry point for simulation loops.

| Method | Purpose |
| ------ | ------- |
| `registerCollisionShape(ID, CollisionShape)` / `unregisterCollisionShape(ID)` | Shape registration |
| `setPhysicsProperties(ID, PhysicsProperties)` / `getPhysicsProperties(ID)` | Per-entity physics data (`PhysicsProperties`) |
| `processAllCollisions()` | One collision pass, returns `List<ProcessedCollision<ID>>` |
| `processEntityCollisions(ID)` | Collision pass for one entity |
| `processCCDForEntity(ID, float deltaTime)` | Continuous collision detection for a moving entity |
| `updatePhysics(float deltaTime, Vector3f gravity)` | Integrates physics for one step |
| `addCollisionListener(...)` / `removeCollisionListener(...)` | Event callbacks |
| `getLastStats()` | `CollisionStats` from the last pass |

```java
CollisionSystem<LongEntityID, PhysicsBody> system = new CollisionSystem<>(index);
system.registerCollisionShape(id, new SphereShape(center, radius));
system.setPhysicsProperties(id, properties);

system.updatePhysics(dt, new Vector3f(0, -9.8f, 0));
List<ProcessedCollision<LongEntityID>> processed = system.processAllCollisions();
```

Collision responses are produced by `CollisionResolver` and `CollisionResponse`. The default resolver is linear. The
multi-point `contactManifold` is passed through the pair; the default resolver does not use it.

## Filtering

`CollisionFilter<ID, Content>` decides which pairs are processed. Its factory methods are `all()`, `none()`,
`byContentType(Class)`, `byEntityIds(BiPredicate)`, `excluding(Set)` and `involving(Set)`. Its single abstract method is
`shouldProcess(CollisionPair)`.

## Thread safety

The index guards its state with a read-write lock (see `AbstractSpatialIndex`). Queries can run concurrently with each
other. This document does not state the locking behavior of `CollisionSystem`; read its code before sharing one across
threads.

## Related

- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md): entity insert and update
- [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md): `MeshShape.intersectRay` and index ray queries
- [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md): entity bounds and physics data
