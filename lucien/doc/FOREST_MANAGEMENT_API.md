# Forest management API

**Last Updated**: 2026-12-24
**Status**: Current
**Owner**: Project Maintainers

A forest is a set of spatial index trees, each with metadata, managed as one unit. The classes are in
`com.hellblazer.luciferase.lucien.forest`. Each tree is an `AbstractSpatialIndex` (Octree, Tetree, Prism or Pyramid).

## Forest classes

| Class | Purpose |
| ----- | ------- |
| `Forest<Key, ID, Content>` | Holds trees, routes queries, tracks neighbor relationships |
| `GridForest` | Trees laid out on a regular grid; factories `createOctreeGrid` and `createTetreeGrid` |
| `AdaptiveForest` | Subdivides and merges trees on entity count, density and volume |
| `HierarchicalForest` | Trees grouped into levels by distance from a viewer |
| `ForestEntityManager` | Entity lifecycle across the trees of one `Forest` |
| `DynamicForestManager` | Splits and merges trees, with pluggable split and merge strategies |
| `ForestLoadBalancer` | Identifies overloaded and underloaded trees and plans migrations |
| `TreeConnectivityManager` | Records connections between trees and finds connected components |

## Forest

```java
var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
String treeId = forest.addTree(octree, metadata);   // returns the tree ID
TreeNode<MortonKey, LongEntityID, String> node = forest.getTree(treeId);
List<LongEntityID> near = forest.findKNearestNeighbors(point, 10);
List<LongEntityID> inRegion = forest.findEntitiesInRegion(region);
Stream<TreeNode<MortonKey, LongEntityID, String>> hits = forest.routeQuery(queryBounds);
```

`Forest` has a no-argument constructor and a `ForestConfig` constructor. `addTree` has two forms: one takes a
`TreeMetadata`, the other only the index. `removeTree(treeId)` removes a tree with whatever it holds, and returns false
for a tree that is not there or that is split: a tree an `AdaptiveForest` has split is not removed while it has
children. Removing a child is allowed; its set is then incomplete and never merges back. `refine(Key)` refines a tree at a key. `getAllTrees()` returns every
`TreeNode`. `getTreeCount()` and `getTotalEntityCount()` return counts.

Entities are not inserted into a `Forest` directly. Use a `ForestEntityManager`.

An entity ID names one entity across the whole forest. The trees a `HierarchicalForest` or `AdaptiveForest` creates
share one generator, and `ForestEntityManager` refuses an ID it holds. Trees given their own generators can hand out the
same ID; queries then answer with that ID once, at the nearest of its entities where the answer is ordered by
distance, and the caller cannot tell the two apart.

### Pruning

Region queries, `ForestSpatialQueries.findEntitiesWithinDistance` and `HierarchicalForest`'s two queries skip a tree
the query cannot reach (`hierarchicalKNN` once it holds `k` candidates, and `hierarchicalQuery` only among the levels its
mode selects). `Forest.findKNearestNeighbors`, `ForestSpatialQueries.findKNearestNeighbors` and the ray and frustum
queries ask every tree. A tree is judged by the box
of the positions written to its index (`EntityManager.positionExtent`), not by its `globalBounds` or by the cells of its
nodes, so an entity written outside the tree's bounds, or moved without being re-filed, is still found. The box grows as
positions are written. After the removal or move of an entity on one of its faces it is worked out again from the
entities, once it has been read or written as many times as there are entities; `clear` empties it. So an entity that
goes far and comes back widens what its tree is asked about only until then. A tree whose manager stores entities in a
caller's map is always asked.

A query that fails in one tree fails: it throws what the tree threw and returns no partial answer.

## Entity management

```java
var manager = new ForestEntityManager<MortonKey, LongEntityID, String>(forest, idGenerator);
String treeId = manager.insert(entityId, content, position, bounds);
manager.updatePosition(entityId, newPosition);
manager.remove(entityId);
```

Constructors:

- `ForestEntityManager(Forest, EntityIDGenerator<ID>)`
- `ForestEntityManager(Forest, EntityIDGenerator<ID>, ForestEntityManager.TreeAssignmentStrategy)`. The strategy can also
  be set later with `setAssignmentStrategy`.

