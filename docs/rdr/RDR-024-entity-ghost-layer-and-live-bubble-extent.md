---
title: "Entity Ghost Layer and Live Bubble Extent for the Bubble Grid"
id: RDR-024
type: Architecture
status: closed
closed_date: 2026-12-24
accepted_date: 2026-12-19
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
owns. The design below calls it the *entity box*. `BubbleBoundsTracker` computes it, but it started as the root cell of the
level (which lies partly outside the world; bead `Luciferase-59ui2` made it start
with no bounds, so a bubble with no entity has none), and until step 1a (bead
`Luciferase-1510l`) was rebuilt from every position on every move; it is now
rebuilt on the first read after a move or remove. Nothing uses it to decide ghost exchange, and nothing draws it;
its only readers are in topology and VON code that the demo does not reach. The demo drew the live extent until
2026-01-16; since commit `ded5bc34` it draws the fixed cell.

#### Gap 5: The ghost margin has no relation to the sensing radius

The margin (how close to another bubble an entity must be to be sent there) is
10 in `TetreeGhostSyncAdapter`, 20 in `GridBoundaryDetector`, 30 in the deleted
`TwoBubbleSimulation`, and 75 in the January design documents. Behaviours sensed
at 20 to 45, and prey detected predators at 42, when this was written; in the
default world today prey sense at 105 and hunters at 147. The adapter does not measure
distance to the shared face. When this was written it sent an entity within 10 of
the centroid of the neighbour's root tetrahedron; since bead `Luciferase-pq144` it
sends an entity within 10 of the neighbour's box (tested on a conservative box in
RDG axes), still a constant. No document says how the margin follows from the
radius.

#### Gap 6: Sensing radius and cell size are at the wrong scale

`EntityBehavior`'s javadoc assumes sensing of 10 to 100 against bubble regions
of 500 to 2000. When this was written the demo's cells were 64 across in a world of 100, and a
sphere of radius 42 touched about 20 of its 48 cells, so the ring of adjacent cells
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

#### Gap 9: The adjacent-leaf lookup misses most edge and vertex neighbours

`TetreeBubbleGrid.resolveAdjacentLeafKeys` is the only way a bubble finds the
leaves around it. Measured on 2026-12-19: it returns every leaf that shares a
face, and one in six of the leaves that share only an edge or a vertex (58 of
348 such pairs on the 48-cell grid). It is also asymmetric: 268 of 2,256
ordered pairs have `B` in `A`'s set and `A` missing from `B`'s. A point 0.64
units outside a leaf lies in an unreturned leaf 3.3 percent of the time. Bead
`Luciferase-nasdz`. This gap was closed by PR 361 on 2026-12-19, ahead of the
rest of this RDR, because it is a plain defect in `lucien`.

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
  leaves across refinement levels. Gap 9 was a defect in that traversal that
  its tests did not catch; PR 361 fixed it.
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

1. Cell owns, extent is live. Restated on 2026-12-19 in the design's terms:
   the cell decides ownership; the entity box is live, is drawn, and with the
   sensing radius decides ghost exchange.
2. Grow the world. Keep the behaviours' radii and make cells large against
   them. Superseded in part: the world grew to 1024, and PR 434 then redesigned
   the radii to body lengths (prey 42 to 105, hunters 45 to 147 in the default
   world).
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

Three read-only passes and one set of probe spikes on 2026-12-19, stored in the knowledge store under
subject `simulation-ghost`: `ghost-layer-map-predator-prey-2026-12-19` (code
inventory), `ghost-layer-mechanics-verified-2026-12-19` (mechanics, with two
probe runs), and `ghost-layer-intent-from-record-2026-12-19` parts 1 and 2
(intent from RDRs, deleted documents read through `git show`, commit history
and beads), and `rdr-024-research-spikes-2026-12-19` parts 1 and 2 (the
assumptions below).

### Key Discoveries

- **Verified** (probe): the position clamp and the null-bounds exception in
  `GhostStateManager` (Gap 3).
- **Verified** (exact computation over about 12,900 leaves in 110 grids, cross
  checked by 470,000 sampled points): the clearance of a cell, defined below,
  is the edge of the finest leaf present divided by the square root of 3
  (0.577 of that edge). It is the same for all six tetrahedron types and next
  to a refined neighbour. Sampling at 1.03 times that distance finds
  violations, so the value is tight. Depths beyond two refinement levels are
  argued (refine every leaf to the finest level), not run.
- **Verified** (probe): `resolveAdjacentLeafKeys` is incomplete and asymmetric
  (Gap 9). The likely cause, confirmed at one vertex and consistent with the
  one-in-six total, is that the vertex descent in `TetreeNeighborDetector`
  (lines 307 to 310) starts from one of the six tetrahedra of the root cube. A
  correct set for an interior leaf holds about 70 leaves.
