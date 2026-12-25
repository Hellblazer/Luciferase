# Distributed Architecture - Luciferase Simulation

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Simulation module maintainers
**Scope**: The `simulation` module's bubble runtime, VON overlay (`von` package), ghost layer, entity migration, committee consensus and Fireflies view tracking, as they exist in the tree at HEAD. Counts were taken on 2026-12-16.

---

## Overview

The simulation module runs a set of mobile bubbles. Each bubble is a spatial region with a position, bounds and a set of neighbor bubbles. Bubbles find neighbors through a k-nearest-neighbor query on a spatial index, not through Voronoi cells. The package name `von` is a legacy name for this overlay (Voronoi Overlay Network).

The code has three layers that are wired into a running bubble and several layers that exist as library components with tests but are not constructed by any production code path:

| Layer | Status at HEAD |
|-------|----------------|
| Bubble runtime and in-process P2P transport (`von.Manager`, `von.Bubble`, `von.LocalServerTransport`) | Wired. `Manager` builds bubbles, sends JOIN and LEAVE messages and broadcasts MOVE through the transport registry. |
| Ghost state with dead reckoning (`ghost.GhostStateManager`, `bubble.BubbleGhostCoordinator`) | Wired. `EnhancedBubble` constructs a `BubbleGhostCoordinator`, which constructs a `GhostStateManager`. |
| Socket transport (`von.transport`, `von.NodeBootstrap`) | `NodeBootstrap` is the production assembly seam for a node. Multi-node operation is not finished. |
| Fireflies view monitoring (`causality.FirefliesViewMonitor`, `von.CrashDetectionCoordinator`) | Library components. Not constructed in `src/main`. `CrashDetectionCoordinator` is meant to turn view changes into `LeaveProtocol.handleCrash` calls. |
| Two-phase entity migration (`distributed.migration.CrossProcessMigration`) | Library component. Constructed only in tests and Javadoc examples. |
| Committee consensus (`consensus.committee.ViewCommitteeConsensus`) | Library component. Not constructed in `src/main`; `TopologyConsensusCoordinator` and `OptimisticMigratorIntegration` refer to it. Not used by `Manager` or `Bubble`. |
| VON join, move and leave protocols (`von.JoinProtocol`, `von.MoveProtocol`, `von.LeaveProtocol`) and `ghost.GhostSyncVONIntegration` | Library components. Not constructed in `src/main`. `Manager` and `Bubble` do not call them. |

Check these facts with `grep -rn "new CrossProcessMigration\|new ViewCommitteeConsensus\|new MoveProtocol\|new JoinProtocol\|new GhostSyncVONIntegration" simulation/src/main`. The result should be empty except for Javadoc.

---

## Table of contents

