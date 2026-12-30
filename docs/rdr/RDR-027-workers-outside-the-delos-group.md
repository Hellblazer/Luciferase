---
title: "Workers Outside the Delos Group"
id: RDR-027
type: Architecture
status: draft
priority: medium
author: self
reviewed-by: self
created: 2026-12-30
related_issues: [Luciferase-ut59r]
---

# RDR-027: Workers Outside the Delos Group

> Revise during planning; lock at implementation.
> If wrong, abandon code and iterate RDR.

## Problem Statement

RDR-025 built one path on which entities go from node to node. A *node* is a
process that runs entities. Every node is also a *member* of the Delos group: it
takes part in the membership service (Fireflies) and in the consensus (CHOAM)
that keeps the *ownership log*, the ordered list of decisions about who owns
which entity. RDR-025's choice 18 is one member for each machine.

So a machine that is added for its processor also becomes a voter. That costs
three things.

- **Processor time.** An almost idle member used 34 to 44% of the two cores of a
  small rented machine as our nodes set it, and 21 to 33% with Delos's default
  setting (one run each, 2026-12-30).
- **Slower decisions for everybody.** The median time of a write, one after
  another, was 125 ms with 5 members, 275 ms with 7, 700 ms with 10 and 1,740 ms
  with 13 (2026-12-30). With 10 and 13, two or three members shared a machine and
  the processors were nearly full, so those two figures are not the group's size
  alone.
- **Less calm.** Machines that run a world are the busy ones, and the ones that
  are added, replaced and overloaded. When one of five members was cut off for
  15 s and another one 6 s after it was back, the whole log stood for 16 to 27 s in
  5 of 10 rounds. With only one cut off it never stood longer than 2.4 s
  (2026-12-30).

### Enumerated gaps to close

- **G1.** Processing power can't be added without adding a voter.
- **G2.** A process that is no member has no way to the log.
- **G3.** What a node learns from its Fireflies view, a worker has to learn in
  another way.
- **G4.** Nodes send each other states and backups through the Fireflies view too:
  it has their addresses and says who may be sent to. Workers need another way.

## Relationship to Prior RDRs

- **RDR-025** stays the migration path. This RDR changes its choice 18 and leaves
  D3 (one owner, nothing lost by a transfer) and D4 (CHOAM decides each transfer)
  as they are. It narrows D2, see "What it changes in RDR-025".
- **RDR-026** is a draft on event-driven animals. Stage 1 fits it, stage 2 competes
  with one of its directions. See the next section.

### The owner's decisions of 2026-12-30

They were made for RDR-026 and for phase 3 of RDR-025, and aren't in those documents
yet. This table goes by the notes of them (T2
`Luciferase/rdr-026-owner-decisions-2026-12-30` and
`Luciferase/rdr-025-phase-3-owner-answers-2026-12-30`).

| Decision or direction | Stage 1, this RDR | Stage 2, the prototype |
|---|---|---|
| An ownership change is submitted before the crossing | Fits. A worker submits through its gate as a node does | **Conflicts.** Both are there to shorten the pause. See "Stage 2" |
| Motion by legs, with computed crossings | Fits, a leg is part of an entity's state | Would have to be added. The prototype moves entities by ticks and hands over a state of fixed size, without pending events |
| Border copies of the neighbours' legs, dated and only read | Fits, and needs the channel between workers (G4) and the list of who is present, not the view | Fits. A backup is another thing: nobody reads positions from it |
| Time between regions: real-time, strict or bounded | Fits. In strict mode a dead worker holds up its neighbours until the takeover, 22 s and more | The same, for a shorter time. Transfers would need the sender's time as well |
| A reaction delay on effects on others | Not touched | Not touched. The prototype has no effects between segments |
| A node that is voted out rejoins in the same process | For control members only | The same |
| A member that is behind the stores only reports it | For control members only. A worker that is too far behind ends itself and starts as a new one, without an operator | The same |
| A removal that was received and not taken is submitted by the receiver | Fits, the rule runs in the worker | Not needed for crossings, which have no removal |
| Recovery of the whole group by an operator, with five or more members | Fits, five control members | The same. Entities' states would come from the workers or a save, not from the log |
| The two-phase path stays beside the log's | Fits | Would be a third path |


## Context

### Terms

