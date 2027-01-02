---
title: "Event-Driven Simulation: Entities as Prime-Mover Events on a Live Spatial Index"
id: RDR-026
type: Architecture
status: accepted
priority: high
author: self
reviewed-by: self
created: 2026-12-29
accepted_date: 2026-12-31
related_issues: []
---

# RDR-026: Event-Driven Simulation: Entities as Prime-Mover Events on a Live Spatial Index

> Revise during planning; lock at implementation.
> If wrong, abandon code and iterate RDR.
> Prose: see REGISTER.md beside this file.

## Design direction

On 2026-12-31 UTC the owner chose direct handover, with the Delos
log deciding takeovers. Design B of RDR-027 applies to real-time crossings.
The owner reopened D2, D4, D7 and D9 of RDR-025.

How it is organised:

1. **Foundation**: the model. Every statement there is the project owner's
   decision, including the change of direction recorded above.
2. **Problem Statement**: what in the repository does not follow the model.
3. **Technical Design** (D1 to D9): how the model is built. Each part says which
   of its statements the owner decided and which are the author's proposal.
4. **Open decisions**: what remains for the project owner to decide.
5. **Research Findings**: what was read and measured, in short, with a pointer to each
   full record.

Terms are the usual ones of discrete event simulation and of distributed
virtual environments. Project names are given once beside them.

## Context

### Background

The tick demo rebuilds spatial state on a schedule shared by the
animals. The event-driven comparison asks whether agents can react
at different times while looking up positions in one live index.

### Technical Environment

Use Java 25, Prime-Mover controllers and lucien spatial indexes.
E1 distinguishes the runtime selected at the design baseline from
earlier measurements. RDR-027 supplies the distributed protocol.

## Foundation

### F1. Space: one hierarchical index with nested frames

- All of space is one spatial index, and the index is hierarchical. The root
  cell is the whole world: a cube, or the root tetrahedron. About 21 bits per
  axis locate a cell under it. Any cell can be the root of another index with
  21 bits of its own, to any depth.
- Each index in the hierarchy has its own local coordinate frame, fixed by the
  system.
- A location is addressed by a path of cell keys, one per level. The project
  calls this address the *spatial tumbler*. The class `SpatialTumbler` in the
  simulation module today is a load balancer and is something else.

### F2. The index is the single authoritative store of spatial state

- The motion of every entity, voxel or other thing that occupies space is held
  in the index. Entities update the index and query it.
- There is one authoritative copy of every entity's motion, held by the region
  that owns the entity. No snapshot per step, no index rebuilt per step, no
  spatial index private to the simulation.
- A region may hold dated, read-only copies of entities that a neighbouring
  region owns (F6). Such a copy is a message about the neighbour's past. It is
  never written locally.

### F3. Partitioning: a region per logical process

- The world is partitioned into regions. A region is a set of cells of the
  index; it has no fixed shape. The project calls a region with its process a
  *bubble*.
- Each region is simulated by one logical process: one controller, which owns
  the entities in the region's cells and manages those cells.
- A region can span several indexes of the hierarchy. Regions are many, and
  they change and move while the simulation runs.

### F4. Events and motion

- The simulation is discrete-event: state changes only in events, and each
  event is one thing that happens to one entity. A change of velocity, a
  crossing of a cell boundary and an encounter are each an event.
- No event performs an entity's whole update. A periodic update that senses,
  decides and moves every entity is a time step, and is excluded.
- An entity reacts to events. They are of two kinds:
  - *Internal events*, which the entity's behaviour schedules for the entity
    itself. The behaviour is an autonomous agent or a player's input, and the
    entity does not distinguish the two.
  - *External events*, which other entities or the environment cause: the
    entity is hit, pushed, bitten, or meets a wall.
- **Motion is by legs.** A leg is a straight path: a start point, a velocity, a
  start time and an end time. The index holds the leg. An entity's position at
  any time is computed from its leg; nothing writes a position per step. An
  entity changes its motion by an internal event that replaces its leg. An
  entity whose behaviour schedules nothing stops at the end of its leg.
- **Events that follow from a leg are computed and cancellable.** The time at
  which a leg leaves a cell, and the time at which it brings the entity into
  contact with something, are computed when the leg is set and posted as
  events. When the leg changes, those events are cancelled and computed again.
  This is what cancellable events are for.
- Perception is a query, not an event. An entity senses its surroundings by
  querying the index during one of its own events. Perceiving and deciding are
  one event; moving is not part of it. Perception is limited as real senses
  are: a field of view and a range, not complete knowledge of the
  neighbourhood.

### F5. Time and order

- Each logical process has its own simulation time (its local virtual time), in
  which it orders and executes its events. Wall-clock time is outside the
  system's control. The project's names for the two are *kairos* and *chronos*.
- There is no global clock and no total order of events across the system.
  Within a region, the controller's event order is total. Between regions the
  order is partial: only the causal order given by the messages that passed
  between them.
- **How far one region's time may run ahead of a neighbour's is a setting of
  the region**, over one mechanism. Every message between regions carries the
  sender's region, the sender's simulation time and a sequence number. The
  receiver records the time at which it applied the message and the difference
  (the *skew*). The setting has three values:
  - *real-time* (the default): a region never waits for a neighbour. Real-time
    requirements decide this.
  - *strict*: a region does not pass its slowest neighbour's time plus a fixed
    window. A run of several regions in this mode repeats from its seed.
  - *bounded*: a region waits as in strict mode, up to a wall-clock budget, then
    goes on and records that it did.
- Repeatability across regions is a property of strict mode. It is not a
  requirement on the system as a whole.
- **An effect on another entity takes time.** An event that one entity causes
  on another is delivered after a *reaction delay*: a named setting, 50 ms of
  simulation time by default, never zero. An entity's change to its own state
  is immediate.
- CHOAM, the consensus layer of Delos, orders changes to who runs a
  domain. Ordinary crossings and interactions between assigned domains
  generate no consensus traffic.

### F6. What a region knows of its neighbours

- Near a shared border, a region holds dated, read-only copies of the legs of
  its neighbour's entities. The neighbour sends a copy when a leg changes; the
  receiver computes the entity's position from the copied leg (dead reckoning).
- The copies travel on lucien's ghost layer, as the stamped messages of F5.
- What one region knows of another is always that region's past.

## Problem Statement

Luciferase simulates entities that move in space. Two things in the project
exist for that purpose:

- *Prime-Mover*, a discrete event simulation framework. It turns a method call
  on a class marked `@Entity` into an event at a simulated time. A *controller*
  runs the events in time order, one at a time.
- *lucien*, the spatial index module: the Octree, the Tetree, the flat
  Morton-ordered index (`SFCArrayIndex`) and others, with nearest-neighbour and
  range queries over entities that are inserted, moved and removed.

The predator/prey demonstration (`PredatorPreyGridSimulation`, *the demo*
below) is the largest running simulation in the repository, and it uses
neither as the Foundation requires. Its animals are not Prime-Mover entities.
The world advances by a *tick*: a plain method, called from a loop, that copies
every animal's record, has every animal sense that copy, and then applies all
the moves. The animals find their neighbours through two indexes written
inside the simulation module and rebuilt on every tick, while the lucien index
that each region holds is never searched.

The two faults have one cause. A tick that treats all animals at once needs a
frozen copy of the world, so that the result does not depend on which animal
the loop reaches first. A frozen copy rebuilt every tick has no use for an
index kept up to date move by move.

### Enumerated gaps to close

#### Gap 1: The animals are not entities, and the world advances by a time step

No class of the demo is marked `@Entity`. `PredatorPreyGridDemo` calls
`simulation.tick()` from its own loop. Nothing is an event, simulated time is a
tick counter, and nothing can happen between two ticks.

What closing it delivers: each animal is an entity whose deciding, crossing,
striking, breeding and dying are events at simulated times (D1).

#### Gap 2: Sensing goes around the spatial index

A prey asks for its seven nearest prey and for the hunters within a radius; a
hunter asks for everything within a radius. These go to `NeighbourIndex` and
`BubbleSnapshot`, both in the simulation module and both rebuilt from copied
records on every tick. The Tetree that each bubble's store holds is not
searched by the demo.

