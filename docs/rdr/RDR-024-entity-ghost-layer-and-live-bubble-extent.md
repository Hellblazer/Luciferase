---
title: "Entity Ghost Layer and Live Bubble Extent for the Bubble Grid"
id: RDR-024
type: Architecture
status: draft
priority: high
author: self
reviewed-by: self
created: 2026-12-19
related_issues: [Luciferase-rfxk9, Luciferase-1ln8r, Luciferase-pq144, Luciferase-59ui2, Luciferase-1510l]
---

# RDR-024: Entity Ghost Layer and Live Bubble Extent for the Bubble Grid

> Revise during planning; lock at implementation.
> If wrong, abandon code and iterate RDR.

## Problem Statement

The simulation module divides space into bubbles. A bubble is one unit of
ownership and computation: it holds a set of entities, runs their behaviour,
and is meant to be able to run on its own host. Today a bubble is one leaf cell
(a tetrahedron) of a Tetree partition, and it owns every entity inside that
cell.

An entity's behaviour decides its next move from the entities it can sense
within a radius. A bubble that may live on its own host can only use what it
holds. So for an entity near a cell face to behave correctly, the bubble on the
other side must hold a copy of it. That copy is a ghost: a read-only replica of
an entity owned by another bubble.

No ghost reaches any behaviour today, and none ever has. The repository holds
three partly built generations of ghost code, written between 2026-01-04 and
2026-01-11. None of them is connected end to end. The original work item for
this, "Inc 6: Ghost Layer - Cross-Bubble Perception" (bead `Luciferase-x7fw`,
goal "flocking works across boundary"), was closed as restructured and never
built. The reference video of 2026-01-16 shows flocks that look continuous only
because its six cells were large enough to hold most flocks whole.

The owner confirmed the intent on 2026-12-19 and asked for the intent to be
repaired, not the existing pieces patched together.

### Enumerated gaps to close

#### Gap 1: Behaviours cannot sense across a cell face

`PreyBehavior` and `PackHuntingBehavior` find neighbours through
`EnhancedBubble.queryRange` and `EnhancedBubble.kNearestNeighbors`. Both read
only the bubble's own entity store. Measured on the current demo: a prey's
own-cell query at its radius of 42 returns 173 entities on average, and 506 are
actually in range. A flock that straddles a face behaves as two flocks.

#### Gap 2: No ghost is ever sent

Every `EnhancedBubble` constructs a `BubbleGhostCoordinator` and a
`GhostStateManager` with a channel receive handler. Nothing in `src/main` sends
on the channel. The one class that computes which entities to send,
`TetreeGhostSyncAdapter`, is constructed only by `MultiBubbleSimulation`, which
nothing in `src/main` constructs, and it writes received ghosts to a private
map that no behaviour reads.

#### Gap 3: The receive side cannot serve a spatial query and corrupts positions

`GhostStateManager` looks ghosts up by id only. Its position accessor clamps
the ghost into the receiving bubble's bounds: a ghost at (80,80,80) held by a
bubble whose bounds sit near (10,10,10) reads back as (9.9,9.9,9.9). A ghost is
outside the receiver by definition, so the clamp destroys the one fact a ghost
exists to carry. The accessor also throws once the receiver holds no entities.
`InMemoryGhostChannel` delivers every message to every handler instead of to
the bubble it is addressed to.

#### Gap 4: A bubble's extent is not live, and nothing uses it

A bubble's extent is where its entities are now, as opposed to the cell it
owns. `BubbleBoundsTracker` computes it, but it starts as the root cell of the
level (which lies partly outside the world), is rebuilt from every position on
every move, and has no live reader. The demo drew the live extent until
2026-01-16; since commit `ded5bc34` it draws the fixed cell.

#### Gap 5: The ghost margin has no relation to the sensing radius

The margin (how close to another bubble an entity must be to be sent there) is
10 in `TetreeGhostSyncAdapter`, 20 in `GridBoundaryDetector`, 30 in the deleted
`TwoBubbleSimulation`, and 75 in the January design documents. Behaviours sense
at 20 to 45, and prey detect predators at 42. The adapter does not measure
distance to the shared face at all: it sends an entity that is within 10 of the
neighbour's centroid. No document says how the margin follows from the radius.