- **Control member**: a member of the Delos group that runs no entities.
- **Control group**: all control members, five to begin with.
- **Worker**: a process that runs entities and is no member.
- **Gate**: the part of a control member through which workers use the log.
- **Region**: a part of the world that one node runs (RDR-025, "Many bubbles on one
  machine").
- **Run**: one life of a node, from its opening in the log until it is closed.
- **Committee**: the members that decide the next blocks, four of the group here.
- **Batch**: what a node submits to the log at a time; RDR-025 defines it.
- **Lease**: a node may run its entities for 20 s after the submission of its last
  batch that the log has decided. If the log doesn't answer, it stops by itself.
- **Silence**: after 22 s without a batch of a node, the others may call it silent,
  and once two of them have, they share its regions between them.

### Technical Environment

Luciferase `main` at a21855a6, Delos 0.5.6, Java 25.

## Research Findings

### Investigation

`OwnershipNode` was read for what it needs of the group, and tried in a test with
workers that are no members (`WorkersOutsideTheGroupTest`, `LogGate`,
`RelayedLog`, all in the test sources). States and backups went from worker to
worker by a call inside the process, so that part (G4) was not tried. Five members kept the log and ran
nothing. Eight workers with 200 entities reached it over TCP, each through one
member. Everything ran in one process on a cloud machine with four cores, with
short leases (5 s, silence 7 s) and with the signatures of Delos stubbed, as the
other tests of that package have it.

### Key Discoveries

- **Verified: today's rules work through a member, unchanged.** `OwnershipNode`
  uses the log only through the interface `NodeLog`. What a worker receives has
  been decided and applied by a member, so it is late but never wrong. A lease
  counts from the worker's own submission, so a slow gate can only make it end too
  early.
- **Read, not tested: a worker that is late can't have a live one evicted.** An
  entry that calls a node silent names the number of batches that it had seen from it
  (`Silent.beats`), and has no effect if the log has had another one since. This
  helps against late news only. A worker whose own batches a gate holds back for
  longer than the silence is evicted, though it lives. Its lease has run out by
  then, so nothing is run twice.
- **Verified: a member can die.** Its workers went on through another one, from the
  batch that they had.
- **Verified: a worker can die.** The others ran all of its entities again after
  7.7 s, with a silence of 7 s.
- **Verified: a worker can do without the view.** In its place stood the workers of
  which the log has had a batch within the time of silence.
- **Measured: no cost seen for going through a member.** See the table. The rows
  in which members run the entities come from a changed copy of the test that isn't in
  the repository, with the same entities, speeds, leases and backups. The
  processors were 96 to 98% busy in all runs, so only the differences mean
  anything, and the times of real machines will be others.

| 400 entities, about 400 handovers, two runs each | Median decision | 95% |
|---|---|---|
| 5 members that run the entities | 224, 217 ms | 347, 332 ms |
| 10 members that run the entities | 376, 378 ms | 598, 674 ms |
| 5 members, 5 workers | 214, 205 ms | 355, 353 ms |
| 5 members, 10 workers | 279, 311 ms | 442, 471 ms |
| 5 members, 20 workers | 349, 350 ms | 564, 562 ms |
| 5 members, 40 workers | 944, 1,115 ms | 1,544, 1,644 ms |

- **Verified: the minimum of four counts the wrong thing.** `SubmitRule` proposes
  no move unless both the view and the committee have four. The first number would
  be that of the workers, and a world with two or three workers is reasonable. (The
  experiment had eight.)
- **Verified: a worker can fall too far behind.** `OwnershipNode.restore` refuses a
  checkpoint while the node holds entities. That is right, and it means that a
  worker which a gate can't bring up to date batch by batch has to begin again as a
  new one.

### Critical Assumptions

- **A1.** The differences in the table hold on separate machines, with real
  signatures. *Not tested.*
- **A2.** Five control members on small machines of their own keep up with the
  submissions of 20 workers. *Not tested on such machines.* Members cost
  processor time even when idle; what a gate adds isn't measured apart.
- **A3.** Nodes fail by stopping, not by lying (RDR-025, A5). A gate is trusted
  like the member that it is part of.

## Proposed Solution

### Approach

Five control members keep the log and nothing else. Every process that runs
entities is a worker, and uses the log through one of them. Rules, batches and
maps of RDR-025 stay as they are.

### Technical Design

**The gate.** It passes on what its workers submit, and sends each of them every
decided batch, in the log's order. The same number has to mean the same batch at
every gate, so that a worker can change to another. The experiment counts batches
from the start of the log, which a member that itself began from a checkpoint
doesn't know. The real gate names a batch by its block's height and its place in
the block. It keeps the batches of the last few minutes, much longer than the
silence, and also across checkpoints. If it kept only those since the last
checkpoint, every worker that is a little behind just after one would have to end
itself, and with it the backups that it holds. To a worker that asks for more the
gate sends the maps, which only a new worker can use.

**The worker's log.** `RelayedLog` becomes the second implementation of `NodeLog`
beside `ChoamOwnershipLog`. It goes to another gate when the connection ends, and
also when none of its own batches has come back for a quarter of the lease. The
second case isn't in the experiment: a gate that hangs and keeps the connection
would now cost its workers the lease, though never correctness.

**Who is there.** A worker takes as present those of which the log has had a batch
within the time of silence. A worker with nothing to say sends an empty batch every
2 s already, so no new message is needed. The gate sends with each batch how long
ago it applied it. Otherwise the batches that a worker gets after a change of
gates would make a dead one look alive; the experiment has that fault. If the log
stands for longer than the silence, nobody is present, and by then every lease has
run out. When it goes on, a worker calls nobody silent before it has caught up
and a whole silence has passed after that.

**From worker to worker.** States, backups and answers go directly from one worker to
the other, over gRPC with certificates, as they do between nodes now. The first
batch of a run gets a new field, the worker's address, so that everybody learns it
from the log and forgets it when the run ends. A worker accepts messages only from
present ones. Messages can get lost already, and are repeated.

**The minimum of four** applies to the members of the committee only, which the gate
tells its workers. For workers there is none: what CHOAM has decided is decided,
however few of them there are. To call one silent takes two others, so with two
workers that is an operator's step, as RDR-025 has it.

**One worker on each machine.** A worker's backups go to two others, which are chosen
without knowing which machine they are on. If one machine had several workers, its
end could take an entity's worker and both backups. More workers on a machine would
need the machine in the choice of backups, and are left for later.

**Identity.** A worker has an identity as a member has, and a gate accepts it by
its certificate. The gate passes on only batches in the name of that identity.
Which identities are admitted is part of the world's configuration. A worker that
has lost its memory opens a new run, as a node does today.

**Where the control members are.** On machines of their own if there are more than
a few workers. A small world may have a control member beside a worker on each
machine, as two processes. That is today's layout with the two parts taken apart.
What it costs has not been measured.

### What it changes in RDR-025

| Decision | Change |
|---|---|
| Choice 18, one member for each machine | Replaced: only control members are members |
| D2, consensus, membership and failure detection come from Delos | Narrowed. Consensus stays Delos's. Delos no longer sees the workers, so that one is dead is noticed by leases in the log alone. Takeovers follow the log today too, but a new owner is looked for in the view |
| D9, members that host nothing | Control members take the place of padding members, and are no nodes of the ownership map |
| The batch | One new field, so a new `format`: a full stop and a new world, or a save that is loaded |
| D3, D4 | None |
| All entities stop after 20 s without the log | None |

### Decision Rationale

It is the smallest step that gives G1. It adds no protocol for entities. It is
also the first half of a larger change, see "Stage 2", and is worth having if that
one is never made.

It isn't needed for the demo. Five machines with a member each carry that.

## Alternatives Considered

### Alternative 1: Stay with one member for each machine

Nothing to build. It costs a third of each small machine, and decisions get slower
with each one. Good for a group of about five, so this RDR can wait until a world
needs more.

### Alternative 2: More members, but a fixed committee

CHOAM's committee is already smaller than the group. The figures by group size
include that. What a member costs when idle and its part in the membership remain.

### Alternative 3: Workers read the maps and ask a member to decide

The member would run the rules for its workers. Then the rules run where the
entities are not, and a decision needs another round trip. Rejected: the
experiment shows that the rules can stay where they are.

## Trade-offs

### Consequences

- Two kinds of processes to deploy instead of one.
- With five control members the log can stand once two are gone, whatever the number of
  workers. The world then stops after 20 s, as today. (RDR-025 has five members
  with a committee of four that needs three.)
- Every worker still gets every batch, with the state of every entity that crosses.
  The traffic grows with crossings times workers. Sending a worker only what it
  needs would be a change of the rules, since each worker applies them all.

### Failure Modes

| What fails | What happens |
|---|---|
| A worker | Its lease ends, two others call it silent, all share its regions. As today |
| A control member | Its workers go to another gate |
| A gate hangs | Its workers go to another gate after a quarter of the lease |
| Two of five control members | The log can stand. If it does, all workers stop after 20 s and go on when the log does |
| A worker is cut off from all gates | It stops after 20 s, the others take over after 22 s |
| A worker is further behind than its gate's batches | It ends itself. Its entities are taken over, and it starts as a new one |

## Implementation Plan

### Prerequisites

- The owner accepts this RDR, and with it the change of choice 18 and D2.
- A1 is measured on separate machines: 5 control members and 5 workers against 5
  members, with the same world, then with 10 and 20 workers. It goes on if the median
  decision with 5 is no more than a quarter longer.

### Phase 1

`NodeLog` gets the gate and the relayed log as production classes over gRPC with
the certificates that nodes use now, with numbers by block height, and the change
to another gate when one hangs. Workers get their own transport to each other. The
minimum of four counts the committee alone. The operator's entry point that gives
regions to a new worker is built too: RDR-025 (choice 24) has the step but nothing
calls it, and without it an added worker gets nothing to do. The animal node gets a
start option for "worker" and one for "control member".

### Phase 2

Run the animal world of RDR-025's trial in this form. Kill a worker, a control
member, and two control members.

### Day 2 Operations

Workers can be added and taken away one by one; taking one away in good order
gives its regions to others first, as a planned stop does now. Control members are
replaced seldom and one at a time.

### New Dependencies

None.

## Test Plan

- The three tests of `WorkersOutsideTheGroupTest` against the production classes.
- A gate that hangs without closing: its workers change, and no lease runs out.
- A gate at a member that began from a checkpoint.
- A worker that is too far behind ends, and nothing is run twice.
- A worker that is a little behind when its gate dies just after a checkpoint goes on
  at another gate.
- A gate that holds back a worker's batches for longer than the silence: the worker
  has stopped before the others take over.
- A log that stands for longer than the silence, and goes on: nobody is evicted.
- A worker that died during another one's change of gates isn't taken as present.
- States and backups between workers, with lost messages.
- A batch in another worker's name is refused.
- Three workers, of which one dies: a takeover, and then moves between the two that
  are left. Two workers: no takeover by itself.
- A worker that is added gets regions.

## Stage 2: handover without the log (not decided here)

RDR-025's D4 has the log decide each crossing. A prototype tries whether two
workers can hand an entity to each other directly, with two backups for each region
and the log only for who owns a region. **D2 and D4 stay in force. Nothing in this
RDR asks to change D4**, and stage 1 doesn't depend on the outcome.

**Against submitting early.** The owner's direction for the pause is to submit the
change before the entity reaches the border. No design of it is written yet. If the
decision is there in time, a crossing that could be foreseen has no pause, and then
the pause is no reason for stage 2. An entity's leg would have to be known as long
ahead as a decision takes. With Delos 0.5.5 that was, at the median, 0.40 s (4 nodes,
speed 0.1), 0.49 s (4 nodes, speed 0.5) and 0.64 s (7 nodes, speed 0.1) with all nodes
on one machine, one run each, and 1.04 s on five rented machines. The slowest
twentieth took 0.55, 0.67 and 0.94 s or more on the one machine (T2
`Luciferase/handover-pause-measurement-hellmini-2026-12-28`). With 0.5.6, which `main`
uses, the pause hasn't been measured.

What stage 2 would still have for itself:

- Crossings that nobody foresaw, because a leg changed shortly before the border. How
  many there are is not known.
- Crossings go on while the log stands.
- Traffic that doesn't grow with the number of workers.

Against it stand a second protocol, and that an entity can't be brought back after two
of three holders are lost at once. The two can be combined, but that would be the
most complicated of the three. The proposal is to design early submission in RDR-026
first and to count the crossings that it doesn't foresee, and to take up stage 2 only
if those, the traffic or the standing log turn out to matter.

The rules, what was tested and what wasn't are in
[DIRECT_HANDOVER_PROTOTYPE.md](../../simulation/doc/DIRECT_HANDOVER_PROTOTYPE.md).

## Questions Put to the Owner

The owner agreed with the draft's proposals on 2026-12-30:

1. Control members replace choice 18, and D2 is narrowed, as in the table above. RDR-025
   is amended when this is built.
2. It is built when a world needs more than about five machines, not now.
3. For the pause at a crossing, early submission comes first, in RDR-026. Stage 2 stays
   an experiment, and D4 stays in force.

## Finalization Gate

Not run yet.

## Revision History

- 2026-12-30: first draft, with the experiment. Revised the same day after a critique:
  messages between workers, one worker on each machine, how long a gate keeps batches,
  who is present, and no minimum for workers. Set against the owner's decisions of that
  day. The owner's answers added.
