# Neighbor Detection API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Lucien Module Team

## Overview

The `com.hellblazer.luciferase.lucien.neighbor` package finds the cells that touch a given cell. Ghost layer creation (`GhostBoundaryDetector`) and collision candidate search use it. The package has three types:

- `NeighborDetector<Key>`: the interface.
- `MortonNeighborDetector`: for `Octree`, using Morton grid arithmetic.
- `TetreeNeighborDetector`: for `Tetree`, using the t8code connectivity tables through `Tet.faceNeighbor`.

## Contract: geometric neighbors

The find methods return geometric neighbors. They do not check whether the neighbor cell exists in the index. A returned key can name an empty cell. Callers that need occupied neighbors must test each key, for example with `SpatialIndex.containsSpatialKey(key)`. `GhostBoundaryDetector` and `TwoOneBalanceChecker` do this.

## Quick Start

```java
Octree<LongEntityID, String> octree = new Octree<>(idGenerator, 10, (byte) 21);
NeighborDetector<MortonKey> detector = new MortonNeighborDetector(octree);

List<MortonKey> faces = detector.findFaceNeighbors(key);
List<MortonKey> faceAndEdge = detector.findEdgeNeighbors(key);
List<MortonKey> all = detector.findVertexNeighbors(key);

Set<NeighborDetector.Direction> boundary = detector.getBoundaryDirections(key);
```

`idGenerator` is an `EntityIDGenerator<LongEntityID>`, for example a `SequentialLongIDGenerator`.

## API Reference

### NeighborDetector

```java
public interface NeighborDetector<Key extends SpatialKey<Key>> {
    List<Key> findFaceNeighbors(Key element);
    List<Key> findEdgeNeighbors(Key element);     // includes face neighbors
    List<Key> findVertexNeighbors(Key element);   // includes face and edge neighbors

    default List<Key> findNeighbors(Key element, GhostType type);  // NONE, FACES, EDGES, VERTICES

    boolean isBoundaryElement(Key element, Direction direction);
    Set<Direction> getBoundaryDirections(Key element);

    List<NeighborInfo<Key>> findNeighborsWithOwners(Key element, GhostType type);
}
```

`findNeighbors` dispatches on `GhostType`. `NONE` returns an empty list. The `GhostType` enum is `com.hellblazer.luciferase.lucien.forest.ghost.GhostType`.

### Direction

`NeighborDetector.Direction` is a six-value enum for the Cartesian half-axes: `POSITIVE_X`, `NEGATIVE_X`, `POSITIVE_Y`, `NEGATIVE_Y`, `POSITIVE_Z`, `NEGATIVE_Z`. It tests whether an element lies on the domain boundary along an axis. It does not describe topological neighbors. A tetrahedron has four triangular faces, so use the find methods for neighbors.

`MortonKey.Direction` is a different enum with 26 values. It is used by `MortonKey.neighbor(Direction)`. Do not mix the two.

### NeighborInfo

```java
public record NeighborInfo<Key extends SpatialKey<Key>>(
    Key neighborKey,
    int ownerRank,
    long treeId,
    boolean isLocal
) {}
```

### findNeighborsWithOwners

Both implementations throw `UnsupportedOperationException`. No partition ownership resolver is wired into either detector. The message refers to bead Luciferase-8neqb. Use the three find methods for single-index work. Distributed ghost wiring goes through `GhostBoundaryDetector`, which takes ownership through `setElementOwner`.

## Morton Neighbor Detector (Octree)

`MortonNeighborDetector(Octree<?, ?> octree)` builds each neighbor key by adding a fixed offset, scaled by the cell size at the element's level, to the decoded grid coordinates. It then re-encodes the result with `MortonCurve.encode`.

- `findFaceNeighbors` uses the face offsets (at most 6 keys).
- `findEdgeNeighbors` uses the face and edge offsets (at most 18 keys).
- `findVertexNeighbors` uses all offsets (at most 26 keys).

A candidate is kept only if each coordinate is in `[0, Constants.MAX_COORD]`. The domain does not wrap, so a cell on the domain edge has no neighbor across it.

`isBoundaryElement(key, direction)` tests the cell's coordinates against the domain limits. For example, `NEGATIVE_X` is true when the x coordinate is 0.

## Tetree Neighbor Detector

`TetreeNeighborDetector(Tetree<?, ?> tetree)` works on the `TetreeKey` of an element. `keyToTet(TetreeKey)` rebuilds the `Tet`. Each face neighbor comes from `Tet.faceNeighbor(face)` over the four faces. A returned neighbor is the non-conforming face neighbor from the SFC connectivity. It can share between zero and three vertices with the element, so do not check neighbors by counting shared vertices.

- `findFaceNeighbors` returns up to 4 keys. The element itself is removed.
- `findEdgeNeighbors` adds the neighbors that share an edge to the face neighbors, and drops duplicates through a set.
- `findVertexNeighbors` adds the neighbors that share a vertex to the edge neighbors.

`isBoundaryElement` takes the min and max coordinates of the tetrahedron's `coordinates()` and compares them with the domain limit `(1 << Constants.getMaxRefinementLevel()) - 1`.

The tetrahedron type numbering follows t8code dtet (see `CLAUDE.md`, "Tet type numbering"). The S0-S5 labels are retired.

## Usage Patterns

### Check occupancy of face neighbors

```java
NeighborDetector<MortonKey> detector = new MortonNeighborDetector(octree);
for (MortonKey neighbor : detector.findFaceNeighbors(key)) {
    if (octree.containsSpatialKey(neighbor)) {
        // neighbor cell is occupied
    } else {
        // empty cell: a candidate for a ghost or a boundary check
    }
}
```

### Find boundary elements

```java
Set<MortonKey> boundaryElements = new HashSet<>();
for (MortonKey key : octree.getSpatialKeys()) {
    if (!detector.getBoundaryDirections(key).isEmpty()) {
        boundaryElements.add(key);
    }
}
```

### Ghost layer

```java
var ghostDetector = new GhostBoundaryDetector<MortonKey, LongEntityID, String>(
    octree, detector, GhostType.FACES, GhostAlgorithm.MINIMAL);
ghostDetector.createGhostLayer();
GhostLayer<MortonKey, LongEntityID, String> layer = ghostDetector.getGhostLayer();
```

`GhostAlgorithm` values are `MINIMAL`, `DEEP_COVERAGE`, `AGGRESSIVE`, `ADAPTIVE` and `CUSTOM`. See [GHOST_API.md](GHOST_API.md).

### Collision candidates

Collect the occupied neighbors of an element, then test only those cells:

```java
List<MortonKey> candidates = detector.findVertexNeighbors(key).stream()
    .filter(octree::containsSpatialKey)
    .toList();
```

## Performance

The tree has no benchmark for the neighbor detectors, so this document gives no timings. Morton detection does a fixed number of offset computations per call. Tetree detection decodes the key to a `Tet` and calls `faceNeighbor` for each face. Its cost grows with the key level. For measured figures, see [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md).

## Thread Safety

Each detector holds a reference to its index and no other mutable state. Results are computed per call. Index modifications still need the index's own synchronization.

## Error Handling

- A null index passed to a constructor throws `NullPointerException`.
- `findNeighborsWithOwners` throws `UnsupportedOperationException`.

## See Also

- [GHOST_API.md](GHOST_API.md): ghost layers that use neighbor detection
- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md): index operations, including `containsSpatialKey` and `getSpatialKeys`
- [COLLISION_DETECTION_API.md](COLLISION_DETECTION_API.md): collision queries