#### Gap 6: Sensing radius and cell size are at the wrong scale

`EntityBehavior`'s javadoc assumes sensing of 10 to 100 against bubble regions
of 500 to 2000. The demo's cells are 64 across in a world of 100. A sphere of
radius 42 touches about 20 of its 48 cells, so the ring of adjacent cells
cannot cover what one entity senses.

#### Gap 7: Splits, collapses and migration do not tell a ghost layer anything

`TopologyExecutor` fires events when a bubble splits into eight children or
eight children collapse into a parent. No ghost code listens. Children of a
split would have no ghost state, and a removed bubble's ghosts would never be
purged. When an entity crosses a face its owner changes at once, with no rule
that stops it being counted as owned and as a ghost in the same bubble.

#### Gap 8: Sensing reads positions while they are being changed

The demo moves entities one at a time, and each one senses the live store. An
entity moved earlier in the loop is seen at its new position, a later one at
its old position. Results depend on iteration order. This is deterministic
today only because the order is fixed, and it would not survive a second host.

## Relationship to Prior RDRs

- **RDR-018 (dynamic topology vs single-level partition), origin.** It decided
  that a bubble's region is its Tetree cell, that a split is refinement to
  eight children, and that collapse is the inverse. This RDR builds on that and
  does not reopen it. RDR-018's post-mortem item 3 records that split children
  get no ghost infrastructure; this RDR closes it.
- **RDR-015 (bubble-grid coordinate space), precedent.** It keyed ghost and
  neighbour logic on bubble bounds and quoted a margin of about 20, taken from
  the grid code. This RDR replaces that figure with a derived one.
- **RDR-014 (cross-level tet neighbours), dependency.** Its neighbour traversal
  is what `TetreeBubbleGrid.resolveAdjacentLeafKeys` uses to find adjacent
  leaves across refinement levels.
- **RDR-004, RDR-005, RDR-013, RDR-023, adjacent.** They cover lucien's gRPC
  ghost exchange for a partitioned spatial index. That layer replicates index
  elements, not simulation entities. Owner decision of 2026-12-19: the two stay
  separate and share only the `GhostEntityHalo` payload type.

## Context

### Background

Three ideas of a bubble are on record: an emergent group of interacting
entities (PR 63, 2026-01-04), a mobile animator with adaptive bounds and no
owned region (the v3 and v4 architecture documents, since deleted), and a fixed
partition cell (RDR-018 and all code since June). The owner decided on
2026-12-19: the cell owns, and the extent is live. Mobile bubbles are a later
layer and are out of scope here.

Owner decisions of 2026-12-19, recorded on bead `Luciferase-rfxk9`:

1. Cell owns, extent is live. The extent decides ghost exchange and is drawn.
2. Grow the world. Keep the behaviours' radii and make cells large against
   them.
3. Simulation ghosts stay separate from lucien's ghost layer.
4. The demo shows free flocking with the look of the January video. The herd
   waypoints added in PR 351 go.

The owner also confirmed that ghosts travel over the channel abstraction, in
process for the demo, so that the same path works between hosts. A bubble never
reads another bubble's store.

### Technical Environment

Java 25, module `simulation`. Tetree keys from `lucien`. A level-15 cell lies in
a cube of edge 64; each coarser level doubles the edge. Tests must be
deterministic: injected `Clock`, seeded `Random`, ticks driven by `step`.

## Research Findings

### Investigation

Three read-only passes on 2026-12-19, stored in the knowledge store under
subject `simulation-ghost`: `ghost-layer-map-predator-prey-2026-12-19` (code
inventory), `ghost-layer-mechanics-verified-2026-12-19` (mechanics, with two
probe runs), and `ghost-layer-intent-from-record-2026-12-19` parts 1 and 2
(intent from RDRs, deleted documents read through `git show`, commit history
and beads).

### Key Discoveries