What closing it delivers: an entity's motion is one record in a lucien index
and a sense is one query on it. The simulation module holds no spatial index
of its own (D2, D3).

#### Gap 3: The live index is too slow for one query per event

Measured (Research Findings, E2): a nearest-neighbour query on a live lucien index costs
8 to 20 microseconds where the demo's private index costs 0.6 to 0.8. With the
framework overhead under a microsecond in one experiment (E1), the
combined workload deserves measurement.

What closing it delivers: one search in lucien that walks the index by space
and stops early, holds legs, and answers at a measured cost the design can
afford (D3).

#### Gap 4: Repeatability is defined by a frozen copy, not by the order of events

The demo is *bit-exact*: the same seed gives the same positions to the last
bit, and a pinned digest of a run is a test. Today that rests on the frozen
copy.

What closing it delivers: a stated rule for what makes an event-driven run
repeatable, tests that hold it, and a new pinned trajectory (D8). The
trajectory will differ from today's.

#### Gap 5: The demo lacks a distributed event model

Each bubble can have a controller of its own. The existing demo does not define how
events in different bubbles relate in time, how an animal senses and is sensed
across a border, and how it passes from one bubble's controller to another's
with its pending events.

What closing it delivers: the time setting of F5, the border copies of F6 and
border crossing as an event (D5, D6).

#### Gap 6: Other parts of the simulation module are time-stepped too

The inner event `SimulationBubble.SimulationBubbleEntity.physicsTick(EventChain)` sleeps a fixed
interval and calls itself: a time step inside an event. The viewer, the
camera, and save and load read the world between ticks. The node of RDR-025 is
written as a tick. Inside the demo the tick is also the unit of things that
are not time: random draws and newborn ids are keyed by tick number, and
energy is counted in ticks.

What closing it delivers: a decision, part by part, on what is redesigned
under this RDR and what follows later (D7, D9).

## Proposed Solution

### Approach

Represent motion between events as a leg. Schedule the next relevant
change and query other legs at the observation time. Keep the region
responsible for its events until the handover rules transfer authority.

### Technical Design

The Foundation records the owner's decisions. Each part below distinguishes
those decisions from proposals. In particular, the reaction delay constrains
effects on other animals. It does not bound when a remote observer can see
a turn or when ownership can change. D5 and D6 address those separately.

### D1. An entity and its events

**Decided**. Motion follows legs. Crossings and contacts are predicted and
cancellable. An entity perceives and decides in one event without moving
in that event. It can replace its leg immediately. Effects on other entities take
the reaction delay R (default 50 ms).

**Proposed**. Each animal is a Prime-Mover `@Entity`. Use Prime-Mover
handles to cancel predictions. Annotate each entity subclass separately. Avoid
calling a superclass event method from an event, which can post a second
event. Keep model state independent of the executing thread. Only the
index holds the current leg. An agent and a player use the same behaviour
interface. Given a perception, return a leg or none and when to decide next.
A resting animal keeps a decision pending unless it elects to wait for input.

| Event | Who schedules it | Transition |
| --- | --- | --- |
| `decide` | The living animal or an admitted player command | Read the senses once. Choose a leg or keep the current one, and choose when to look again. A resting animal can wait for external input alone. |
| `cellCrossing` | The leg setter and each crossing | If the leg version matches, update the geometric cell. D2 governs storage in the border band and D5 governs transfer. |
| `contact` | The owner of a declared interaction | Check both versions in the observation that produced the encounter (D2). Strike at the computed point, push, or respond to a wall. |
| `legEnd` | The leg setter | If the leg is still current, replace it with a stationary leg at its endpoint. |
| `struck`, `pushed` | The actor at time t | The target's owner resolves the attempt at t + R. A push may change the target's leg. |
| `strikeResult` | The resolver at time u | At u + R, settle the hunter's outstanding attempt once. Only a living winner eats. |
| `starve` | The animal at predicted exhaustion | Preserve a due check through meal settlement. Die if the balance is still zero. |
| `birthCheck` | The animal at a scheduled opportunity or on a meal | Apply the demo rules once per instant after survival is settled. |
| `gestationEnd`, `cooldownEnd` | The animal | Check the generation when the interval ends. Preserve checks already due at the end of the interval. |
| `born` | A committed birth | Deliver the reserved child once at the recorded place and time, then schedule its first decision. |
| `died` | A lethal transition | Remove the animal from sensing immediately. Cancel its private work and retain the records needed to answer outstanding requests. |

Setting a leg increments its version, cancels predictions by handle and
recomputes crossings, the endpoint and affected contacts. Keep reverse
references for declared encounters, including a hunter tracking a prey.
A changed or withdrawn observation invalidates the dependent prediction.
For a remote target the hunter knows only the visible version (D6). A contact
is an attempt based on that observation. Only the target can confirm it.
A wall constrains the leg at contact. Any later behavioural response must
respect that constraint.

#### One prey, one meal within a retained history

**Proposed**. A strike carries a unique attempt ID, both animal IDs, the strike point in
a named frame, the radius and the due time. In D8 order the target's owner
first checks the result table. Otherwise it tests the prey's current position
against the original strike point. On the first in-range hit on live prey it
marks the prey captured and records the winner **in the same transition**.
Subsequent attempts miss, including those at the same time. Cleanup cannot
cancel the reply. Death leaves a record that answers late attempts with a
miss. A change of owner forwards the attempt with its original ID and time.
Retries return the recorded answer. The hunter credits an attempt at most once
within the retained history.
Keep results and death records until all possible senders have closed the
relevant input intervals and acknowledged settlement.

**Recovery scope (research-18).** In strict mode protect the winner,
death record and pending reply before releasing success under D6.
Protect consumption with the hunter's settlement before publishing its
effects. Recover that history or block. In real time, a surviving hunter
can retain credit while the prey's region rolls back before the strike.
A new attempt can then win in the restored history. Checking the attempt ID
prevents duplicate settlement on retry within the retained history. Report the affected
interval and exclude such runs from claims of exact settlement.
Apply the same limit to bounded execution after a real-time fallback.
This example illustrates the existing rollback exposure. It grants no
additional loss allowance.

#### The demo's timers

**Proposed**. Keep the animals an unscripted example of agents. Their
steering frequency should not set how quickly they starve or breed.

- Charge energy for elapsed simulation time. Keep fractional energy in
  fixed units and round a deadline up to the first representable instant.
  One unit left at a drain of 0.6 per q reaches zero at 2q. Clamp at zero.
  Pay the old rate through t before changing it. Preserve a check due at t
  even if the animal rests. Credit meals, then kill any hunter still empty.
  Only future deadlines can be cancelled by a rate change.
- Give each animal its own birth check at the demo's reference interval,
  independent of steering. Prey use the existing crowding-adjusted chance
  once per opportunity. Hunters check energy and nearby hunter count at
  those times **and when fed**, so a short opportunity after a meal counts.
  Combine checks due together. Use the existing `birthEnergy` and
  `birthCompany` limits. A dead parent or one with a birth pending cannot
  start another.
- Reserve the child ID, location and endowment once. A hunter gives half
  its energy in stored units, keeping the odd unit. Require positive shares
  and update its starvation deadline. Propose delivering the child after R.
  Once reserved, the birth survives a move or the parent's death. A retry
  cannot charge twice or create a second child.

Use parent ID and birth ordinal for child IDs. Treat a birth as an
example of deferred entity creation. The reservation, delivery and
handover all carry the same creation ID. A reservation alone does not
prove delivery. Before replay, reconcile pending creations with accepted
departures under RDR-027. Suppress a delivery already proved to have
happened, including after the child has died or moved again. Retain the
exact consumed IDs and advance the parent's next ordinal beyond every
known allocation. A higher ordinal alone cannot cancel an earlier pending
event. Move this evidence with the parent and retain it after parent death
while an older image can replay the event. This protects identity across
a crash even when real-time accounting rolls back.

