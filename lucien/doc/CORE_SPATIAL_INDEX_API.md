# Core spatial index API

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Project Maintainers

This document covers the operations every spatial index supports: insert, lookup, update, remove, region and node
queries, entity positions and bounds, collision shape assignment, and statistics. It applies to `Octree`, `Tetree`,
`SFCArrayIndex`, `Prism` and `PyramidIndex`, which all extend `AbstractSpatialIndex`. The method declarations are in
`SpatialIndex.java` (package `lucien`). Signatures below were checked against that file at HEAD on 2026-12-16.

Where a method is used on a type-specific index, the key type is named in the example. Index types differ in key class
(`MortonKey` for `Octree` and `SFCArrayIndex`, `TetreeKey` for `Tetree`, `PrismKey` for `Prism`, `PyramidKey` for
`PyramidIndex`).

## Contents

1. Insertion
2. Lookup by ID
3. Updates and removal
4. Spatial queries
5. Node access
6. Entity positions and bounds
7. Spanning
8. Collision shapes
9. Statistics
10. Entity IDs

## Insertion

```java
ID insert(Point3f position, byte level, Content content)
void insert(ID entityId, Point3f position, byte level, Content content)
void insert(ID entityId, Point3f position, byte level, Content content, EntityBounds bounds)
```

The first form generates an ID with the index's `EntityIDGenerator`. The third form stores the entity with its bounds;
how many nodes it occupies follows the index's spanning policy (see Spanning).

```java
ID playerId = index.insert(new Point3f(100, 50, 200), (byte) 10, player);

LongEntityID buildingId = new LongEntityID(12345L);
EntityBounds footprint = new EntityBounds(new Point3f(0, 0, 0), new Point3f(50, 100, 50));
index.insert(buildingId, new Point3f(25, 50, 25), (byte) 8, building, footprint);
```

`level` is a refinement level. Its valid range depends on the index's maximum depth; the maximum for the key classes is
`MortonCurve.MAX_REFINEMENT_LEVEL`.

## Lookup by ID

| Method | Returns |
| ------ | ------- |
| `boolean containsEntity(ID)` | whether the ID is in the index |
| `Content getEntity(ID)` | the stored content; null both for an ID that is not held and for one held without content |
| `Optional<EntityView<Content>> getEntityView(ID)` | content, position and bounds read together; empty for an ID that is not held |
| `List<Content> getEntities(List<ID>)` | content for each ID, in order |
| `List<ID> lookup(Point3f position, byte level)` | entity IDs at that position and level |

```java
List<Content> team = index.getEntities(teamIds);
for (Content member : team) {
    if (member != null) {
        member.applyTeamBonus();
    }
}
```

## Updates and removal

```java
void updateEntity(ID entityId, Point3f newPosition, byte level)
boolean removeEntity(ID entityId)
```

`updateEntity` moves an entity to a new position and level. `removeEntity` returns `true` when the entity was present.

```java
index.updateEntity(playerId, newPosition, (byte) 10);
if (index.removeEntity(enemyId)) {
    cleanup(enemyId);
}
```

## Spatial queries

| Method | Returns |
| ------ | ------- |
| `List<ID> entitiesInRegion(Spatial.Cube region)` | IDs of entities in an axis-aligned cube: an entity with bounds whose box meets it, one without whose position is in it |
| `Stream<SpatialNode<Key, ID>> bounding(Spatial volume)` | nodes that intersect the volume |
| `Stream<SpatialNode<Key, ID>> boundedBy(Spatial volume)` | nodes wholly inside the volume |
| `SpatialNode<Key, ID> enclosing(Spatial volume)` | smallest occupied node whose cell holds the volume's bounding box, or `null` |
| `SpatialNode<Key, ID> enclosing(Tuple3i point, byte level)` | node at a discrete position and level |
| `List<ID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance)` | see [K_NEAREST_NEIGHBORS_API.md](K_NEAREST_NEIGHBORS_API.md) |