- **Verified** (probe): the position clamp and the null-bounds exception in
  `GhostStateManager` (Gap 3).
- **Verified** (probe): `resolveAdjacentLeafKeys` returns face, edge and vertex
  neighbours across levels. On the 48 level-15 leaves a leaf has 2 to 11 such
  neighbours.
- **Verified** (sampling, a lower bound): a sphere of radius 42 touches a mean
  of 20 of the 48 leaves; radius 10 touches 3.5.
- **Verified** (probe): `BubbleBoundsTracker` starts at the level's root cell,
  only grows on add, rebuilds from all positions on move.
- **Documented** (source): no `src/main` constructor call reaches
  `MultiBubbleSimulation`, `GridMultiBubbleSimulation`, `BubbleGhostManager`,
  `P2PGhostChannel`, `GhostSyncVONIntegration` or `BubbleDynamicsManager`.
- **Documented** (source): `TopologyExecutor` events carry the source or parent
  id, the eight child ids and a success flag, and fire after commit or
  rollback. Creating the initial bubbles fires no event.
- **Documented** (source): `PreyBehavior` reads neighbour velocities from the
  previous tick's buffer and positions from the live store.
- **Documented** (history): `BubbleLocation` (commit `ca13cf0c`) describes the
  intended pair: the Tetree key is the ownership cell, and the bounds are "the
  union of entity AOIs" (AOI: area of interest, the sphere an entity senses).
  `BubbleBoundCalculator.fromAOIs` still carries the note "Future: incorporate
  AOI radius".
- **Assumed**: the clearance of a cell (below) is a fixed fraction of its cube
  edge at every level. Needs a measurement.
- **Assumed**: the cost of cross-cell sensing at the new scale is acceptable
  for 1,000 to 10,000 entities. Needs a measurement.

### Critical Assumptions

| # | Assumption | Status | Method |
|---|---|---|---|
| A1 | For a Kuhn tetrahedron in a cube of edge E, every point within distance c·E of the tetrahedron lies in it or in a vertex-adjacent leaf, for a constant c that holds across mixed levels | Unverified | Spike: sample, then bound geometrically |
| A2 | A per-tick ghost exchange built from a tick-start snapshot makes sensing independent of bubble and entity iteration order | Unverified | Spike: two-bubble run against a one-bubble run |
| A3 | Behaviours draw their random numbers in a way that can be made independent of how space is partitioned | Unverified | Source search |
| A4 | The in-memory channel can be made to route by target with no change to `GhostChannel`'s interface | Unverified | Source search |

## Proposed Solution

### Approach

One rule decides everything: **a bubble must hold a ghost of every entity that
any of its own entities can sense.** The extent, the margin, the neighbour set
and the tick order all follow from it.

### Technical Design

**Terms.** `r(e)` is the sensing radius of entity `e`, the largest radius its
behaviour queries. `R(B)` is the largest `r(e)` over the entities bubble `B`
owns. The *entity bounds* of `B` are the tight box around the positions of its
entities. The *extent* of `B` is its entity bounds grown by `R(B)`. It is the
region `B` can sense, and it is empty when `B` owns nothing. This is the "union
of entity AOIs" of the original design, as a box.

**Ghost rule.** Bubble `A` sends entity `e` to bubble `B` when `e`'s position
lies inside `B`'s extent. No separate margin constant exists. An entity that
`B` cannot sense is not sent; an empty bubble receives nothing.

**Extent advertisement.** `A` can apply the rule only if it knows `B`'s extent.
Each bubble sends its extent to its candidate neighbours at the start of every
exchange, over the same channel as ghosts.

**Candidate neighbours.** The candidates of `A` are the leaves adjacent to its
cell by face, edge or vertex, across refinement levels, from
`resolveAdjacentLeafKeys`. This is sufficient only while no entity can sense
beyond that ring. Define the *clearance* of a cell as the largest distance `d`
such that every point within `d` of the cell lies in the cell or an adjacent
leaf. The design holds the invariant

    R_max <= clearance of the smallest cell the topology may create

