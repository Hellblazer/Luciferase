# Simulation Module

**Last Updated**: 2026-12-16
**Status**: Active. Bubbles, ghost layer, migration and the von overlay are implemented. Multi-node productionization is not finished; see the open beads (`bd list --status open --limit 0`).

Distributed animation framework for 3D spatial systems with causal consistency. Built on PrimeMover discrete event simulation with Tetree spatial indexing (from the lucien module).

Counts as of 2026-12-16, from the tree: 321 main Java files in 36 package directories under `src/main/java`; 454 test Java files under `src/test/java`; 6 files under `src/integration-test`.

For the event-driven design, see [Distributed simulation architecture](doc/DISTRIBUTED_SIMULATION_ARCHITECTURE.md). It follows one animal across a region boundary and through recovery, and distinguishes the running paths from the planned integration.

## Features

### Simulation Bubbles

The animation is split into consistency regions called bubbles. The wired runtime is `von.Manager` and `von.Bubble`, with the in-process transport; `EnhancedBubble` builds a `BubbleGhostCoordinator` for ghost state. See [doc/ARCHITECTURE_DISTRIBUTED.md](doc/ARCHITECTURE_DISTRIBUTED.md) for which components are wired.

The following classes have tests and no construction site in `src/main/java`. They are library components, not part of the running bubble runtime:

- `scheduling.BucketScheduler` (time bucket coordination) and `scheduling.CausalRollback` (bounded rollback). `BucketScheduler` takes a `CausalRollback` in its constructor, so the two are only used together by tests.
- `causality.EventReprocessor` (bounded lookahead queue for out-of-order events).
- `topology.TopologyConsensusCoordinator` (topology change proposals).
- `bubble.BubbleDynamicsManager` (entity clustering and bubble management).

The intended consistency model is causal consistency within the interaction range and eventual consistency across bubbles. The rollback and scheduler classes above are the planned mechanisms for it. They are not wired into the runtime yet.

### Core Animation Framework

Frame-rate controlled animation loop using PrimeMover discrete event simulation. `VolumeAnimator` runs its frame loop at 100 frames per second (`new AnimationFrame(100)`).

```java
var animator = new VolumeAnimator("scene");
animator.start(); // Starts the RealTimeController frame loop

// Track an entity; the returned Cursor is backed by a Tetree
Cursor cursor = animator.track(new Point3f(x, y, z));
cursor.moveTo(newPosition);
animator.close();
```

`VolumeAnimator` builds its index as a Tetree with 16 entities per node and max depth 21. It supports several entities per spatial location and reports frame statistics through `VolumeAnimator.AnimationFrame`. It owns a PrimeMover `RealTimeController`. `close()` must be called on the thread that called `start()`, because the Kairos binding is thread-local.

### Entity Interfaces

- `spatial.Cursor` provides `getLocation()`, `moveBy`, `moveTo` and neighbor queries, and is backed by the spatial index.

### Saving and Loading a World

`PredatorPreyGridSimulation.save(folder)` writes the whole world between two ticks: every entity with its state, every bubble with its cell and identifier, the tick, the settings and the population counts. `PredatorPreyGridSimulation.load(folder)` goes on from there. A loaded run is the saved run bit for bit, as long as the behaviour code is the same.

A save is a folder with a manifest (`world.pb`, written last) and a part (`part-0.pb`); the format is in `grpc/src/main/proto/lucien/world.proto`. Loading checks the format number, checksums and counts, and refuses a save that is damaged, unfinished or of another format. Only this one-process simulation can be saved; a world on several nodes cannot yet.

The demo saves when it stops with `-Dpredatorprey.save=<folder>` and goes on from a save with `-Dpredatorprey.load=<folder>`.

### Deterministic Testing

Clock injection lets tests control time. The `Clock` interface lives in the `common` module (`com.hellblazer.luciferase.common.time.Clock`). `Clock.system()` delegates to the system clock; `Clock.fixed(long)` does not support `nanoTime()`.

```java
// Test clock: com.hellblazer.luciferase.common.time.TestClock, from the common test-jar
var testClock = new TestClock(1000L);   // T=1000ms
var migration = new CrossProcessMigration(dedup, metrics);
migration.setClock(testClock);

testClock.advance(500);                 // T=1500ms
```

No raw `System.currentTimeMillis()` or `System.nanoTime()` call remains in `src/main/java` outside comments. Checked with grep on 2026-12-23.

**See**: [H3_DETERMINISM_EPIC.md](doc/H3_DETERMINISM_EPIC.md) for the conversion work.

## Architecture

**See Complete Documentation**:

- [doc/ARCHITECTURE_DISTRIBUTED.md](doc/ARCHITECTURE_DISTRIBUTED.md): distributed architecture, with the wired and library-only components listed
- [doc/H3_DETERMINISM_EPIC.md](doc/H3_DETERMINISM_EPIC.md): deterministic testing architecture
- [doc/TESTING_PATTERNS.md](doc/TESTING_PATTERNS.md): testing practices

**Key Concepts**:

- Simulation bubble: a connected component of interacting entities.
- Causal consistency: the design target for ordering within the interaction range. The rollback mechanism (`CausalRollback`) is not wired yet.
- Ghost layer: boundary entity synchronization. It uses Lucien's `GhostBoundaryDetector` and `GhostCoordinator` (`lucien`, package `forest.ghost`), with `GhostBoundarySync` and `GhostLayerHealth` in this module.
- Bucket scheduler: time-based coordination for the animation. `BucketScheduler` is a library component (see Simulation Bubbles).
- Clock interface: deterministic time control for testing.

## Packages

Main source packages (under `com.hellblazer.luciferase.simulation`): `animation`, `behavior`, `bubble`, `causality`, `config`, `consensus`, `delos` (Fireflies membership), `distributed` (grid, integration, migration, network), `entity`, `events`, `examples`, `ghost`, `lifecycle`, `metrics`, `persistence`, `scheduling`, `spatial`, `tick`, `topology`, `tumbler`, `viz`, and `von`. The `von` package is the Voronoi overlay network. It is a package in this module, not a separate module.

## Dependencies

- PrimeMover 1.3.0: discrete event simulation (`RealTimeController`, `Kronos`, `@Entity`).
- Lucien: `Tetree` spatial indexing, the `GhostBoundaryDetector` and `GhostCoordinator` ghost layer, and `Forest` multi-tree support.
- common: the `Clock` interface.

## Usage

```bash
# Run all simulation tests
mvn test -pl simulation

# Run bubble and scheduler tests only (name patterns)
mvn test -pl simulation -Dtest=*Bucket*,*Bubble*
```

Single test: `mvn test -pl simulation -Dtest=ClassName`.

## Performance Targets

These are design targets. This document has no measurements for them. The bucket and rollback targets refer to classes that are not wired into the runtime.

- Bucket processing: under 100 ms per time bucket.
- Rollback window: 100-200 ms (2 buckets).
- Ghost sync: sub-frame boundary synchronization.

For measured figures see the performance documents under `doc/`.

## License

AGPL v3.0
