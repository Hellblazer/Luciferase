# Entity management API

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Project Maintainers

This document describes the entity types in the `entity` package (package `com.hellblazer.luciferase.lucien.entity`) and
the `EntityManager` that stores entity records. Index-level insert, update and remove calls are on the spatial index
itself; see [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md). The index delegates entity bookkeeping to
`EntityLifecycleManager`.

## EntityManager

`EntityManager<Key extends SpatialKey<Key>, ID extends EntityID, Content>` keeps the `Entity` record for each ID and
answers queries about them.

```java
EntityManager<MortonKey, LongEntityID, GameObject> entities =
    new EntityManager<>(new SequentialLongIDGenerator());
```

Constructors: `EntityManager(EntityIDGenerator<ID>)` and `EntityManager(EntityIDGenerator<ID>, Map<ID, Entity<Key, Content>>)`
(the second takes the storage map).

| Method | Purpose |
| ------ | ------- |
| `ID generateEntityId()` | next ID from the generator |
| `Set<ID> getAllEntityIds()` | every stored ID |
| `Entity<Key, Content> getEntity(ID)` | the record |
| `Content getEntityContent(ID)` | content only |
| `List<Content> getEntitiesContent(List<ID>)` | content for each ID |
| `Point3f getEntityPosition(ID)` | position |
| `Map<ID, Point3f> getEntitiesWithPositions()` | every position |
| `EntityBounds getEntityBounds(ID)` / `setEntityBounds(ID, EntityBounds)` | bounds |
| `CollisionShape getEntityCollisionShape(ID)` / `setEntityCollisionShape(ID, CollisionShape)` | collision shape |
| `int getEntitySpanCount(ID)` | nodes the entity occupies |
| `byte getSpanLevel(ID)` | level at which the spanning policy took up the box (also when a box over a limit is filed coarser or held in one node), -1 when it did not |
| `byte getFilingLevel(ID)` | level a move files the entity at: the spanned level, else the coarsest it is held at |
| `void updateEntityPosition(ID, Point3f)` | move the entity record; refuses a position its index cannot hold |
| `Entity<Key, Content> removeEntity(ID)` | remove and return the record |
| `List<ID> findEntitiesInRegion(float minX, float maxX, float minY, float maxY, float minZ, float maxZ)` | IDs in a box |
| `int getEntityCount()`, `boolean isEmpty()` | counts |
| `void setFrameManager(FrameManager)` | frame source for timing |

## Entity

`Entity<Key extends SpatialKey<Key>, Content>` is the stored record.

- Constructors: `Entity(Content content, Point3f position)` and `Entity(Content content, Point3f position, EntityBounds bounds)`.
- Accessors: `getContent()`, `getPosition()`, `getBounds()`, `getCollisionShape()`, `getLocations()`, `getSpanCount()`,
  `getDynamics()`.
- Predicates: `hasBounds()`, `hasCollisionShape()`, `hasLocations()`.
- Mutators: `setPosition`, `setBounds`, `setCollisionShape`, `setDynamics`, `addLocation`, `removeLocation`, `clearLocations`.

`setPosition` writes the entity record and no more. For an entity an `EntityManager` holds, the manager records it as
away from its nodes (`entitiesAwayFromNodes`) and tells its change listeners. The cell queries `lookup`, `enclosing`
and `bounding` read the nodes, so they see it where it was until the index moves it (`updateEntity` on the index, or an
insert under its id). An entity that a caller put into its own storage map is neither recorded nor told of.

## EntityBounds

`EntityBounds` is an axis-aligned box, in absolute coordinates.

- Constructors: `EntityBounds(Point3f min, Point3f max)`, `EntityBounds(Point3f center, float radius)` and
  `EntityBounds(Point3f center, float halfWidth, float halfHeight, float halfDepth)`.
- Static factory: `EntityBounds.point(Point3f position)`, a zero-extent box at the position.
- Accessors: `getMinX()`, `getMinY()`, `getMinZ()`, `getMaxX()`, `getMaxY()`, `getMaxZ()`, `getMin()`, `getMax()`,
  `getCenter()`, `volume()`.
- Tests: `intersectsCube(float cubeX, float cubeY, float cubeZ, float cubeSize)` and `containedInCube(...)` with the same
  arguments.

```java
EntityBounds box = new EntityBounds(new Point3f(-25, -50, -25), new Point3f(25, 50, 25));
EntityBounds ball = new EntityBounds(new Point3f(0, 0, 0), 3.0f);
```

## Entity IDs

`EntityID` (package `entity`) is an interface that extends `Comparable<EntityID>`.

- `LongEntityID(long)`: `getValue()` returns the `long`.
- `UUIDEntityID()`, `UUIDEntityID(UUID)` and `UUIDEntityID(String)`: `getValue()` returns the `UUID`.