and checks it when a simulation is configured and before a split is approved. A
split that would break it is refused, the same way RDR-018 refuses a split at
the level limit. Assumption A1 supplies the clearance.

**Scale.** Cell size comes from the Tetree level, so "grow the world" means
choosing a coarser level for the initial cells and a larger world, with no
change to the behaviours. The level is the finest one for which the invariant
holds after the allowed number of splits. Research step R1 measures the
clearance and fixes the level and world size. A first estimate, to be replaced
by the measurement: with `R_max` 45 and one level of refinement, initial cells
of edge 256 to 512 in a world of 400 to 800.

**Receive side.** `GhostStateManager` keeps its record
(`SimulationGhostEntity`: position, velocity, type, source bubble, epoch,
version) and gains a spatial index over ghost positions, so it can answer range
and nearest-neighbour queries. The clamp to the receiver's bounds is removed. A
ghost's age is counted in ticks, not wall-clock milliseconds.

**Sensing.** `EnhancedBubble` gains a sensing view with the two queries
behaviours use: entities within a radius, and the `k` nearest. Each merges
owned entities and ghosts first and truncates after. Ties in distance break on
entity id. `queryRange`, `kNearestNeighbors` and `getEntities` keep their
meaning (owned entities only), because accounting and migration depend on it.
The behaviours change the one call they make.

**Send side.** `BubbleGhostCoordinator` gains the sending half: for each
candidate neighbour whose advertised extent overlaps this bubble's entity
bounds, it sends the entities inside that extent as one batch, and a removal
for each entity it sent last time and no longer sends. `GhostChannel` carries
the batch. `InMemoryGhostChannel` is fixed to deliver to the addressed bubble
only.

**Tick order.** Each tick has five phases, and no phase reads what a later
phase writes:

1. Snapshot: every bubble records its entities' positions and velocities.
2. Exchange: bubbles advertise extents, then send ghosts, both from the
   snapshot.
3. Sense and decide: every entity computes its next velocity from the snapshot
   plus the ghosts.
4. Apply: positions change; an entity that left its cell changes owner.
5. Topology: split and collapse checks.

With an exchange every tick a ghost is exact for the tick it is used in, and
dead reckoning is not needed. The exchange interval is a parameter. For an
interval of `n` ticks the extent is grown by a further `v_max · n` (the
farthest an entity can travel between exchanges), and ghosts are advanced by
dead reckoning in between. The in-process default is 1.

**Migration.** When an entity moves from `A` to `B`, `B` adds it as owned and
drops any ghost it holds with that id, in the same step. Invariant: within one
bubble an id is never both owned and a ghost. Whether `A` then holds a ghost of
it is decided by the ghost rule at the next exchange, like any other entity.

**Topology.** The ghost layer registers the initial bubbles itself and listens
to `TopologyExecutor`. On a successful split it drops the parent's ghost state
and registers the eight children. On a successful collapse it does the reverse.
The neighbour cache is invalidated on both. An unsuccessful event changes
nothing.

**Live extent.** `BubbleBoundsTracker` starts empty, grows on add, and is
recomputed at the snapshot phase once per tick, not on every move. The
visualization server sends each bubble's entity bounds every frame (the eight
corner path that the server and the web client still have) along with the fixed
cell. The page draws the cell faintly and the extent clearly.

**Demo.** The herd waypoints are removed. Prey flock freely through the grown
world. Cells split when a flock makes one dense.

### Existing Infrastructure Audit