A buffered transfer proves neither acceptance nor a committed creation.
Follow RDR-027's recovery table. With complete evidence of nonacceptance,
replay a saved reservation once with the same ID. If the real-time image
predates reservation and no obligation survives, roll back the creation
and retire that ID if the buffer can survive recovery. In the first
fixed real-time trial a never-installed volatile buffer can instead be
discarded under the old epoch fence. This assumes one receiver applying
the log in order and no observable effect from buffering. Preserve all
accepted creation evidence through recovery. In strict mode restore protected work or stop and
report. Never infer delivery from an ordinal alone.

Key random draws by seed,
animal, purpose and occurrence. An extra steering call cannot consume a
birth draw. The demo is judged by D9.

### D2. The index holds legs

**Decided**. The index computes position from the leg at query time.
**Proposed**. Give the run a fixed simulation time unit q and a specified
coordinate precision. Choose q before the run and represent deadlines as
integer multiples of q. R and the strict window W are positive multiples of q.

Store the leg in lucien's entity record. At representable time t
compute the geometric cell from the evaluated position. File the entity
there while that cell belongs to its executor's region. Use one deterministic rule for points on shared faces, edges
and vertices, including the outer world boundary. Choose the least incident
cell key in a common frame on exact ties. Use the same rule for lookup,
crossing and transfer. A leg change in the same cell writes in place.

**Storage at a border (research-17).** F3 refers to the cell that holds
the record during execution. Distinguish the geometric cell
from the cell holding the record. Between the face and the transfer
margin, keep the record in the last cell owned by the source. Track the
geometric key separately for predicting crossings. Extend the holding
cell's search bounds and its ancestors to enclose the leg through the
next update, including a wait at the margin. Refresh those bounds on a
turn, stop or refiling before queries. On re-entry, file in the current
local cell and cancel the pending departure. No neighbour cell is written.

Compute the first later representable instant when the geometric cell differs.
Evaluate the destination directly, even if several faces were crossed.
Compute contacts separately along the swept segment, including tangencies
and endpoints. Round first contact up to the next representable instant
and retain the physical contact point. A short encounter entirely between
two instants still counts. Clip motion at an impenetrable wall. The error in
delivery time is less than q. Reject a configuration whose maximum travel
per unit could skip an intermediate ownership region unless the route can
be handled explicitly. Check the actual swept route, including thin corners.

**Which observation counts?** For a swept contact in (t − q, t], retain
the observer's two leg versions, frames, interaction ID, contact point and
time from the interval just ending. A sweep tests the whole path between
two instants. A change already visible at the start invalidates a stale
prediction. A copy becoming visible at t applies to the next interval,
including when contact is exactly at t. Transfer the ending evidence with
the animal. The destination resolves it once before binding predictions
to its own view. A more recent local leg cannot erase the attempt. The
target still decides whether it succeeds when the effect arrives.

The positive delay applies to behavioural feedback. Resolve an initial
overlap once when establishing the interaction, then rearm only after
separation. Resolve coincident faces in one lookup. Never round a geometric
event up to a behavioural delay. D8 orders all due crossings before queries
and endpoint contacts before leg expiry. Test the precision and q against
the smallest interaction radius and fastest declared speed before choosing
defaults.

### D3. Perceiving: one spatial walk in lucien

**Decided**: perception is a query on lucien's index, shaped as a sense, and
the simulation keeps no index of its own. **Proposed**: the search below and
the order of its results.

- lucien gains one search that walks the index by space, nearest cells first,
  and stops when no unvisited cell can hold a better answer. It serves three
  queries: everything within a radius, the k nearest, and everything in a view.
- Use the extended bounds from D2 for traversal and termination, then
  test the leg at the observation time. Include dated copies under D6
  and suppress duplicates before counting neighbours. Bypass the
  mutation-based result cache for these queries. Time alone can change
  the ranking (research-19).
- A view is a new shape: an apex, a heading, a half-angle and a reach (a sector
  of a sphere). The frustum stays for cameras and gets the same walk.
- Results are ordered by squared distance, then entity id. Distances are never
  rooted before comparison. Break equal computed squares by ID.
- Cost today, per query: 8 to 20 microseconds (E2). Cost to aim for: near the
  demo's private index, 0.6 to 0.8.
- Checked against brute force on every index.
- No notification or subscription facility is added to lucien.

### D4. The region and its controller

**Decided**. The region's controller is the only writer of its cells.
**Proposed**. Simulation queries use only the region's live state and
observations admitted by D6. In the border band the source queries
its indexed leg and the neighbour queries its admitted copy, even when
the geometric point is inside the neighbour. A read lock on a faster neighbour could expose
its future. The viewer may read a completed local instant under a lock and
display its date. It cannot feed that read back into a decision.

Real-time controllers execute overdue events in order and report lateness.
They drop none. If a behaviour adapts to load, record the chosen action as
an external input. Disable that adaptation in autonomous strict runs.

### D5. Crossing a region's border

**Decided**. The Delos log decides takeovers. An ordinary crossing between assigned domains is a
direct handover. It produces no CHOAM transaction, including on retry.
This supersedes the earlier plan to submit a move before the crossing.
[RDR-027](RDR-027-workers-outside-the-delos-group.md) describes the
directory and the selected recovery rules. Each participant checks its
own lease, regardless of member count. There is no optimistic rollback
during normal execution. A crash can still roll back real-time state.

A keeper holds a backup for another worker. An inherited base is the
confirmed image that a successor still depends on from a previous
assignment. L is the world-wide travel limit for an arrival waiting
for backup confirmation (RDR-027).

**Decided for real-time crossings**. Send directly and reconcile by reports
after takeover. The source keeps the outgoing state until a confirmed
backup of the destination covers the arrival. A direct receipt can relay
that confirmation. An installation or transport acknowledgement alone
cannot release the outgoing state. Permanent loss of the node and both keepers loses
the region's entities. Stop and report the region. Preserve neighbours' obligations.

**Decided for workers outside the control group.** In a three-worker
world, if one dies, an affected second crossing waits for the log to
record the loss and for a new backup to confirm. This can take about as
long as takeover. The world can continue with one keeper and reports
reduced protection. Permanent loss of both remaining holders loses that
region's entities. With two workers left, takeover needs an operator.

**Decided for stopped regions.** In real time, a recovering region R
may skip stopped Q's report only if R's host had already applied the
confirmation of Q's last confirmed backup when it captured R's recovery
image. Use the evidence in that image, even after another takeover.
If the evidence is absent or stale, wait and report the dependency.
This exception never starts Q or discharges work owed to it.

Use each region's inherited base where applicable. At capture, record
each region's confirmed base by node, run and backup name within the
same world incarnation. Omit stopped Q's report only if the entry for Q
in R's selected image names exactly the base bound to Q's Stop. Neither
block height nor the current host's progress establishes this.

Only an operator may initiate Q's restart through the Delos log, from
the exact confirmed image named by Stop. A reappearing copy alone
cannot schedule events. Restore the required reports, pending inputs
and current authority before execution. This is distinct from loading
an entire world. Reject a repeated or stale restart in the log before
it can schedule any work. The exception depends on the confirmation wait even
within a worker. Revalidate it before relaxing that wait. It supplies
no missing strict input or time promise.

The owner retained the four-member minimum for moving a whole region.
This design interprets the minimum as applying to the log committee.
Workers are counted separately for declaring silence. An ordinary
crossing checks authority and leases without counting members. A
takeover needs a log decision. Requiring four members still present
in the view would block recovery when one of four fails, so RDR-027
does not propose that additional test for takeovers.

**Owner decision for the first node implementation, 2026-12-31.**
Number every change of region, including within a worker. A newly
arrived entity continues moving up to L but cannot cross again, even
back, until a confirmed backup covers its arrival. Removing the local
wait later requires a separate decision. The first transfer trial has
fixed regions and volatile buffers. Saves and strict execution require
additional work.

On repeated takeover reconcile the entity across every inherited
region image before replaying any event. An acceptance in a different
region can suppress a restored creation or a live copy.