`insert` takes the entity ID, the content, the position and the `EntityBounds`, and returns the ID of the tree that
received the entity. It returns null, and changes nothing, for an ID the manager tracks or the tree already holds. A
change listener on a tree's index that fails does not stop the index's write, so an `insert` or `updatePosition` that
throws for that reason has stored or moved the entity, and the manager records it where it is held. A migration puts
the entity into the new tree before it takes it out of the old one; a tree that does not take it leaves it where it
was. It takes the collision shape along and moves shape and bounds by as much as the position. It throws
`IllegalStateException`, and changes nothing, when the new tree already holds an entity with that ID. `clear()`
removes every entity from every tree, those written straight into a tree's index included; every entity manager of
the forest forgets them, and density tracking no longer counts them. Lookups: `getEntityLocation`,
`getEntityPosition`, `getEntityContent`, `getEntitiesInTree`, `getEntityDistribution`, `containsEntity`,
`getAllEntityIds`, `getEntityCount`.

## Adaptive forest

`AdaptiveForest` subdivides a tree when it grows past a threshold, and merges trees that become small (below). It decides from per-tree density counts. `trackEntityInsertion`, `trackEntityRemoval` and `trackEntityMovement` update them, and so does every split, merge or `DynamicForestManager` move, which counts each entity it copies against the receiving tree. A `ForestEntityManager` `insert`, `insertInto` and migration count the entity the same way, and its `remove` and `clear()` take it out of the count; a refused insert, or one undone because the tree did not take it, counts nothing. So a tree filled through the entity manager is split without the caller tracking anything (a caller that also calls `trackEntityInsertion` counts the entity once). Counting such an insert starts no check of its own. A crowded tree is split by the periodic density analysis, every ten seconds and only with auto-subdivision on, or by `checkAndAdapt()` or the check `trackEntityInsertion` runs every `densityCheckInterval` insertions, which split it whether auto-subdivision is on or off. The thresholds are
set on an `AdaptiveForest.AdaptationConfig`, which has a `builder()`:

```java
var adaptation = AdaptiveForest.AdaptationConfig.builder()
    .maxEntitiesPerTree(10_000)
    .minEntitiesPerTree(100)
    .densityThreshold(0.5f)
    .enableAutoSubdivision(true)
    .enableAutoMerging(true)
    .build();

var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(
    ForestConfig.defaultConfig(), adaptation, idGenerator);
forest.setClock(clock);
```

The three-argument constructor assigns a random forest ID. The four-argument form takes the forest ID as a `String`,
and a five-argument form also takes the seed of the `K_MEANS` strategy (default 42). A k-means split depends only on the
entity positions and that seed. Two further forms take a `ForestIndexFactory` as the last argument (below).