- **Verified** (probe, 200 prey and 8 predators, 3 seeds): with the current
  loop, reversing the processing order changes all 200 prey velocities. With
  sensing from a snapshot it changes none. Changing the store's insertion order
  still moves 1 or 2 of 200 by about 1e-7, from the order of floating-point
  sums.
- **Documented** (source): each behaviour kind owns one `Random`, drawn in
  iteration order. In 40 ticks of the default run prey draw nothing and
  predators draw 132 values. `PreyBehavior` reads neighbour velocities from one
  map shared by all bubbles.
- **Documented** (source): `InMemoryGhostChannel` passes the target bubble as
  the handler's first argument; `P2PGhostChannel` and the interface javadoc
  pass the source. `BubbleGhostCoordinator` records it as the source.
- **Documented** (source): `BubbleBounds` is a box in RDG coordinates (a basis
  with axes at 60 degrees), so in ordinary coordinates it is a skewed solid.
  Growing it by a distance is only possible per skewed axis, by about 1.22
  times the distance.
- **Verified** (sampling, a lower bound): a sphere of radius 42 touches a mean
  of 20 of the 48 leaves; radius 10 touches 3.5.
- **Verified** (probe): `BubbleBoundsTracker` started at the level's root cell,
  only grew on add, rebuilt from all positions on move (before step 1a). Bead
  `Luciferase-59ui2` later made it start with no bounds.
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
- **Verified** (sampling, 300,000 points per case): a tetrahedron of a cube of
  edge E has an inscribed sphere of radius 0.207·E. In one cube of edge 256
  cut into six leaves, 87 percent of uniformly placed points lie within 45 of
  another leaf; at 512, 58 percent; at 1024, 33 percent. After one split the
  figures are 100, 95 and 70 percent.
- **Verified** (timing on a loaded machine, no ghosts): a bubble's range query
  visits every entity in its leaf, so a tick is quadratic in leaf population.
  At edge 256 with uniform prey a tick takes 7.6 ms at 1,120 entities, 25 ms
  at 2,500, 77 ms at 5,000 and 306 ms at 10,000. Inserting entities at a finer
  level of the store's index made it slower.
- **Verified** (probe): splits from level 13 to 14 work: six of six, eight
  registered children each, keys and containment correct.
- **Documented** (source, read by the gate critic): the limits of the earlier
  ghost code listed under Alternative 2; prey query at 42 while
  `getAoiRadius()` returns 35; pack hunters take the 20 nearest with no radius;
  velocities and behaviour bindings are simulation-wide maps.
- **Measured** (step 3c, `Luciferase-rfxk9.8`; amended 2026-12-20, this line
  first read "Assumed: the exchange costs little next to sensing"): the
  assumption holds for large populations and fails at demo size. Advertise plus
  send is about half the tick at 1,120 entities in a world of 512 (3.4 of
  6.6 ms) and a quarter at 5,000 (7.6 of 30 ms). In a world of 256 it is 36,
  12 and 5 percent at 1,120, 5,000 and 10,000 entities. With ghosts on the
  whole tick is 2.7 times the ghosts-off tick at 1,120 entities and 2.0 times
  at 5,000 (world 512), because sensing also reads the ghosts. One loaded
  machine; the ratios are the evidence.

### Critical Assumptions

| # | Assumption | Status | Method |
|---|---|---|---|
| A1 | Every point closer than c·E to a leaf lies in it or in a leaf that touches it, where E is the cube edge of the finest leaf present and c is constant across mixed levels | Verified, c = 1/√3, by two independent oracles. The lookup returns the touching set since PR 361 | Spike: exact distances, cross-checked by sampling |
| A2 | Sensing from a tick-start snapshot is independent of iteration order | Verified on one bubble with the real behaviours, on condition that neighbour sums run in id order. The two-bubble tick is not built yet | Spike |
| A3 | Behaviours' random draws can be made independent of how space is partitioned | Fails as the code stands; holds with a stream derived from seed, entity id and tick | Source search and a draw count |
| A4 | The in-memory channel can route by target with no change to `GhostChannel` | Withdrawn. Routing was verified, but the channel has no message for an extent, so the design uses a new exchange interface | Source search |
| A5 | A snapshot grid index makes sensing cost follow local density, not leaf population | Not met where tested (amended 2026-12-20; was "Unverified"). With one cube for the whole leaf in place of the grid, sense time was the same: 27.2 against 27.0 ms at 5,000 entities and 123.5 against 123.2 ms at 10,000 (world 256). A prey query there returns about half its leaf, so sensing stays quadratic. The index was not tested off at 1,120 entities | Step 1d measurement, `Luciferase-rfxk9.4` |

## Proposed Solution

### Approach

One rule decides everything: **a bubble must hold a ghost of every entity that
any of its own entities can sense.** The ghost test, the neighbour set and the tick
order follow from it.