1. [Components](#components)
2. [Bubble and neighbor discovery](#bubble-and-neighbor-discovery)
3. [Join, move and leave](#join-move-and-leave)
4. [Transport](#transport)
5. [Ghost layer](#ghost-layer)
6. [Entity migration](#entity-migration)
7. [Committee consensus and view stability](#committee-consensus-and-view-stability)
8. [Time and determinism](#time-and-determinism)
9. [Defaults](#defaults)
10. [Known gaps](#known-gaps)

---

## Components

```mermaid
classDiagram
    class Manager {
        +joinAt(Bubble, Point3d) boolean
        +move(Bubble, Point3d) void
        +leave(Bubble) void
        +addEventListener(Consumer~Event~) void
    }
    class EnhancedBubble {
        +ghostCoordinator BubbleGhostCoordinator
    }
    class Bubble {
        +initiateJoin(Point3d) boolean
        +broadcastMove() void
        +broadcastLeave() void
    }
    class Node {
        <<interface>>
        +id() UUID
        +neighbors() Set~UUID~
    }
    class Transport {
        <<interface>>
        +sendToNeighbor(UUID, Message) void
    }
    class LocalServerTransport
    class Registry
    class BubbleGhostCoordinator
    class GhostStateManager
    class CrossProcessMigration
    class ViewCommitteeConsensus
    class FirefliesViewMonitor

    EnhancedBubble <|-- Bubble
    Bubble ..|> Node
    Manager --> Bubble : manages
    Manager --> Registry : uses
    Registry --> LocalServerTransport : creates
    LocalServerTransport ..|> Transport
    Bubble --> Transport : sends through
    EnhancedBubble --> BubbleGhostCoordinator
    BubbleGhostCoordinator --> GhostStateManager
    ViewCommitteeConsensus --> FirefliesViewMonitor
```

Source files:

| Class | File |
|-------|------|
| `Manager` | `simulation/src/main/java/com/hellblazer/luciferase/simulation/von/Manager.java` |
| `Bubble` (VON bubble, implements `Node`) | `.../simulation/von/Bubble.java` |
| `EnhancedBubble` (base class of the VON bubble) | `.../simulation/bubble/EnhancedBubble.java` |
| `LocalServerTransport` and nested `Registry` | `.../simulation/von/LocalServerTransport.java` |
| `BubbleGhostCoordinator` | `.../simulation/bubble/BubbleGhostCoordinator.java` |
| `GhostStateManager` | `.../simulation/ghost/GhostStateManager.java` |
| `CrossProcessMigration` | `.../simulation/distributed/migration/CrossProcessMigration.java` |
| `ViewCommitteeConsensus` | `.../simulation/consensus/committee/ViewCommitteeConsensus.java` |
| `FirefliesViewMonitor` | `.../simulation/causality/FirefliesViewMonitor.java` |

There is a second class named `Bubble` in `simulation/bubble/Bubble.java`. It does not implement `Node`. The VON runtime uses `von.Bubble`.

---

## Bubble and neighbor discovery

`von.Bubble` extends `bubble.EnhancedBubble` and implements `von.Node`. It keeps a map of `NeighborState` records (`nodeId`, `position`, `bounds`, `lastUpdateMs`) keyed by neighbor UUID. Its public operations include `initiateJoin(Point3d)`, `broadcastMove()`, `broadcastMoveAsync()`, `broadcastLeave()`, `addNeighbor(UUID)`, `removeNeighbor(UUID)` and `notifyMove`, `notifyJoin`, `notifyLeave` for incoming notices.

Neighbors come from two sources:

- Spatial queries. `von.MoveProtocol.move` calls `findKNearest(newPosition, 10)` on a `SpatialNeighborIndex`, keeps candidates within the AOI radius, and drops neighbors beyond the AOI radius plus a 10.0 unit buffer. This class is not constructed in `src/main`; its logic is the reference for the behavior.
- Ghost arrivals. `ghost.GhostSyncVONIntegration.onGhostBatchReceived` adds a sender that is not yet a neighbor. This class is also not constructed in `src/main`.

No code path computes a neighbor-consistency ratio. There is no `Manager.calculateNC` method.

---

## Join, move and leave

`Manager.joinAt(bubble, position)` returns `true` for the first bubble. For later bubbles it finds an entry point and sends a `Message.JoinRequest` through the bubble's transport. `Manager.joinAndWait` waits on a `Event.Join` for that bubble, with the caller's timeout.

`Manager.move(bubble, position)` calls `bubble.broadcastMove()`. The position is not applied by `Manager`; the caller updates the bubble first.

`Manager.leave(bubble)` removes the bubble from the registry and the bubble map.

`von.JoinProtocol.join` and `von.LeaveProtocol` implement a more complete protocol: the joiner is routed to the closest bubble, obtains a neighbor list (the acceptor, the bubbles whose centroid is within the AOI radius of the join position, and the bubbles whose bounds overlap its own), establishes neighbor links both ways, and then inserts itself into the spatial index. `MoveProtocol` keeps the same rule as a bubble moves (its constructor rejects an AOI radius other than the index's, which `JoinProtocol` uses) and drops links beyond the AOI radius plus `NEIGHBOR_RETENTION_BUFFER` (10.0 units, so a bubble at the edge of the radius does not link and unlink on every move), so a link made only by overlapping bounds is dropped on the first move if the other centroid is that far away; neighbor consistency counts the bubbles within the AOI radius ([NC_MONITORING_STRATEGY.md](NC_MONITORING_STRATEGY.md)). A bubble's bounds are the box of its entities and a bubble with no entity has none (Luciferase-59ui2). Concurrent joins are serialized with a lock. These protocols are tested directly. They are not used by `Manager`.

Message records in `von.Message` (a sealed interface): `JoinRequest`, `JoinResponse`, `Move`, `Leave`, `GhostSync`, `Ack`, `Query`, `QueryResponse`. Each carries a `timestamp` taken from `MessageFactory` (see [Time and determinism](#time-and-determinism)).

---

## Transport

### In-process transport

`von.LocalServerTransport` implements `von.Transport`. A `LocalServerTransport.Registry` (created with `Registry.create()`) maps bubble UUIDs to transports. `Registry.register(nodeId)` returns a transport. `sendToNeighbor` looks up the target and delivers the message to it; `sendToNeighborAsync` returns a `CompletableFuture<Message.Ack>`. The class has failure-injection hooks (`injectDelay`, `injectPartition`, `injectException`) used by tests.

This transport is the one that `Manager` uses in tests and in single-process runs.

### Socket transport

`von.transport.SocketTransport` implements `von.transport.NetworkTransport`. The same package holds `SocketConnectionManager`, `ConcurrentMemberDirectory` and `ProcessAddress`. `von.NodeBootstrap` (`NodeBootstrap.assemble(...)`) wires a `Manager`, a socket connection manager and the fault subsystem for a node. `von.FirefliesMemberLookup` discovers members from a Fireflies view.

On the wire a message is a 4-byte length (1 to 262144) plus one protobuf `VonEnvelope` (`grpc/src/main/proto/lucien/von.proto`), written and read by `von.transport.VonWire`; there is no Java serialization on the socket. `VonWireConverter` is the single place a frame is accepted: it checks the closed sets of message types and migration subtypes, every UUID, finite numbers, list and string limits and the bubble bounds, and a pre-parse scan bounds list entries and nesting before the parser builds anything. A frame that fails is dropped with its connection. The socket still has no peer authentication or transport security, so `SocketServer` and `SocketConnectionManager` accept loopback addresses only (Luciferase-ah3).

Multi-node operation over sockets is not complete. Check the open beads with `bd list --status open --limit 0` before relying on it.

---

## Ghost layer

`ghost.GhostStateManager` keeps one `GhostState` per ghost entity (the entity, its velocity) and a `DeadReckoningEstimator` from `spatial`. Its main methods are `updateGhost` (authoritative update), `getGhostPosition(entityId, currentTime)` (dead-reckoned position clamped to the bubble bounds through the bounds supplier) and `tick(currentTime)`, which expires stale ghosts.

Ghost lifecycle is in `ghost.GhostLifecycleStateMachine`. The states are `CREATED`, `ACTIVE`, `STALE` and `EXPIRED`:

- `CREATED` to `ACTIVE` on the first update.
- `ACTIVE` to `STALE` when the last update is older than the staleness threshold (default 300 ms).
- `STALE` to `EXPIRED` when the last update is older than the TTL (default 500 ms). Expired ghosts are removed.

`bubble.BubbleGhostCoordinator` constructs `GhostStateManager(boundsSupplier, 1000)`, which caps the ghost count at 1000. It owns a `GhostChannel` and exposes `tickGhosts(currentTime)`.

Dead reckoning extrapolates a position from the last authoritative update and velocity. Clamping keeps the prediction inside the bubble bounds.

---

## Entity migration

`distributed.migration.CrossProcessMigration` implements `AutoCloseable`. Its `migrate(entityId, source, dest)` and `migrate(migrationId, entityId, source, dest)` return a `CompletableFuture<MigrationResult>`. Both bubbles must implement `EntityStoreOperations`; one that does not fails the migration with `NO_ENTITY_STORE` before anything moves. Each migration is a nested `@Entity` class (`CrossProcessMigrationEntity`, a PrimeMover entity) with states `ACQUIRING_LOCK`, `PREPARE`, `COMMIT` and `ABORT`.

Flow:

1. `ACQUIRING_LOCK`: one timed `tryLock` on a per-entity lock. It waits up to `MigrationConfig.maxLockRetries()` x `lockRetryIntervalNs()` (10 x 5 ms = 50 ms by default), and blocks the coordinator's controller event thread while it does, so later migrations wait behind it. Per-entity locks are held in a `ConcurrentHashMap` of `WeakReference<ReentrantLock>`.
2. `PREPARE`: snapshot the whole entity record (position, content, velocity, type, sensing radius, added bucket), write the PREPARE record to the WAL, and remove the entity from the source. A failed removal fails the migration and resolves the PREPARE as ABORT. A removal that throws is checked with `EntityStoreOperations.holding`: HELD resolves as ABORT, NOT_HELD restores the entity, and UNKNOWN (including a store that returns no snapshot) records the transaction ORPHANED and re-adds nothing.
3. `COMMIT`: add the snapshot to the destination. A refused add moves the migration to `ABORT`. An add that throws is checked the same way: HELD completes the migration, NOT_HELD aborts, UNKNOWN records ORPHANED (`ADD_OUTCOME_UNKNOWN`) and restores nothing. Once the add returns true the destination holds the entity and nothing after it may abort; the COMMIT record is written, retried once, and queued if the WAL still refuses it.
4. `ABORT`: add the snapshot back to the source and write ABORT. If the restore fails, the entity is recorded as orphaned (ORPHANED in the WAL) and the rollback failure is counted in `MigrationMetrics`. An `Error` in any phase still releases the lock and completes the future (`INTERNAL_ERROR`, or success if the destination had already acknowledged the add).

PREPARE and COMMIT are each timed against `MigrationConfig.phaseTimeoutMs()`. `totalTimeoutMs()` is an alert: it is checked only when ABORT starts, which logs an error past it and still restores the source, because skipping the restore would lose the entity. It does not fail a migration that succeeds. The failure reasons are listed below.

Idempotency has two parts, both in `IdempotencyStore`. The key (entity, source, destination) guards a migration while it is in flight (`ALREADY_APPLIED` for a second one) and is released on success or failure, so the same entity can migrate between the same pair later. The request id is the caller's: `migrate(migrationId, ...)` joins a repeat of a running id to the first future, returns the stored success of an id that succeeded less than the TTL ago, and runs a new migration for an id that failed or whose success is older than the TTL. A live id used for a different entity, source or destination fails with `REQUEST_ID_REUSED`. `migrate(entityId, source, dest)` generates a fresh id, so it has no retry protection. The default TTL is 5 minutes (`IdempotencyStore()`); `IdempotencyStore(long ttlMs)` sets another. `CrossProcessMigration` calls `IdempotencyStore.cleanup()` on its 60 second maintenance pass, and `setClock` sets the store's clock too.

Ordering: PREPARE removes the entity from the source before COMMIT adds it to the destination. On the normal path the entity is never at both ends at once, which is what the ordering is for. The cost is a window in which it is at neither end. A COMMIT whose destination add succeeds completes the migration even when it runs past `phaseTimeoutMs`, so the entity is not left at both ends. A refused add is repaired by ABORT, which restores the snapshot to the source. If ABORT also fails, the entity is orphaned (see Known gaps).

| Result reason | Cause in `CrossProcessMigration` |
|---------------|-----------------------------------|
| `ALREADY_MIGRATING` | The entity's lock was still held after the timed wait (`maxLockRetries` x `lockRetryIntervalNs`), so another migration of the same entity is running or a caller holds the entity. |
| `ALREADY_APPLIED` | The idempotency store reported a duplicate token when the call was checked. |
| `UNREACHABLE` | The destination reference is null (`DESTINATION_NULL`), or it implements `EntityStoreOperations` and reports `isReachable() == false` (`DESTINATION_UNREACHABLE`). |
| `WAL_PREPARE_FAILED` | The WAL could not record PREPARE. This is checked before the removal, so the entity was not removed and nothing needs rollback. |
| `NO_ENTITY_STORE` | The source or the destination does not implement `EntityStoreOperations`. Nothing moved. |
| `REQUEST_ID_REUSED` | The request id is live and belongs to a different migration. |
| `WAL_UNRESOLVED` | An earlier migration of this entity left a WAL resolution record unwritten and the WAL still refuses it. The entity did not move. |
| `INTERNAL_ERROR` | An `Error` stopped a phase. The lock is released; an entity that may have left the source is recorded ORPHANED. |
| `PREPARE_FAILED` | The source reported that removal failed, or PREPARE threw. If the throw came after the removal, the entity is restored, or recorded ORPHANED when the source cannot say whether it still holds it. |
| `TIMEOUT` | Removal took longer than `phaseTimeoutMs` (metric `PREPARE_TIMEOUT`). The entity removed by that PREPARE is restored to the source and ABORT is written. If the restore fails, the migration is logged as critical and the transaction is recorded ORPHANED. |
| `COMMIT_FAILED` | The add to the destination reported failure, or threw and the destination does not hold the entity, or threw and could not say (ORPHANED, nothing restored). |
| `COMMIT_TIMEOUT` | The add was refused, and it returned after `phaseTimeoutMs`. ABORT then restores the source. An add that succeeded is a completed migration even when late, so it does not produce this reason. |
| `ROLLBACK_FAILED` | ABORT could not restore the source. The entity is recorded as orphaned. |

Phase times are measured after each phase returns, so a slow phase is only detected when it finishes. With the defaults, a refused COMMIT that returns after 100 ms ends as `COMMIT_TIMEOUT`, and ABORT restores the source. `MigrationConfig` requires `totalTimeoutMs >= 3 × phaseTimeoutMs`.

### WAL resolution and recovery

With a `MigrationLogPersistence` wired, every migration that wrote a PREPARE record ends in one resolution record: COMMIT (entity at the destination), ABORT (at the source), ORPHANED (possibly in no bubble, for an operator) or SUPERSEDED (written by recovery when the entity has moved on). Endings before PREPARE write nothing: `NO_ENTITY_STORE`, `UNREACHABLE`, `ALREADY_APPLIED`, `WAL_PREPARE_FAILED`, `WAL_UNRESOLVED` and `ALREADY_MIGRATING`. Without a WAL nothing is written at all. A record the WAL refuses is queued in `CrossProcessMigration` (`getUnresolvedWalEntities()`, `getPendingWalRecords()`). It is retried before the entity migrates again, on every maintenance pass and before recovery reads the WAL.

`MigrationRecovery` settles the transactions that still have only a PREPARE. For each one it asks the coordinator to hold the entity (a migration in flight is left alone, `IN_FLIGHT`, and is not counted as stuck), takes the mutation locks of every local bubble in the stores map (not only the source and destination) in ascending bubble-id order, and asks every local store `holding(entityId)`. The WAL write that settles the transaction is an fsync'd append and happens inside that hold, so store operations on those bubbles wait for it. A transaction whose resolution was written between the WAL read and the hold (by a migration, an operator or an overlapping pass) is skipped (`ALREADY_RESOLVED`). `recover` and `retryOrphaned` share one lock, so two passes never act on the same transaction at once. A store that cannot answer, or whose answer is UNKNOWN, leaves the transaction open and nothing is written. Two holders record ORPHANED. One holder gives COMMIT (the destination), ABORT (the source) or SUPERSEDED (another bubble). No holder rebuilds the entity from the PREPARE record's snapshot into the source and records ABORT, or ORPHANED when that fails. One bad record does not stop the others. `loadResolutions()` returns the last resolution per transaction. Recovery asks only bubbles in this process. `CrossProcessMigration.enableRecovery(stores, maxPerPass)` puts it on the 60 second maintenance pass, beside the WAL retry and `IdempotencyStore.cleanup()`: each pass looks at no more than `maxPerPass` open and `maxPerPass` orphaned transactions, starting where the last pass stopped, and sets `MigrationMetrics.getRecoveryEscalated()` to the number of distinct transactions it looked at and could not settle (a transaction in flight is counted by `getRecoveryInFlight()` instead; a pass that could not read the WAL sets `isRecoveryPassFailed()` and leaves the counts as they were). Without that call nothing runs recovery on a schedule.

The WAL is read once per pass, and the read covers the whole file: it has no compaction, so "bounded per pass" bounds the transactions processed, not the I/O. A record write waits for a read in progress, so a migration's WAL write can wait behind a pass that is scanning the file. A pass that finds nothing logs at DEBUG.

A transaction with a bubble in another process cannot be settled here, and it is not guessed. It stays open in the WAL, nothing is written, and it is reported on each pass that reaches it (with no more stuck transactions than `maxPerPass`, that is every pass): a WARN line from `MigrationRecovery` per transaction (`Recovery: transaction <txn> entity <id> left open: no entity store in this process for ... bubble <uuid>`), one WARN line from `CrossProcessMigration` per pass (`Migration recovery: <n> transaction(s) need attention ...`), and the gauge above (a non-zero gauge means that many distinct transactions were looked at, not settled and not in flight on the last pass that read the WAL). It is resolved by hosting that bubble's store in this process (the stores supplier names it; the next pass settles the transaction), or by checking the other process by hand and writing the resolution with `MigrationLogPersistence.recordCommit` or `recordAbort`; the gauge returns to zero on the pass after that.

Entity store operations of a migration (PREPARE remove, COMMIT add, restore, the holder probes) run under the mutation locks of the source and destination bubbles that are in this process; recovery's rebuild and holder probes run under the locks of every local bubble in its stores map. Locks are taken in ascending bubble-id order (`MutationLocks`, through `EntityStoreOperations.mutationScope()`), so a topology change or a grid move of the same entity cannot interleave with them. A migration waits a bounded time for its per-entity lock (`maxLockRetries` x `lockRetryIntervalNs`), holding no bubble lock while it waits; `tryHold` only tries it.

Nothing in `src/main` constructs `CrossProcessMigration`, `MigrationLogPersistence`, `LocalBubbleReference`, `DistributedBubbleNode` or `IdempotencyStore`. The causality package's `MigrationCoordinator` talks to it through the `CrossProcessMigrationProtocol` seam, so it can be wired later without change.

---

## Committee consensus and view stability

The committee exists to stop conflicting migration decisions for one entity. In the case it guards against, node A decides to move entity E to B while node C, working from a different view or clock, decides to move E to C. Without a vote, both decisions can reach the migration path, and the nodes disagree about where E is. The design is a vote over each proposal before 2PC runs. It assumes that nodes can be faulty as well as slow: clock skew, a partition that gives two nodes different ownership claims, a buggy proposer, or a race between two migrations of one entity. The code's protections against those are:

- `validateProposal` rejects malformed proposals: a null or malformed entity ID, a missing source or target, source equal to target, or a null proposal ID.
- The committee comes from `bftSubset`, so its size is set by the Fireflies tolerance level rather than by the proposer.
- `CommitteeBallotBox` counts one vote per voter. A repeated vote from one member is ignored, so one member cannot reach quorum alone.
- The view ID is checked before and after the vote, so a proposal from an old view is not executed.

`consensus.committee.ViewCommitteeConsensus.requestConsensus(MigrationProposal)` does the following:

1. Validates the proposal (`validateProposal`). An invalid proposal returns `false`.
2. Compares the proposal's `viewId` with the current view. A stale view returns `false`.
3. Selects the committee with `ViewCommitteeSelector.selectCommittee(viewId)`, which calls `DynamicContext.bftSubset(viewId)` on the Fireflies context. The committee size comes from that context, not from a table in this document.
4. Runs a vote through `CommitteeVotingProtocol`, which detects quorum. The voting timeout defaults to 5 seconds (`CommitteeConfig`).
5. Checks the view again before returning `true`. A view change in between returns `false`.

`onViewChange(newViewId)` fails pending proposals.

`causality.FirefliesViewMonitor` tracks view changes from a `MembershipView`. `onTick(simulationTime)` counts ticks since the last change. `isViewStable()` is true once the count reaches the threshold. The default threshold is 30 ticks. Callers can pass another threshold.

---

## Time and determinism

The `Clock` interface is in the `common` module: `common/src/main/java/com/hellblazer/luciferase/common/time/Clock.java`. It has `currentTimeMillis()`, a default `nanoTime()`, `Clock.system()` and `Clock.fixed(long)`. The clock from `Clock.fixed` throws `UnsupportedOperationException` from `nanoTime()`, so elapsed-time code needs a `TestClock` or the system clock.

The test clock is `TestClock` in `common/src/test/java/com/hellblazer/luciferase/common/time/TestClock.java`, shared through the `common` test-jar. It is a test source, not a production class.

`von.MessageFactory` takes a `Clock` in its constructor and stamps messages with its time. `MessageFactory.system()` uses `Clock.system()`. `Manager` builds its factory from the clock it is given.

`IdempotencyStore` and `GhostStateManager` hold a `Clock` field that defaults to `Clock.system()` and can be replaced with `setClock`. `CrossProcessMigration` also exposes `setClock`.

---

## Defaults

Values from the code at HEAD:

| Name | Value | Where |
|------|-------|-------|
| Ghost TTL | 500 ms | `GhostLifecycleStateMachine` (`DEFAULT_TTL_MS`) |
| Ghost staleness threshold | 300 ms | `GhostLifecycleStateMachine.DEFAULT_STALENESS_THRESHOLD_MS` |
| Ghost cap per bubble | 1000 | `BubbleGhostCoordinator` |
| k for neighbor discovery | 10 | `MoveProtocol.move` |
| AOI buffer | 10.0 units | `MoveProtocol.move` |
| Migration phase timeout | 100 ms (`defaults()`) | `MigrationConfig` |
| Migration total timeout | 300 ms (`defaults()`) | `MigrationConfig` |
| Idempotency token TTL | 5 minutes | `IdempotencyStore` |
| View stability threshold | 30 ticks | `FirefliesViewMonitor` |
| Committee voting timeout | 5 s | `CommitteeConfig` |

`MigrationConfig` also has `forHighLatency()` (500 ms phase, 1500 ms total) and `forLowLatency()` (50 ms phase, 150 ms total).

---

## Known gaps

- `CrossProcessMigration`, `ViewCommitteeConsensus`, `MoveProtocol`, `JoinProtocol`, `LeaveProtocol` and `GhostSyncVONIntegration` are not wired into the bubble runtime. Their tests exercise them directly.
- The 2PC protocol has no production caller, so "migration with exactly-once semantics" describes the library component only.
- Orphaned entities (a failed rollback, or an unknown remove or add outcome) are kept in memory, reported by `CrossProcessMigration.getOrphanedEntities()` and recorded ORPHANED in the WAL. `MigrationRecovery.retryOrphaned()` tries them again, on the maintenance pass once `enableRecovery` is called. Nothing reconciles a transaction whose bubbles are in another process; it is reported on each pass that reaches it until an operator resolves it (see above). `retryOrphaned` cannot tell a lost entity from one that despawned after the orphaning once the process has restarted, because `BubbleEntityStore` is in memory and does not survive it.
- `MultiDirectionalMigration` (grid moves) commits as take-then-put under both bubbles' mutation locks. If the rollback of a refused move also fails (the source refuses its own entity back, or the target take succeeds and the source put throws), the entity is declared lost: the full record is logged at error, its velocity and cooldown entries are removed, and the id is returned in `PassResult.lostEntities()` and `getLostEntities()`. That class keeps no `EntityAccountant`; the velocity map and cooldowns are its books.
- ABORT never removes an entity from the destination. A COMMIT whose add succeeds is a completed migration even if it returns after `phaseTimeoutMs`, so no rollback runs for it.
- A PREPARE timeout restores the entity and writes ABORT. If the WAL refuses the record, the queued record is written by the next retry; until then the PREPARE is open in the WAL.
- gRPC code exists in this module (`distributed/network/GrpcBubbleNetworkChannel.java`, `consensus/committee/CommitteeServiceImpl.java`), but the bubble runtime in `von` does not use it. `SocketTransport` is the transport `NodeBootstrap` wires.

---

## Related documentation

- [H3_DETERMINISM_EPIC.md](H3_DETERMINISM_EPIC.md): Clock injection for deterministic tests.
- [TESTING_PATTERNS.md](TESTING_PATTERNS.md): Testing practice in this module.
- [ADR_001_MIGRATION_CONSENSUS_ARCHITECTURE.md](ADR_001_MIGRATION_CONSENSUS_ARCHITECTURE.md): Migration and consensus design record.
- [GHOST_LAYER_CONSOLIDATION.md](GHOST_LAYER_CONSOLIDATION.md): Ghost layer implementation details.
