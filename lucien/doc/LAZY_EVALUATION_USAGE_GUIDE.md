# Lazy Evaluation Usage Guide

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Lucien Module Team

## Overview

The tetree package has lazy ways to walk large sets of TetreeKey values, making each key when it is read and building no list of them first. This guide lists the public entry points, what each one holds in memory, and how to use them. All classes are in `lucien/src/main/java/com/hellblazer/luciferase/lucien/tetree/`.

## Public Entry Points

### 1. LazyRangeIterator

`LazyRangeIterator` is a public class that implements `Iterator<TetreeKey<? extends TetreeKey<?>>>`. It gives the keys from a start tetrahedron to an end tetrahedron, both at the same level and both included, in `TetreeKey.compareTo` order, by descent from the six root tetrahedra. It holds the two ends' ancestors and at most a few cells per level, so its memory does not grow with the number of keys. The constructor throws `IllegalArgumentException` if the two tetrahedra are at different levels.

```java
byte level = 10;
Tet startTet = Tet.tetrahedron(startIndex, level);
Tet endTet = Tet.tetrahedron(endIndex, level);

var iterator = new LazyRangeIterator(startTet, endTet);
while (iterator.hasNext()) {
    TetreeKey<?> key = iterator.next();
    if (shouldStop(key)) {
        break;
    }
    processKey(key);
}
```

`estimateSize()` returns the number of keys still to come without walking them, or `Long.MAX_VALUE` when there are that many or more.

`LazySFCRangeStream.stream(handle)` gives the keys of a `RangeHandle` one at a time, and `streamMultiple(handles)` gives the keys of several handles, each once. To do that it keeps a set of the keys it has given, so its memory grows with the number of keys read; `stream(handle)` keeps no such set.

### 2. RangeHandle

`RangeHandle` is a public class that describes a volume query and runs it only when a terminal operation is called. The constructor takes the root tetrahedron, a `VolumeBounds`, a flag for whether intersecting tetrahedra count, and the level. `RangeHandle.from(rootTet, volume, includeIntersecting, level)` accepts any `Spatial` shape.

```java
var handle = new RangeHandle(rootTet, bounds, true, level);

long count = handle.count();                 // runs the query
boolean any = handle.exists();               // stops at the first match
TetreeKey<?> first = handle.first();

List<TetreeKey<? extends TetreeKey<?>>> valid = handle.stream()
    .filter(key -> isValid(key))
    .toList();
```

A handle's keys are those of the tetrahedra of its level, over the whole domain whatever the root tetrahedron given, that
meet the bounds, or with the flag false those that lie inside them. Both tests are closed, so a tetrahedron that touches
the bounds meets them, and at level 0 the root's key stands for the whole cube. The keys are made one at a time, depth
first from the root tetrahedra, which is not SFC order; `first()` is the first of that order. `split` cuts the bounds
across their longest side: with intersecting tetrahedra the parts together meet what the whole meets and a tetrahedron
at a cut is met by both sides, and without them a tetrahedron that crosses a cut is in neither part.

Other methods are `anyMatch(Predicate)`, `iterator()`, `estimateSize()`, `split(int parts)` (returns an array of handles over sub-volumes) and `getBounds()`.

`estimateSize()` does not walk the range. It is six for each cell of the level that the closed bounds meet, and one at
level 0, so it is never less than `count()`; `Long.MAX_VALUE` stands for that many or more. Bounds that reach out of
the domain are cut to it, and bounds wholly outside it estimate zero.

Several handles can be combined in one stream. Duplicates across overlapping volumes are removed with `distinct()`:

```java
List<RangeHandle> handles = regions.stream()
    .map(bounds -> new RangeHandle(rootTet, bounds, true, level))
    .toList();

handles.stream()
    .flatMap(RangeHandle::stream)
    .distinct()
    .forEach(this::processKey);
```

### 3. Tree queries that return streams

`Tet.boundedBy(Spatial)`, `Tet.bounding(Spatial)` and `Tet.intersectingBound(Spatial.aabt)` return `Stream<TetreeKey<?>>`. The tree-level `Tetree.boundedBy(Spatial)` returns `Stream<SpatialIndex.SpatialNode<Key, ID>>`, and each node has `sfcIndex()` and `entityIds()`. Both are lazy streams, so `limit()` stops the traversal early.

```java
Spatial.Cube cube = new Spatial.Cube(originX, originY, originZ, extent);

List<ID> firstHundred = tetree.boundedBy(cube)
    .flatMap(node -> node.entityIds().stream())
    .limit(100)
    .toList();
```

### 4. RangeQueryVisitor

`RangeQueryVisitor<ID, Content>` is a public class in the `tetree` package. Its constructor takes a `VolumeBounds` and the same include-intersecting flag.

- `boolean visitNode(SpatialNode<TetreeKey<?>, ID> node, int level, TetreeKey<?> parentIndex)` returns `false` when the node has already been visited, when the node cannot contain results, or when the level is past the maximum depth. A `false` return means the caller should not descend into that node.
- `visitEntity(...)` records entity-level results.
- `getResults()` returns the matching nodes as a `List`.
- `getStatistics()` returns a formatted `String` with visited, pruned and found counts.
- `reset(VolumeBounds)` reuses the visitor with new bounds.