`Spatial` is an interface with the records `Spatial.Cube(float originX, float originY, float originZ, float extent)` and
`Spatial.Sphere(float centerX, float centerY, float centerZ, float radius)`.

`bounding` returns the nodes whose cell meets the volume, and also every node that lists an entity with bounds whose box
meets it, wherever that node's cell is: a box may reach out of the cells it is filed in. `boundedBy` returns the nodes
whose cell lies inside the volume, and also every node that lists an entity with bounds whose box lies inside it, when
everything the node lists does.

The cell test differs between the indices. On `Octree` and `SFCArrayIndex`, a cell that a `Spatial.Cube` only touches is
not reported for the cell alone, only when an entity in it reaches the cube; a sphere is tested exactly, and any other
volume by its bounding box, touching included. `Tetree`, `PyramidIndex` and `Prism` report every cell the query touches:
`Tetree` tests the tetrahedron against the volume's bounding box, `PyramidIndex` a tetrahedron the same way and a
pyramid cell by its cube, and `Prism` the prism's bounding box.

For `enclosing(Spatial)` a `PyramidIndex` cell is its cube, as it is to most of that index's queries: the two root
pyramids cover two thirds of the domain, and a position in the rest is filed by cube. The node returned is, of those a
point at the centre of the volume's bounding box is filed in, the finest occupied one whose cube holds the box: an empty
cell sends the search coarser. The pyramid or tetrahedron that key names need not itself hold the box. Where the box is flat on a face, the cell below the face
is asked too, on every index.

```java
List<ID> room = index.entitiesInRegion(new Spatial.Cube(0, 0, 0, 10));

index.bounding(new Spatial.Sphere(cx, cy, cz, radius))
     .forEach(node -> process(node));
```

`SpatialNode<Key, ID>` is a record with `sfcIndex()` (the key) and `entityIds()` (a `Set<ID>`).

## Node access

| Method | Returns |
| ------ | ------- |
| `boolean hasNode(Key sfcIndex)` | whether a node exists for the key |
| `Stream<SpatialNode<Key, ID>> nodes()` | every node |

```java
MortonKey key = MortonKey.fromCoordinates(x, y, z, (byte) 10);
boolean present = index.hasNode(key);
```

`MortonKey.fromCoordinates(int, int, int, byte)` is the factory checked here. Other key types have their own factories.

```java
Map<MortonKey, Integer> perNode = index.nodes()
    .collect(Collectors.toMap(SpatialNode::sfcIndex, n -> n.entityIds().size()));
```

## Entity positions and bounds

| Method | Returns |
| ------ | ------- |
| `Point3f getEntityPosition(ID)` | the entity's position |
| `Map<ID, Point3f> getEntitiesWithPositions()` | every entity with its position |
| `EntityBounds getEntityBounds(ID)` | the entity's bounds, or null |
| `int getEntitySpanCount(ID)` | number of nodes the entity occupies |

## EntityBounds

`EntityBounds` (package `entity`) is an axis-aligned box. Its constructors are:

- `EntityBounds(Point3f min, Point3f max)`
- `EntityBounds(Point3f center, float radius)`
- `EntityBounds(Point3f center, float halfWidth, float halfHeight, float halfDepth)`

Accessors include `getMinX()`, `getMaxX()` (and Y and Z), `getMin()`, `getMax()`, `getCenter()` and `volume()`. The method
`intersectsCube(float cubeX, float cubeY, float cubeZ, float cubeSize)` tests against a cube.

```java
EntityBounds bounds = index.getEntityBounds(buildingId);
if (bounds != null) {
    log.info("Building volume: {}", bounds.volume());
}
```

## Spanning

`EntitySpanningPolicy` (package `entity`) controls which nodes an entity with bounds is stored in. Its nested enum
`SpanningStrategy` has the constants `SINGLE_NODE_ONLY`, `SPAN_TO_OVERLAPPING` and `SPAN_TO_LEAVES_ONLY`.
Factory methods: `adaptive()`, `memoryOptimized()`, `performanceOptimized()`, `withSpanning()`.

`AbstractSpatialIndex` keeps the policy in its `spanningPolicy` field, set at construction.