For real-time retries apply RDR-027's confirmed sender count and list
of still-owed slots together. A sender backup taken after departure
must also have cleared the obligation before the receiver can forget
acceptance. Use only the confirmed images identified by the takeover.
The numbered trial with the wait uses these checks without a separate
hold on every acceptance from a failed run. Exclude unnumbered local
moves. The model produced duplicate execution even with that hold when
a successor knew only of another region's acceptance and the evidence
of an outstanding departure was elsewhere.
A closed transport slot cannot complete a strict input.

**Proposed**. Treat a region as one domain in the first trial. Its epoch is
the generation of its assignment in the directory. A leg generation changes
whenever its animal changes leg. They guard different things.

1. Predict the crossing locally. A turn cancels the prediction without
   reserving the destination. If a turn at 90 replaces a crossing into B
   at 100 with one into C at 91, only C receives a transfer.
   Schedule the margin event separately from cell events. A leg can
   reach the margin without another change of geometric cell.
2. At crossing time c, the source finishes the interval ending at c before
   any ordinary event at c. Check the leg generation and destination cell.
   When departure is permitted, stop the animal and replace the live
   index entry with the outgoing obligation before sending under the
   selected RDR-027 recovery rule.
   While in transit it has no executor. The source can retry the same ID,
   never resume it on timeout. A later turn is input to the destination.
3. Carry the leg and frame, ending observations, due checks, random counters,
   reservations, creation IDs, ordinal counters, attempts, outcomes,
   input positions and pending events
   from D7. Preserve their IDs. Invalidate source handles. A strike sent
   to an old address follows the forwarding record without acquiring a new
   delay. Keep forwarding and duplicate records until old routes drain.
4. The authorized receiver records acceptance once and installs the
   live record in its own cell as part of that transition. Until then
   neither controller executes the animal. The evidence required
   to clear the sender's obligation depends on RDR-027. A bare transport
   acknowledgement never suffices. Restore the ending view for D8 before
   binding predictions to new observations. A removal follows the animal
   as a numbered input. A change of route preserves the transfer ID.
5. Send delays remaining at c. In strict mode map c to the destination's
   logical time and add the delays there. Ten units left at 100 means due
   at 110. Hold dependent work at c until the transfer and inputs are
   complete. In real-time mode, or after a bounded timeout, other animals
   continue. Rebase delays once when the receiver first activates the
   animal. Record skew and apply overdue inputs late, never rewind.

Keep the border margin in both modes. In strict mode it is a fixed
distance in model space. Crossing at the first change of cell remains a
protocol test. Between the face and the margin, keep the current executor
and include the displacement in ghost coverage. Use D2's holding
cell until departure. If blocked, stop in the band before passing the
margin and keep the source record. A second handover waits
for confirmation of the first. Show the animal waiting if it reaches the
distance limit L or the destination has no live host. Never resume a
departed animal on timeout.

### D6. Between regions

**Decided**. Use stamped messages, three per-region time settings, read-only
ghost legs and a positive reaction delay.
**Proposed**. Each message carries the F5 fields, run, membership version,
event ID, payload and delay. Record the actual application time and skew.
For strict runs map neighbouring logical times to a common simulation unit
and starting boundary. A strike at t is due at the mapped t + R. Delivery
latency cannot restart R. Other modes use local admission and record it.
CHOAM orders domain assignments. Time messages do not decide membership or ownership.

#### What can an agent see?

**Proposed**. Give remote observations a separate latency S, initially R. Choose
S as a positive multiple of q. At time t a strict observer uses the latest applicable copy dated at or before t − S.
Extrapolate that leg to t, stopping at its endpoint. A turn at 100 ms cannot
change a neighbour's decision at 101 ms with S = 50 ms. Provide initial
copies before the first decision as part of the starting state. On transfer,
seed the old owner with its last observation and carry the history needed
by the new executor. This model gives a local agent fresher information than a remote one. Moving the border
can therefore change behaviour.

For every potential observer region, intersect the swept leg with its
cells expanded by maximum sensing reach, allowed ownership slack and the
distance the mover can cover during S + q. The extra quantum q is needed
because a contact ending at t uses the observation in force at t − q.
Include corner neighbours and distant cells within reach. Schedule
publication on entry even if the leg never changes. Publish replacements
to existing readers on a change and send dated withdrawals on exit, death
or transfer. A replacement invalidates obsolete entry and exit predictions.
Include births and stationary legs.
When bounds cannot be certified, publish to all potentially affected regions.

Use entity, owner version, leg generation and sequence to reject stale
copies. Keep versions through their observation intervals. At a transfer,
switch the remote source once at c + S and suppress any copy of a locally
owned entity. Index immutable copies by their swept bounds in lucien and
test the extrapolated point in D3. Deduplicate by entity ID. An observer
can still act on stale information. D1 settles the actual outcome.

#### How does a strict controller advance?

**Proposed for strict regions, not yet modelled.** Before releasing a
transfer, effect, phase boundary or final time promise, protect it and
the state needed to honour it at both keepers as in RDR-027. A silent
keeper delays release. Bind each acknowledgement to the strict keeper
configuration and run. On a change, pause release, fence the old
generation and transfer every protected input and potentially releasable
promise through a common cutoff. Both new keepers must attest coverage
before resuming. An old acknowledgement cannot release work after the
cutoff, even when the owner run is unchanged. Stop strict progress and report if recovery
cannot reconstruct a released promise. Seed repeatability gives no
guarantee of exact replay across a crash.

For the first trial freeze the participants and routes for the instant.
Include every possible forwarding destination. Use all peers if the
neighbour set cannot be proved sufficient. At c = b + q, after finishing
b, exchange two sets of records. Each sender identifies the instant,
phase, stream and last sequence it covers for each recipient. Send even
an empty phase boundary before waiting. A boundary that overtakes data
does not fill a gap. Neither phase waits for a transfer receipt.

1. **Initial inputs.** Send departures, observations and effects due at
   c on the routes known at b. Close only this initial set. Collect all
   initial records covered by the bounds and stage the new locations without running arrivals.
2. **Forwarding.** Using those locations, send inputs addressed to former
   owners to the final executor, retaining their IDs and due time. Allow
   only one handover per entity at c. Require a direct route to the final
   executor in this phase. If another hop is needed, stop and report.
   Once all forwards have been sent, promise no further input through c.
   The promise covers both phases. A receiver waits for every promise
   and completion of every covered logical input before running D8.

An event ID identifies the work. A stream and sequence identify one
delivery attempt. A takeover changes execution authority and can move
that work to another stream. For each original slot in the promise,
require installation of its exact logical input, either directly or
through the verified mapping in RDR-027. An equal sequence on a new
stream proves nothing. A sealed transport prefix stays frozen. Persist
completion and the phase commit with the consumed IDs so a second
takeover cannot apply an input twice.

Persist the phase, staged locations, pending forwards, covered prefixes
and consumed input IDs. Resume an incomplete exchange from that state,
retrying with the original IDs. A late input outside a final promise
breaks the protocol. Stop and report it. No transfer may depend on an
ordinary event at the same instant.

Never run past the slowest neighbour plus W. The simple exchange advances
by q, so a larger W buys nothing yet. A turn can leave only q notice.
How to exploit a longer window and prove coverage of changing routes
remains open. A failed peer stalls dependent strict work until its domain
has a successor with complete history and the old owner is fenced.

**Proposed test oracle only.** With fixed regions, send every effect to
every peer when caused, including local effects whose target could move.
At each q, exchange initial prefixes, resolve destinations, then exchange
final promises with empty forwarding sets where broadcast suffices.
Only the executor consumes the effect. Repeat
through the stop time. Compare the neighbour implementation with this
slow reference. The demo does not require a world-wide exchange per q.