```java
var visitor = new RangeQueryVisitor<ID, Content>(bounds, true);
// The caller supplies the traversal and the parent key of each node it visits
visitor.visitNode(node, level, parentKey);
List<SpatialIndex.SpatialNode<TetreeKey<?>, ID>> matches = visitor.getResults();
System.out.println(visitor.getStatistics());
```

### 5. Package-private range type

`Tet.SFCRange` is a record that holds a start and end key. It has `iterator()`, `stream()`, `estimateSize()` and `isSingle()`. It is package-private, and nothing in the tree creates one apart from its own merge and split methods. Use `LazyRangeIterator` or `RangeHandle`.

## Usage Patterns

### Large range queries

Do not collect every key of a large volume into a list. Stream it:

```java
// Collects every key first; memory grows with the number of keys
List<TetreeKey<?>> allKeys = new ArrayList<>();
new RangeHandle(rootTet, bounds, true, level).stream().forEach(allKeys::add);

// Streams keys one at a time
new RangeHandle(rootTet, bounds, true, level).stream()
    .forEach(this::processKey);
```

### Early termination

`limit()`, `anyMatch()` and `exists()` stop the traversal once the answer is known. Use them instead of collecting and then filtering.

### Batches

To process a long range in fixed-size batches, read from a `LazyRangeIterator` and flush when the batch is full:

```java
var iterator = new LazyRangeIterator(startTet, endTet);
List<TetreeKey<?>> batch = new ArrayList<>(1000);
while (iterator.hasNext()) {
    batch.add(iterator.next());
    if (batch.size() >= 1000) {
        processBatch(batch);
        batch.clear();
    }
}
if (!batch.isEmpty()) {
    processBatch(batch);
}
```

### Splitting work

`RangeHandle.split(parts)` divides a volume into sub-handles. Each one can run on its own thread or in its own task.

```java
RangeHandle[] parts = handle.split(4);
Arrays.stream(parts).parallel().forEach(part -> part.stream().forEach(this::processKey));
```

Parts of a range of intersecting tetrahedra share those a cut goes through; `LazySFCRangeStream.streamMultiple` gives each once.

## Memory

- `LazyRangeIterator` holds a few cells per level. Its memory does not depend on the number of keys in the range.
- `LazySFCRangeStream.stream(handle)` holds the walk of the range, like the handle's own `stream()`.
- `LazySFCRangeStream.streamMultiple(handles)` holds one walk and every key it has given.
- Collecting a stream into a `List` costs memory in proportion to the number of keys.

The tree contains no benchmark for these classes, so the tree does not record a speed or memory figure for them. Measure a workload before you choose a strategy.

## Choosing an Approach

- Use streaming or `LazyRangeIterator` for large volumes, memory-constrained code, early exit, and single-pass processing.
- Collect to a list when the range is small, when you need random access, or when you will walk the same keys more than once.
- Avoid nested lazy streams that each rebuild a range. Collect the outer result once if it is reused.
- A lazy iterator is single-use. Create a new one for each pass.

## Examples

### Keys near a point

The keys returned by the tree queries are TetreeKey values. To test a key against a query point, build its tetrahedron and average its four vertices from `Tet.coordinates()`, which returns `Point3i[]`:

```java
Tet tet = Tet.tetrahedron(key);
Point3i[] v = tet.coordinates();
double cx = (v[0].x + v[1].x + v[2].x + v[3].x) / 4.0;
double cy = (v[0].y + v[1].y + v[2].y + v[3].y) / 4.0;
double cz = (v[0].z + v[1].z + v[2].z + v[3].z) / 4.0;
double dist = Math.sqrt((cx - qx) * (cx - qx) + (cy - qy) * (cy - qy) + (cz - qz) * (cz - qz));
```

Do not use the cube center formula for a tetrahedron. See the Critical Architecture Notes in `CLAUDE.md`.

### Progressive loading

```java
public class ProgressiveLoader {
    private final Iterator<TetreeKey<? extends TetreeKey<?>>> iterator;
    private static final int BATCH_SIZE = 100;

    public ProgressiveLoader(Tet startTet, Tet endTet) {
        this.iterator = new LazyRangeIterator(startTet, endTet);
    }

    public List<TetreeKey<? extends TetreeKey<?>>> loadNextBatch() {
        List<TetreeKey<? extends TetreeKey<?>>> batch = new ArrayList<>(BATCH_SIZE);
        for (int i = 0; i < BATCH_SIZE && iterator.hasNext(); i++) {
            batch.add(iterator.next());
        }
        return batch;
    }

    public boolean hasMore() {
        return iterator.hasNext();
    }
}
```

### Sizing before processing

```java
var handle = new RangeHandle(rootTet, bounds, true, level);
long estimated = handle.estimateSize();
if (estimated > 10_000) {
    handle.stream().forEach(this::processKeyLazily);
} else {
    processBatch(handle.stream().toList());
}
```