### Positions and the edges of the domain

The domain is `[0, 2^21)` on each axis for `Octree`, `SFCArrayIndex` and `Tetree`, and `[0, worldSize)` for `Prism`.
The position given to `insert`, `insertBatch`, `updateEntity` or `buildTreeStackBased` must be inside it. One that is
not, NaN and the infinities included, throws `IllegalArgumentException` before anything is written: an insert leaves no
record, an update leaves the entity where it was, and `insertBatch` and `buildTreeStackBased` change nothing.
`ParallelBulkOperations.insertBatchParallel` reports every input of such a batch as failed and stores none; `Tetree`'s
`insertBatchParallel` throws and stores none. `PyramidIndex` refuses no position: it files one outside the domain under
a single reserved cell.

Bounds may reach past either edge, or lie wholly outside the domain:

| Call | Where an entity with such bounds is filed |
| ---- | ----------------------------------------- |
| `insert` or `updateEntity`, spanning | the cells of its box that exist; the cell of its position when there are none |
| `insert` or `updateEntity`, not spanning | the cell of its position |
| `insertBatchWithSpanning`, spanning | the cells of its box that exist; the cell of its position when there are none |
| `insertBatchWithSpanning`, not spanning | the cell of its position |

`insertBatchWithSpanning` takes no positions. The entity's position is the centre of its box, or, when the centre is
outside the domain, the nearest point inside it (`PyramidIndex` included).

Under `memoryOptimized()`, and under `adaptive()` when it takes the memory-efficient path, `insert` and `updateEntity`
file a spanning box in the cell of its centre, and across its cells as well only when it is more than two cells wide.
When the centre is outside the domain they file it as the spanning row above says.