**Proposed for real-time mode.** Admit available inputs without waiting.
A copied leg carries its age at send. Date it on receipt, advance from
that age and record the admission. A newly received remote effect waits
R from first local admission. Forwarding and retries preserve the remaining
delay. Within the retained history (D1), keep logical outcomes across stream changes until no eligible
image, retry or forwarding route can replay the input. Age alone cannot prove a retry impossible. Bounded mode
waits for closure up to its wall-clock budget and records any overrun.
Apply late inputs at the next open instant in D8 order, logging original
and actual times. Never infer ownership from a timeout. The strict promise
covers only a closed set of strict peers. A mixed-mode run records its
boundary inputs for replay. Moving partitions require draining the old
membership version and installing new routes and initial copies before resuming strict
work. Dynamic reconfiguration and the RDR-027 worker channel remain open.

### D7. Viewing, saving and loading

**Decided**. Migrate a running world only through a complete save. No in-place upgrade.

**Proposed**. For one controller save after a completed instant. Store
the local time, legs, behaviour, counters, outstanding results and input
log position. For each pending event keep its ID, kind, source, target,
remaining delay, ordering key, arguments, guards and cancellation links.
A pending strike keeps its original point. Preserve the ending observation,
due checks, creation dispositions, ordinal counters and reserved births.
Save outstanding promise slots, replacement mappings, installations and
phase commits. Rebuild handles and reverse references on load. Never
serialize a controller or closure.

**Decided.** After a full stop, start a new log from the last complete
save. **Proposed.** Commit a globally unique world incarnation in its
first entry, even for repeated loads of the same save. Rebind saved
references together and reject traffic from every earlier incarnation.

**Distributed saves under direct handover.** The following rule passed
bounded model checks for assembly. End-to-end restore remains open.

1. On applying a save mark, each host records its immutable part or
   refuses in that same simulation step. If any region still awaits
   takeover reconciliation, abandon the save. Never reconstruct a missing
   part from a successor's later state. Two failures can then put one
   entity in two parts.
2. Stamp messages, reports and any direct receipts with the latest mark
   applied by their sender. A receiver holds them for the save only until
   its own log reaches that mark. Then process them subject to the usual
   epoch, input ordering and strict time checks. Neither a part nor a
   save outcome is required to release that hold, even on reconnect.
   A receipt relaying backup confirmation must identify the handover
   and both region epochs. Recheck both when processing it. Ignore
   stale evidence and reconcile through the current route. Otherwise
   an early receipt could erase the only departure saved at the mark.
3. During assembly match each outstanding transfer against acceptance
   by entity ID and handover number within the saved incarnation. Stream
   slots can change across takeover. Count each live entity and pending
   delivery once. Preserve event order, creation IDs, inputs, effects,
   strict promises and remaining delays. The model did not check these
   event records or actual loading.

**Proposed publication under RDR-025.** Two named save holders normally
assemble the same cut independently. They stage the files before sending
their checksums to the log. Matching preparations allow the log to declare
completion. A reader still needs the complete result and matching files.
After a full stop, prepared bytes alone cannot authorize a load. Preserve
the prior save throughout publication. Keep log progress and event
processing independent of disk work after capturing the immutable part.

**Event worlds.** RDR-025's proposed format 2
folds outstanding transfers into target state and omits undelivered
reservations. RDR-025 at `b040a4e6d` proposes limiting it to tick
worlds. Refuse an event mark before making any part until a distinct
versioned event payload exists. Refuse to
prepare, repair or load it as a state-only world. A committed creation
is independent of its parent's continued existence. A reservation
debited before a parent's death and due after the mark must survive
under its original ID without a second debit.

Freeze each part when its region applies the mark. Compute remaining
delay from the simulation time recorded there. Vary assembly and repair
times in the test and require identical bytes and firing order. Use
only the marked part for an entity owed to another region, including
its pending records.

Require canonical records for pending events, creations and their
allocator positions, causal input and output positions, clock and
ordering state and any outstanding phase. Preserve the D7 fields above
even when a target is in transit. Resolve ownership once. Never also
schedule the same delivery as an independent event. Include the event
payload digest, schema and model settings in the manifest that both
holders prepare. Compare the reconstructed event inventory to the
captured inputs before voting prepared.

**Recovery check.** Follow RDR-027, “Recovery after holder rotation”.
For one load, consult every reachable node's `saves.pb`, including
non-holders, and check earlier as well as current holders. Keep staged
files of unknown outcome across checkpoints. A list gap, lost disk or
unreachable node can hide a later mark. Report uncertainty and any
known loss interval. Never infer a refusal from absence. Under
RDR-025 at `35eb2bb18`, a terminal list entry and a separate
`result.pb` have equal authority when persisted from this load's
decided log state. Either complete record suffices when it
matches the load, mark and manifest checksum. An opening entry or
prepared bytes alone prove nothing. Reject conflicts even on manual
selection. Preserve the original proof through reload and verify the
event payload separately. Search reachable roots even when their
lists omit marks. If coverage cannot exclude a newer mark, the design
requires the operator to name the verified save in the restart plan.
Keep the existing command unchanged until the operator policy is approved.
A node installing a checkpoint verified against the same log chain can write
both proofs for the explicit last complete mark and its checksum.
This says nothing about older marks omitted from that checkpoint.
An offline loader cannot issue proofs from checkpoint files.

The first fixed-region handover trial has no distributed world saves
or reload. It still needs confirmed backups for live recovery. Before
enabling event saves, exercise publication, repair and actual reload
together. Before activating controllers, verify the selected
manifest and payloads, rebuild each pending event once and rebind all
saved references to the new incarnation. Check transfer identities,
relative deadlines, input positions, random counters and actual next
event order. Reject missing state. The separate publication model
treats the world as a checksum. It does not establish event continuity.
Compare a restored D8 trace with uninterrupted execution for the same
strict inputs and partition. For real time check ownership and recorded
admissions, allowing the documented rollback.

### D8. Repeatability

**Decided**. Strict runs repeat across regions for the same inputs without
failure. The other modes need not. In strict mode complete D6 before
committing any of the steps below.

**Proposed**. Test runs with the same seed, starting state, model settings
and inputs. For each instant t apply these rules in order.

1. Finish accounting through t with the old rates. Retain the checks and
   encounter evidence for the interval ending at t. These travel with the
   animal, even if its new owner has fresher information.
2. Apply D2 storage changes and D5 transfers before queries. A face
   inside the border band does not by itself change the executor. Resolve the retained contacts
   once against the ending view. Expire legs, admit observations effective
   at t and bind new predictions to the resulting view.
3. Settle due effects and meals. Check starvation against the resulting
   balance, even if a new rate is zero. Deliver reserved births, settle
   other deadlines, then run due birth checks and decisions. A meal can
   save a hunter. A dead animal cannot start a birth.
4. Within a phase sort by target ID, seeded tie value, then full event ID
   (origin, purpose, occurrence). Reserve origins for input and environment.
   A meal flags a check in step 3 inline. It never posts a second event at t.
   Queue new events only for later instants.

Use `submit` to bring input to the controller. Sorting newly arrived
messages cannot put one ahead of an event already posted at that time.
Test a Prime-Mover ordering key or separate admission and resolution phases
with a deterministic resolver. Neither can repair missing input. The
mechanism is open. Keep execution and cancellation in Prime-Mover.

For replay, record player commands, external failures, load responses,
mode changes and received messages with payload, logical admission time
and order. Record timeout decisions as well as skew. Replay injects these
records with the wall clock disconnected. A live player run needs that
input trace. Compare committed transitions and outcomes as well as final
positions. A different partition is a separate experiment because D6
changes the information available to agents.

### D9. What goes

**Proposed.**

- Keep the demo's `simulation.tick()` as the comparison baseline.
  Defer converting the separate `SimulationBubbleEntity.physicsTick(EventChain)`
  path and its callers (research-21).
- `tick()`, the frozen copy of the bubble and the per-tick neighbour index stop
  being used by the demo once the event-driven path passes its tests. What
  becomes of each class is the owner's decision, part by part.
- The animals will behave differently from today, because they no longer all
  update together. The bar is the demo's: unscripted, repeatable, the
  populations survive, and it looks good.

### Order of work

1. lucien: legs in the entity record, the spatial walk and the view shape (D2,
   D3), with their own tests and measured costs.