| Need | Existing | Action |
|---|---|---|
| Ghost record | `SimulationGhostEntity`, `GhostEntityHalo` | Keep |
| Ghost store and lifecycle | `GhostStateManager`, `GhostLifecycleStateMachine` | Keep; add spatial index, remove clamp, count age in ticks |
| Per-bubble coordination | `BubbleGhostCoordinator` | Keep; add the sending half |
| Transport | `GhostChannel`, `InMemoryGhostChannel` | Keep; fix routing |
| Neighbour resolution | `TetreeBubbleGrid.resolveAdjacentLeafKeys` | Keep |
| Extent | `BubbleBounds`, `BubbleBoundsTracker` | Keep; fix start state and cost |
| Topology events | `TopologyExecutor` listeners | Keep |
| Boundary selection | `TetreeGhostSyncAdapter`, `GhostBoundarySync` | Superseded by the ghost rule |
| Earlier generations | `BubbleGhostManager`, `GhostSyncVONIntegration`, `SameServerOptimizer`, `ServerRegistry`, `GridGhostSyncAdapter`, `GridBoundaryDetector`, `GridMultiBubbleSimulation`, `MultiBubbleSimulation`, `BubbleDynamicsManager`, `InstrumentedGhostChannel`, `GhostPhysicsMetrics` | Not used by this design |
| Network transport | `P2PGhostChannel` | Not used now; the interface it implements is kept for the distributed step |

Deleting the superseded and unused classes is a separate decision for the
owner after this design is implemented and is not part of this RDR's plan.

### Decision Rationale

Deriving the extent from the sensing radius removes the margin constant that
drifted to four different values. Using the extent as the ghost trigger makes
the dynamic extent the owner asked for do real work, and makes an empty or
distant bubble cost nothing. Sending over the channel in process keeps one code
path for one host and many. A snapshot per tick makes the result independent of
how space is cut up, which gives the design its strongest test: a partitioned
run can be compared with an unpartitioned one.

## Alternatives Considered

### Alternative 1: Read the neighbour's store directly

**Description**: a sensing query takes the union of the bubble's store and its
adjacent bubbles' stores. The January v3 design did this for bubbles on one
server (`SameServerOptimizer`).

**Pros**: smallest change; no copies, so nothing goes stale.

**Cons**: works only while every bubble is in one process; exercises none of
the ghost protocol.

**Reason for rejection**: the owner confirmed that a bubble may use only what
it holds.

### Alternative 2: Repair and adopt `TetreeGhostSyncAdapter`

**Description**: fix its construction order, register split children, and
merge its private ghost map into the sensing query.

**Pros**: batching and neighbour discovery exist.

**Cons**: its selection test is distance to a centroid, its margin is a
constant, it bypasses the channel and the per-bubble ghost store, and it would
leave two receive paths.

**Reason for rejection**: it repairs the jumble, not the intent.

### Briefly Rejected

- **Build on lucien's ghost layer**: it replicates index elements; owner
  decision to keep them separate.
- **One global entity index**: defeats per-bubble ownership. Kept as the test
  oracle.
- **Mobile bubbles now**: reopens RDR-018; a later layer.
- **Shrink the radii**: owner chose to grow the world.

## Trade-offs

### Consequences

- Every tick now has an exchange phase. In process it is a copy of the entities
  that lie inside a neighbour's extent.
- Behaviours sense the state at tick start. Today they sense a mix of old and
  new positions, so trajectories change for every seed. Tests that pin exact
  trajectories or topology history for a seed will need their expected values
  re-derived.
- The world and cells grow. Density thresholds for split and collapse must be
  re-tuned for the demo.

### Risks and Mitigations

- **Risk**: A1 fails, or the clearance is so small that cells must be very
  large. **Mitigation**: R1 runs first; if it fails, candidates come from a
  query for all leaves that intersect the extent, which needs a new index
  query.
- **Risk**: behaviours share one `Random` in iteration order, so a partitioned
  run cannot equal an unpartitioned one. **Mitigation**: R3 checks; if so,
  derive each entity's random stream from the seed and its id, or weaken the
  oracle to equality of sensed neighbour sets.
- **Risk**: an entity moves farther than the extent allows between exchanges.
  **Mitigation**: the default interval is one tick; for longer intervals the
  growth term covers it and a configuration check enforces it.

### Failure Modes

- A ghost batch for a bubble that no longer exists (it split or collapsed in
  the same tick) is dropped and counted; the next exchange uses the new
  topology.
- A bubble whose extent advertisement is missing receives no ghosts that tick.
  In process this cannot happen; between hosts it is the staleness case the
  growth term and dead reckoning exist for.

