# Ghost API

**Last Updated**: 2026-12-25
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
manager.publish();                           // on every rank first, then:
manager.initialize(serviceDiscovery);
manager.createDistributedGhostLayer();
manager.synchronizeWithAllProcesses();       // or synchronizeWithProcess(rank)
manager.setAutoSyncEnabled(true);
manager.setSyncInterval(1000);               // milliseconds
manager.shutdown();
```

A synchronization waits 30 seconds by default (`setSyncTimeout`, or a `Duration` passed to a synchronize method) and
cancels the flushes or fetches still out. `synchronizeWithAllProcesses`, `synchronizeWithProcess` and
`updateDistributedGhostLayer(Duration)` return a `SyncOutcome` naming the ranks that timed out or failed, and throw
nothing for that. `initialize`, `createDistributedGhostLayer`, `updateDistributedGhostLayer()`, `synchronizeIfDue` and
the index's `synchronizeDistributedGhosts` return nothing and throw a `CompletionException` when the synchronization was
not complete. An incomplete synchronization is owed (`isSyncOwed`): the next `synchronizeIfDue` runs whatever the sync
interval.

An index with distributed ghosts and auto-sync on (the default) synchronizes after `insertBatch` and
`insertBatchWithSpanning` (outside the stack-based builder and a caller's bulk load), after an `insertAll` of at least the
configured batch size outside a bulk load, and in `finalizeBulkLoading`. It does so when there has been no complete
synchronization for the sync interval (30 seconds) or one is owed. While a rank does not answer, such a call waits the
sync timeout and fails: `insertBatch` and `insertBatchWithSpanning` take the batch out again, and `insertAll` and
`finalizeBulkLoading` throw with everything stored. An `insertAll` that had already failed on an entry throws that
failure, with the synchronization's suppressed in it, and what it stored before that entry stays. The synchronization
stays owed, so every later such call does the same until the rank answers, is removed (`removeDistributedProcess`) or
auto-sync is turned off (`setDistributedGhostAutoSync(false)`). The index sets the timeout with
`setDistributedGhostSyncTimeout`. It keeps both settings, so either can be set before `setupDistributedGhosts` and holds
for a later setup. It has no setting for the interval.

What a synchronization moves depends on the channel. Over a `PublishingGhostChannel`, which `GrpcGhostChannel` is, it
publishes this rank's boundary and fetches each rank's publication. Over a plain `GhostChannel` it queues this rank's
boundary ghosts, as the last local rebuild found them, for each rank and flushes them; a complete outcome then means
every flush succeeded, and what a flush delivers is the channel's.

Ownership is recorded per key: `setElementOwner(key, rank)` and `getElementOwner(key)`. Known processes are added with
`addKnownProcess(rank)` and removed with `removeKnownProcess(rank)`. `getStatistics()` returns a map of counters.

The manager takes a clock through `setClock`.

## Publish and fetch

A synchronization over a `PublishingGhostChannel` has two steps. The rank publishes its own boundary, and then asks each
known rank for that rank's publication and puts it in place of that rank's ghosts in the ghost layer. The ranks agree on
nothing: each takes from each other rank whatever that rank had published when it was asked.

```java
var channel = new GrpcGhostChannel<>(comm, currentRank, treeId, GhostType.FACES);
octree.setGhostType(GhostType.FACES);
octree.setupDistributedGhosts(channel, serializer, LongEntityID.class, currentRank, treeId);
octree.setElementOwner(key, otherRank);      // the cells other ranks own
octree.publishDistributedGhosts();           // on every rank, before the first sync on any
octree.initializeDistributedGhosts(serviceDiscovery);
```

The tree identifier names one distributed tree, so every rank uses the same one for it. A communication manager holds one
publication for each tree identifier.

### What is published, and when

Every synchronization publishes before it fetches, also when this rank knows no other rank. `publish`
(`publishDistributedGhosts` on an index) publishes without fetching. The index is scanned as it is at that moment: for
each local element with a face neighbor that another rank owns, one ghost for each of its entities. The whole set is sent
to every rank that asks; it is not filtered by which rank neighbors which element.

An index holds its read lock while the boundary is read, so a publication is the boundary between two writes. A
`DistributedGhostManager` built directly takes no lock unless it is given one in the constructor.

A publication is not changed after it is made, and the next one takes its place. A fetch that is being answered when that
happens gets the earlier publication whole, and succeeds; the next synchronization takes the newer one. The earlier one is
released when no reply is being built from it. A ghost's position is copied; its content is the object the index holds and
is serialized when a fetch is answered, so content that is changed in place is seen as it then is. `shutdown` withdraws
the publication.

A write to the index does not publish by itself. A rank's publication is as old as its last synchronization or `publish`.

### All or nothing

A fetched publication replaces all of that rank's ghosts in one step, or changes nothing. An element that is no longer in
it is gone, and an empty publication removes them all. The rank keeps the ghosts it had, and is named in the
`SyncOutcome`, when any of these happens:

| What happens | Reported as |
|---|---|
| The rank does not answer within the sync timeout; the fetch is cancelled | `timedOut` |
| The rank does not answer within the request's own deadline, where that ends first | `failed` |
| The rank cannot be reached, or fails while it builds the reply | `failed` |
| The rank has published nothing for the tree | `failed` |
| The reply is larger than this rank accepts | `failed` |
| One element of the reply cannot be read | `failed` |
| The reply is from another rank, or holds a ghost another rank owns | `failed` |
| The publication is older than the one already held | `failed` |

The request deadline is `GhostCommunicationManager.setRequestTimeout`, 30 seconds by default like the sync timeout, so
with both at their defaults a silent rank can be reported either way.

The other ranks' publications are still taken. The calls that return nothing throw a `CompletionException`, and the
synchronization is owed.

A rank that has published nothing is a failure, so ranks that start together publish first: call `publish` on every rank
before the first synchronization on any. Without that, `initialize` throws on a rank whose peers have not published yet.
It has still published its own boundary and taken what the others had published, its synchronization is owed, and the
next `synchronizeIfDue` or `synchronizeDistributedGhosts` after the peers have published succeeds.

### Versions and a restarted rank

Each publication has a version: the time of the communication manager's clock in milliseconds, raised to one more than the
last version where the clock has not passed it. A rank refuses a publication older than the one it holds.

The last version is not kept across a restart. A rank that starts again with its clock behind its earlier versions is
refused by every rank that holds one of them, until its clock passes it. To take it sooner, remove the rank and add it
again (`removeDistributedProcess` and `addDistributedProcess`): removing drops its ghosts and forgets its version. A
client keeps its connection to each rank, so a restarted rank has to come back at the address it had.

### What keeps and drops fetched ghosts

A local rebuild of the ghost layer (`createGhostLayer`, or the rebuild that follows a bulk load) keeps the ghosts that
were fetched, for every rank, since it cannot make them again. They change at the next successful fetch of that rank.
`removeKnownProcess` drops that rank's ghosts, and `shutdown` drops all that were fetched.

### Reply size

A rank's publication is one reply. A client accepts replies of up to 4 MiB
(`GrpcServerHardening.DEFAULT_MAX_INBOUND_MESSAGE_BYTES`), and a larger one fails the whole fetch, with the bound in the
message. With Morton keys and `LongEntityID`s, 4 MiB holds about:

| Content of each ghost | Ghosts in 4 MiB |
|---|---|
| empty | 63,000 |
| 16 bytes | 49,000 |
| 100 bytes | 24,000 |
| 1,000 bytes | 3,900 |

The eleventh argument of the `GhostCommunicationManager` constructor sets the bound of the rank that asks. The server also
refuses a publication of more than 1,000,000 ghosts.

## gRPC transport

`GhostCommunicationManager` is in `lucien-distributed`. It runs a gRPC server for this rank and makes requests to others.

```java
// mutual TLS: the server credentials with the interceptor that verifies each caller, and the client credentials
// that verify each server (build both from a member with FirefliesGrpcSecurity.forMember in the simulation module)
var serverAuth = GrpcCredentialFactory.serverAuth(key, certificate, verifier);
var channelCredentials = GrpcCredentialFactory.mtlsChannel(key, certificate, verifier);

var comm = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
    currentRank, bindAddress, port, contentSerializer, LongEntityID.class, serviceDiscovery,
    serverAuth, channelCredentials);
comm.start();                                // throws IOException
comm.addGhostLayer(treeId, layer);           // answers requests for a tree that has not been published

GhostBatch batch = comm.requestGhosts(targetRank, treeId, GhostType.FACES, ...);
SyncResponse sync = comm.syncGhosts(targetRank, List.of(treeId), GhostType.FACES);
comm.shutdown();
```

The credentials are required: a `null` is refused. For tests and loopback development, plaintext is an explicit opt-out
that logs a warning: pass `GrpcCredentialFactory.ServerAuth.insecure()` and `GrpcCredentialFactory.insecureChannel()`
in place of the two credentials.

The constructor shown has eight arguments. There are three more overloads, with nine, ten and eleven: the ninth is the
server's inbound message size limit in bytes, the tenth the largest rank a request or response may carry, and the eleventh
the largest reply this rank's own requests accept. All four take `serverAuth` and
`channelCredentials`; the constructors that took no credentials were removed. The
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