2. One region, one controller: entities, behaviours, the event table, birth and
   death (D1), with the repeatability tests (D8), beside the existing tick
   path.
3. The viewer, the camera, save and load on the new path (D7).
4. Several regions: border copies, the time setting, crossing with its pending
   events and direct handover (D4, D5, D6).
5. The demo moves to the new path (D9).

## Open decisions

The following choices are proposals for the owner.

1. How much border slack is permitted within the sensing clearance?
2. The D1 event table, guards, resting policy, capture and settlement rules.
3. The demo timer interval, hunter birth checks, endowment and whether a
   reserved birth should arrive after R. At 50 ms, 10,000 individual
   checks per interval cost 200,000 events per second. Measure that load.
4. The time unit, numerical precision, boundary rules and minimum delay for
   behavioural feedback. Decide which swept routes the first model admits.
5. Remote perception latency, extrapolation and ghost coverage. Decide
   whether behaviour may depend on the partition.
6. The strict window, neighbour promises and proof of progress on changing
   routes. Use the all-peer protocol only as a test oracle.
7. Delays versus clock times at handover, mapping strict time, and when
   a delayed transfer takes effect in the other modes.
8. Queue order versus the D8 key on restore, where to enforce that key,
   and what RDR-025 saves need for bit-exact continuation.
9. The overload policy, external input log and mixed-mode replay.
10. Query ordering, the first lucien index and regions spanning indexes.
11. The demo transition, including the viewer and persistence.

## Research Findings

### Investigation

Each entry is a T2 record, `Luciferase_rdr/026-research-N`, or the record
named. Marks: ✅ verified by source search or measurement here; ⚠️ documented,
based on the sources cited below.

### Key Discoveries

#### E1. Prime-Mover

These are historical measurements. The revision starts from Luciferase
`a1afcf213` (PR 552), whose root POM selects 1.2.0. For 1.3.0, check
`isCalledFromEvent()` and `controller.run(Runnable)` during setup and restore.
Neither is assumed to order simultaneous events.

- ⚠️ **Controller threads.** In 1.2.0 nonblocking events share a
  controller thread. A blocking event parks its thread and another
  continues the loop. Discard the early per-event thread estimate.
  The rates below apply to the builds measured. Measure the actual
  workload on the selected build. (Devi.java:45–47, research-5)
- ✅ **1.1.0 (released; used by Luciferase at PR 548).** Events at
  the same time run in posting order. `Kronos.eventOf(delay, call)` returns a
  handle with `cancel()`. `controller.submit(call)` hands a call to a
  controller from another thread, in the sender's order. A subclass needs its
  own `@Entity`; `super.method()` on an event posts a second event. With 10,000
  entities, 25,000 pending events and 2.7 million cancels, the queue stayed
  within twice the pending events; a cancel and repost costs about 110
  nanoseconds. (research-16; T2
  `Luciferase/rdr-026-prime-mover-combined-branch-test-2026-12-29`)
- ✅ **Event rate, 1.1.0**, one laptop: 136,000 to 460,000 empty events a
  second depending on the controller, 800 to 1,040 bytes an event. One region
  of 10,000 animals deciding 20 times a second would need 200,000.
- ✅ **The single-thread development build tested before 1.2.0** runs all
  of a controller's events on one thread. Measured against Luciferase: 5
  million empty events a second for 10,000 entities with cancel and repost, 199
  nanoseconds and 376 bytes an event; the full simulation suite passes with
  changes prototyped on a local branch. With one lucien nearest-neighbour query
  and one move in each event the rate is 20,500 a second: the event's own work
  takes 48 microseconds and the framework 0.7. (T2
  `Luciferase/prime-mover-faster-loop-r5-2026-12-30`, `-r4-`,
  `prime-mover-1.2.0-upgrade-notes-2026-12-30`)
- **What follows.** The combined workload needs measurement. At
  48 microseconds an event, one thread carries about 20,000 events a second,
  where 10,000 animals deciding 20 times a second need 200,000.
  Whether legs reduce total work depends on crossing and contact rates.
- ✅ **A fault in GraalVM 25's default compiler** (a scoped value seen as bound
  on a virtual thread that never bound it) stopped event loops on an earlier
  Prime-Mover commit. 1.1.0 avoids it by using thread-locals. A 34-line program
  without Prime-Mover reproduces it on GraalVM 25.0.3, 25.0.5.1 and 25.6.5.1.
  Reported to GraalVM.
- ⚠️ Prime-Mover has nothing that coordinates simulated time across
  controllers: no lookahead, shared clock or rollback. On 1.1.0,
  `RealTimeController.submit` stamps a submitted call with wall-clock time.
  Luciferase must implement the time setting of F5. (research-3)
- ⚠️ The controller and its queue cannot be serialized. (research-4)
- 1.0.6's faults (same-time order, no cancellation, no hand-off between
  threads) are in research-1, 2, 4 and 10. They no longer apply.

#### E2. lucien today

- ✅ **Answers are right.** Every lucien index gave the demo's own answers in
  4.93 million prey queries, and the pinned trajectory test passed with each.
  (research-11; T2 `Luciferase/demo-on-lucien-index-e0-results-2026-12-29`)
- ✅ **A query is slow.** One prey query, microseconds, at 2,000 and 10,000
  entities: the demo's private index 0.63 and 0.79; a live `SFCArrayIndex` 10.5
  and 20; a live Octree 11.6 and 20; a live Tetree 7.9 and 8.9. The Morton
  search tests 858 to 1,787 candidates where 35 to 39 are in reach: it scans
  one interval of the curve and does not stop at the k-th neighbour.
  (research-11, research-7)
- ✅ **A move is cheap**: 0.5 to 0.8 microseconds. (research-11)
- ✅ **A view-shaped query does not prune by space** today: the frustum query
  tests every occupied cell and is no better than a plain scan. The cheapest
  view query is a sphere search followed by a view test, 8.8 to 17
  microseconds. (research-15)
- ⚠️ The existing cache checks an index modification count. A leg
  can move without changing it (KnnSearcher.java:171–180, research-19). The rooted-distance tie is
  real on a constructed pair, at an estimated 1.3 to 2 in 10 million queries.
  (research-11)
- The 48 microseconds of E1 and the 8 to 20 here come from different
  workloads and densities. They have not been reconciled.

#### E3. Established models

- ⚠️ **Nearest neighbours.** Hjaltason and Samet 1999: one queue ordered by
  distance holds tree nodes and objects and can stop when the caller
  has enough. This result gives no cost bound here for an array in
  Morton order without a tree. (research-9 supersedes research-8)
- ⚠️ **Time across regions.** Research-9 describes conservative windows
  based on the earliest possible remote influence. The previous draft used
  the reaction delay for that bound. Perception and migration invalidate
  that inference. D6 proposes explicit promises. Optimistic execution
  would need rollback and is outside this design.
- ⚠️ **Events at the same time.** McGlohon and Carothers: an order that survives
  a different partition needs a tie value in each event, then the entity's id,
  then a count per entity. (research-9)
- **Movement.** F4 chooses straight legs and invalidates predictions
  when a leg changes. The design depends on the D2 and D3 tests.
  The survey in research-13 supplied no evidence for their cost.
- ⚠️ **Being told who is near** (spatial publish/subscribe, Hu 2009; continuous
  nearest-neighbour monitoring, Mouratidis et al. 2005) is the alternative to
  asking. This design asks. (research-14)
- ⚠️ **Kinetic data structures** pay for every change of velocity. Contact
  events in D1 are therefore limited to declared interactions. (research-9)

#### E4. This repository

- ⚠️ **The demo's tick** is the unit of random draws, newborn ids, counters and
  the settling of two strikes on one prey. (research-6)
- ✅ **The handover pause**, measured on one machine, all nodes over loopback:
  an entity at the distance limit stands still for the ownership decision. On
  Delos 0.5.3 the decision took a median of 518 to 549 ms and a 95th percentile
  of 1.05 to 1.10 s; on 0.5.5, 396 to 637 ms and 546 to 943 ms. One run each.
  Not measured on 0.5.6, which main uses. (T2
  `Luciferase/handover-pause-measurement-hellmini-2026-12-28`)