```java
LongEntityID a = new LongEntityID(42L);
UUIDEntityID b = new UUIDEntityID(UUID.randomUUID());
```

## ID generators

`EntityIDGenerator<T extends EntityID>` has one abstract method, `T generateID()`, and a default `reset()`.

- `SequentialLongIDGenerator`: constructors `()` (starts at 0) and `(long startValue)`. Produces `LongEntityID`.
- `UUIDGenerator`: produces `UUIDEntityID`.

```java
SequentialLongIDGenerator gen = new SequentialLongIDGenerator(1000L);
LongEntityID first = gen.generateID();   // LongEntityID(1000); the next call gives 1001
```

## Records

- `EntityData<ID, Content>(ID id, Point3f position, byte level, Content content, EntityBounds bounds)`. It has no
  timestamp component.
- `EntityDistance<ID>(ID entityId, float distance)`. A `Comparable` record that carries the ID and the distance only.

## Spanning

`EntitySpanningPolicy` is a class (not an enum). It has the nested enum `SpanningStrategy` with the constants
`SINGLE_NODE_ONLY`, `SPAN_TO_OVERLAPPING` and `SPAN_TO_LEAVES_ONLY`.

Factory methods: `EntitySpanningPolicy.adaptive()`, `memoryOptimized()`, `performanceOptimized()` and `withSpanning()`.
Accessors include `getStrategy()`, `isSpanningEnabled()`, `requiresBounds()` and `getMaxSpanNodes()`.

The policy is given to the index at construction. Read `AbstractSpatialIndex` for the constructor that takes it.

Spanning is off by default on `Octree`, `Tetree`, `SFCArrayIndex` and `PyramidIndex`: an entity with bounds is filed in
the one cell of its position. `Prism` always spans.

With spanning there are two limits on the cells of one box. For a box with N cells at the level asked for (counted from
the box and the level: six tetrahedra to a cube on a `Tetree`, one cube each on the others):

| N | the box is |
|---|---|
| at most `getMaxSpanNodes()` (1000 by default) | spanned in the cells of the level asked for |
| more, and at most `Constants.MAX_SPANNING_CELLS` (1,000,000) | filed in the cells of the finest coarser level at which it has at most `getMaxSpanNodes()`, level 0 if there is none |
| more than `Constants.MAX_SPANNING_CELLS` | held in one node, that of the entity's position, and found by its bounds (see CORE_SPATIAL_INDEX_API.md, "The limit on spanned cells") |

`getSpanLevel` is the level asked for in all three. A `PyramidIndex` has several elements to a cube and goes a level
coarser until the elements are within `getMaxSpanNodes()`. A `Prism` takes at most 4 (`Prism.MOST_PRISMS_PER_BOX`), or
at most 12 at the floor two levels past the box's size level
([PRISM_API.md](PRISM_API.md#the-limit-on-prisms-per-box)), fewer if the policy says so, and files coarser at any size:
it has no one-node case. A node split moves a box filed
coarser down into the children only while its cells stay within `getMaxSpanNodes()`.

Region, ray, plane and frustum queries find an entity by its box in each case. `lookup` reports it from a cell it is
filed in (on an `Octree` or a `Tetree` also from the cells below); a box filed coarser is also looked up by its bounds
at the level asked for on `SFCArrayIndex`, `Prism` and `PyramidIndex`. k-nearest-neighbour search measures to its
position.

## Forest entities

`ForestEntityManager<Key, ID, Content>` (package `forest`) places entities into the trees of a `Forest`.

```java
Forest<MortonKey, LongEntityID, GameObject> forest = new Forest<>();
ForestEntityManager<MortonKey, LongEntityID, GameObject> forestEntities =
    new ForestEntityManager<>(forest, new SequentialLongIDGenerator());
forestEntities.setAssignmentStrategy(strategy);   // a TreeAssignmentStrategy
String treeId = forestEntities.insert(entityId, content, position, bounds);   // bounds may be null
forestEntities.updatePosition(entityId, newPosition);
forestEntities.remove(entityId);
```

Constructors: `ForestEntityManager(Forest, EntityIDGenerator)` and `ForestEntityManager(Forest, EntityIDGenerator,
TreeAssignmentStrategy)`. `ForestEntityManager` has no batch methods; `insert` takes one entity. The
`TreeAssignmentStrategy` interface (in `forest`) chooses the tree for an entity on insert and for a migration.

## Batch loading

Batch insertion and bulk loading are on the index. See [BULK_OPERATIONS_API.md](BULK_OPERATIONS_API.md).

## Errors

The entity package does not define `EntityAlreadyExistsException` or `SpatialIndexException`. Check the Javadoc of the
method being called for the exceptions it declares.

## Related

- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md): insert, update and remove on the index
- [BULK_OPERATIONS_API.md](BULK_OPERATIONS_API.md): batch insertion
- [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md): forests