The design builds a small, exact exchange for bubbles in one process and does
not reuse the three earlier ghost generations. Those were built around
wall-clock staleness, dead reckoning (estimating a ghost's position between
updates from its last velocity) and a network channel. Round 1 of the gate
showed that almost every part of them would need changing to serve an exact
per-tick exchange. They stay in the tree, unused by this design, as the
starting point for exchange between hosts, which is future work.

### Technical Design

**Terms.** A *leaf* is a cell of the partition that has no children; each
bubble owns one leaf. `r(e)` is the sensing radius of entity `e`: the largest
distance at which another entity can change `e`'s next move. `R(B)` is the
largest `r(e)` over the entities bubble `B` owns. The *entity box* of `B` is the
tight axis-aligned box around its entities' positions; it is empty when `B`
owns nothing. The *reach* of `B` is its entity box grown by `R(B)`. Reach is a
term for explaining and drawing the ghost region; no method returns it.

**Sensing radius is declared and enforced.** `EntityBehavior` gains
`sensingRadius()` with a default of zero, which means the behaviour senses its
own bubble only, as every behaviour does today. Prey and pack hunters compute
it from the same fields they query with: prey return their query radius and pack hunters their area of
interest. These were 42 and 45 in the demo when this was written. Since PR 434
they follow from the world: a hunter's is the clearance over two, held between
45 and 147, and a prey's is 105/147 of the hunter's, no less than 42; the
default world gives 147 and 105. A perception refuses a query wider than its
entity's declared radius, with an error that names both numbers. The existing
`getAoiRadius()` is left alone; it returned 35 for prey and would under-ghost
by 7 (87.5 and 17.5 at today's radii).

**Per-entity state lives in the bubble.** A bubble's record for an entity holds
position, velocity, type and sensing radius, and since PR 434 the entity's
behaviour memory. Before this RDR velocity and the behaviour
binding were simulation-wide maps; now velocity is in the record and the
behaviour is chosen by type. The record moves whole when an
entity's owner changes: a bubble gains take-record and put-record, and
`BubbleSplitter`, `BubbleMerger`, `TetrahedralMigration` and the demo's
move use them, on their rollback paths too. Before this RDR each of those re-added
the entity by id, position and content; the demo's `moveEntity` no longer exists.

**Snapshot.** At the start of a tick each bubble freezes its records into a
snapshot. The snapshot carries a uniform grid index with cells of side
`R_max` (the largest sensing radius in the run) as designed; as built the side is
`R_max` capped at 45 and no less than the snapshot's minimum cell side, 45 in the demo, so a range query visits the
cells near the query point and not the bubble's whole population. Research
found that today's store scans every entity in the leaf for each query, which
makes a tick quadratic in leaf population.

**Ghost rule.** Bubble `A` sends entity `e` to bubble `B` when `B` is not empty
and both hold:

- the distance from `e` to `B`'s leaf (the tetrahedron) is at most `R(B)` plus
  `B`'s leaf slack;
- the distance from `e` to `B`'s entity box is at most `R(B)`.

The *leaf slack* of `B` is the largest distance from an entity `B` owns to
`B`'s leaf, and 0 when every one lies inside it. Every entity of `B` lies
inside the entity box and within the leaf slack of the leaf, so anything it can
sense passes both tests. (Amended 2026-12-20, step 3b, PR 372: the first
version assumed every owned entity lies inside its leaf. `BubbleSplitter` gives
an entity that no child contains to the child with the nearest centroid, so an
owned entity can lie outside its owner's leaf until the next apply phase
re-homes it. The slack was 0 in every run measured.) The rule is sufficient, and it may send some
entities that nothing in `B` senses. The leaf test matters because a
tetrahedron's box is its whole cube; the entity box alone would send nearly
everything. Both tests use a small tolerance so that rounding cannot drop an
entity that sits exactly at the radius.

**Candidate neighbours.** `A` considers the leaves that touch its own leaf,
from `TetreeBubbleGrid.resolveAdjacentLeafKeys` (complete and symmetric since
PR 361). This is enough while

    R_max < clearance of the smallest leaf present

where the clearance of a leaf is its cube edge divided by the square root of 3.
The inequality is strict: at exactly that distance a point can lie on a leaf
that does not touch. The check runs when a simulation is configured and before
a split is approved; a split that would break it is refused. With leaf slack the
condition for two bubbles `A` and `B` is `R_max` plus both slacks below the
clearance of the smaller of their two leaves. That is not enforced: the
simulation counts and logs a bubble with entities when, for some candidate leaf
`B` (a leaf that touches its own), `R_max` plus both slacks reaches the clearance
of the smaller of the two leaves (bead `Luciferase-dfwrc`; amended 2026-12-20).
The count is a diagnostic: nothing is refused. It looks only at candidates, and
uses `R_max` for `R`, so it approximates the condition and does not count missed
ghosts: it can read 0 while two leaves that do not touch, each with a large
slack, break it. The candidate set
is read from the grid at each exchange, so a split or collapse needs no
separate notice to the ghost layer.

**Exchange.** A new interface, `BubbleExchange`, carries two message types
between bubbles:

- `Advert`: the sender's leaf key, entity box, `R`, leaf slack, and the tick;
- `GhostBatch`: the sender's leaf key, the tick, and a list of ghost records
  (entity id, position, velocity, type).

The in-process implementation delivers each message to the addressed bubble.
`GhostChannel` and its implementations are not used and not changed.

A `GhostBatch` replaces everything the receiver held from that sender. The
receiver stores ghosts by sender and entity id. Nothing is removed by a
separate message, and nothing expires by a clock: ghosts are valid for the tick
they were sent in and are discarded at the next snapshot. The order in which
messages arrive therefore cannot change the result.

**Sensing.** Behaviours receive a *perception* for the tick, with two queries:
entities within a radius of a point, and the `k` nearest within a maximum
radius. Both draw on the bubble's snapshot and its ghosts, merge before they
truncate, break distance ties on entity id, and return results in id order so
that sums over neighbours do not depend on storage order. The perception also
supplies the tick and a random stream derived from the run's seed, the entity's
id and the tick. `EntityBehavior` gains a `computeVelocity` overload that takes
a perception. The existing five-argument method stays and, by default, adapts
to a perception over the bubble's own entities, so `SimulationBubble`,
`EntityPhysicsManager`, `EntityUpdateExecutor` and the behaviours the demo does
not use keep working unchanged. Prey and pack hunters are moved to the
overload.

**Tick order.** Six barriered phases as designed; each completes for every bubble before
the next begins. Since predation and births (PR 436) the tick has nine: snapshot,
advertise, send, sense, resolve, remove, apply, birth, topology. Apply is then phase 7
and topology phase 9 wherever the text below says 5 and 6.

1. Snapshot: every bubble freezes its records and discards last tick's ghosts.
2. Advertise: every non-empty bubble sends its `Advert` to its candidates.
3. Send: every bubble sends one `GhostBatch` to each candidate that advertised,
   holding the snapshot entities that pass the ghost rule. An empty batch is
   still sent.
4. Sense and decide: every entity computes its next velocity from its
   perception.
5. Apply: positions and velocities change; an entity that left its leaf moves,
   with its record, to the bubble that owns its new position.
6. Topology: split and collapse checks.

A bubble never receives a ghost of an entity it owns, because only the owner
sends an entity and ownership is exclusive. In phase 5 a bubble that takes
ownership of an entity drops any ghost it holds of that id, so no bubble holds
an entity as both owned and ghost at any point in the tick.

**Live entity box.** `EnhancedBubble` gains `entityBox()`, computed at the
snapshot. `bounds()` is the box of the entities. It no longer starts at the level's root cell, so a bubble with no entity has none, and a bubble that was never moved no longer includes the root cell (bead `Luciferase-59ui2`). It has readers in topology and VON code (VON: the Voronoi overlay network that finds neighbouring bubbles). Apart from that starting value, `BubbleBoundsTracker` changes only in when it computes: a move marks its box
stale and the next read rebuilds it, where before step 1a every move rebuilt
it from every position (bead `Luciferase-1510l`). The visualization server sends each
bubble's entity box and `R` with each entity frame. The page draws leaves
faintly and an outline for each bubble's entity box, and has a toggle, off by
default, that also draws each bubble's reach. The outline is a display of the
box: interpolated between frames, padded to a minimum edge, and stretched with
its reach to a drawn entity no outline holds, which may not be its own (PR 455).
The boxes in a frame are one tick older than the positions. Ghost exchange uses
the records' box, which none of this changes.

**Scale.** The world size becomes a setting; today it is the constant `WORLD`
of 100, read by the grid, the behaviours, the spawn code and the wall
reflection. The setting must be the cube edge of a level (256, 512, 1024, and
so on); any other value is refused. The
grid gains a way to create the six leaves of one cube (today the smallest grid
is 48 leaves, because the overlap test counts cubes that only touch the world).

Measured share of uniformly placed points that lie within 45 of another leaf
(the hunters' radius when this was written; it is 147 in the default world now),
for one cube of edge `E` cut into six leaves, before and after one split:

| E | Level | Before split | After split | Clearance after split |
|---|---|---|---|---|
| 256 | 13 | 87% | 100% | 73.9 |
| 512 | 12 | 58% | 95% | 147.8 |
| 1024 | 11 | 33% | 70% | 295.6 |

A tetrahedron is thin (its inscribed sphere has radius 0.207 of `E`), so in a
small world most entities are ghosted somewhere. That is correct and costs one
record copy per ghost per tick; it is not a defect. It does mean the entity
box of a bubble fills its leaf when the world is small, so the live entity box is
only visibly distinct from the leaf in a larger world with flocks smaller than
a leaf.

The default for the demo was to be one cube of edge 512 with one level of refinement
allowed, and prey spawned in loose groups with no waypoint pull, with edge 256
the fallback if flocks look too sparse. As built, on the owner's decision of
2026-12-21, the default is edge 1024 with 2,000 entities (1,964 prey and 36 hunters). The choice is a setting, made in step 6
from recordings at 256, 512 and 1024, and can be changed later at no cost.

**Not in this design.** An exchange less often than every tick, dead reckoning,
exchange between hosts, mobile bubbles, and lucien's element ghost layer.

### Existing Infrastructure Audit

| Need | Existing | Action |
|---|---|---|
| Touching leaves | `TetreeBubbleGrid.resolveAdjacentLeafKeys` | Use (fixed in PR 361) |
| Point to tetrahedron distance | none found in `simulation` | Add |
| Split and collapse | `TopologyExecutor` | Use; add the clearance check to split approval |
| Behaviour contract | `EntityBehavior` | Add `sensingRadius()` and the perception overload |
| Bubble | `EnhancedBubble` | Add per-entity record fields, take-record and put-record, snapshot, `entityBox()` |
| Moving an entity between bubbles | `BubbleSplitter`, `BubbleMerger`, `TetrahedralMigration`, the demo's `moveEntity` | Change: move the whole record, rollback paths included |
| Box for topology and VON code | `bounds()`, `BubbleBoundsTracker` | The box of the entities. It no longer starts at the level's root cell, so a bubble with no entity has none, and a bubble that was never moved no longer includes the root cell (Luciferase-59ui2); rebuilt on read, not on every move |
| Earlier ghost code | `GhostChannel`, `InMemoryGhostChannel`, `P2PGhostChannel`, `GhostStateManager`, `GhostLifecycleStateMachine`, `BubbleGhostCoordinator`, `SimulationGhostEntity`, `GhostBoundarySync`, `BubbleGhostManager`, `GhostSyncVONIntegration`, `SameServerOptimizer`, `ServerRegistry`, `GridGhostSyncAdapter`, `GridBoundaryDetector`, `GridMultiBubbleSimulation`, `MultiBubbleSimulation`, `BubbleDynamicsManager` | Not used by this RDR's ghost layer, not changed by this RDR |
| Adapter of the non-demo grid | `TetreeGhostSyncAdapter` | A separate older layer, used only by `MultiBubbleSimulation`. Bead `Luciferase-pq144` changed it: it registers its bubbles (a split's children too) and sends an entity within the constant margin 10 of a neighbour's box, so the non-demo grid now forms ghosts. It writes them to a private store that no behaviour reads (`MultiBubbleSimulation.getAllEntities` and `getGhostCount` do report them), and its margin is not tied to any sensing radius. This RDR's ghost rule does not use it |

Whether to delete the unused ghost code is a separate decision for the owner
and is not part of this plan.

### Decision Rationale

Declaring the sensing radius removes the margin constant that drifted to four
values. A full replacement each tick removes removal messages, expiry and
delivery order as sources of error. Freezing a snapshot makes the result
independent of how space is cut up, which gives the design its strongest test:
a partitioned run can be compared, value for value, with an unpartitioned one.
A new, small exchange is preferred to adapting the earlier code because the
gate found that the store's key, its position clamp, its clock, its capacity
limit and its driver would all have to change.

## Alternatives Considered

### Alternative 1: Read the neighbour's store directly

**Description**: a sensing query takes the union of the bubble's store and its
adjacent bubbles' stores. The January v3 design did this for bubbles on one
server (`SameServerOptimizer`).

**Pros**: smallest change; no copies.

**Cons**: works only while every bubble is in one process.

**Reason for rejection**: the owner confirmed that a bubble may use only what
it holds.

### Alternative 2: Adapt `GhostStateManager`, `BubbleGhostCoordinator` and `GhostChannel`

**Description**: add a sender, a spatial query and routing to the per-bubble
ghost store every bubble already constructs. This was the first draft of this
RDR.

**Pros**: reuses a tested lifecycle and dead reckoning.

**Cons**: the store is keyed by entity id alone, clamps positions into the
receiver's bounds, expires by wall clock, drops ghosts silently past 1,000, is
driven by a controller the demo never starts, and its channel has no message
for an extent.

**Reason for rejection**: every one of those would change, and what would be
left is the new design under old names.

### Alternative 3: Repair and adopt `TetreeGhostSyncAdapter`

**Description**: fix its construction order, register split children, and merge
its private ghost map into the sensing query.

**Cons**: selects with a constant margin (10) that has no relation to the sensing
radius, and bypasses both the channel and the per-bubble store. (When this was
written it selected by distance to a centroid.)

**Reason for rejection**: it repairs the jumble, not the intent. Bead
`Luciferase-pq144` did the first two parts for the non-demo grid, outside this
RDR: the adapter registers its bubbles and forms ghosts into its private store.
The third part was not done: no behaviour reads those ghosts, so cross-bubble
sensing in that grid is still absent, and the adapter stays a separate layer
from this RDR's ghost rule.

### Briefly Rejected

- **Build on lucien's ghost layer**: it replicates index elements; owner
  decision to keep them separate.
- **One global entity index**: defeats per-bubble ownership. Kept as the test
  oracle.
- **Mobile bubbles now**: reopens RDR-018; a later layer.
- **Shrink the radii**: owner chose to grow the world.

## Trade-offs

### Consequences

- Every tick copies each ghosted entity once per receiving bubble. At edge 512
  that was expected to be 0.8 copies per entity before a split and 2.6 after.
  Measured in the default world of 1024: 3.59 copies at 2,000 entities, 5.11 at
  5,000 and 6.23 at 20,000.
- Behaviours sense the state at tick start, and prey read neighbour velocities
  from the snapshot instead of a one-tick-old buffer. Trajectories change for
  every seed. Tests that depend on how many splits a seeded run produces need
  their expected values re-derived.
- The unused ghost code grows by none, but it is now clearly a fourth body of
  ghost code beside three unused ones until the owner decides on deletion.

### Risks and Mitigations

- **Risk**: flocks are too sparse at edge 512, or the tick is too slow at the
  count that makes them dense. Measured without ghosts or the snapshot index at
  edge 256: 2,500 uniform entities take 25 ms a tick and 5,000 take 77 ms.
  **Mitigation**: the snapshot index is expected to remove the sensing
  share of the quadratic cost (A5, unverified) and the tracker change the
  per-move rebuild; step 1 measures both shares. (Amended 2026-12-20 with the
  results. The tracker change cut the tick 19, 41 and 41 percent at 1,120,
  5,000 and 10,000 entities. The index did not remove the sensing share (A5).
  The tick still fell, from 77 to about 33 ms at 5,000 entities by step 1d,
  because perceptions read the snapshot's flat records and not the live store;
  ordering results by a snapshot rank in place of a UUID-string sort then cut
  it by about 40 percent more, `Luciferase-ewa3t`.) World size and count are settings, and edge 256 is the fallback.
- **Risk**: bit-equal positions against the unpartitioned run are not reached
  because of an order effect not yet found. **Mitigation**: the test compares
  sensed sets first, then velocities, then positions, so the first difference
  names its cause. Any difference is treated as a defect.
- **Risk**: an entity moves farther in one tick than the tolerance allows for.
  It cannot matter: sensing uses only the snapshot of the same tick.

### Failure Modes

- A bubble that sent no `Advert` (it is empty) receives no batch and holds
  no ghosts.
- A leaf created by a split in phase 6 takes part in the next tick's exchange
  as an ordinary leaf; its parent is gone from the grid and is sent nothing.
- A sensing radius at or above the clearance fails configuration with both
  numbers in the message; a split that would cause it is refused and counted.

## Implementation Plan

### Prerequisites

Done: the adjacent-leaf lookup is complete and symmetric (PR 361, bead
`Luciferase-nasdz`). Step 0 comes first because steps 1, 3 and 4 need a world
whose leaves have a clearance above 45; at today's world of 100 it is 36.95. Not yet measured: the cost of the exchange (measured since at step 3c; see Research Findings), a second level
of refinement, and collapse at levels 12 to 14.

### Minimum Viable Validation

Two bubbles on touching leaves, one prey in each, 5 units apart across the
shared face. Each prey's perception returns the other. Today it returns
nothing.

### Phase 1: Code Implementation

#### Step 0: World size as a setting

Replace the constant world of 100 with a setting that must be a level's cube
edge. Move the demo's default to 512. Re-derive the demo tests that hard-code
48 leaves, level 15 and a world of 100. Grid creation is unchanged, so a 512
world gives the same count of larger leaves, many of them outside the world
and empty. No ghosts yet: flocks are sparser and still stop at leaf faces
until step 3.

#### Step 1: Perception, per-bubble state and the snapshot tick

Add `sensingRadius()` and the perception overload to `EntityBehavior`, with
the refusal of a query wider than the declared radius. Move velocity and type
into the bubble's entity record; add take-record and put-record and use them
in `BubbleSplitter`, `BubbleMerger`, `TetrahedralMigration` and the demo's
`moveEntity`. Add the snapshot with its grid index. Change
`BubbleBoundsTracker` to rebuild on read. Restructure the demo tick into
snapshot, sense, apply, topology. Move prey and pack hunters to the overload
with id-ordered results and per-entity random streams. No ghosts yet.
Re-derive the tests that assert when a seeded run first splits or collapses.
Measure the tick at 1,120, 5,000 and 10,000 entities, reporting sensing and
the rest separately, against the baseline in Performance Expectations.

#### Step 2: Live entity box

Add the entity box and `entityBox()`. Test growth, shrink and the empty
bubble.

#### Step 3: Exchange and ghosts

Add `BubbleExchange`, `Advert`, `GhostBatch`, the in-process implementation,
point-to-tetrahedron distance, the ghost rule and the per-sender ghost store.
Add the advertise and send phases and the purge on taking ownership. Ghosts
are added to the snapshot's grid index as they arrive, so the perception
queries one index. Add the unpartitioned oracle harness: the same behaviours
over one store holding every entity.

#### Step 4: Clearance check

Check `R_max` against the clearance at configuration and at split approval.

#### Step 5: One-cube grid

Add grid creation for the six leaves of one cube and use it for the demo.
Tests: one cube gives 6 leaves; a world of 100 on the existing creation path
still gives 48.

#### Step 6: Demo

One level of refinement. Remove the herd waypoints; spawn prey in loose
groups. Tune the entity count and the split and collapse thresholds from
recordings at 256, 512 and 1024. Send the entity box and `R` with each entity
frame; draw the entity box, draw leaves faintly, and add the reach toggle.
Update the demo documentation.

### Phase 2: Operational Activation

#### Activation Step 1: Demo on main

`PredatorPreyGridDemo` runs with ghosts by default. A new 60 second recording
is compared with the January video.

### Day 2 Operations

Counters per bubble and per tick: ghosts held, ghosts sent, splits refused by
the clearance check, entity box volume. They are exposed with the demo status.

### New Dependencies

None.

## Test Plan

- **Scenario**: two bubbles, entities each side of the face within radius —
  **Verify**: each perceives the other; beyond the radius, neither does.
- **Scenario**: the same seed on the unpartitioned oracle and on the grid —
  **Verify**: at every tick, each entity's radius-filtered sensed set, velocity
  and position are equal, bit for bit.
- **Scenario**: an entity crosses a face — **Verify**: at no tick does any
  perception return its id twice, and after every phase no bubble holds it as
  both owned and ghost.
- **Scenario**: a behaviour queries wider than its declared radius —
  **Verify**: the query is refused with both numbers in the message.
- **Scenario**: a cell splits — **Verify**: every entity's velocity, type and
  sensing radius are the same in the child as in the parent, and after a
  failed split's rollback, except for a record the rollback could not put back,
  which is declared lost (logged in full, its accountant entry removed, listed in
  `lostEntities`; Luciferase-fy4fu).
- **Scenario**: a bubble splits, then its children collapse — **Verify**:
  perception across the new faces is correct on the tick after each event, and
  the oracle comparison still holds.
- **Scenario**: an entity moves from bubble A to bubble C, both touching B —
  **Verify**: B holds exactly one ghost of it on every tick it is in range.
- **Scenario**: a sensing radius equal to the clearance — **Verify**:
  configuration fails with a message naming both numbers.
- **Scenario**: the last entity leaves a bubble — **Verify**: its entity box is
  empty, it receives no batch, and nothing throws.
- **Scenario**: more ghosts than owned entities in one bubble — **Verify**:
  none is dropped.
- **Scenario**: same seed twice on the grid — **Verify**: equal entities and
  topology history.

## Validation

### Testing Strategy

The oracle is the unpartitioned run. Every correctness test is deterministic
and runs in the default build. Cost measurements carry the `performance` tag.

### Performance Expectations

To record at step 1 and step 3: time per tick at 1,120, 5,000 and 10,000
entities, ghosts held per bubble, and copies per tick. Baseline without ghosts
or the snapshot index, edge 256, uniform prey, one seed, on a loaded machine,
mean of ticks 21 to 60, which is after the first split (48 leaves of edge
128): 7.6 ms at 1,120, 77 ms at 5,000, 306 ms at 10,000. Before the split the
same runs took about 30 ms, 400 ms and 1.6 s a tick. Step 1 reproduces the
after-split condition at edge 256. Expected ghost copies per entity at
edge 512: 0.8 before a split, 2.6 after (measured since in the default world of
1024: 3.59 at 2,000 entities).

## Open Questions for the Owner

1. The unused ghost code (the list in the audit table): keep as the base for
   exchange between hosts, or delete after implementation?
2. Predators take the 20 nearest of any type. With ghosts that set comes from a
   wider area. Keep 20? Moot since PR 434: a hunter senses everything within
   its radius and scores up to 24 of the nearest prey within 0.95 of it.

## Finalization Gate

### Contradiction Check

The ghost rule uses `R(B)` and the clearance check uses `R_max`, the largest `R(B)`.
Ownership (the leaf) and sensing (the perception) are kept apart: `queryRange`,
`kNearestNeighbors` and `getEntities` keep their meaning, `bounds()` keeps its meaning, the box of the entities, except that a bubble with no entity has none (bead `Luciferase-59ui2`), and
ghosts are visible only through the perception. `GhostChannel` is neither used
nor changed. RDR-018's decisions on leaves, split and collapse are unchanged.

### Assumption Verification

Research records 024-research-1 to 7. Verified by spike: the clearance, the
lookup defect and its fix, snapshot order independence on one bubble, the scale
table and the no-ghost tick cost. Read in source: random draws, the behaviours'
actual queries, the earlier ghost code's limits. Not yet measured: the exchange
end to end on two bubbles, its cost (measured since at step 3c; see Research
Findings), a second level of refinement, and collapse at levels 12 to 14.

#### API Verification

No external API.

### Scope Verification

In scope: entity ghosts between bubbles of one grid in one process, the live
entity box, and `BubbleBoundsTracker` rebuilding on read (bead
`Luciferase-1510l`), the snapshot tick, declared sensing radius, world size as a setting,
and the demo. Out of scope: mobile bubbles, exchange between hosts, exchange
less often than every tick, lucien's element ghost layer, the topology and
VON uses of `bounds()` (its root-cell starting value was removed by bead
`Luciferase-59ui2`), and deleting unused ghost code.

### Cross-Cutting Concerns

- **Versioning**: N/A
- **Build tool compatibility**: N/A; no new dependency
- **Licensing**: N/A
- **Deployment model**: in process only; `BubbleExchange` is the seam for a
  network implementation
- **Determinism**: no clock in the ghost path; per-entity random streams;
  id-ordered results; full replacement makes delivery order irrelevant
- **CI**: every step adds tests, so each PR raises the simulation floor in
  `.github/test-floors.json`

## Revision History

- 2026-12-19: Gate round 1 — BLOCKED (2 Critical, 8 Significant, 1 ship-blocker(s)); blob `a184efd1dc37`; critique `Luciferase_rdr/024-gate-critique-2026-12-19-r1`.
- 2026-12-19: Gate round 2 — PASSED (0 Critical, 6 Significant, 0 ship-blocker(s)); blob `fec6175f0451`; critique `Luciferase_rdr/024-gate-critique-2026-12-19-r2`.
- 2026-12-19: Gate round 3 — PASSED (0 Critical, 3 Significant, 0 ship-blocker(s)); blob `180511bc90ec`; critique `Luciferase_rdr/024-gate-critique-2026-12-19-r3`.
- 2026-12-19: Accepted by the owner. Round 3 residuals dispositioned by bead: S-A, S-B and the zero-default, record-field, move-site and tracker residuals on `Luciferase-086w7` (step 1); S-C and the world-size-reader and test-step residuals on `Luciferase-ah9fi` (step 0); the Scope Verification residual on `Luciferase-gkvo7`.
- 2026-12-20: Amended after acceptance, on the owner's decision ("keep leafSlack, merge and amend the RDR"), to match step 3b as reviewed (PR 372, `Luciferase-rfxk9.7`): the ghost rule's leaf test adds the receiver's leaf slack, `Advert` carries the leaf slack, and the candidate-neighbour condition states the slack term and that it is not enforced (`Luciferase-dfwrc`).
- 2026-12-20: Amended after acceptance, on the owner's decision ("amend"), to state two measured results in place of the assumptions they contradict: A5 (the snapshot grid index gave no measurable gain in sense time; step 1d, `Luciferase-rfxk9.4`) and the exchange cost (about half the tick at 1,120 entities in a world of 512; step 3c, `Luciferase-rfxk9.8`). The risk mitigation that cites A5 carries the results, including `Luciferase-ewa3t`. No design or code change. Sources: T3 `simulation-ghost`, "RDR-024 step 1d: tick cost after the snapshot" and "rdr-024-exchange-cost-measurement-2026-12-20".
- 2026-12-20: Amended to match the code as changed for `Luciferase-dfwrc`: the slack counter now tests the pair of the bubble's leaf and each candidate leaf, `R_max` plus both slacks against the clearance of the smaller of the two (the test first compared the bubble's own slack with the clearance of its own leaf). It is still a diagnostic and still not enforced.
- 2026-12-24: Amended at close-out to match the code as merged through PR 455: sensing radii (105 and 147 in the default world, derived from the clearance; PR 434), the default world (edge 1024, 2,000 entities; owner 2026-12-21), the entity record (behaviour memory; no `moveEntity`), the snapshot grid's cell side (capped at 45), the nine tick phases (PR 436), what the page draws for an entity box (PR 455), and measured ghost copies. Open question 2 is marked moot. The implementation plan's step text (clearance above 45, default 512, `moveEntity`) is left as written; it records the plan. Post-mortem: `docs/rdr/post-mortem/024-entity-ghost-layer-and-live-bubble-extent.md`.
- 2026-12-29: Bubbles in one process no longer exchange ghosts by default. They sense from one index over all their snapshots, with the same results; the exchange stays for bubbles in different processes, and its tests run it. A prey asks that index for its 7 nearest prey and the hunters in range, instead of everyone in range.