## Implementation Plan

### Prerequisites

- R1: measure the clearance of a Kuhn tetrahedron cell as a fraction of its
  cube edge, at one level and across adjacent levels; fix the initial level,
  world size and refinement limit for the demo.
- R2: spike the five-phase tick on two bubbles and compare with one bubble.
- R3: find how behaviours draw random numbers.
- R4: confirm `GhostChannel` can route by target without an interface change.

### Minimum Viable Validation

Two adjacent bubbles, one prey in each, 5 units apart across the shared face.
Each prey's sensing view returns the other. Today it returns nothing.

### Phase 1: Code Implementation

#### Step 1: Sensing view and snapshot tick

Add the sensing view to `EnhancedBubble` (owned entities only at this step) and
restructure the demo tick into snapshot, sense, apply, topology. Switch the
behaviours to the view. No ghosts yet; this isolates the change in
trajectories.

#### Step 2: Live extent

Fix `BubbleBoundsTracker` (empty start, once per tick). Add the extent (entity
bounds grown by `R`). Test growth, shrink and the empty case.

#### Step 3: Ghost store

Spatial index in `GhostStateManager`; remove the clamp; age in ticks. The view
now merges ghosts, with the tie-break.

#### Step 4: Channel routing and the sending half

Fix `InMemoryGhostChannel`. Add extent advertisement and ghost sending to
`BubbleGhostCoordinator`, with removals. Add the exchange phase to the tick.

#### Step 5: Migration and topology

Ownership handoff drops the ghost. Listener for split and collapse. The
clearance check at configuration and at split approval.

#### Step 6: Scale and demo

Initial level and world size from R1. Remove the herd waypoints. Re-tune
density thresholds. Send and draw the live extent; cells faint.

### Phase 2: Operational Activation

#### Activation Step 1: Demo on main

`PredatorPreyGridDemo` runs with ghosts by default. A new 60 second recording
is compared with the January video.

### Day 2 Operations

Counters, per bubble and per tick: ghosts held, ghosts sent, batches dropped,
extent volume. They are exposed with the existing demo status.

### New Dependencies

None.

## Test Plan

- **Scenario**: two bubbles, entities each side of the face within radius —
  **Verify**: each senses the other; beyond the radius, neither does.
- **Scenario**: the same seed run on one bubble and on the partitioned grid —
  **Verify**: every entity's sensed neighbour set is equal at every tick; if R3
  allows, positions are equal too.
- **Scenario**: an entity crosses a face — **Verify**: at no tick is its id
  both owned and a ghost in one bubble, and no bubble's sensing view returns it
  twice.
- **Scenario**: a bubble splits, then its children collapse — **Verify**:
  sensing across the new faces works the tick after each event, and no ghost
  state remains for a removed bubble.
- **Scenario**: a sensing radius larger than the clearance — **Verify**:
  configuration fails with a message naming both numbers.
- **Scenario**: the last entity leaves a bubble — **Verify**: its extent is
  empty, it receives no ghosts, and nothing throws.
- **Scenario**: exchange interval of 3 ticks — **Verify**: sensed neighbour
  sets still contain every entity truly in range.
- **Scenario**: same seed twice on the partitioned grid — **Verify**: equal
  entities and topology history (the existing determinism test, re-derived).

## Validation

### Testing Strategy

The oracle is the unpartitioned run. Every correctness test is deterministic
and runs in the default build. Cost measurements carry the `performance` tag.

### Performance Expectations

Unknown until measured. To record: time per tick with and without the exchange
at 1,000 and 10,000 entities, and ghosts held per bubble. Moving the bounds
rebuild from every move to once per tick should lower the current cost (bead
`Luciferase-1510l`).

## Open Questions for the Owner

1. `MultiBubbleSimulation` and `GridMultiBubbleSimulation` have no caller in
   `src/main` and are not used by this design. Keep, or delete after
   implementation?
2. Should predators' nearest-neighbour count (20) stay as it is once it draws
   from a much larger sensed set?

## Finalization Gate

Not yet run.
