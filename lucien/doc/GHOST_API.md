# Ghost API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

A ghost layer holds copies of elements that sit on the boundary of a neighboring partition, so that queries near a partition
edge can see entities owned elsewhere. The local classes are in `lucien/src/main/java/.../lucien/forest/ghost`. The gRPC
transport and its client are in the `lucien-distributed` module, under `forest/ghost/grpc`.

## Classes

| Class | Module | Role |
| ----- | ------ | ---- |
| `GhostLayer<Key, ID, Content>` | lucien | Stores ghost elements and remote elements, indexed by spatial key and by remote rank |
| `GhostElement` | lucien | One ghost: spatial key, entity ID, content, owner rank |
| `GhostType` | lucien | Which boundary elements to copy: `NONE`, `FACES`, `EDGES`, `VERTICES` |
| `GhostAlgorithm` | lucien | How to choose ghosts: `MINIMAL`, `DEEP_COVERAGE`, `AGGRESSIVE`, `ADAPTIVE` |
| `GhostCoordinator` | lucien | Creates and updates the ghost layer for one index |
| `DistributedGhostManager` | lucien | Keeps ghost layers in sync with other processes |
| `GhostChannel`, `GhostExchange` | lucien | Transport abstraction used by the distributed manager |
| `ServiceDiscovery` | lucien | Maps a process rank to its endpoint |
| `ContentSerializer` | lucien | Converts content to bytes for transfer |
| `GhostCommunicationManager` | lucien-distributed | gRPC server and client for ghost requests and syncs |
| `SimpleServiceDiscovery` | lucien-distributed | A `ServiceDiscovery` implementation |

## Single-process ghost layer

`GhostCoordinator` builds the local layer. It is constructed from a `SpatialIndexCore`, a `KnnProvider` and the index facade.

```java
coordinator.setGhostType(GhostType.FACES);
coordinator.setGhostCreationAlgorithm(GhostAlgorithm.MINIMAL);
coordinator.createGhostLayer();
coordinator.updateGhostLayer();

GhostLayer<MortonKey, LongEntityID, String> layer = coordinator.getGhostLayer();
List<LongEntityID> withGhosts = coordinator.findEntitiesIncludingGhosts(key);
```

`triggerGhostUpdateAfterBulkInsert()` and `triggerGhostUpdateAfterAdaptation()` rebuild the layer after those operations.

`GhostLayer` is filled by hand or by the coordinator:

```java
var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
layer.addGhostElement(element);
layer.removeGhostElementsAt(key);
layer.getGhostElementsInRange(fromKey, toKey);
layer.getRemoteRanks();
```

## Distributed ghost layer

`DistributedGhostManager` holds the sync logic. Its constructor takes a `SpatialIndex`, a `GhostChannel` and a
`GhostBoundaryDetector`. `initialize(ServiceDiscovery)` is the setup call that connects it to the other ranks.

```java
manager.initialize(serviceDiscovery);
manager.createDistributedGhostLayer();
manager.synchronizeWithAllProcesses();       // or synchronizeWithProcess(rank)
manager.setAutoSyncEnabled(true);
manager.setSyncInterval(1000);               // milliseconds
manager.shutdown();
```

Ownership is recorded per key: `setElementOwner(key, rank)` and `getElementOwner(key)`. Known processes are added with
`addKnownProcess(rank)` and removed with `removeKnownProcess(rank)`. `getStatistics()` returns a map of counters.

The manager takes a clock through `setClock`.

## gRPC transport

`GhostCommunicationManager` is in `lucien-distributed`. It runs a gRPC server for this rank and makes requests to others.

```java
var comm = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
    currentRank, bindAddress, port, contentSerializer, LongEntityID.class, serviceDiscovery);
comm.start();                                // throws IOException
comm.addGhostLayer(treeId, layer);

GhostBatch batch = comm.requestGhosts(targetRank, treeId, GhostType.FACES, ...);
SyncResponse sync = comm.syncGhosts(targetRank, List.of(treeId), GhostType.FACES);
comm.shutdown();
```

The constructor shown is the six-argument form. There are two more overloads that add parameters; see the source. The
`requestGhostsAsync` method returns a `CompletableFuture<GhostBatch>`. `getRemoteStats(rank)` and `getLocalStats()`
report statistics.

Endpoints come from a `ServiceDiscovery`: `getEndpoint(rank)`, `registerEndpoint(rank, endpoint)`, `getAllEndpoints()`.

## Content serialization

Ghost content crosses the network as bytes. Implement `ContentSerializer<Content>`:

```java
public interface ContentSerializer<Content> {
    byte[] serialize(Content content) throws SerializationException;
    Content deserialize(byte[] bytes) throws SerializationException;
    String getContentType();
}
```

Pass the serializer to the constructor of `GhostCommunicationManager`, `GhostServiceClient` or `GhostExchangeServiceImpl`
(all in `lucien-distributed`). There is no registry: each component holds the one serializer it was given.

## Tests

Ghost tests are under `lucien/src/test/java/.../forest/ghost` and in `lucien-distributed/src/test`. Run
`rg -l Ghost lucien/src/test lucien-distributed/src/test` for the current list.

## See also

- [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md)
- [FAULT_TOLERANCE.md](FAULT_TOLERANCE.md)
- [GHOST_LAYER_PERFORMANCE_ANALYSIS.md](GHOST_LAYER_PERFORMANCE_ANALYSIS.md)