- ⚠️ **Earlier 2D predator/prey model** (`Boids` with `Thoth`): each
  animal is an entity told of its neighbours by events, and motion is still
  stepped by a timer. (research-12)
- ⚠️ **History.** No document, bead or commit before 2026-12-29 records events
  per entity, one index holding all motion, or the tumbler as a hierarchy of
  indexes. This RDR is the first written statement. (T2
  `Luciferase/rdr-026-research-original-plan-and-drift-2026-12-29`)
- ⚠️ **An event-modelling critique of the first draft** (2026-12-30) found it
  inconsistent: no guarantee named for time between regions, two motion models
  mixed, pending events lost at a crossing, and a restore order that differed
  from posting order. (T2
  `Luciferase/critique-894bf7f82-none-2026-12-30-substantive-critic`)
- Posting order alone cannot settle simultaneous
  remote strikes. The test plan gives the counterexamples.

### Critical Assumptions

- [ ] A direct transfer allows at most one executor and preserves pending events and the
  ending view under retry and reassignment. **Unverified**. Run D5 and
  the RDR-027 failure cases together.
- [ ] Prime-Mover can enforce D8 for previously queued and incoming events.
  **Unverified**. Reverse their posting order in a controller experiment.
- [ ] Strict neighbours can safely advance farther than q where dependencies
  allow. **Unverified**. Compare with the fixed-domain reference.
- [ ] Neighbour promises cover every incoming cause at acceptable cost.
  **Unverified**. Compare against the D6 oracle and measure waiting time.
- [ ] q resolves the supported routes and interactions. **Unverified**.
  Check thin corners and contacts at ownership boundaries.
- [ ] The save mark accounts for events in flight. **Unverified**. Compare
  restored traces with uninterrupted runs across a transfer.

- [ ] lucien's spatial walk (D3) answers a query at a cost near the demo's
  private index. **Status**: Unverified. **Method**: Spike, before step 2 of the
  order of work.
- [ ] With legs, an animal needs few enough events that one controller carries
  a region at the demo's size in real time. **Status**: Unverified. **Method**:
  Spike on the selected Prime-Mover version.
- [ ] Computing contact events for declared interactions costs less than
  asking on a timer. **Status**: Unverified. **Method**: Spike.
- [ ] A run on one controller is bit-exact from a seed. **Status**: Partly
  verified: two runs of the index workload on 1.1.0 gave identical positions
  (research-16). Not verified for the full design. **Method**: Spike.

## Relationship to Prior RDRs

| RDR | Relationship | What it means for this one |
| --- | --- | --- |
| RDR-024, Entity Ghost Layer and Live Bubble Extent (closed) | Origin | It introduced the frozen per-tick copy and the exchange of copies of entities near a border. The frozen copy does not carry over. The ghost layer carries the border copies of F6. |
| RDR-025, One Migration Path (accepted) | Current path | D2, D4, D7 and D9 are reopened. Amend the logged path, recovery and saves before cutover. Preserve D3's safety requirements. |
| RDR-027, Workers Outside the Delos Group | Companion | Uses design B for real-time handovers and proposes protecting strict effects before release. D5 defines the state and logical instant of that exchange. |
| RDR-015 and RDR-018 (bubble grid and its splits) | Precedent | The Tetree partition of the world into bubbles stays. |
| RDR-008, Decompose the AbstractSpatialIndex God-Class (closed) | Adjacent | The nearest-neighbour search that D3 replaces is in `KnnSearcher`. |

## Alternatives Considered

### Alternative 1: Keep the time step and move the per-tick index into lucien

A read-only, packed Morton-order index in lucien, built once a tick. It has
the speed of today's demo and keeps the pinned trajectory. Rejected: it keeps
the time step, which F4 excludes.

### Alternative 2: Keep the tick as one periodic event per bubble, on a live index

The tick becomes a Prime-Mover event that calls itself. Rejected: F4 excludes
an event that performs the whole update, however it is scheduled.

### Alternative 3: An entity jumps to a new position at each of its own events

The first draft's design: one `act` event that perceives, decides and moves.
The error in position between events is the speed times the interval (a hunter
at a burst covers 6 units in 50 ms against a strike distance of 15.75), and a
contact is seen only when the mover next acts. Rejected by the owner in favour
of legs.

## Trade-offs

### Consequences

Delayed observations make remote decisions reproducible at the cost of
border-dependent behaviour. Exact instantaneous remote perception would
require coordinating reads with the writer. The strict oracle trades frequent
control messages for a simple check. Forecasting encounters saves
repeated searches only when the cost of invalidating predictions stays low.

### Risks

Simultaneous events can diverge on restore. A delayed crossing can
leave two controllers able to act. Compare the D8 ordering trace and
the D5 ownership history before enabling cross-region execution.

## Implementation Plan

### Phase 1. Local execution

Follow the order under Technical Design after acceptance. First build the
spatial and single-controller oracles. Test the local viewer and reload.

### Phase 2. Distributed execution

Compare a fixed set of strict
regions with a serial execution of the same partition and observation
rules. Enable migration only after demonstrating D5's rule of one executor while active and none in transit.
Exercise bounded and real-time lateness separately. Keep the tick path
available throughout the comparison.

## Test Plan

These are proposed experiments. No result below has been measured for this
design. Keep existing tests and performance criteria unchanged.

