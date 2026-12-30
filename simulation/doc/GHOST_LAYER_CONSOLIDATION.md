# Ghost Layer: Boundary Synchronization for Mobile Bubbles

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Simulation module maintainers

**Note**: For the place of the ghost layer in the distributed design, see [ARCHITECTURE_DISTRIBUTED.md § Ghost layer](ARCHITECTURE_DISTRIBUTED.md#ghost-layer). This document covers the implementation.

---

## Summary

Ghost entities are copies of entities near a bubble boundary, held by the neighboring bubble. They let a neighbor render or hand off an entity without asking the owner for its state on every frame. The owner bubble stays authoritative.

---

## Classes

| Class | Package | Role |
|-------|---------|------|
| `GhostStateManager` | `ghost` | Holds ghost state (entity, velocity, timestamp), extrapolates positions, expires ghosts. Capped at `maxGhosts`. |
| `GhostLifecycleStateMachine` | `ghost` | Tracks the `CREATED`, `ACTIVE`, `STALE`, `EXPIRED` states for each ghost. |
| `GhostBoundarySync` | `ghost` | Batches ghosts into time buckets and enforces the per-neighbor memory limit. Used by `GridGhostSyncAdapter` and `TetreeGhostSyncAdapter`. |
| `GhostSyncVONIntegration` | `ghost` | Adds VON neighbors when ghosts arrive. Not constructed in `src/main` (see the architecture document). |
| `BubbleGhostCoordinator` | `bubble` | Owns a `GhostChannel` and a `GhostStateManager` for one bubble. `EnhancedBubble` constructs it. |
| `EntityUpdateEvent` | `events` | The update passed to `GhostStateManager.updateGhost`. |

---

## Ghost state

`GhostStateManager` has two constructors: one takes a fixed `BubbleBounds`, the other a `Supplier<BubbleBounds>`. The supplier form re-reads the bounds on every clamp, so extrapolated positions follow the current bounds after a bubble moves. `BubbleGhostCoordinator` uses the supplier form with a limit of 1000 ghosts.

Per ghost, the manager stores the entity, its velocity and the time of the last update. Its main methods are:

- `updateGhost(UUID sourceBubbleId, EntityUpdateEvent event)`: records an authoritative update. It creates the lifecycle entry on the first update and feeds the dead reckoning estimator.
- `getGhostPosition(StringEntityID entityId, long currentTime)`: returns the extrapolated position, clamped to the bounds.
- `tick(long currentTime)`: moves ghosts to `EXPIRED` and removes them.
- `isStale(entityId, currentTime)`, `getActiveGhosts()`, `getGhost(entityId)`, `getGhostVelocity(entityId)`, `removeGhost(entityId)`, `getActiveGhostCount()`.

The clock is injectable with `setClock`. It defaults to `Clock.system()`.

---

## Lifecycle

`GhostLifecycleStateMachine` has four states:

- `CREATED`: the entry exists but has not had an update.
- `ACTIVE`: the entry has had an update.
- `STALE`: the last update is older than the staleness threshold, 300 ms (`DEFAULT_STALENESS_THRESHOLD_MS`).
- `EXPIRED`: the last update is older than the TTL, 500 ms (`DEFAULT_TTL_MS`). `tick` removes the ghost.

The staleness threshold is below the TTL, so `STALE` is a warning state that lasts from 300 ms to 500 ms.

---

## Dead reckoning

`spatial.DeadReckoningEstimator` extrapolates from the last authoritative position and velocity:

```
predictedPosition = lastKnownPosition + velocity × (currentTime - lastUpdateTime)
```

When an update disagrees with the previous estimate, `getGhostPosition` does not jump to the new one. It returns the estimate less a pending correction, which `tick` consumes one frame at a time. Each frame takes 5% of the velocity, or the remainder divided by the frames left if that is more, so a correction is finished within 30 frames (`MAX_CORRECTION_FRAMES`) of the last update that increased the error, at any speed, a ghost at rest included. An update that agrees with the estimate or leaves less to correct keeps the count, and an increase of 1 mm or less counts as none. A larger error restarts the count but never takes a smaller step than the correction under way was taking. An error smaller than 5% of the velocity is applied in a single frame. An error larger than 1.5 x speed units therefore moves more than 5% of the velocity per frame, and no frame moves more than the greatest of 5% of the velocity, error / 30 and the step of the correction a restart replaced. Reading a position changes nothing. `getGhostEstimate` returns the estimate without the correction.

The result of `getGhostPosition` is clamped to the bounds; the estimate is not. `GhostStateManager.clampToBounds` converts the point to the bubble's RDGCS basis with `BubbleBounds`, clamps each coordinate to the bounds, and converts back. A point that is already inside the bounds is returned unchanged.

Accuracy of the prediction has not been measured in this tree.

---

## Synchronization

Ghost updates are batched into buckets. `config.SimulationConfig` defines the bucket interval (`bucket.interval.ms`, default 100 ms) and the ghost TTL (`ghost.ttl.ms`, default 500 ms). `GhostBoundarySync` groups entities by neighbor region and sends one batch per bucket boundary. The memory limit is `ghost.memory.limit` (default 1000 ghosts per neighbor).
Messages go over the bubble's transport. `EntityUpdateEvent` carries the entity update.

---

## Neighbors from ghosts

`GhostSyncVONIntegration.onGhostBatchReceived(UUID fromBubbleId)` adds the sender as a VON neighbor when it is not already one, and registers it with the ghost manager. `onVONMove` and `onVONJoin` add boundary neighbors found with a spatial query. These methods are tested in `GhostSyncVONIntegrationTest` but are not constructed by production code in `src/main`.

---

## Migration and ghosts

A ghost is a copy, not the owner. When an entity crosses a boundary, the destination holds a ghost before the transfer, so the transfer can make the ghost the local copy. The transfer itself is the two-phase protocol in `distributed.migration.CrossProcessMigration`, which is a library component (see the architecture document).

Ghosts and migration differ in purpose: ghost sync keeps copies current, and migration moves ownership.

---

## Configuration

| Property | Default | Source |
|----------|---------|--------|
| `ghost.ttl.ms` | 500 | `SimulationConfig.DEFAULT_GHOST_TTL_MS` |
| `ghost.memory.limit` | 1000 | `SimulationConfig.DEFAULT_GHOST_MEMORY_LIMIT` |
| `bucket.interval.ms` | 100 | `SimulationConfig.DEFAULT_BUCKET_INTERVAL_MS` |

These are read by `SimulationConfig` from a `Properties` object. The table above lists the defaults at HEAD. No `GHOST_ENABLED` setting exists in the tree.

---

## Tests

- `simulation/src/test/java/com/hellblazer/luciferase/simulation/ghost/GhostStateManagerTest.java`: lifecycle and dead reckoning.
- `simulation/src/test/java/com/hellblazer/luciferase/simulation/ghost/GhostSyncVONIntegrationTest.java`: neighbor discovery from ghosts.
- `simulation/src/test/java/com/hellblazer/luciferase/simulation/ghost/GhostLifecycleStateMachineTest.java`: state transitions.
- `lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/TetrahedralForestE2ETest.java`: a forest-level test in the `lucien` module, not in `simulation`.

---

## Related documentation

- [ARCHITECTURE_DISTRIBUTED.md](ARCHITECTURE_DISTRIBUTED.md): the distributed design.