A `Prism` spans by default and takes no other policy. It files a box at the level asked for or a coarser one, in at
most 4 prisms (`Prism.MOST_PRISMS_PER_BOX`) or, where that would make it more than two levels coarser than its own size
asks, in at most 12 ([PRISM_API.md](PRISM_API.md#the-limit-on-prisms-per-box)), and a box wholly outside its world at
its position.

`updateEntity` translates the bounds with the position and files the entity again under the spanning policy, at the
level given, as `insert` would.

An entity filed in the cells of its box is also stored in the cell of its position where none of those is that cell or
one over it (a box
that does not hold the position, the centre-only filing above, a box over the cap below), so `lookup` at its position
finds it. On a `Tetree` face that two cells share, where the walk from the root and the key of the position name
different cells, it is stored in both. Each extra cell counts in `getEntitySpanCount`. The queries that go by boxes
then look at such an entity directly, so they do not depend on which cells hold it.

At level 0 a `Tetree` has one cell, the type 0 root tetrahedron.

#### The limit on spanned cells

A box is spanned over at most `Constants.MAX_SPANNING_CELLS` (1,000,000) cells. Every index counts the cells from the
box and the level before it enumerates any, for a box inside the domain as for one that reaches past it, and for every
path that spans: insert, update, batch insert, the forest's moves, the balancer's migration and a node split. `Tetree`
counts six tetrahedra to a cube, the others one cube each. `PyramidIndex` has several elements to a cube: a box with
1,000,000 cubes or fewer but more elements is refused only once about that many elements have been enumerated.

Under this limit the spanning policy has its own: a box with more than `getMaxSpanNodes()` cells at the level asked for
is filed in the cells of a coarser level (ENTITY_MANAGEMENT_API.md, "Spanning"). On `SFCArrayIndex` and `Prism`, which
split no node, `lookup` returns such a box at two levels only: at the level asked for, for a point inside its bounds, and
at the level of the cells it is filed in, for a point in one of those cells. A lookup at any finer level misses it.

A box with more than `Constants.MAX_SPANNING_CELLS` cells at the level asked for is not spanned: the entity is filed at its position (and at its box's
centre where the memory-efficient path filed it there), and a warning is logged. A node split does not move an entity
down to a level where its box has more than the limit; the entity stays in the cells it has, is found by its box like
the other, and the warning is logged.

The queries that find a box over the limit far from the cells that hold it are `entitiesInRegion`,
`findCollisionsInRegion`, `findCollisions`, `findAllCollisions`, `planeIntersectAll`, `planeIntersectWithinDistance`,
`planeIntersectPositiveSide`, `planeIntersectNegativeSide`, `rayIntersectAll`, `rayIntersectFirst`,
`rayIntersectWithin`, both forms of `frustumCullVisible` and `frustumCullIntersecting`.

`lookup(point, level)` also returns it for a point inside its bounds, at the levels a box in cells answers at: a level
whose key at the point is the key of the level the box was filed at (that level itself, and on a `PyramidIndex` any
level whose element there is the same), and on an `Octree` or a `Tetree` also finer levels, and a coarser one from which
the lookup goes down that far through split nodes. The boxes filed this way are also kept by where they are, on grids
whose cells have the size of the boxes, so `lookup` tests the ones whose cell holds its point and no other; an index
with none pays one emptiness check (a `PyramidIndex` has one more case, below). Many boxes in one place, or boxes a large
part of the domain wide, are still tested by every `lookup` near them, and a box with a coordinate that is not finite, or
too far out or too large for any grid, is tested by every `lookup`. The grids take about 470 B of heap a box for boxes
spread thinly, 290 B for crowded ones, where the map of ids they replace took about 50 B (measured on 100,000 boxes with sides of 512 to 3,584).

`bounding(volume)` answers with nodes, and a box over the limit has only the one at its position (and its centre's):
`bounding(volume)` returns only those nodes, and `getEntitySpanCount`, `getEntityLocations` and `nodeCount` report
them. `frustumCullVisible(frustum)` tests the box of an entity that has one, and `kNearestNeighbors` measures to the
position, as it does for every entity.

A `PyramidIndex` spans a box over the leaves of its two root pyramids, and its cells miss a point of the box in two
ways. The roots leave out the points whose z lies between x and y; a box that reaches there is looked at by its bounds
as a box over the limit is, so `lookup`, the plane queries and the others above find it there. `lookup` tests the ones
near its point; the region, plane, ray, frustum and collision queries and `kNearestNeighbors` test such boxes one by one.
Inside the roots, the location of a point can also stop at a pyramid above the level asked for, where no child takes the
point; no box is filed under such a key, so `lookup` there tests each spanned entity's box, and no other entity.

A forest move between `PyramidIndex` trees files the box at level 0, and a lookup at its earlier level misses it.

An entity with bounds that was never spanned (a policy that does not span) is held in one node.
`entitiesInRegion`, `findCollisionsInRegion`, `planeIntersectAll` and `rayIntersectAll` find it by its box, also where
the box reaches away from that node.

A position written through `getEntityManager()` (`updateEntityPosition`, `createOrUpdateEntity`) is refused like one
given to `insert`.

#### Forest moves and the level an entity is filed at

`lookup` descends from the root through split nodes, so an entity filed below the first unsplit node is not found by a
lookup at a coarser level. `ForestEntityManager.updatePosition` therefore files the entity as `insertFromRoot` does: an
entity of one node goes down through every split node around the new position, whatever level it was held at before,
into the cell a node subdivision picks. The copies a split, merge or removal makes, and `ForestLoadBalancer`'s
migration, do the same for an entity its source reaches from its root; one the source did not reach (inserted at a fixed
level with nothing split above it) keeps the level it is held at, whatever level it was spanned at.

#### A spanned entity and the level it was spanned at

An entity whose bounds the spanning policy takes up records the level asked for
(`getEntityManager().getSpanLevel(id)`), also when the box is over the limit above and so sits in one node, and when the
memory-efficient path files it only at its centre. It is -1 for an entity the policy does not span. `insert` and
`insertBatchWithSpanning` set it (an insert under an ID already held sets it anew), `updateEntity` sets it to the level
given (-1 when the policy does not span the box there; a move deferred by occlusion culling keeps it), and it goes when
the entity is removed. A forest update, split, merge or removal, and `ForestLoadBalancer`'s migration, carry it to
where the entity goes. `ForestEntityManager.insert` inserts at level 0, so an entity inserted through the forest manager
records 0 and no split moves it down.

A tree not split that deep around the entity holds it coarser, in the root node when the tree is not split at all. When
a node of an `Octree` or a `Tetree` that holds it splits, whether by an insert, a deferred subdivision or a balancer,
the entity moves down into the children its box meets and the child of its position, and on down while the children are
split, as far as the level recorded and the limit above allow. This holds under every spanning policy: a box below the
policy's threshold at the coarser level stays spanned. `SFCArrayIndex`, `Prism` and `PyramidIndex` do not do this:
`SFCArrayIndex` and `Prism` split no node, so a forest move there files an entity it reached from a root in a level-0
cell, and `PyramidIndex` has no split that keeps spanned entities.

Filing the entity again changes `getEntitySpanCount`, `getEntityLocations` and `nodeCount`, and the index's change
listeners are told of it. That includes an entity in one node: a split, a merge or a balancer pass that moves it down
or up is seen by them.

The stack builder empties the index before it builds, so it has no spanned entity to move.

Where the walk from the root and the key of a position name different cells (a point on a face two tetrahedra share),
`lookup` returns the entities at exactly that position from the nodes on the walk as well.

```java
int span = index.getEntitySpanCount(buildingId);
if (span > 10) {
    log.warn("Entity {} spans {} nodes", buildingId, span);
}
```

## Collision shapes

```java
void setCollisionShape(ID entityId, CollisionShape shape)
CollisionShape getCollisionShape(ID entityId)
```

Shape constructors: `SphereShape(Point3f center, float radius)`, `BoxShape(Point3f center, Vector3f halfExtents)` (or
the four-float form), `CapsuleShape(Point3f endpoint1, Point3f endpoint2, float radius)`, and
`MeshShape(Point3f position, TriangleMeshData meshData)`. See [COLLISION_DETECTION_API.md](COLLISION_DETECTION_API.md).

A shape gives the entity its box, in place of any it had, and an entity whose box changes by it is filed again, by the
new box. A box written after the shape (`EntityManager.setEntityBounds`) stands and moves with the entity; one set to
null stays null through a move, within an index and between the trees of a forest. A null shape removes the shape and
the box the shape gave, not a box the caller wrote.

```java
index.setCollisionShape(ballId, new SphereShape(ballCenter, 2.5f));
CollisionShape shape = index.getCollisionShape(ballId);
if (shape == null) {
    // no shape: collision uses the entity bounds
}
```

## Statistics

| Method | Returns |
| ------ | ------- |
| `int entityCount()` | number of distinct entities |
| `int nodeCount()` | number of nodes |
| `EntityStats getStats()` | snapshot of counts |

`EntityStats` (nested in `SpatialIndex`) is a record with `nodeCount()`, `entityCount()`, `totalEntityReferences()` and
`maxDepth()`, plus the derived methods `averageEntitiesPerNode()` and `entitySpanningFactor()`.

## Entity IDs

`EntityID` is the ID interface. The implementations in `entity` are:

- `LongEntityID(long)`, from `SequentialLongIDGenerator` or supplied by the caller
- `UUIDEntityID` with constructors `()`, `(UUID)` and `(String)`

`EntityIDGenerator<T extends EntityID>` has one abstract method, `T generateID()`, and a default `reset()`.
`SequentialLongIDGenerator` is the sequential implementation; it has a no-argument constructor and one that takes a start
value.

```java
Octree<LongEntityID, Content> index = new Octree<>(new SequentialLongIDGenerator(), 10, (byte) 20);
```

## Related

- [BULK_OPERATIONS_API.md](BULK_OPERATIONS_API.md): batch insertion
- [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md): entity lifecycle
- [K_NEAREST_NEIGHBORS_API.md](K_NEAREST_NEIGHBORS_API.md): proximity queries
- [COLLISION_DETECTION_API.md](COLLISION_DETECTION_API.md): collision queries