| Experiment | Required observation |
| --- | --- |
| Replay a single seed twice and compare with an uninterrupted run after a save | Bit-identical committed events, counters, positions and outcomes. Save after a strike and turn the hunter before delivery. The strike point survives. |
| Change a remote leg at 100 ms and decide at 101 and 150 ms with S = 50 ms | Both transport orders hide the turn at 101 and show it at 150. A future copy cannot leak through a read lock. |
| Give two peers their first events at 100 ms with W = 50 ms, then repeat with one empty queue and a cycle of three peers | All reach the stop time. Hold back the final input while delivering its promise. No receiver passes that gap. |
| Permute controller speeds, delivery order and retries at a fixed partition | The strict trace equals the serial reference per region and per interaction. Report the first differing input or transition. |
| Send an unchanged leg through the sensing band and out again, then turn or kill it while visible | Compare every observation with a brute-force calculation from dated messages. Check withdrawal, duplicates and a corner neighbour. |
| Cross into B and turn back inside the margin. Repeat with a blocked departure and with a margin reached inside one cell. | A alone writes the holding record until departure. Check both searches against their admitted views, zero transfers on return, no executor in transit and one B record after acceptance. |
| Exchange the ranks of two moving neighbours in one cell without an index mutation. Repeat the same query at both times. | Compare ordered results with brute force at each time. Reject a stale cache hit. |
| Restore the prey before capture while the credited hunter survives. Try another strike. | Strict recovery retains the first result or blocks. Real-time recovery reports the rollback interval and does not claim exact settlement across histories. |
| Cross a face in less than a decision delay, touch an edge and contact at leg expiry | Check every representable instant against brute force, including an earlier-posted query at crossing time, initial overlap, grazing and two distances that tie only after taking a square root. |
| Deliver two strikes to one prey at the same instant from different regions | Reverse arrivals, retry both and migrate the prey. Within one retained history, one capture, one credited meal for a surviving winner and one terminal result per attempt. |
| Cross at 100 with an event due at 110. Lose the receipt and change the destination owner. | Strict time stays 110. One executor processes the event once. The previous owner cannot resume. |
| At 90 replace A to B at 100 with A to C at 91. Also cross in opposite directions simultaneously. | Only C receives the changed route. No circular wait, duplicate execution or crossing-related CHOAM submission. |
| Predict contact at c − 0.2q. Move the hunter at c, expose a new prey leg at c, then do both. Repeat with contact exactly at c. | One attempt from the ending view in every case. The next prediction uses the new view. |
| End a leg at exhaustion and set drain to zero. Repeat with a meal at that instant. | The unfed hunter dies. The fed hunter survives. One unit at 0.6 per q depletes at 2q even with an extra steering call. |
| Feed a lone hunter above the birth threshold only between decisions. Repeat with an extra decision, simultaneous birth check, migration and parent death after commitment. | One debit, one reserved child and one delivery. A duplicate meal cannot create a second birth. Extra steering consumes no prey birth draw. |
| Replay a player command, a bounded timeout and an overload response | The recorded admissions reproduce the local trace without the original wall clock. |
| Buffer a new entity behind a gap and fail its sender before acceptance. Restore before reservation and then with a pending reservation. Deliver the late retry. | Fence the old packet. Retire the first ID for persistent buffers and replay the second reservation once. Strict recovery honours protected work or stops. |
| Delay a promise acknowledgement across a keeper change while the owner stays up. Fail the owner after replacement. | No release on stale evidence. Both replacements cover the protected history or strict progress stops. |
| Cross X→Y→Z on one worker before Y's first confirmation. Repeat across workers. | Both trials defer the second crossing. Record time waiting at L and the fraction of crossings delayed. |
| In the unnumbered alternative, restore two inherited regions from distinct images after a local move and an external departure. | Reconcile across both before D8. A reported acceptance suppresses the old copy wherever it was saved. |
| Receive the final promise first, seal the sender stream, remap its missing input to a different slot and fail the receiver after installation. | A different event at the old number never counts. The replacement satisfies the original bound once, without advancing the sealed prefix. |
| Restore from before reservation and from a pending creation after the child crossed and the source crashed. Repeat with the parent moved and the child dead. | No duplicate creation, reused ID or cancellation of an unrelated earlier reservation. |
| Move a target at c, deliver its due input to the old owner last in the initial phase and crash between phases. Repeat with a final promise overtaking a forward. | No early D8. Resolve once at the new owner or explicitly stop if the protected state is unavailable. |
| In the unnumbered alternative, split recovery of X and Y across successors after X→Y→Z. Confirm Z's removal and Y's backup, then fail X's successor. | Neither a live copy nor a pending creation in X can recreate the removed entity. |
| Reserve and debit, remove the parent, mark before delivery, then repair and reload. | Both holders agree on the event inventory. The original child ID is delivered once. No parent is recreated. A state-only payload is refused. |
| Skip an older mark by checkpoint, then lose the only separate result file. | Report the gap. Require a matching terminal record from a surviving list, then remove that evidence too and refuse the load. |
| Rotate the holder pair between marks and start recovery from an older folder. | Discover the newer verified cut or identify incomplete discovery before any controller runs. |
| Interrupt publication before either result file is durable, then after one result but before the manifest rename. Repeat after losing the first publisher's disk. | Never activate a prepared-only cut. Recover a verified save or refuse to load. Check pending transfers, effects and the next event sequence. |
| Stop Q after R captured an image that already saw Q's final confirmation. Repeat with a capture just before that confirmation. | Only the first R may proceed without Q's report. Q stays idle until operator restart from its named image. |
| Hold a marked confirmation receipt while the source is two log entries behind. Change either epoch before delivery. | Retain the departure at the mark. A stale receipt never clears it. |
| Mark during reconciliation. Withhold the save outcome and deliver a required stamped report before local mark application. | Abandon the save. Release the report when the receiver applies the mark and let recovery finish without any outcome message. |
| Fail the receiver after its part records an unconfirmed arrival and before its next backup. Recover the sender after the mark. | No late sender part. Never publish a save containing two copies. |
| Put the RDR-025 save mark inside a transfer with a future strike and reserved birth | The assembled save has one animal and each pending effect once. Compare the resumed trace with uninterrupted execution. |

The real-time engineering target is 2,000 agents per controller. Keep
10,000 agents per controller as a stress test. Falling behind at that
load does not block distributed experiments. The short local samples
do not establish sustained real-time capacity or change the D9 demo gate.

Measure query and leg-change cost separately and together. At 2,000 and
10,000 animals include sparse and crowded scenes, resting and bursting
animals and border traffic. Count decisions, crossings, cancellations,
predictions, messages, queue depth, allocation and controller lateness
per simulated second. Report control traffic separately. Measure performance without
adding timing bounds to the default build. D9 remains the demo criterion.

## Validation

Design review only. The counterexamples above are proposed tests. The
assumptions under Research Findings and full-workload throughput remain unverified.

## Finalization Gate

The decision is to test legs and independently scheduled agents against
the retained tick path. The animal demo exercises scheduling, spatial
queries and ownership. Biological accuracy is outside its success criteria.

The local comparison must establish query correctness and repeatability
before measuring throughput. The distributed comparison must preserve pending
events through transfer and reload. Check for one executor when active
and none during transit.
The open choices above remain explicit design work before the affected
experiments. Acceptance alone does not retire the tick path, qualify a
save format or establish a performance result.

## References

- Prime-Mover release notes, 1.1.0.
- T2 records named under Research Findings.
- PR 526 (the per-tick indexes), RDR-024 and RDR-027.
- The Foundation and Technical Design distinguish the decisions of
  2026-12-30 from proposed implementation details.
- The RDR-025 Phase 3 decisions of 2026-12-30 cover the distance limit,
  recovery rules and coexistence of both migration paths.

## Revision History

- 2026-12-29: first draft: problem, gaps, what has been read, a first design.
- 2026-12-30: rewritten after an event-modelling critique and the owner's
  decisions: motion by legs, the time setting, the reaction delay, border
  copies, early submission. Research cut to a summary with pointers.
- 2026-12-30. Second simulation review. Revised D1–D8 to cover observation
  time, strict progress, event ordering, biological rates, ownership and
  replay. Added counterexamples as proposed experiments. The new mechanisms
  remain proposals.
- 2026-12-30. Follow-up review. Added the earlier crossing case, retained
  the observation behind each contact and ordered meals, starvation and
  birth checks. Restored the strict-mode wording and aligned the save
  proposal with RDR-025.
- 2026-12-30. Direct transfer replaces early submission as the target.
  D5 and D7 now share the domain and recovery rules proposed in RDR-027.
- 2026-12-31 UTC. Recorded direct handover and log-decided takeovers.
  D4 is reopened. RDR-027 holds both recovery proposals.
- 2026-12-31 UTC. Recorded decisions A–F on direct recovery, strict
  publication, loss of all holders and migration through a complete save.
- 2026-12-31 UTC. Round two of the RDR-027 review. Reconcile deferred
  creations and separate initial input delivery from final time promises.
- 2026-12-31 UTC. Round three. Specify buffered creation rollback and
  completion of strict inputs across stream replacement.
- 2026-12-31 UTC. Round four. Tie strict publication to keeper generations,
  reconcile inherited images and flag direct-handover saves as open.
- 2026-12-31 UTC. Round five. Preserve evidence across successors and
  abandon a save that would block takeover reconciliation.
- 2026-12-31 UTC. Round six. Align local handover with the fixed-region
  trial and separate the proposed distributed save tests.
- 2026-12-31 UTC. Round seven. Record the first-node wait decision and
  separate local mark processing from durable save publication.
- 2026-12-31 UTC. Round eight. Adopt the narrower Stop rule and
  operator-controlled restart. Clarify direct confirmation receipts.
- 2026-12-31 UTC. Round nine. Separate a completed log decision from
  a loadable event history and specify restart and trace checks.
- 2026-12-31 UTC. Round-nine review follow-up. Require event-capable
  saves and cross-holder recovery discovery for event worlds.
- 2026-12-31 UTC. Round ten. Separate the handover trial from event
  reload and align recovery discovery with RDR-025 at b040a4e6d.
- 2026-12-31 UTC. Align checkpoint proof and ordinary reload with
  the RDR-025 proposal at 35eb2bb18.
- 2026-12-31: Gate round 2 — PASSED (0 Critical, 0 Significant, 0 ship-blocker(s)); blob `6c3fe8ff2bec`; critique `Luciferase_rdr/026-gate-critique-2026-12-31-r2`.
- 2027-01-01 UTC. Clarify D6 publication coverage for contacts ending
  at t. Allow for travel during S + q under the D3 observation rule.