A split or a merge moves every entity the source index holds, whether or not it was tracked, with its content, position,
bounds, level, collision shape and movement history; `ForestEntityManager` follows the move. A move that DSOC has
deferred is applied first. Every other move between trees takes the same with it ([How an entity moves between
trees](#how-an-entity-moves-between-trees)).

`ForestEntityManager.insert`, `insertInto` and `updatePosition` never put an entity into a split tree: they go to the leaf below it
whose bounds contain the position, or failing that the nearest. When a tree is removed, the manager forgets the entities
it still had in it.

### Writes and reads while a tree is split or merged

A split, a merge and a removal hold a write gate on every tree they work on, the new ones included, from their first
check until the last entity has moved and the old trees are gone. The gate is internal to the library: it sits in front
of the index's write lock, so it holds off every write made through the index, whoever makes it, and a caller cannot
take it. A write made straight to `getEntityManager()` is not held off.

A write to one of those trees waits. What it does afterwards depends on who makes it.

- `ForestEntityManager` `insert`, `insertInto`, `updatePosition`, `remove` and `clear()`, and
  `HierarchicalForest.insertAtLevel`, act on the forest as it is by then. `insertInto` a tree that a merge or a removal
  has taken returns null, as for any tree that is not in the forest.
- `ForestLoadBalancer` and the level moves of `HierarchicalForest` act only on the trees they were given or had
  recorded. A balancer move whose source or target has left the forest, or whose target has been split, is not made:
  the entity stays in its source and the call logs why. A level move whose source tree has gone does nothing; one whose
  target has gone takes another tree of the level. One level move of an entity runs at a time: a second one made while
  it does, from another thread or from a listener, skips that entity. A skipped move is made up at the next
  `updateViewerPosition`, and not before.
- A write made straight to an index whose tree has been removed, merged away or split by `DynamicForestManager` throws
  `IllegalStateException` naming which, whether it waited for that or came after it. The index can still be read. An
  index held by trees of several forests takes writes until the last of them has let it go (unless one of them splits its
  tree, below), and takes them again once a forest holds it (`addTree`). A manager no longer routes to an index that has
  left its forest: `insertInto` the old tree returns null, as does `insert` into a forest with no tree left.
- A forest that is discarded without removing its trees keeps its hold on their indexes. Such an index, used again in
  another forest, is not retired when it is removed there.
- A write made straight to the index of a tree that an `AdaptiveForest` has split throws `IllegalStateException` too,
  until the children have merged back or all been removed and the tree is a leaf again. The manager and the forest route
  a write to a leaf. Code of your own that writes to every tree's index, a `removeEntity` over all trees included, has to
  skip split trees (`TreeNode.isSubdivided()`). The index is closed for every forest that shares it: the split moves the
  entities out, and the other forests' trees refuse writes too.

Writes and reads that do not wait:

- A write to any other tree does not wait.
- A query does not wait, with two exceptions.
  - The entity queries of `Forest` and `ForestSpatialQueries` (region, nearest neighbours, within a distance, ray and
    frustum) wait while an `AdaptiveForest` hands the entities of a split or a merge over (takes them out of their old
    trees), and hold that step off while they run. So such a query finds an entity that this hand-over is moving, in one
    tree or the other. One made by a thread that must not wait (below) is refused with `IllegalStateException` while a
    hand-over is running. A caller refused this way leaves the visitor or listener first and queries after it has
    returned.
  - A DSOC cull that has deferred moves to apply writes to the index. It applies none to an index that takes no writes,
    one whose tree has gone or been split while it waited included.

  `DynamicForestManager`'s splits, merges and `removeTree`, a `ForestEntityManager` move, a `ForestLoadBalancer`
  migration and a `HierarchicalForest` level move do not hold queries off; a query follows them ([Queries while entities
  move](#queries-while-entities-move)). A query made through a tree's index, or one of `HierarchicalForest`'s level
  queries, waits for no hand-over. The queries of `Forest`, `ForestSpatialQueries` and `HierarchicalForest` report each
  ID once, which also reports once two different entities that share an ID in different trees.

### How an entity moves between trees

Every move the library makes between the trees of a forest is made in this order: the entity is copied whole into the
new tree under one hold of that index's write lock, a departure note is written, and only then is it taken out of the old
tree. The movers are the entity manager's `updatePosition`, `ForestLoadBalancer`, `HierarchicalForest`'s level changes,
the splits, merges and removals of `AdaptiveForest` and `DynamicForestManager`, and `Forest.moveEntity(id, from, to)`,
which is how a caller moves an entity from one tree to another. An insert into one tree's index and a removal from
another's, made by the caller, is noted nowhere: a query can miss the entity while it is made, and nothing that follows a
move follows it. `moveEntity` answers false, having changed nothing, if the forest does not hold both trees, the source
does not hold the entity, the destination already holds the ID or is split, or the calling thread must not wait for a tree
(it is inside a write to a tree, a split, a merge or a manager write, or holds the lock of one of the forest's indexes).

The copy takes the content, position, box, level, movement history and collision shape. The box goes in with the entry,
so no bounds listener of the new index is told of it; the shape is set after it, once. A copy that fails, its shape
included, is taken back before the lock is let go, and the entity stays where it was; no other thread sees half a copy.
While `updatePosition` moves an entity with a shape, the old tree holds a copy of the shape, so that nothing there reads
the caller's object while it moves. The object ends in the new tree, and after a refused move it is where it was.

The calls the listeners of the two indexes get for one move of an entity:

| The entity carries | new tree: bounds / change | old tree: bounds / change |
|---|---|---|
| a position, or a position and a box | 0 / 2 | 0 / 2 |
| a shape | 1 / 3 | 0 / 2 (`updatePosition`: 1 / 3) |
| a shape and a box written after it | 2 / 4 | 0 / 2 (`updatePosition`: 2 / 4) |

When the note is written, every forest that holds both trees records the move under its own tree IDs: its
`ForestEntityManager`s' records follow, and so do the levels and counts of a `HierarchicalForest` and the density counts
of an `AdaptiveForest`. The bounds of the tree that took the entity grow to hold its box, which is what `routeQuery` and
a hierarchy's choice of a tree go by.

### Queries while entities move

The entity queries of `Forest`, `ForestSpatialQueries` and `HierarchicalForest` read the trees one at a time, then read
the departure notes written while they ran, and read again each tree that an entity they have not seen may have gone to,
until none is left. Each tree is read under its index's read lock, from the search to the last look at what it found.

- Filter queries (region, distance, frustum, all ray hits, `hierarchicalQuery` with its levels fixed): an entity that is
  in the forest and matches throughout the query is reported once; one that never matches is not reported; any other may
  be either. For level queries read "in the chosen levels".
- Ranked answers (k-nearest neighbours, first hit, sorted order) mix positions from different moments. With k = 2: e at
  distance 5 and f at 3 are read in one tree; f moves far off and g moves near before g's tree is read; the answer is f
  and g, and e is left out although it was among the nearest two at every instant. Updates within a tree do the same.
  Moves that change no position do not disturb a ranking.
- A caller that needs one instant holds its own lock over its writes and its query, as the simulation does.

A query that meets a move costs one more read of the tree the entity went to, and that read waits if the tree is being
written. A query holds a tree's read lock over its search and the reads that follow, so writes to the tree wait longer
than for the search alone, and it holds its place against an `AdaptiveForest` hand-over until its last read, so a
hand-over waits longer too. The queries of `Forest` list the trees once, when they begin.

Which trees a query locks depends on the query. A tree left out is neither locked nor searched.

| Query | A tree is left out when |
|---|---|
| region (`findEntitiesInRegion`) | it has never held a box and no position of it can be in the region |
| ray (`rayIntersectAll`, `rayIntersectFirst`) | it has never held a box and the ray, within its length, comes near none of its positions |
| frustum (`frustumCullVisible`, sorted or not) | it has never held a box and its positions all lie beyond one plane |
| `findEntitiesWithinDistance`, `ForestSpatialQueries.findKNearestNeighbors` with a limit | the box around its positions is farther than the distance |
| `hierarchicalQuery`, `hierarchicalKNN` | no position of it is in reach (for the search, once k are found) |
| `Forest.findKNearestNeighbors`, and a search with no limit | never: every tree is read |

"Its positions" means the box around the positions written to the tree's index, which a write grows before the entity
can be seen; the tree's global bounds are not used, as a write through the index does not grow them. A ray or k-nearest
query with a negative coordinate in its origin or point is passed to every tree, so that an index that refuses it still
does; `findEntitiesWithinDistance` with such a centre leaves trees out by the cube around its sphere.

A subclass of an index runs under that read lock where it overrides `kNearestNeighbors`, `bounding`, `rayIntersectAll`,
`rayIntersectFirst`, `frustumCullVisible(Frustum3D)`, `getEntityBounds`, `getEntityPosition` or `containsEntity`. A search
that writes the index, or waits on a thread that does, is unsupported under a forest query: the query would not return.
An override that waits on a thread that only reads the index is unsupported too, as a queued writer holds that reader back.

What this does not cover:

- Two writers on one entity: a balancer move, a level change or `moveEntity` beside a managed insert, update or removal
  of the same entity, or two moves of it at once. An update can be lost, a removal undone, and an entity left in two
  trees, with records and level maps naming the wrong one. A removal that lands before a move has read the entity stops
  the move, and nothing is copied. One that lands while the entity is being copied is lost: the removal and the move both
  report success, the entity is left in the destination, and a manager that removed it no longer tracks it.
- A move of your own through the trees' indexes is not noted. Use `moveEntity`.
- A level query can miss an entity that two movers move at once out of one tree, one of them into a tree outside the
  query's levels.
- The hand-over lock of `AdaptiveForest` stays, with its wait and its refusal.
- An index added to a forest while a move into it or out of it is already under way: a query running then can miss that
  one entity.
- `clear()` beside a balancer move or a level change can leave an entity, or a record of one that is gone.
- Counts: `getTotalEntityCount` and the like can count a moving entity twice; a level's count is not lowered when an
  entity is removed straight from a tree's index.
- A loop of your own over `getAllTrees()` or `routeQuery` can miss a moving entity.
- A query can go on as long as one entity keeps leaving every tree before it is read.
- A merge across levels moves entities to the target's level, where a query of their old level no longer finds them.

Code that the library calls while it is in the middle of something cannot wait without risking a deadlock. That is a
listener told from inside a write, a split, a merge or a removal (`TreeAdded` in a split, `TreesMerged`, `TreeRemoved`
and an index's change listeners; `TreeSubdivided` and the ghost updates come after the gates are let go), the assignment
strategy inside a `ForestEntityManager` write, a visitor of a traversal, which holds the index's lock, and what a split
or a merge runs while it holds its trees: the forest's index factory, and a `DynamicForestManager`'s split strategy and
tree supplier. A call on a
forest from such code that would have to wait is refused: a `ForestEntityManager` write and
`HierarchicalForest.insertAtLevel` throw `IllegalStateException` ("a tree this write needs is in use, and this thread
must not wait for it"), `Forest.removeTree` and `DynamicForestManager.removeTree`, `splitTree` and `mergeTrees` return
false, `ForestLoadBalancer` and a level move leave the entity where it is, `Forest.moveEntity` returns false (whether or
not it would have had to wait), and an entity query of `Forest` or
`ForestSpatialQueries` that meets a split or a merge taking entities out of their old trees throws
`IllegalStateException` ("this thread's query must not wait for it"). With no such step running, the query is answered.
The rule goes by what the thread holds and not by the tree it holds it on: a change listener told from inside a write
made straight to an index, also of a tree the split or merge does not touch, has its query refused while the step runs,
although waiting would have been safe there. `HierarchicalForest`'s level queries neither wait nor throw.

What still waits, and can deadlock:

- a write made straight to an index, its batch methods included, from any of that code;
- a DSOC cull run from a listener, of an index with deferred moves to apply: applying them is a write, so it waits;
- a call on a forest from a visitor of a traversal of a tree of another forest: that thread holds only the index's lock,
  which this forest does not see;
- a `ForestLoadBalancer` move made from a visitor of a tree that is not in the map the balancer is given, whose lock it
  does not see;
- any of that code having another thread write to a tree the library holds while it runs, and waiting for it.

Gate waits have no timeout and cannot be interrupted. A split or a merge takes its gates all or none, and tries longer
for the others on each round that fails, up to 640 ms; writes to a tree it has taken stand still for that long, and
writes to several trees that each last longer and overlap could keep it waiting.

An index's parallel batch methods, called from a listener inside a write to that index, run on the calling thread.

A child tree, or the new tree of a pairwise merge, gets a new index from the forest's `ForestIndexFactory`, of the
source's class (the tetrahedra of a cube are `Tetree`s) and with these settings of the source:

- node capacity, maximum depth and spanning policy
- the subdivision strategy (a copy; not carried to the `Tetree`s of another kind of index, whose keys differ)
- bulk operation, locking, parallel operation and tree builder configurations (copies)
- the balancing strategy (the same object, since it has no copy) and whether balancing is automatic
- ghost type and ghost creation algorithm
- the DSOC configuration and buffer size, when DSOC is on
- the clock (a clock set on the forest takes precedence)

What an index holds or is wired to stays with the source: ghost elements, the distributed ghost manager and element
owners (bound to a channel, a tree ID and keys of the source), change listeners, a bulk load in progress, and the
camera, frames and statistics of DSOC.

### Index factory

The default factory, `ForestIndexFactory.stock(idGenerator)`, supports `Octree`, `Tetree`, `SFCArrayIndex`,
`PyramidIndex` and `Prism` themselves. A subclass of one, or any other index, needs a factory given to the constructor,
since the forest cannot know what such a class adds:

```java
var stock = ForestIndexFactory.<LongEntityID, String>stock(idGenerator);
var factory = new ForestIndexFactory<LongEntityID, String>() {
    @Override
    public AbstractSpatialIndex<?, LongEntityID, String> create(
    AbstractSpatialIndex<?, LongEntityID, String> source, Kind kind) {
        if (kind == Kind.SAME_AS_SOURCE && source.getClass() == MyOctree.class) {
            var mine = (MyOctree) source;
            return new MyOctree(idGenerator, mine.getMaxEntitiesPerNode(), mine.getMaxDepth(),
                                mine.getSpanningPolicy(), mine.myOwnSetting());
        }
        return stock.create(source, kind);
    }

    @Override
    public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
        return source.getClass() == MyOctree.class || stock.supports(source);
    }
};
var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(
    ForestConfig.defaultConfig(), adaptation, idGenerator, factory);
```

- The factory is asked for every index a split or a merge creates, stock ones included, so it hands those it does not
  make to `stock`. `supports` has no default: a factory says which indexes it can build.
- `Kind.SAME_AS_SOURCE` wants the source's class. `Kind.TETREE` wants a `Tetree` or a subclass of it, for a tetrahedron
  of a cube whose index is not a `Tetree`.
- For `Kind.TETREE` the example gets a plain `Tetree` from `stock`, so the class of the cube's index is not carried to
  its tetrahedra. To carry it, return a `Tetree` subclass of your own and handle that class in `create` and `supports`
  too: its trees are split with `Kind.SAME_AS_SOURCE`.
- The index returned must be new, empty and in no forest, with the source's node capacity, maximum depth, spanning
  policy and, for `Prism`, world size. The forest then applies `adoptSettings`, which gives the source's settings over
  what the factory set, and compares the two. An index with DSOC enabled for a source without it is refused.
- A class with settings of its own sets them in the factory and overrides `differingSetting`, so that trees which differ
  in them are not merged. Without the override, two such trees are merged and the second tree's value is lost. The
  override returns `super.differingSetting(other)` when its own settings agree. Check the type of `other` before reading
  your settings from it:

```java
@Override
public String differingSetting(AbstractSpatialIndex<?, LongEntityID, String> other) {
    if (other instanceof MyOctree o && o.myOwnSetting() != myOwnSetting()) {
        return "my setting";
    }
    return super.differingSetting(other);
}
```

  The forest calls this for an index of the source's class. The `Tetree` of a cube's tetrahedron is compared with
  `differingBaseSetting`, the settings every index has.
- Every index of a split is made and checked before the first child is added. An index that fails these checks, or a
  `create` that throws, leaves the tree unsplit, or the two trees unmerged, with no listener event, and the reason is
  logged: for a split once for each tree and reason, for a merge once for each pair. The split is tried again at each
  later check. The indexes `create` returned for a split before the one that failed are discarded.
- A `supports` that throws counts as a no, and is logged the same way, with what it threw. A `VirtualMachineError` from
  either method is not caught.
- The set merge (below) creates no index: the parent comes back with the one it had.
- Both methods have to be thread safe. `supports` runs on the caller's thread in `checkAndAdapt`,
  `trackEntityInsertion` and `DynamicForestManager`, and both run on the forest's adaptation thread.

A split by a `DynamicForestManager` does not ask this factory: it takes its indexes from the manager's own `Supplier`
(see below). Its merge rules do ask `supports`. `GridForest` and `HierarchicalForest` build stock indexes when they
create their trees.

A tree whose index the factory does not support is not split, by any strategy: `checkAndAdapt()` throws, naming
`ForestIndexFactory`, and the background checks log it once. Two trees are merged pairwise only when their indexes
are supported, are of one kind, agree on the settings above other than the clock (and, for `Prism`, on world size) and hold no entity ID in
common; any other pair is left alone and logged once. A balancing strategy of a class outside this project agrees only
with one that `equals` it.

The children of a split merge only as a complete set, back into the tree they were split from, which keeps its ID,
index, bounds and settings and is a leaf again. The set merges when every child the split made is still there and is a
leaf, and the entities it holds, N, are under `minEntitiesPerTree`, at most `maxEntitiesPerTree / 2`, and under a tenth
of `densityThreshold` per unit of the parent's volume. A set that holds one entity ID in two of its children is not
merged, reported once. Listeners get one `TreesMerged` event that names the parent as
`mergedId` and the whole set as `sourceIds`. A merge that fails leaves the children as they were and the parent split.

Trees that are not children of a split can merge two at a time, and this is the only merge of such trees the forest starts itself. The two hold no
more than `maxEntitiesPerTree / 2` entities between them, the cap a set has, so that a merged tree is not split again by
the next few insertions. The new tree takes
the box around the two, and keeps it as its `CubicBounds` when both trees had `CubicBounds`. The two are not merged when
that box holds space of a third tree that neither covers, as for two diagonal octants, or when either has
`TetrahedralBounds`. Merging runs in the periodic density analysis. See
[TETRAHEDRAL_HIERARCHICAL_FOREST.md](TETRAHEDRAL_HIERARCHICAL_FOREST.md#merging).

A `DynamicForestManager` on an adaptive forest picks candidates with its own merge strategy, and the forest says what
may be merged. These are the rules, taken over all the trees of a group:

- every tree it names, the target included, is in the forest, is neither split nor a child of a split, and has no
  `TetrahedralBounds`;
- each tree is reached from the target through trees of the group that overlap or touch (a row of three qualifies,
  though its ends are apart);
- the indexes are of one kind and settings, and no two hold the same entity ID;
- all of them together hold at most `maxEntitiesPerTree / 2` entities;
- the box around all of them holds no space of a tree outside the group that none of them covers.

A group a caller passes to `mergeTrees` is allowed or refused as a whole. A refused group changes nothing, and
`mergeTrees` returns false with a warning that gives the reason. An allowed group can still fail partway, when a tree
does not take an entity; the method then returns false, what had moved stays in the target, and a source that was not
emptied is kept (see the `mergeTrees` Javadoc).

A pass of `checkAndMergeTrees` settles each group before anything in it moves. A group that keeps the rules is merged
whole. Otherwise sources join the target one at a time, each only if the group so far with it keeps the rules, and only
those are merged; not every part of a refused group is tried. When a source is left out, the strategy is offered again,
in the same pass, the trees still in the forest without the targets that left one out. When a target could take none of
its group, the strategy is then offered once more every tree except the sources so refused, so that the target can have
another partner. The pass warns for a source left out when it first meets that refusal for that set of trees, when the
reason changes, and when a pass in between did not meet it. The `UnderutilizedMergeStrategy` the manager builds for
itself takes `maxEntitiesPerTree / 2` as its cap
when that is the lower one; a strategy the caller sets keeps the cap it was given.

The manager moves entities into the target, which keeps its own `TreeBounds`; only the forest's own pairwise merge
makes a new tree with the box around the two.

Runtime controls: `setAdaptationEnabled(boolean)`, `checkAndAdapt()`, `whenAdaptationQuiescent()`,
`getSubdivisionCount()`, `getMergeCount()`, `getAdaptationStatistics()`, `getLeaves()`, `getTreesAtLevel(int)`,
`shutdown()`.

Adaptation runs on a thread of the forest's own, so `checkAndAdapt()` returns before the trees are split. One call
splits the trees that are over `1.5 * maxEntitiesPerTree` when it is made, and none of the children it creates; a
crowded child is split by the next call. `whenAdaptationQuiescent()` returns a `CompletableFuture` that completes when
no adaptation is queued or running, and the tree structure is safe to read then:

```java
forest.checkAndAdapt();
forest.whenAdaptationQuiescent().join();
```

The `TETRAHEDRAL` strategy splits a tree with `CubicBounds` into the six tetrahedra of that box, any axis-aligned box, a
tree with `TetrahedralBounds` into its eight Bey children, and a tree with no bounds into octants. This replaces the
earlier rule that the strategy split only a cube that is a Tetree grid cell and refused any other. See
[TETRAHEDRAL_HIERARCHICAL_FOREST.md](TETRAHEDRAL_HIERARCHICAL_FOREST.md).

`createForestGhostLayers()` builds ghost layers for the forest's trees. See [GHOST_API.md](GHOST_API.md).

## Hierarchical forest

`HierarchicalForest` places trees in levels, and moves them between levels as the viewer moves. Its configuration is
`HierarchicalForest.HierarchyConfig`, with a `builder()` that has `maxLevels(int)` and `levelDistances(float...)`.

```java
var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(
    ForestConfig.defaultConfig(), hierarchyConfig, idGenerator);

forest.updateViewerPosition(new Point3f(100, 100, 100));
forest.insertAtLevel(entityId, content, position, preferredLevel, metadata);
List<LongEntityID> near = forest.hierarchicalKNN(queryPoint, 10);
List<LongEntityID> within = forest.hierarchicalQuery(queryPoint, radius, mode);
int level = forest.getEntityLevel(entityId);
```

`hierarchicalQuery` takes a `QueryMode` argument.

## Grid forest

```java
GridForest<MortonKey, LongEntityID, String> grid = GridForest.createOctreeGrid(
    idGenerator, origin, totalSize, gridX, gridY, gridZ);
TreeNode<MortonKey, LongEntityID, String> cell = grid.getTreeAt(x, y, z);
```

`createTetreeGrid` has the same parameters and returns a grid over `TetreeKey`. Grid coordinates are read with
`getGridCoordinates`, `getCellSize`, `getOrigin` and `getTreeType`.

## Dynamic management

`DynamicForestManager` splits trees that hold too many entities and merges groups of small trees.

- `checkAndSplitTrees()` and `checkAndMergeTrees()` run one pass and return the number of trees changed.
- `splitTree(TreeNode)` and `mergeTrees(MergeGroup)` run one operation.
- `enableAutoManagement(long intervalMs)` runs the checks on a schedule. `disableAutoManagement()` stops them.
- `setSplitStrategy` and `setMergeStrategy` replace the default strategies. The built-in split strategy is
  `EntityCountSplitStrategy`; the built-in merge strategy is `UnderutilizedMergeStrategy`.
- `getOperationStatistics()` reports the recorded splits and merges.
- `removeTree(treeId, targetTreeId)` moves the tree's entities and removes it. `removeEmptyTrees()` removes the trees
  that hold nothing. On an adaptive forest the target may not have `TetrahedralBounds`, and its index must be of the
  same kind and settings as that of the tree being removed. Overlap, adjacency, size and the box around the two do not
  hold a removal. Naming a target that fails returns false with a warning and changes
  nothing; when no target is named, the trees that fail are passed over, and the method returns false if none is left.

A split, a merge and a removal move every entity the source tree's index holds, whether or not a `ForestEntityManager`
knows it, with the copy `AdaptiveForest` uses: content, position, bounds, level, spanned nodes and collision shape. The
entity leaves its tree only after the copy is made. One that the target does not take, or whose ID the target already
holds, stays where it is; its tree is then kept and the method returns false. `getLostEntities()` and its `LostEntity`
type are deprecated: a move copies an entity before it removes it, so none is lost and the list is always empty.

A split takes the index of each new tree from the `Supplier` the manager was built with, and holds it to what a
`ForestIndexFactory` is held to: new, empty, in no forest, of the class of the index being split, with its node
capacity, maximum depth, spanning policy and, for `Prism`, world size. The new index is then given the other settings of
the one being split (`adoptSettings`) and compared with it (`differingSetting`), so DSOC, balancing, ghost and bulk
settings carry over. When one does not meet this, or the supplier throws, `splitTree` returns false, adds no tree and
logs the reason once. `checkAndSplitTrees()`, and so auto-management, leaves a tree so refused alone until it holds
another number of entities; a call of `splitTree` tries it again. One manager therefore splits only trees whose class
and construction settings are those of its supplier's indexes. `addTree` uses the supplier's index as it comes.

On a forest that splits trees in place (`AdaptiveForest`), the manager leaves what a split made to the forest:

- Neither the merge strategy nor the split strategy is offered a split tree or a child of a split. `mergeTrees` returns
  false for a group that names one, as one of its trees or as its target, and `splitTree` returns false for one.
- `removeTree` returns false for a split tree, and for a named target that is a split tree or a child. It does not choose
  one as the target either.
- `removeEmptyTrees()` leaves split trees and their children.
- A caller can still remove a child by name; its entities go to a tree outside every split set, and if there is none, a
  child that holds entities is kept. A removed child's set never merges back.

To remove a split tree, remove its children first. When the last has gone the tree is a leaf again, and it can be
removed. `DynamicForestManager.removeTree` moves what a child holds; `Forest.removeTree` discards it. The forest's own merge (above) is what puts a set back into its parent, and it runs only while
`enableAutoMerging` is on.

`ForestLoadBalancer` finds trees to rebalance and plans moves between them.

- `LoadBalancingStrategy` values: `ENTITY_COUNT`, `QUERY_RATE`, `MEMORY_USAGE`, `COMPOSITE`.
- Thresholds: `setOverloadThreshold`, `setUnderloadThreshold`, `setTargetLoadRatio`, `setMinEntitiesForMigration`,
  `setMaxMigrationBatchSize`. Set the strategy with `setStrategy`.
- Steps: `collectMetrics()`, then `identifyOverloadedTrees()` and `identifyUnderloadedTrees()`, then
  `createMigrationPlans()`, then `executeMigration(...)`.
- `executeMigration` puts each entity into the target tree before it takes it out of its source, so one the target
  refuses, or whose ID it holds already, stays in its source. An entity takes its level, bounds and collision shape with
  it. It takes plain indexes and cannot see split trees.
- Query load is recorded with `recordQuery`. `getMetrics()` returns per-tree `TreeLoadMetrics`.

## Connectivity

`TreeConnectivityManager` records how trees touch each other.

```java
connectivity.addConnection(tree1Id, tree2Id, connectivityType, ...);
TreeConnection c = connectivity.getConnection(tree1Id, tree2Id);
List<TreeConnection> faces = connectivity.getConnectionsByType(treeId, connectivityType);
List<Set<String>> components = connectivity.findConnectedComponents();
```

Other methods: `areNeighbors`, `findTreesWithinDistance`, `findShortestPath`, `findSharedBoundary`, `getSharedBoundary`,
`removeConnection`, `removeAllConnections`. `addConnection` has more parameters than shown; check the signature in
`TreeConnectivityManager.java` before calling it.

## Configuration

`ForestConfig` is built with `ForestConfig.builder()`:

- `withOverlappingTrees(boolean)`
- `withPartitionStrategy(PartitionStrategy)`. Values: `GRID`, `KD_TREE`, `BSP_TREE`, `HILBERT_CURVE`, `CUSTOM`.
- `build()`

`ForestConfig.defaultConfig()` returns the default.

`TreeMetadata.TreeType` has four values: `OCTREE`, `TETREE`, `PRISM`, `PYRAMID`.

## Tests

Forest tests are under `lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/`. See
[FOREST_TEST_COVERAGE.md](FOREST_TEST_COVERAGE.md).

## See also

- [GHOST_API.md](GHOST_API.md)
- [TREE_BALANCING_API.md](TREE_BALANCING_API.md)
- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md)
