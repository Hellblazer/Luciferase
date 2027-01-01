---
title: "Workers Outside the Delos Group"
id: RDR-027
type: Architecture
status: accepted
accepted_date: 2026-12-31
priority: medium
author: self
reviewed-by: self
created: 2026-12-30
related_issues: [Luciferase-ut59r]
---

# RDR-027: Workers Outside the Delos Group

> Revise during planning; lock at implementation.
> If wrong, abandon code and iterate RDR.

## Design direction

**Owner decision, 2026-12-31 UTC.** Switch to direct handover. The Delos
log decides takeovers. Use design B for real-time recovery. D2, D4, D7
and D9 of RDR-025 are reopened.

CHOAM decides which worker may run a domain. When an entity moves between
two domains whose assignments are unchanged, their workers transfer it
directly. **An ordinary crossing causes zero consensus submissions.**
That includes retries, acknowledgements and cleanup. The rule applies even
when the workers also happen to be Delos members.

This replaces the earlier priority of submitting each crossing to CHOAM in
advance. It changes the target architecture of RDR-026 and RDR-027. The accepted
[RDR-025](RDR-025-one-migration-path-on-fireflies.md) and the running path
still use the log for each entity transfer. The protocol below is proposed.
The [prototype](../../simulation/doc/DIRECT_HANDOVER_PROTOTYPE.md) lives
in the test sources.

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
- **G5.** Routing through a gate still logs each crossing. Even a perfectly
  predicted crossing adds work at every replica. Ordinary movement should
  cost the two domains and their backups only.

## Relationship to Prior RDRs

- [RDR-026](RDR-026-event-driven-simulation-on-a-live-spatial-index.md)
  defines the event boundary, the state that moves and the treatment of
  time and perception. This RDR defines who may execute that state and
  what constitutes acceptance.
- RDR-025 supplies membership, the ownership log and the existing recovery
  and save machinery. The amendment needed for direct transfer is below.
  No change to the accepted record or its phase 3 plan is made here.

Separating compute from voting and removing crossings from consensus solve
different problems. A small deployment can try direct transfer between
workers colocated with members. The earlier direction to defer separate
control machines until a world needs more than about five machines stands.

## Context

### Background

Adding a simulation worker currently adds a participant to the log.
The proposed separation lets the worker count grow while the control
group retains authority over placement and recovery.

### Terms

- **Control member**: a member of the Delos group that runs no entities.
- **Control group**: all control members, five to begin with.
- **Worker**: a process running entities. In the separated layout it is outside the Delos group.
- **Gate**: the part of a control member through which workers use the log.
- **Domain** (region): a part of the world that one node runs (RDR-025, "Many bubbles on one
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

- **Relayed-log experiment with unchanged transfer rules.** `OwnershipNode`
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
  which the log has had a batch within the time of silence. This test
  did not establish freshness across replay (research-3).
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

- **In the existing log path** `SubmitRule` proposes
  no move unless both the view and the committee have four. The first number would
  be that of the workers, and a world with two or three workers is reasonable. (The
  experiment had eight.)
- **Verified: a worker can fall too far behind.** `OwnershipNode.restore` refuses a
  checkpoint while the node holds entities. That is right, and it means that a
  worker which a gate can't bring up to date batch by batch has to begin again as a
  new one.

### What the direct prototype establishes

The [experiment report](../../simulation/doc/DIRECT_HANDOVER_PROTOTYPE.md)
and [SegmentHandoverTest](../../simulation/src/test/java/com/hellblazer/luciferase/simulation/consensus/segment/SegmentHandoverTest.java)
cover a simulated network, a line of segments and tick-driven motion.
The report records 30,000 random runs without loss or double execution
under its fault assumptions. During a simulated 20 s log stall, crossings
continued. Estimated traffic stayed at 2.2 to 2.3 KB per crossing at both
5 and 20 workers for a 300-byte state. Neither the table above nor this
estimate measures direct transfer latency on separate machines.

An owner failure lost up to 19 motion steps. Losing an owner and one backup
could halt a segment permanently. The experiment excludes interactions
across domains, pending event histories and restoration from a world save.
It does not establish event-level recovery or D3 compliance.

### Critical Assumptions

- **A1.** The differences in the table hold on separate machines, with real
  signatures. *Not tested.*
- **A2.** Five control members on small machines of their own keep up with the
  submissions of 20 workers. *Not tested on such machines.* Members cost
  processor time even when idle; what a gate adds isn't measured apart.
- **A3.** Nodes fail by stopping, not by lying (RDR-025, A5). A gate is trusted
  like the member that it is part of.

- **A4.** Evidence of departure and acceptance survives every supported
  single failure and authority change. *Open*. Check the state machine,
  including paused owners and backup replacement.
- **A5.** A save can recover direct transfers and causal inputs exactly once.
  *Open*. Compare restored executions against an uninterrupted run.
- **A6.** A crossing on real machines takes less than one tick in the
  prototype workload. *Open*. Retain that experiment and separately
  measure RDR-026 events without translating a tick into a new criterion.

## Proposed Solution

### Approach

Assign domains through the log. Transfer ordinary crossings directly
between authorized workers and reconcile interrupted transfers from
confirmed backups and retained receipts.

### Technical Design

The directory defines who can run a region. The handover protocol
below defines who can run each entity during a crossing. Check both
permissions before executing an event.

### Authority and execution

A domain is the unit assigned by the log. The prototype calls it a segment.
For the first event-driven trial map one region to one domain. The
directory records its ID, owner and an
epoch, a generation number that changes on reassignment. Only the current
authorized worker can execute its domain's entities.

| Operation | Who decides or records it |
| --- | --- |
| Assignment, takeover, split, join or planned move | CHOAM orders the directory change |
| Worker run, lease renewal, save mark | Existing control path, independent of crossings |
| Motion, sensing, encounters and delayed effects | Regional controllers and direct worker channels |
| Crossing, retry, acceptance and cleanup | Source, destination and their backups |

### Direct handover

**Decided.** The source hands the entity to the destination directly.
The Delos log alone decides a takeover. Backups can supply evidence and
refuse obsolete writes. They cannot vote in an owner. Losing contact,
missing a receipt or hearing that a worker has stopped never transfers
authority.

**Proposed common rules.** Number each handover of an entity. Record
the source and destination domains, the entity and handover number, and
a sequence within a stream identified by the ordered domain pair and
the source epoch. The epoch on the envelope fences obsolete traffic.
The first fixed real-time trial can omit it from the logical handover
number. Preserve the logical ID on retry and on replacement streams.
The world incarnation is the UUID committed in the first log entry
(see Saves and recovery). Scope all IDs to that incarnation. Restore
pending deliveries together and reject packets from earlier loads.
Keep the payload and ID unchanged on retry. Use separate routing fields
for the authorized runs and epochs.

Keep RDR-026 D5's border margin in both modes. In strict mode the
margin is a fixed distance in model space.

1. Stop the entity before sending. The source records the state it owes
   the destination. It cannot resume on timeout. If the destination is
   down, show the entity as waiting at the boundary and bound the outgoing
   queue. Reserve bytes before departure or keep the entity on its own
   side of the margin. With no live host wait at the boundary, at the
   latest L beyond it. Do not send to a stopped region. Retain outstanding
   work until reconciliation or an explicit operator disposition.
2. Accept only under current domain authority and refuse obsolete runs.
   Buffer a handover of a newer epoch until the directory catches up, or
   refuse it. Such a refusal records nothing, closes no slot and sends no
   receipt. The source keeps the obligation and repeats it by the wall
   clock, never by simulated time. The first trial refuses and has no
   buffer.
   Reconcile pending work under the new route. Return a retained outcome on retry. After
   safe retirement reject a closed slot without reinstalling anything. Never advance a received sequence through
   a gap. A transport acknowledgement or stable view proves no installation.
3. A removal in transit follows the entity as a numbered input after its
   arrival. Record death and duplicate suppression in the domain state.
   Neither death nor a second crossing may erase an outstanding obligation.

   The first node code removes residents only, by a call on the region's
   own node. A region that still owes the entity names the region it is
   owed to. That answer reports no removal, and the caller tries again at
   that region's node, which may be another machine. A removal is done
   once a region has reported it and a backup of that region made
   afterwards is confirmed under the same epoch. The first node code
   cannot tell the caller yet when that is. If the region is taken over
   before, the entity may be back and the caller tries again. That an
   entity is not found proves no removal. A repeated call does not say
   whether an earlier one removed the entity, so a caller that has lost
   the answer may give up; it then reports "not found", and the entity may
   still be alive. Removals over the network need an identity and a saved
   outcome first. The caller must never use an entity ID again; a repeated
   removal is harmless only on that condition.

4. The source clears its obligation only on the evidence specified below.
   Keep the history needed for retries and saves. A failed or partitioned
   owner cannot choose its successor.

### Two recovery designs to compare

Both designs use the existing Delos lease for permission to run. Retain
the 20 s limit from submission of the last decided batch and the existing
silence rule. Recheck on return from a pause and before publishing work.
Neither proposal uses the prototype's backup timer to decide takeovers.
Its 1.3 s simulated takeover and continued movement during a 20 s log
stall do not predict performance here.

#### A. Save before sending

**Comparison only.** Save the stopped state and outgoing record on the owner and
**both** backups before sending. Save the arrival, receipt history and
resulting state on both destination backups before acknowledging. Only
that receipt retires the source obligation. The initial trial also waits
before running the arrival. Compare allowing local work sooner while
withholding every visible consequence.

- Protect outgoing strikes, results, births, ghost changes and strict time
  promises with the same rule. Save their IDs and enough state to resume
  without contradicting them. Group records from one instant and send to
  backups in parallel. Never release a later group over a missing earlier
  group. Measure save, transit and processing against the 50 ms reaction
  budget and separately against q for strict real-time throughput.
- After the log decides a takeover, a backup refuses further saves from
  the old run **before** reporting its copy. One surviving holder can
  supply all fully saved records because both had to confirm. Reconcile
  partial records and restore redundancy before releasing new outputs.
  This fence protects saved work. The lease still limits isolated local
  execution. Test a pause between checking permission and performing work.
- A silent backup stalls external work until replacement. Seed a complete
  replacement before proposing it to the log. Until the decision is known,
  require confirmation under both the old and proposed sets. Bring the
  retained backups up to date before another takeover. With no protected
  copy, pause further simulation by default. Any allowance for unsaved
  local movement needs an explicit bound.
- Compare three backups, writing any two and recovering from any two.
  One silent backup would no longer block output. The extra copy and
  replacement rules need measurement and a common model.

#### B. Reconcile on takeover

**Selected for real-time execution.** Stop and record the departure, then
send directly without waiting for a backup write. Reserve space for the
entire outstanding payload before departure. Keep retrying until a
confirmed periodic backup of the destination covers the arrival.
Confirmation must validate the keeper runs as specified below.
A direct receipt may convey that confirmation as specified under Saves
and recovery. Mere installation or transport acknowledgement cannot
retire the obligation. The arrival may run up to
distance L but cannot cross again until confirmation. At L it waits.

Use one takeover decision per failed node as a precaution in the
numbered trial. The local no-wait experiment requires this fence. A normal node backup records
all its regions at one instant. Until the next combined confirmation,
regions can have different recovery images.

**Keeper configuration for real time.** With workers outside the control
group the owner accepted these costs. In a three-worker world after
one failure, affected second crossings wait for the log to record the
loss and for a replacement backup to confirm. The wait can approach
takeover time. First crossings under valid authority can continue.
With two workers left the world continues with one keeper and reports
reduced protection. A further takeover requires operator action.
Permanent loss of the worker and that keeper loses the region's entities.
A live lease does not limit the age of a backup.

**Proposed mechanism.**

- The worker nominates two other eligible workers on distinct machines
  separate from itself. Require fresh presence under “Who is there”.
  It can substitute a freshly observed keeper for a silent one on a **new** image without a prior log entry.
  Never change the set for an existing image or credit a silent keeper.
- Bind the image and its acknowledgements to the world incarnation, owner
  identity and run, image number and immutable set of keeper identities.
  Each keeper acknowledges its own retained copy and names its run. If
  that run ends before confirmation, the acknowledgement is void. The
  worker may send the same image to the same keeper again, and only an
  acknowledgement in the keeper's open run counts. At confirmation the log
  checks, as of that entry, that the owner's run and the acknowledging
  runs are open, that as many keepers are named as it asks for, and that
  none of them is the owner or a padding member (research-4). It cannot
  check that they are the keepers the image was made for. The worker
  ensures that.
  Reject a replaced run even when the machine count is unchanged.
  Use log order (RDR-025 at `8ee7bebce`, research-6). If a keeper run
  ends before confirmation, retain the obligation and previous base.
  If it ends later, the source may already have retired the obligation.
  Treat the ended run's copy as unavailable. A physical crash can
  precede the log entry that reports it.
  Require all
  named keepers to hold the same image. Reject excluded members, repeated
  machines and fewer than two keepers while two are eligible. A local
  view cannot authorize a smaller set.
- Only after the log records just one eligible other worker can a new
  one-keeper image confirm. With zero keepers nothing confirms. On
  return of a third eligible worker, immediately make a two-keeper
  image. Reject stale one-keeper confirmations. Continue reporting
  reduced protection until the new pair confirms. Strict publication
  has a separate transition below.

**Keeper retention (erratum, 2026-12-31).** Each named keeper run must
retain the last confirmed image and every later image it has acknowledged.
It may drop an image only when the log confirms a newer one for that run,
even if the keeper configuration is unchanged. Once the owner's run has
ended and the maps no longer name it, the keeper may drop all images of
that run, as RDR-025 has it. If n is confirmed and the keeper
acknowledges n+1, receiving n+2 cannot retire either n or n+1.
The log may still confirm n+1 alone. This requires
changing `Backups`, which currently replaces the previous image on
receipt. Today's `BackupRecord` in `ownership.proto` contains only tick
and height. Naming the set in the confirmation changes the log format.

**How many unconfirmed images a keeper is sent.** A worker first chooses
the keepers of its next image by the rule for a silent keeper in RDR-025,
"How much a keeper holds". An image is unconfirmed here if it is newer
than the last image of the worker's current run that the log has
confirmed. For each keeper, count all unconfirmed images sent by this
worker in its current run across all runs of that keeper. The threshold is
configurable and defaults to four. In the first code it is fixed at four.
It becomes configurable when a worker first runs the keepers. If every
chosen keeper is below the threshold, send the new image.

If any chosen keeper is at or above the threshold and a complete image
awaits only the log, send nothing. Otherwise, when a chosen keeper is at
or above the threshold, find the newest unconfirmed image naming exactly
the chosen keepers. Resend that same image only to keepers that have not
acknowledged it, whose acknowledging run has ended by the worker's own
maps, or whose acknowledging run these maps do not know yet. An
acknowledgement in a run that they do not know yet stands: the worker is
behind the log then. The image goes again so that such a keeper is noticed
if it falls silent. If no such image exists, send the new
image. This allows a full keeper at most one additional image for each set
of chosen keepers that it has no unconfirmed image with, a single keeper
included, however often runs end. The threshold never permits dropping an
acknowledged image. A keeper may refuse an image before acknowledging it
if its maps do not yet know the owner's run.

**First fixed-region real-time trial.** The pure transfer logic assumes
one receiver per region, ordered application of the log and volatile
buffers without visible effects. Every change of region uses a numbered
handover. Even on the same worker, a second crossing waits for a confirmed
backup covering the arrival. Regions themselves stay on their assigned
workers except at takeover. Saves, strict mode and planned reassignment
are outside this trial.

PR #557 merged at `d05298e77` in the test sources only. Its scope is
in `simulation/doc/DIRECT_HANDOVER_LOGIC.md` at that revision.
It exercises the transfer and directory rules without a network, clock
or running node. Its results cannot establish save consistency, real
crossing delays or availability during a control-group failure.

| Evidence | Required in this trial | Additional state for other cases |
| --- | --- | --- |
| Stream changes | Fence the old epoch, preserve logical obligations, reissue and deduplicate, close numbers from confirmed counts and owed exceptions | Explicit seals and slot mappings are optional here. Strict promises require durable coverage of remapped slots. |
| Delivery | Retain accepted identities through the post-departure confirmation and slot closure checks below | No permanent per-handover history after safe retirement. Preserve evidence needed by unfinished saves or strict work. |
| Creation | Reconcile accepted creations, pending reservations and allocator positions | A never-installed volatile buffer needs neither a report nor a retired ordinal under the stated assumptions. Revisit for persistent buffers. |
| Identity | Authorize the run and epoch on every delivery and fence old traffic | Encoding the originating epoch in the logical handover number is optional here. Strict work retains the originating reference. |

**Takeover before a node opens its first run, decided 2026-12-31.**
In a fresh world the seed can assign regions to a node X that never
opens a run. There is no run to evict. Only an operator may initiate
takeover of these assignments. A timeout cannot distinguish a late X
from one that will never start. This exception does not apply during
a load from a save or to a failed run.

The node enforces the operator requirement. The log can identify the
submitting run but cannot verify who initiated the command. On that
command the node submits one takeover item per region, in one batch
if they fit. Each names the region, X, its assignment epoch
and the proposed new host. The Delos log decides each item when it
applies it. In the same world incarnation the directory must still show
that seeded assignment to X at the named epoch, with no run and no
confirmed or inherited base. The new host must have an open run and
must not be a padding member. If the target is ineligible, use the
submitting node only if it meets the same conditions. Refuse only the
affected item if any required check fails. Report each outcome to the
operator. If the submitter fails, the operator can repeat the command
through another node. The original epoch prevents a repeated transfer.

Advance the epoch of each reassigned region and mark it as awaiting
its first backup. Under step 3 below it starts empty without reports
and owes none to any takeover or operator restart ordered before its
first confirmation. Execution still requires that confirmation,
current authority and a valid lease.

If X opens first, its run prevents the takeover. If X opens later, it
must apply its opening entry and use the resulting directory before
acting. Opening never restores a transferred region from the seed.
If X opens between batches it keeps only the regions still assigned
to it. If all were taken, a late X can still keep backups. It has no
region to run until a later takeover gives it one.

The bounded check in `never-opened.md` (3c3007c5) explored both log
orders without a fault in 224,812 distinct states. Reading the seed
instead of the directory allowed two executors. Restoring transferred
assignments on opening or omitting both run and epoch checks could
move an accepted entity's region to the wrong node. The check covered
one affected region and one entity. Receiver selection, submission
and batching follow from the design. The check did not cover later
failures, multiple affected regions or entities, or loads.

**Proposed takeover procedure.** The following steps apply to a failed
run and require model checks.

1. On applying the takeover, fence the failed run before reporting. Fix the roster at that log entry. For each recovering region, collect a report from every other region, even one with nothing to report. Apply the exceptions for a first confirmation and a load in step 3 and the stopped-region rule below separately to each recovery base. A recovering reporter may report from its restored base before it starts. It need not wait for reports of its own. A timeout never counts as an empty report.

   In the first real-time node implementation, identify a report by world incarnation, reporting region and epoch, and recovering region and epoch. The latter epoch identifies the takeover or operator restart. For each part, check the authenticated sender, its run and the reporting epoch against the receiver’s applied directory. Accept it only for the recovery pending here at the named target epoch. Drop a part that fails any of these checks. Do not hold it until the directory catches up. The reporter repeats it. A part that passes these checks is kept even if the host has not yet restored the region. It counts once the region is restored. Even a host taking over its own earlier run needs a new region epoch.

   After applying the takeover, the reporter freezes one report for that pair of regions and epochs. Repeat the frozen report on a wall-clock timer while both epochs hold and the directory still shows the recovery pending. Stop repeating when the reporter applies the recovering region’s arrival. The receiver ignores reports once it starts. The log fixes the image to restore. The report describes what the reporter knows when it first makes the report. What is owed anew from it has the state of that moment. If the reporter changes or removes the entity afterwards and is lost before a confirmed backup has that, the change is lost, and a removed entity comes back. It names no separate reporter image.

   If split, freeze the division into parts as well. Each part names the report, its index and the part count. Count each index once and require all indices with one count. Never combine different reports. If the reporting region changes epoch before completion, discard the partial report and obtain a new one from its successor unless an exception applies. Keep the first complete report even if the reporter later changes epoch. It was made after the failed run was fenced. So the reporter's successor can have accepted nothing from that run that the report lacks, and what the successor lacks is owed to it again from the report. If the recovering region changes epoch or is stopped, discard all reports collected for it. Collect again once it has a new epoch. Keep them while a stop is only asked for. While evidence is missing, keep the region inactive and report what is missing. A region that needs the report of a stopped region that its base does not excuse waits until an operator restarts that region. A region that cannot report, because its named backup lacks it or one item of its report exceeds a message, holds every region that needs its report, also those taken over later. Running regions go on. Report which region each waiting region waits for, and name a region that cannot report as a fault. The first node implementation has no command that clears such a fault, so these regions can stay inactive for good. A way out for the operator is designed later. Limit the length of entity identifiers where an entity is taken in, so that every item of a report fits a message.

   Include every accepted handover that the reporter still remembers. For each one that came from the failed region, say which of these holds when the report is made:

   - **Confirmed.** A confirmed backup of the reporting region has the arrival. No state goes along. An entity that was handed on is always in this case, because it may go on only once its arrival is confirmed.
   - **Here, not confirmed.** The entity is still in the reporting region under that handover number. Its state goes along as it stands there now. The reporter does not keep the payload that the entity came with.
   - **Removed, not confirmed.** The entity was removed there, or came already dead, before a confirmed backup had its arrival. The report says so, without a state.
   - **Missing.** None of these holds. The rules exclude it. The report names the handover without a state, so that the new host finds the fault.

   Each report lists the entity ID and handover number of every remembered acceptance, regardless of source. Only arrivals from the recovering region need the details above. The first node implementation uses fresh entity IDs that must never be reused. It has no pending creation reservations or ordinal allocator to reconcile and sends no separate creation IDs. It sends no stream prefixes or gaps in reports. Restore received slots and gaps from the named base, fence old streams and reconcile by logical handover. Discard fenced volatile buffers. Where pending creations, persistent buffers or strict streams exist, retain the corresponding creation IDs, allocator state, surviving buffers, image bindings, prefixes and gaps needed to repeat reconciliation as specified below.

2. For each region with a kept base, restore its exact confirmed image and collect every report required for that region. In the first numbered real-time trial, the joint inventory described under **Recovery bases** consists, for that region, of its restored image and the complete reports from all other regions that owe it one. Check all of that evidence together before starting the region. It need not wait for the other regions to start. This changes neither the single log entry that fences the failed run nor the evidence required for any other region. If a named backup lacks the region, report the region and backup as a fault and leave the region inactive. Never substitute an empty region.

   Look at all reports before changing anything. If one names a missing entity, and the image does not owe that handover, the region does not start. The new host reports the handover and the reporter as a fault. Otherwise rebuild what the region owes, by handover:

   - **Confirmed:** nothing is owed. If the image still owes it, that entry is settled.
   - **Not confirmed, and the image still owes it:** the entry stays owed with its own payload, whatever the report says of the entity's state or removal.
   - **Here, and the image does not owe it:** it is owed with the reported state.
   - **Removed, and the image does not owe it:** the removal is owed. The destination takes it as an arrival that is already dead, and the entity does not return.

   Each entry is owed until a confirmed backup of the destination has the arrival.

   Check for contradictions across the complete set before applying any change. On a fault leave the restored state untouched and the region inactive. Suppress every departed copy proved by the reports, including one a pending creation would produce. Compare each restored resident with all reported acceptances of that entity. A higher handover number suppresses the older resident, even if the acceptance was from another region. With correct peers the report of the region that got it from this one already shows this; the others are a second guard. A returning entity needs a higher handover number.

   Retain each acceptance, even after death, until a **confirmed source backup taken after departure no longer owes it**. Install rejection evidence before forgetting. The rejected unnumbered alternative below shows why the wait matters. At the source, retain the original payload of each existing obligation until destination confirmation. For a reconstructed obligation retain the state or removal established above. Preserve creation evidence where creations are scheduled. Where strikes have IDs, include the originating epoch in them. The first node implementation has no strike IDs.

   Fence old traffic. For the first real-time node implementation, number outgoing slots anew from one per destination in the new epoch, starting with surviving obligations. Preserve their logical handover identities. Reconcile streams as below and recheck authority and lease before activation. If interrupted, repeat using retained evidence under the current takeover decision.
3. **When a region's backup counts as confirmed.** If the log records the
   confirmation of a backup and the regions in it in separate entries, a
   region's backup counts as confirmed only once both have been applied:
   the confirmation, and the entry that says that the region is in that
   backup (the region's arrival). This holds for the first confirmation
   of a region, for its base, and for who owes no report. It holds as
   well where an entity's arrival in the region has to be confirmed:
   before its sender may forget it, and before it may cross again. While
   a region still waits, the confirmation alone changes none of this. It
   is no new condition for running a region that was taken over with a
   kept backup. Once its host has the copy and the reports and the other
   conditions for running hold, that region may run and accept entities
   before its own arrival. Until that arrival the senders keep what they
   sent, because if the host fails before it, the region starts from the
   kept backup again. Births, deaths and other changes in the region
   itself since the kept backup are then lost, as after any crash.

   **Before the first confirmation.** Nothing runs, is created or is
   accepted in a region until its host has applied the log confirmation
   of a backup containing that region. If the directory at takeover
   proves that the region has never had a confirmed or inherited base,
   the rule guarantees it has never been active.

   Outside a load from a save, the new host then initializes the region
   empty without reports, under the same rule. During a load, a region
   awaiting its first confirmation can already hold saved entities. If
   its host fails, the new host fills it again from the same save, never
   from an empty state. A takeover whose log entry comes before every
   region is filled needs no reports, because nothing runs until then
   (RDR-025, "Loading a world").

   A region owes no report to a takeover or operator restart if, at that
   entry's place in the log, the region has never had a confirmed or
   inherited base. A missing copy or incomplete history proves none of
   this. Block and report uncertainty.

   **Missing confirmed copy.** The new host searches for the exact base.
   Never infer permanent loss from a timeout. The host may request Stop
   only after all keeper runs named in the confirmation have ended and
   the host has found no local copy. Every other node with an open run
   must have answered in that run that it has no copy. The request names
   the host's own run separately from those replies. At application the
   log checks that the requesting host still awaits that base in its open
   run, the epoch and base still match, all named keeper runs have ended
   and the replies cover every other currently open run. Refuse the
   request on any mismatch.

   Allow at most one undecided Stop per region. Retry only the same
   batch. The log decides each request once, including a refusal. Reject
   any opening batch that carries a Stop. After submission the host must
   not start the region unless it has read the refusal and still meets
   all activation conditions. Finding a copy while the request is pending
   changes nothing. If Stop takes effect,
   report it, refuse sends and retain outstanding deliveries. A copy
   found later can serve only an operator-controlled restart. Apply the
   stopped-reporter exception below separately to each recovery base.

**Narrower Stop rule, decided 2026-12-31.** Let Q be stopped and R be
recovering. R may proceed without Q's report only if the host that took
R's selected image had already applied the log confirmation of Q's last
confirmed image when it captured R. The host need not have seen the
later Stop. Seeing the confirmation after capture, even before R's image
is itself confirmed, is too late.

| Evidence at capture of R | Recovery action |
| --- | --- |
| Q's last confirmation was applied and no newer confirmation supersedes it before Stop | Omit only Q's report. Collect all other required evidence. |
| Q confirmed another image after capture, or R had not applied Q's last confirmation | Wait for Q's evidence and report the dependency. |
| Q is stopped and its base or the captured evidence cannot be verified | Keep R blocked and identify what is missing. |

**Comparison by confirmed backup.** Stop binds Q's assignment epoch,
source run and exact confirmed image. Retain the base's original region
epoch, keepers and keeper runs for restart. In the same critical section
as state capture, record for each region the confirmed base in the directory
at that instant, identified by node, run and backup name within the same
incarnation of the world. For a region awaiting an inherited base,
record that base even if the current host has a newer backup of its own.
Keep separate region entries even when several share one image.

R may omit stopped Q's report only if the entry for Q in R's selected
base names exactly the base bound to Q's Stop. A missing or different
entry means wait. Neither block height nor the successor's current
directory can establish what R's host knew at capture.
Preserve this evidence through inherited bases and checkpoints. If one
node restores several bases, a passing comparison for one cannot excuse
a report for another. Continue to enforce the joint reconciliation rule.

**Operator-controlled restart, decided 2026-12-31.** A discovered copy
does not restart Q. Only an operator may initiate restart through the
log and only from the exact last confirmed image bound to the stop.
No later unconfirmed copy, older fallback or empty region is eligible.
Without that image Q stays stopped. Report the missing base and retained
obligations. An operator cannot waive the evidence requirements.

The proposed restart entry references the current Stop and base. Reject
stale or duplicate attempts to change authority. Fence the former run,
assign a fresh epoch, restore the named image, reconcile reports and
outstanding deliveries, and check the lease before admitting work.
If any step fails, keep execution disabled and report why. This does
not create a new world or change the incarnation. The full-world restart
procedure below is separate.

**Scope and evidence.** The merged test logic at `d05298e77` allows the searching
host or operator to propose Stop and checks the epoch and base. It uses
the older, stricter post-Stop capture rule and has no restart transition.
The decision above is the target for node integration. It does not
establish safety for strict regions, where missing causal history still
blocks progress.

**Evidence for Stop and restart.** The model report `stopped-regions.md`
(4cccade9) separates the exemption from the restart. The earlier random
search of 17.6 million states never restarted a stopped region. It
supports only the exemption while the region stays stopped.

The final Op0A, Op0C and Op0H runs exercised operator restart with one
entity, three nodes, at most one entry of lag and no further backup.
They completed at 584,590, 770,890 and 504,452 states respectively.
OpReach reached the restart. In OpAny1 accepting a stale or repeated
restart duplicated an entity. A later unconfirmed image and removing
the local wait also produced duplicates in separate checks. OpRecC completed 6,917,718 states without a fault with one further
backup and arbitrarily late receipts. Its entity starts in region 2
and takes one autonomous step, versus two in Op0. Restart combined
with a save or move and strict recovery remain outside this result.

EarC checked 412,880 states with inherited bases for both regions,
but no later Q confirmation that could force R to wait. Test that
branch explicitly. Ear1C allowed a later unconfirmed restart image
and duplicated an entity. The confirmed-only inherited case with a
further backup remains open.

**Stop requests and first backups.** The bounded checks in
`stop-and-first-backup.md` (ecf8642b) found duplicate execution when
a host started while Stop was undecided or the log accepted a replay
of a previously refused Stop. Both faults occurred even without restart.
Allowing execution before first confirmation also produced a duplicate.

With the safeguards, StImg completed without a fault in 3,283,613
distinct states with a further backup during the Stop scenario. Fr2C
and FrCut completed without a fault in 5,149,210 and 5,016,994 states
respectively, with two further backups or a crash and a partition.
These checks used one entity and one keeper. They did not combine
the two rules, model leases, saves or moves, cover more than two node
failures, or partition a node during a Stop request. Test multiple
entities and two keepers together with both rules in the node.

**Recovery bases.** The directory must preserve, per region, its source
run, confirmed image, placement predecessor and holder identities and runs across
each takeover. Pin these references and copies until a confirmed image
covers the combined assignment. Ask the named keepers and the previous
host holding a retained copy through the placement record. Restore all
regions sharing an image from the same instant. Missing evidence for
one base cannot be filled from another region's image.

If S has X from SX and takes Y from A's AY, then fails before confirming
a combined image, its successor needs both SX and AY. Follow inherited
references across further failures. Build a joint inventory and match
reported handovers by entity and handover number across **all** regions
before activation. Suppress stale copies, including pending creations,
and reconcile external obligations and confirmed deaths. Stop on
conflicting histories. For the numbered trial, X→Y→Z cannot complete
before a confirmed image covers Y's arrival. The counterexample below
explains what changes if local numbering and the wait are removed.

**Confirmed images only.** For the first implementation, name the last
confirmed image of each base in the takeover decision. Bind its source
run, incarnation, image number and retained holder runs. All successors use that choice
across retries and repeated takeovers until the log confirms a replacement
covering the region. If a named image cannot be recovered, apply step 3.
Never choose a newer unconfirmed image locally, even if one successor
can reach all its holders. Any future exception would require a common
logged choice and proof of coverage before activation.

**Rejected alternative: unnumbered local moves.** Retaining evidence
until every successor has confirmed a replacement for the failed run
is insufficient. In a reported four-node trace with two keepers, three
crashes and two region moves, e moves locally from X to Y without a
number and then to Z. The worker fails with e still in X's backup.
Y's successor learns it owes e to Z. X's successor fails before
starting. Z's next host restores an image without e. The next host of
X sees no acceptance because Y reports only what it received. It starts
e while Y retries the delivery to Z. Reporting outstanding obligations
across successors might help, but sufficiency is unproved. The selected
numbered path requires a confirmed arrival in Y before departure for Z.

**Activation cost.** The real-time proposal does not require a full
synchronous backup before activation. Retain all inherited images and
evidence needed to reconstruct obligations. Until combined confirmation,
repeat reconciliation against those bases and fresh fenced reports.
If both successor and reporter fail
before either backs up, an unconfirmed crossing can roll back to the
source's pre-departure copy only when no surviving acceptance or later
handover contradicts it. Verify the retained evidence before discarding
anything. Stop and report any ambiguity. Compare this with protecting
the reports separately and with waiting for a full image, which adds a
keeper round trip and log confirmation to recovery. Measure the slowest
report, waits at L, failed borders and repeated takeovers. Real-time
motion, deaths and strikes since the backup can roll back.
Exposure reaches back to capture of the confirmed base. With a live
log and stalled backups it can exceed the usual confirmation interval
(research-5). No additional loss allowance follows from this estimate.

#### Reconciling a failed sender

A buffered record has no effect and is not accepted until installed.
Installation records the handover ID and outcome together. If independent
real-time arrivals can install out of order, report each such acceptance
explicitly. It never advances the contiguous prefix through a gap.
Keep the contiguous accepted prefix and the records above each gap.
After fencing, freeze the old stream. Never advance its prefix past a
hole. Reconcile by logical ID across all reports and the recovered image.

| Evidence | Action |
| --- | --- |
| Accepted at the destination | Suppress the source copy. Keep the obligation until the destination backup confirms it. |
| Unaccepted, with a saved outgoing obligation | Resend the original payload once under the new route, with retries deduplicated by ID. |
| Buffered only, with the live entity in the source image | Discard the uninstalled buffer after agreement. Restore the source copy once. |
| Buffered creation only, no saved obligation, complete evidence of nonacceptance | Resolve the reservation under Deferred creation before sealing. |
| Missing sequence with complete evidence of nonacceptance and no saved obligation | Retire the unused slot with the old stream. Restore real-time state from the image. |
| Conflicting evidence, missing report or unexplained missing entity | Stop and identify the stream, handover and missing evidence. |

**Proposed stream reset.** Fence the old epoch before admitting traffic
on a replacement stream starting at one. Keep the fence across restarts.
Never reuse an epoch after losing its numbering state. Reconcile and
reissue surviving obligations by logical ID. If explicit seals are used,
record dispositions and replacement references at both ends. A seal
cannot retire an obligation. Reconstruct missing required evidence from
the original obligations and reports or stop.

**Closing real-time sequence numbers.** Reject fenced traffic. For each
ordered pair and current sender epoch, the sender supplies the count
allocated and exact set still owed from one confirmed backup. Bind both
to its image and confirmation entry. The receiver waits until it applies
that entry. Reject stale epochs. A summary of an earlier confirmed backup
counts like one of the last, if the sending node made both in the same run
and under the same epoch of the sending region: as long as entity IDs are
never used again, what it says is done stays done in every later one. Of
the summaries that wait for their entry keep the first for each ordered
pair and sending node, not the newest. Otherwise a receiver that stays
behind the log settles nothing, or one node's summary keeps out those of
another. A waiting summary has no effect. Drop it when its epoch or its
run ends. No other summary undoes what one has settled or closed.

Mark every slot through that count closed except those still owed.
Merge monotonically.
An exception never reopens an installed or closed slot. This closes
unused numbers without pretending an input was installed.

On a fresh slot check the logical handover against retained outcomes
before execution. Resolve duplicates without reinstalling. Stop on
conflicting payloads. Persist the closure and exceptions before deleting
any corresponding acceptance, including after death or onward movement.
Require a confirmed post-departure sender image that no longer owes the
handover. The numbered baseline does not retain a separate failed-run
hold after these checks.
If closure was lost on recovery, rebuild it before accepting
retries. Otherwise a retry sent on the replacement stream can arrive
after both ends have forgotten the entity and run it twice.

When validating explicit slot records, classify each as buffered, installed,
carried with a replacement reference, or closed unused. Unseen gaps
remain unresolved until evidence closes them. Track creation IDs as
reserved, delivered or retired. Reject a conflicting disposition rather
than guessing. Only verified installation completes a strict promise.

For example, the source image ends at zero, packet one is lost and two
is buffered. Fence the old traffic, discard the volatile buffer and
reconcile both entities without fabricating receipt of one. A delayed one cannot
execute. If two was already installed, its acceptance wins instead.

#### Deferred creation

An image can contain a scheduled creation instead of the entity it
later sent away. Match reports against both live entities and pending
events. Preserve each creation ID through transfers. An accepted departure
proves delivery. Mark that creation consumed, suppress any restored
delivery and advance its allocator beyond every known allocation, even
if the image predates reservation. Keep distinct pending IDs below that
bound. Carry these records to the allocator's current host before it
resumes. Retain them until no eligible image or pending retry can recreate
the ID. If the allocator cannot be identified or reconciled, stop and
report. RDR-026 D5–D8 specify the event state.

For a volatile buffer in the first trial, discard the uninstalled packet
under the epoch fence. Restore the reservation and allocator from the
image and reports of actual acceptance. No ordinal can be reused if an
accepted creation or pending obligation still refers to it.

**Candidate for persistent buffers.** For a buffered creation with no
saved outgoing obligation, first obtain
complete evidence that no destination accepted it. In real time:

- If the image contains a pending reservation, discard the uninstalled
  packet and replay the reservation once under its original creation ID.
  Give any subsequent departure a fresh handover identity.
- If the image predates reservation, roll back the creation. Mark the
  observed creation ID retired, advance the allocator and suppress late
  copies. Never synthesize an entity from an unaccepted packet.

Before sealing, record the disposition and ordinal at the allocator and
receiver. Preserve them in recoverable evidence through the next confirmed
image, including across another takeover. If the decision cannot be
reconstructed, stop before allocating or replaying. In strict mode use
the protected creation and delivery records or stop and report.

#### Strict execution

**Proposal only, not yet modelled.** Before releasing a transfer, effect,
phase boundary or time promise, save its ID, payload and
causal state at both keepers. Include inputs, pending events, duplicate
history and the state needed to honour the promise. Hold dependent
outputs while a keeper is silent. Keepers refuse writes from the old run
before reporting. Stop and report if the state supporting a released
output cannot be recovered. Exact replay across a crash is not guaranteed.

Follow RDR-026 D6. An initial sequence bound closes only the first
exchange. Stage arrivals, then forward same-instant inputs to their final
owners before promising closure. Protect the phase, both sets of prefixes,
routes, pending forwards and consumed IDs with the promise. A successor
must honour every released bound. Wait for all covered inputs before D8.
A missing protected record blocks dependent progress even when an older
real-time backup is usable.

**Completing a promise across takeover.** Protect the original sender
epoch, stream, instant, phase, slot and logical input ID with each covered
payload. A final bound covers this immutable set. For each missing slot
record its replacement stream and slot against the original ID. Carry
the original reference through repeated remaps. Verify authority, ID and
payload on installation. A matching number on another stream is insufficient.

Mark an original slot complete only on verified installation of that input,
directly or through the mapping. Protect installation and completion
together at both keepers before relying on the result. Persist the D8
commit with consumed IDs and resulting state before releasing consequences.
On restart restore completed slots and finish only outstanding work.
Never increment a sealed transport prefix to satisfy a promise. Any
unrecoverable mapping or contradictory installation stops strict progress.

**Changing strict keepers (unmodelled).** Tag every protected write
and acknowledgement with the incarnation, owner run, configuration generation,
keeper runs and record position. Serialize a change through the log.
Pause publication before switching, fence the old generation and reject
its delayed acknowledgements even if the owner has not changed. A local
substitution for a real-time image cannot change the strict set.

Establish a common cutoff covering all released records and every write
that could still authorize release. Reconcile partial writes, pending
forwards, installation evidence and phase commits through that cutoff.
If coverage cannot be established, stop and report. Both new keepers
must certify the same protected history and the log must install that
generation before resuming or releasing the old copies. Require fresh
acknowledgements for pending releases. During 2→1→2, keep strict output
paused throughout the one-keeper interval. Confirmation of a periodic
image alone never certifies the strict history.

#### Failure comparison and shared rules

The following loss and topology rules apply to both modes.

| Failure or cost | Existing RDR-025 | A | B |
| --- | --- | --- | --- |
| Ordinary crossing | Log decision | Backup writes at both ends | Direct send, confirmation before next crossing |
| One backup silent | Log still records crossings | External work waits with two backups | Next crossing can wait for confirmation |
| Owner fails | Log map and backup recovery | Log takeover and fenced copy | Log takeover and reports subject to step 3 |
| Owner and one backup fail | Log retains earlier crossing snapshots | One complete holder may remain | Must demonstrate what the reports recover |
| All copies lost | Log snapshots may be stale | No complete copy guaranteed | Reports alone may lack state |

**Permanent loss of the node and both keepers loses its entities.**
Stop the affected region, identify the loss to the operator and preserve
neighbours' outstanding deliveries. Never infer permanent loss from a
timeout. Reports cannot recreate arbitrary missing state. Neither small
model establishes all failures together.
Test shared holders, both endpoints failing, a second takeover during
replacement and a partitioned old owner. Start with fixed regions.
A border closed for a planned topology change differs from a destination
with no live host. Under the RDR-025 amendment proposal, every crossing
of that border uses a numbered handover even between two regions on the
same machine. Require a confirmed backup taken after closure before
the directory change. This alone does not establish safe movement.
**Live region moves, proposed.** Keep the initial trial fixed. For a
later move apply these rules in addition to closing the border.

1. The new host may fetch and report only after the old host has applied
   the move or its lease has expired. Until fenced, the old host reports.
   After fencing, only the new host reports, once it has recovered the
   state. Wait rather than count a missing report as empty.
2. Retain the old host's last confirmed backup of the region until the
   new host's first backup is confirmed, including when moving to a keeper.
3. Transfer outstanding payloads, accepted outcomes, creation records,
   stream histories, gaps, fences, mappings and outstanding reports.
4. If the old host fails before sending, require a separate takeover
   entry for the new host and recover from the confirmed image with
   reports. A move entry alone cannot authorize that recovery.

**Local handover decision.** On 2026-12-31 the owner accepted the wait
inside a node for the first node implementation. All changes of region
are numbered. A second crossing waits for confirmation even if both
regions share a worker. Later removal has not been decided.

The replay analysis (`held-in-a-node.md`, 80e583c1) used four 80-second
demo recordings without failures. At cell edge 512, 11–21% of local
crossings were delayed with median waits of 0.45–1 s and a maximum
of about two seconds. The entity kept
moving until L = 64. An estimated 0.3–2.4% of local crossings reached
that limit. These estimates depend on interpolation and backup cadence.

The first optimisation to compare keeps numbering but drops the wait
between regions on one worker. Carry the unconfirmed-arrival flag and
prevent departure from that worker until confirmation. Require both
a confirmed backup taken after border closure before region reassignment
and one log entry fencing all regions of the failed run. Separate fencing
entries allowed a duplicate in an exhaustive search stopped at the
fault. With the wait retained, separate entries also passed the bounded
one- and two-crash runs (76,216 and 747,508 states). Removing the wait
also requires rechecking the narrower Stop rule.

Exclude unnumbered moves for the failure above. Keep splits and joins
outside the trial. Avoiding reuse of domain IDs is a proposal.

**Evidence limits.** The reports `fixed-regions.md` (b6a3e506)
and `region-moves.md` (2731848d) describe bounded checks and individual
failure traces. Five larger random runs of the proposed form reported
no fault. They are not exhaustive. Separate takeover entries allowed a
duplicate in the no-wait variant. Keep the single entry for all regions
of the failed run. These results do not establish strict recovery.

### Saves and recovery

**Owner decisions.** Migrate only through a complete save. After all
nodes stop, start a new log from the last complete save. This supersedes
the earlier resume and ownership-map rebuild choices.

**Proposed load design.** Refuse resume without a complete save. On a
planned stop wait for final assembly and validation before replacing
the previous checked save. A crash loses changes after that save.
At genesis generate a new world incarnation (a fresh random UUID) and
commit it in the first log entry. A per-log counter can repeat on two
loads of the same save. Rebind saved references together and reject
packets from every other incarnation.

**Distributed save protocol.** Three separate checks concern the cut,
transport and publication. None executes an end-to-end load. A mark
orders the cut. Its outcome governs publication. Applying the mark
releases the save hold on traffic independently of that outcome.

1. Initially allow one open attempt per world as a design proposal.
   The model does not test concurrent attempts. Identify the attempt
   by incarnation and mark.
   Freeze the expected region, host and epoch assignments at that entry.
   As each host applies the mark, it captures its immutable parts or
   refuses in that step. Keep applying the log. If any region still
   needs takeover reports, abandon the attempt. No part may be added
   later for that region, even before its first event.
2. If takeover follows the mark and the previous host failed without
   capturing a required part, abandon the attempt. A successor cannot
   supply a substitute. Distinguish late delivery of an original part
   from late capture. Neither can revive an abandoned attempt.
3. Stamp outgoing messages, reports and backup summaries with the last
   mark applied by the sender. Stamp direct receipts too if used. Hold
   each only until the receiver applies that mark. By then it has taken
   its part or never will. Release the save hold even if no part exists,
   including after reconnect. Continue to enforce epochs, ordering and
   strict promises. No refusal broadcast is needed to unblock traffic.
4. Match what is owed against what was accepted by **entity and logical
   handover number** in the saved incarnation. Check routing epochs and
   conflicting payloads separately. A retry can change streams. Matching
   by transport slot duplicated an entity in the SaveSeals trace even
   with epoch checks. Preserve each outstanding delivery exactly once.
   Never fill a gap from the old per-entity log map.

**Direct confirmation receipts.** Once the destination applies the
confirmation covering an arrival, it may relay that fact directly.
Bind the receipt to the world incarnation, logical handover, both
region epochs and confirmed image. Include the destination's latest
applied mark. The source must reach that mark before clearing its
obligation. Recheck both assignments at processing time, including
after buffering. Discard stale receipts after takeover, movement or
Stop and reconcile under current authority. Retain any separately
required acceptance and duplicate evidence.

Without the mark, a source two log entries behind can send an entity
after the destination recorded its part. The destination confirms the
arrival and sends a receipt. If the source clears the departure before
taking its own part, neither part contains the entity. Waiting for the
mark keeps the outstanding delivery in the source part.

**Why abandon the mark.** There are failures in both log orders. If B
has saved and A sends before seeing the mark, A can die before saving.
B accepts after its part and confirms before A's successor starts.
Substituting the successor's state loses the entity. Conversely, if
A's takeover is open at the mark, B can record an unconfirmed arrival
and fail. B's successor reports no arrival. A recovers the entity and
a late A part would duplicate B's saved copy. Waiting for a part can
also block the report needed to reconcile A. Applying the mark ends the
hold in every case.

#### Publication and restart

**Proposal for review.** RDR-025 at `b040a4e6d`, “How a save is
published”, owns the storage protocol. The operator currently collects
parts and runs `animal-node complete`. The proposal moves routine
assembly to the nodes and reserves that command for repair. It is
neither implemented nor accepted. Save holders assemble a whole world.
Keepers protect a worker's running state.

1. The log opens one numbered mark per incarnation at a time. It
   names the requesting node and another on a different machine by
   identity and run. Only a sole open run can act alone. A whole-world
   stop supersedes an open save. Distinguish that request from stopping
   a single region. Refuse an invalid holder set, a stopped region,
   a missing host run or a takeover still awaiting the new host's
   confirmed image. This last condition is stricter than the cut model.

   **Lost region, direction decided 2027-01-01.** A future save may record a stopped region as lost and omit its state when nobody has its base. Until the design specifies who may declare permanent loss, how to handle outstanding deliveries to that region and what a load restores, a stopped region still prevents a save. Neither a timeout nor a Stop establishes permanent loss.

2. Each host freezes its part or refuses while applying the mark.
   Persist and retry the same part to both holders. Bind it to the
   incarnation, mark, assignments, epochs and original host run.
   Include the outstanding and accepted lists, stream evidence,
   creation state and simulation records needed for reconstruction.
   Each holder independently validates the expected writers, assembles
   a deterministic world, writes the payload and `world.pb.prepared`
   durably, then submits Prepared with the manifest checksum.
3. The log decides once. All named holder runs must prepare the same
   checksum. Count each run once. A valid refusal, disagreement, end
   of a holder run or superseding world stop before completion ends
   the attempt as refused. Late entries cannot change the result.
   A holder missing a part from an ended host refuses. A timeout may
   request refusal but never establishes completion.
4. On applying the decision, write `result.pb` beside the local files.
   After a complete result, rename the staged manifest to `world.pb`.
   Require a matching complete result, manifest and verified payloads
   before loading. A refusal cannot be repaired into a save. Preserve
   the previous whole save until a newer one is readable.

**Replay.** Checkpoint the last mark opened, the open attempt and its
preparations, last complete result and last refusal. A recovering holder
must not judge a folder beyond the mark its own maps have reached.
Leave an open attempt alone. Apply a known decision idempotently.
Never infer refusal just because an old checkpoint lacks the mark.
Keep marks of different world incarnations distinct on disk and in
messages.

**Full stop.** Repair may finish publication with a surviving matching
complete result and staged files or all required original parts. Repair
cannot invent a result. If the only publisher loses its disk before
any other node records the decision and all nodes stop, even a previously
readable save can be lost. Both holder disks lost can also remove their
own indispensable parts. Report the lost interval
where known. See the proposed selection rule below. A full restart does not assume
that the former log can be queried. No rule here authorizes accepting
additional loss or merging node code.

#### Recovery after holder rotation

RDR-025 at `b040a4e6d` incorporates the three round-nine findings.
The following is the shared design for review. The publication model
still uses the previous cleanup rule.

**Contents.** Two holders can agree on bytes that both omit a reserved
creation. The parent pays, dies and leaves a creation due after the
mark. RDR-025 at `3f08db3de` now proposes format 2 for tick worlds
only. Refuse event marks before producing parts until a versioned
format covers RDR-026 D7. Bind the ordered pending records to the
manifest. Carry them with an owed entity from its frozen source part.
Measure delays from simulation time in that part at the mark, even
when assembly or repair runs later. Reject incompatible repair and load.

**Cleanup.** A and B prepare M1. B publishes and A crashes before
writing the result. Host H retains a complete result independently of
its discarded part. C and D complete M2. A replays a checkpoint that
knows M2 but lacks M1's decision. If A clears its staged M1, losing
the disks of B, C and D can leave no usable world. With an indispensable
part gone, H's result and A's staged bytes were the last repair path.

Quarantine undecided folders across replay and rotation. A missing
decision proves neither refusal nor completion. Preserve independently
discoverable decision copies. For staged and published worlds alike,
require local readback of a verified replacement and satisfaction of
the retention policy before retiring the last repair path. Verify any
recovered result against the incarnation, mark and manifest before
publication. This case still has proof, unlike the full stop above.

**Decision history.** Each node, including a non-holder, maintains
`saves.pb` at the save root for the life of the load. On applying the
opening entry record the load, mark and both holder runs. On applying
the terminal entry record the result and applicable checksum. Replace
the file atomically. Replay idempotently. Mark skipped ranges on
checkpoint installation. Test a crash between advancing the maps and
persisting the list. Recover the entry by replay or expose a gap.
A short checkpoint history cannot substitute for that list.

**Repair authority.** RDR-025 at `35eb2bb18` proposes that a terminal
`saves.pb` entry from any node has the same authority as `result.pb`.
Only a node applying this load’s deciding entry or installing the
validated log state described below can originate either record.
Persist both required records durably before
advancing the replay position. A crash between writes may leave just
one proof. Reapply the same decision without changing it. Neither an
operator, a scan, a copy nor a checkpoint gap can originate a result.

Use the same check at repair, publication and load. Require at least
one intact complete record for the load, mark and manifest checksum.
An opening record alone cannot establish completion. A refusal or
conflicting terminal records block the mark even if explicitly named.
Keep the original proof bytes or a durable read-only reference
beside the world before exposing the manifest. A normal loader must
accept either form and verify it again. If the reference breaks,
refuse the load. An offline tool may finish a verified staged manifest
but may never write either decision file. Losing every `result.pb`
no longer implies loss of all proof.

**Checkpoint installation.** An installed checkpoint verified against
the log chain of the same load is replicated log state. For its explicit last complete
mark with checksum, write both proofs as on replay. Leave the open
mark alone. A mark known to have opened after that last completion
and through the applied prefix, and no longer open, was refused.
This relies on one open attempt at a time and a terminal decision
before the next opens. A missing entry alone establishes nothing.
For older or unreached marks preserve uncertain files, replay the
decision or seek original proof from peers. An offline tool cannot
mint proof from a checkpoint. Test these cases separately, including
a wrong load, a missing checksum and a crash between proof writes.
The publication model exercises restored maps but lacks the new list.

**Discovery.** Give `prepare` the world's node roster and intended
load. Read each reachable list and scan each reachable save root for
unlisted evidence even if every node answered. Search current and past holders
for staged and published worlds and collect results and parts from
non-holders too. Verify the complete result, manifest and payloads
together. Rank verified worlds by mark within that load only. Load
identifiers have no time order. Report unreachable nodes, missing or
gapped lists, conflicting results and complete marks without usable
files. Never describe a partial scan as establishing the latest save.

**Operator choice, decided 2027-01-01.** On the path through the log, `prepare` still warns about a newer save. The decision is to refuse by default if a newer complete save exists or discovery cannot exclude one. This includes an unreachable potential holder, a gap in a node’s list after the newest candidate or an unlisted save folder. Report missing roster members even if every listed node replies. To proceed with an older save, the operator must name the verified mark in the restart plan. This includes fallback when files of a newer complete mark are missing. An explicit choice cannot waive verification or resolve conflicting evidence. This change is not yet implemented. Restart remains operator-controlled. Handling lost lists,
bounding their growth and proving roster completeness after changes
of membership remain open. Report exhausted space and keep undecided
files. A newer log entry alone cannot authorize their removal.

#### Evidence and pending tests

**Model evidence and remaining checks.** The corrected report
`saves.md` (cf4db2bc, 2026-12-31) supersedes the earlier late-part
claim. All five cases held within the tested bounds.

| Case | Result or required check |
| --- | --- |
| Sender dies before its part | Incomplete cut cannot publish. |
| Takeover open at mark | Abandon. Empty and populated reports can be produced or delivered late. Release at mark application without an outcome. |
| Confirmation or summary crosses mark | One entity remains. Separate receipt runs cover marked confirmations. Test stale epochs in code. |
| Late parts, assembler restart, subsequent mark | One terminal outcome with durable storage and atomic transitions. Inject crashes between actual file and log writes next. |
| Retry in a new stream | Match the logical handover once. Verify equivalent behaviour through the actual loader. |

The small exhaustive transfer runs used three nodes, three regions,
one entity, one keeper, one mark and at most one entry of lag. With
one takeover, reports produced at the entry or arbitrarily late gave
116,609 and 351,785 states respectively. With two takeovers the counts
were 1,029,592 and 4,913,560. A region move with takeover covered
3,571,984 states. The separate outcome model covered 138,054 states
with two hosts, two saves, one crash and two restarts. These are model
states, not node tests. Actual loading, effects, strict execution,
concurrent marks, outcome-store failure, splits and joins remain outside
that evidence. Multi-entity traces do not establish exhaustive coverage.

**Receipts (`receipts.md`, 4053e5a5).** Distinguish two kinds of delay.

- A mark can be essential when the source is two log entries behind.
  The marked runs with that lag completed at 235,869 and 630,496 states.
  The 3,579,764-state move and 1,030,562-state two-takeover runs
  allowed only one entry of lag. They cannot exhibit the missing-mark
  fault. They test receipts under those schedules only.
- The initial late-delivery runs had no save mark. Omitting the sender epoch
  lost an entity when a slot was reused. With both epochs, R2_sent
  completed 1,517,143 states with two entities. Other runs included
  two regions sharing a host. Keep both epoch checks. The need for the
  receiver epoch alone remains unresolved. LateSave completed 248,886
  states with a mark and two entries of lag. LateMove completed 267,352
  with a move and one entry of lag. Both had three regions, one entity
  and one backup. LateNoMark lost an entity from the save. Retain the
  mark on late receipts. Neither run covers two entities with a save
  or a simultaneous save and Stop.

**Publication (`publish.md`, 4252f5e9).** The separate model represents
a save by its checksum. It found a replay fault when a holder judged a
folder ahead of its maps. Corrected E_replay completed 2,413,658 states
with two nodes, two marks, one crash and a node refusal. C_halt covered
5,799,334 states with an operator finishing surviving files after a full
stop. Several larger runs ended incomplete. These results do not cover
file corruption, age-based retention, actual reload, simultaneous cut
and publication faults or a checkpoint missing a mark still on disk.
The report explicitly excludes the new quarantine and discovery rules,
holder rotation and event restoration. No additional publication run
is scheduled for this round.

### Workers outside the group

The gate carries control traffic only. The relayed-log experiment below
used RDR-025 batches with every crossing. Its figures remain a baseline.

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

**Who is there.** On connection or gate change, invalidate prior
presence and treat workers as unknown through catch-up. A replayed
batch and its age at the gate cannot establish freshness (research-3).

After catching up, the observer sends a fresh challenge directly to
the candidate run. Bind it to the load, observer run and connection
generation. Record the send time on the observer's monotonic clock.
The candidate echoes the challenge in its next new batch, including
an empty batch due after two seconds of inactivity (research-6). Count the run as recently present only after observing that
response in the decided log while the challenge is current. Expire
the observation 22 seconds from challenge send, including relay
delay. Refresh with a new challenge before expiry. Discard stale
responses and clear presence on a run change. These probes are
independent of crossings.

Recent presence helps nominate keepers. It cannot guarantee continuing
availability, renew a lease, shrink a keeper set or authorize takeover.
Keep silence detection separate. Unknown presence alone cannot trigger
eviction. After a stall or reconnect, catch up and wait a full silence
interval before reporting silence under the existing log rules.

**From worker to worker.** Send transfers, effects, ghosts, backups and
receipts directly over gRPC with certificates. Put the worker's address
in the first batch of its run and retire the address when the run ends.
Check the current directory and the sender's run on retries. Presence
alone cannot authorize a transfer.

**Control decisions.** The owner retained the four-member minimum
for region moves. This design interprets the four as committee
members, independent of worker count. The following checks distinguish
the committee from current presence in the control group's view.

| Operation | Check |
| --- | --- |
| Direct entity crossing | Current assignment and valid leases at both ends. No population check. |
| Planned move of a whole region | Four committee members. Propose also requiring four present in the control view. |
| Takeover | The log committee must decide it. No extra four-present check. Losing one of four could otherwise block its own recovery. |
| Reducing keeper count | Validate eligibility at confirmation. Requiring four present in the control view as well remains a proposal. |
| Replacing one of two keepers | Nominate locally for a new image. The log validates both names at confirmation. |

An outside worker has no control-group view. How to convey a fresh
view for the proposed checks is open. A gate could supply it. Do not
substitute the worker list. A seated committee can outlast a view change.
Direct handover still needs the independent backups. Calling a worker
silent takes two others. With only two workers that is an operator's step.

**One worker on each machine.** Place the owner and each named keeper on
different machines. If workers share a machine the directory must account
for that shared failure. Leave such placement for later.

**Identity.** A worker has an identity as a member has, and a gate accepts it by
its certificate. The gate passes on only batches in the name of that identity.
Which identities are admitted is part of the world's configuration. A worker that
has lost its memory opens a new run, as a node does today. It inherits
no credit for the old run's backup acknowledgements.

**Where the control members are.** On machines of their own if there are more than
a few workers. A small world may have a control member beside a worker on each
machine, as two processes. That is today's layout with the two parts taken apart.
What it costs has not been measured.

### What changes in RDR-025

D2, D4, D7 and D9 are reopened. The RDR-025 maintainers own the dated amendment.
Existing code and tests still implement the logged path.

| Area | Disposition |
| --- | --- |
| D1 and migration code | Start from the segment prototype. Retain the two-phase code and tests. Examine its message records and duplicate store for reuse. Restoring execution on timeout as in `CrossProcessMigration` is unsafe here. |
| D2, D9 and choice 18 | Keep Delos membership and consensus for the control group. The log assigns domains and decides takeovers. Preserve the region-move minimum. Keep a separate presence check proposed for planned moves and keeper reductions only. Takeovers need a log decision without a four-present gate. Exclude worker counts. Crossings check leases and authority. A worker outside Fireflies uses the directory and direct channel. A stable view cannot establish acceptance. |
| D3 and D6 | Preserve one executor, no loss by transfer, stale-message rejection and resolution or operator reporting. State the failure envelope and quantify loss of motion or effects against confirmed base age. |
| D4 and D7 | Replace per-entity transactions, state messages following a log decision, wait rows, move batches, submission retries and the interval awaiting a decision. Retain the world-wide distance limit and account for waiting at a border. |
| Entity map, run rule and D16 | Keep run and batch identities and entity ID generation. Replace per-entity log versions and removal tombstones with domain state, handover numbers and saved removals. Rewrite the execution rule around domain epoch and lease. |
| D10 and recovery | Keep eviction and takeover in the log. Use confirmed bases only. Exclude unnumbered moves. Match the captured base for each stopped region to the exact base in its Stop. Require operator restart from that exact image. Validate keeper membership and count at confirmation. Preserve strict history through keeper changes. |
| Saving a world | Capture or refuse at the mark, release messages at local mark application and match logical handovers. Review the two-holder proposal and verify publication through actual load. Give each new log a unique incarnation. |
| Phase 3 | Retain member startup, rejoin, placement, region operations and operator recovery. Replan increments 2–5, including `OwnershipNode`, callers, ghost visibility, back-pressure and retirement. Replace the log-only model for transfer invariants and rerun the failure scenarios. |

Keep current recovery constraints. A voted-out control member rejoins in
process. A member behind the stores reports it for operator recovery.
Whole-group recovery requires the new log and complete save above. A new
directory format needs an explicit transition at a world boundary. Do not
mix old and new authority rules in one running world.

### Decision Rationale

Submitting a predicted move earlier can hide decision latency. It still
creates a transaction for every crossing, including a correction when a
prediction changes. Direct transfer removes that dependency at the cost of
replicating state and proving recovery between workers.

## Alternatives Considered

### Alternative 1: Stay with one member for each machine

Nothing to build. It costs a third of each small machine, and decisions get slower
with each one. Colocation remains an option for a small world.

### Alternative 2: More members, but a fixed committee

CHOAM's committee is already smaller than the group. The figures by group size
include that. What a member costs when idle and its part in the membership remain.

### Alternative 3: Workers read the maps and ask a member to decide

The member would run the rules for its workers. Then the rules run where the
entities are not, and a decision needs another round trip. Rejected: the
experiment shows that the rules can stay where they are.

## Trade-offs

### Consequences

- The group still processes assignments, leases, control batches and save
  marks. Workers can still receive every control batch. Crossing payloads
  go only to the endpoints and their backups. Measure both costs separately.
- A stationary directory can support continued crossing during a short
  log stall while permissions remain valid. Unlike the experiment, this
  proposal retains the existing lease bound. A longer outage stops execution.
- Two or fewer workers cannot provide three independent holders. A small
  test layout does not establish the production failure guarantees.

### Risks and Failure Modes

| Failure | Proposed response |
| --- | --- |
| Worker crashes or becomes isolated | Fence the old run before takeover. Recover both outgoing and accepted records. In strict mode dependent regions wait for complete inputs. |
| Control member dies or gate hangs | Change gates on disconnect or after a quarter lease without progress. Resume by block and position. Do not renew a lease on receipt of old traffic. |
| Log stalls | Stop when the lease expires, even during a transfer. Resume only under current authority after catch-up. |
| Worker too far behind | End its run and recover its domains before allowing a new run to execute them. |
| Lost reply or duplicate delivery | Retry the same logical ID. Return retained outcomes or reject retired slots without another installation. |
| Insufficient copies or contradictory histories | Block the affected transfer and report it. An operator recovery procedure still needs design and testing. |

## Implementation Plan

### Prerequisites

Keep the existing owner acceptance and RDR-025 amendment requirements.
For the worker layout retain the separate-machine comparison of five
control members and five workers against five members with the same world,
then ten and twenty workers. Proceed only if the median decision with five
is no more than a quarter longer. Keep this a matched comparison of the
log paths. Direct crossings have no such decision to time.

### Phase 1

The modelling team owns the model and pure transfer logic. It may measure
direct handover before acceptance on the existing rental only, ending
January 4 at 16:10 UTC. No extension or new spend. A measured direct
crossing between two real machines is required before merging node code.
Record the measurement and apply the existing crossing criterion.
The RDR-025 maintainers own the amendment and node integration.
Integration waits for formal acceptance and the amendment.

Model direct departure, acceptance, receipt retention, fencing, backup
changes and recovery. The RDR-025 model covers log-mediated transfers
only. Compare the prototype and the retained two-phase path. The first fixed-region trial excludes
distributed saves and reload. The three save findings apply before
enabling that functionality. Keep confirmed backups, receipt fencing,
the local wait and live takeover and restart checks in the trial.
Demonstrate the event payload and consistent save with fixed domains
before extending saves to moving domains. Exercise
the original real-machine crossing criterion separately.

### Phase 2

Integrate the directory, gate, relayed log and direct worker transport.
Provide the operator entry point to assign regions to an added worker.
Repeat the animal trial with worker and member failures. Test dynamic
topology only after the fixed-domain invariants hold. These phases describe
dependencies, not approval to start or retire code.

### Day 2 Operations

Move a departing worker's domains before stopping it. Replace control
members one at a time. Report lease age, directory epoch, oldest unconfirmed
transfer, replica lag, age since capture of the confirmed base and
blocked domains separately.

### New Dependencies

No new external library is proposed.

## Test Plan

- Instrument submissions by cause. With a fixed directory vary speed,
  density and crossing rate. Require zero crossing-related CHOAM entries
  or payloads, including retries and cleanup piggybacked on heartbeats.
- Interrupt before and after every save, send, installation and receipt.
  Duplicate, reorder and lose messages. Fail both endpoints, resume a
  partitioned old owner and reassign a domain in flight. Assert at most
  one executor at every step and eventual recovery or explicit reporting.
- Capture R immediately before and after applying Q's last confirmation,
  both before Q stops. Confirm R later. Only the latter capture can omit
  Q's report. Repeat with inherited bases and a superseding confirmation.
- Return Q's exact image without an operator request. Expect no execution.
  Reject older, newer unconfirmed and wrong-run copies. Replay a stale
  restart after reassignment. Verify a valid operator restart reconciles
  pending work exactly once. Exercise missing image and lost lease.
- Combine Stop with a region move and with a save mark. A missing part
  or unresolved takeover must never be treated as an empty region.
- Hold a direct confirmation receipt across two log entries. Change
  either endpoint's epoch or stop it before release. Repeat with several
  regions on one node. A stale receipt must never erase the obligation.
- Kill a reporter after it hands off an unconfirmed arrival. Lose one
  keeper, delay the other and then return it. Test a stale copy, a late
  confirmation of a pre-stop copy and permanent loss of all holders.
- Withhold a strict save acknowledgement. Verify no dependent effect or
  promise escapes. Test a paused old run at each publication boundary.
- Buffer a creation behind a gap. Restore before reservation and with a
  pending reservation. Fail again after recording the disposition, then
  deliver old traffic and a retry on the new stream. Assert no reused
  ordinal, duplicate installation or cancellation of a distinct event.
- Deliver a strict promise first, crash the sender and remap the missing
  input to a different slot. Inject an unrelated input at the old number.
  Fail the receiver after installation and again after D8. Require one
  logical completion and one committed effect with the old prefix frozen.
- Fail the reporter and successor before either backs up. Compare rollback
  with a surviving third-party acceptance. Test moves to a keeper and a
  failed giver under both numbering schemes.
- Restore an image from before creation reservation, then one with a
  pending delivery. Transfer the child before failing the source. Repeat
  after parent migration and child death. Assert one creation ID, no
  repeated delivery and no reuse of the ordinal.
- Lose sequence one, buffer two and fail the sender. Repeat with a saved
  obligation and with two accepted. Deliver one after fencing. Check one
  executor per surviving entity, no stranded gap and progress on the new
  stream with complete evidence. Missing evidence must identify the block.
- Restore SX and AY after a second takeover before combined confirmation.
  Move X→Y and Y→X, then add Y→Z and Z→W. Check one executor across all
  images. In the numbered trial require confirmation before the
  next crossing. Test moving to a keeper separately with placement enabled.
- Reorder confirmed counts, crash after closure and restore an older
  receiver. Inject a late retry after onward transfer and death.
- Delay strict acknowledgements across 2→1→2 and replace one keeper.
  Fail the unchanged owner after the cutoff. Require coverage of every
  released promise or an explicit stop before dependent work.
- Put takeover before the mark. Delay an empty report, then a nonempty
  report until after its sender's part. Withhold all save outcomes.
  Verify release at local mark application and successful recovery. Retry
  with a fresh mark after reconciliation. Repeat with another takeover.
- Reproduce the rejected unnumbered trace with the second receiver
  failing and the obligation known only to a different successor.
  Check that numbered handover with the wait prevents the departure.
- Save an unconfirmed arrival, fail that host, then try to add a late
  part from the recovering sender. Reject the save and retain the last
  complete manifest. Crash after staging, after the log decision, after
  result persistence and after rename. Reconnect and inject delayed parts.
  Verify no disputed load.
- Delay assembly on one holder past a reserved creation's due time.
  Restore once under the original ID after parent death, with no
  second debit. Compare the event trace with uninterrupted execution.
- Exercise the M1/M2 crash sequence above. Recover M1 from A and H.
  Remove H's only proof in a separate run and refuse that repair.
- Start at A while C and D still have M2. Find M2, then repeat with
  unreachable holders, competing results and reused marks in a new
  incarnation. Require explicit diagnostics and no automatic fallback.
- Separate H's list from its result file. With only a matching
  terminal list entry, finish repair and reload without fabricating a
  result file. Crash after persisting proof and before rename. Retry and
  load through the ordinary reader. With an opening entry alone or neither proof, refuse
  repair. Repeat with contradiction and a wrong load. Crash during
  list replacement and install a checkpoint skipping the mark. Require
  reconstructed history or an explicit gap. Test a missing former
  holder in the roster and exhaustion of space with undecided files.
  Have every list omit M2 while a holder still has its files. Discover
  M2 through the root scan or require explicit historical selection.
- Replay from a checkpoint behind a prepared folder. Race a duplicate
  Prepared with a refusal, change holder runs, lose the first publisher's
  disk and halt all nodes. Verify the eligible manifest and actual loaded
  entities at each point. Repeat with a sole holder and two lost disks.
- Make an unconfirmed newer image reachable by one successor only.
  Both use the same confirmed base. Fail one successor and check again.
- Remove one control member with four still seated. Check that a
  takeover can proceed if the log can decide with three present. Exercise
  the proposed presence check separately for planned moves and keeper
  reductions. Test valid leases, lease expiry and view repair. Separately
  lose a worker with the control group intact.
- Leave a seeded node unopened. Verify that silence alone changes
  nothing. Order its opening before and after an operator takeover and
  between two batches. Check each region's epoch and executor. Replay
  a stale request, try an ineligible target with and without an eligible
  submitter, and fail the new host before its first confirmation.
  Reject the never-opened path during a load or for an inherited base.
- In a world started without a save, take over a never-active region
  before its first confirmation. Require empty initialization with no
  execution, creation or acceptance. Confirm just after another takeover
  and check that its roster stays fixed.
  Lose a previously confirmed image and verify that the same shortcut
  is refused. An unconfirmed copy cannot activate the region.
- Find a copy between Stop submission and decision. Require no start
  until refusal is read. Replay that batch after activation and require
  no effect. Reject a second pending Stop, an opening batch carrying
  Stop and a request that omits a newly opened run. After an accepted
  Stop require operator restart even if a previous negative reply is stale.
- Share a backup among regions, take over only some and repeat with two
  inherited bases where only one matches. Exercise both orders in one
  block and on a relay. Missing evidence must block the affected recovery.
- Take B's part before arrival, lose A's part, then confirm receipt.
  Reject that save. Repeat with a second takeover and a one-sided seal.
- In the first real-time trial omit explicit seals and buffer reports.
  Deliver an old packet and a reissued obligation after a stream reset.
  Verify the fence and closed numbers prevent a second execution.
- Deliver image n+1 to both keepers and lose the log confirmation. Fail
  the owner and one keeper. The surviving keeper run must still supply
  confirmed n. Separately withhold backup traffic for a minute while
  batches renew the lease. Crash the owner and compare the reported
  base age with the rollback of motion and effects.
- Take a source backup after departure but lose it before confirmation.
  Recover the older image. The destination must still report acceptance.
- Crash between strict exchanges while an input follows its target.
  Deliver the final promise before the forward. Verify one resolution
  after full coverage or a reported stop if protected state is missing.
- Once loads are supported, fail a host after it has restored saved
  entities but before its first confirmation. Take over the region,
  refill it from the same save and verify each saved entity appears
  exactly once. Count the region as filled only when the new host
  reports arrival with a confirmed backup made after the seed. In
  separate trials, order a takeover just before and just after the last
  region is filled. Delay the new host's view of completion. Only the
  earlier takeover may skip reports on account of loading.
- Load the same save twice and inject receipts from the first load.
  Fail assembly of a newer save and verify the older save remains usable.
- Take a save mark on each side of receipt and across a second crossing.
  Restore pending strikes and births exactly once. Compare strict traces
  with RDR-026. Test a split or join with outstanding deliveries.
- Repeat the original gate and worker checks below against the appropriate
  control path. Test the two-worker case for control behaviour alone.

- The three tests of `WorkersOutsideTheGroupTest` against the production classes.
- A gate that hangs without closing: its workers change, and no lease runs out.
- A gate at a member that began from a checkpoint.
- A worker that is too far behind ends, and nothing is run twice.
- A worker that is a little behind when its gate dies just after a checkpoint goes on
  at another gate.
- A gate that holds back a worker's batches for longer than the silence: the worker
  has stopped before the others take over.
- A log that stands for longer than the silence, and goes on: nobody is evicted.
- Switch to a gate replaying a dead worker's heartbeat after 22 seconds.
  Keep presence unknown. Delay a fresh response beyond expiry and replay
  one from the previous connection. Reject both. Check a timely reply
  under continuous submissions and again with an idle worker.
- States and backups between workers, with lost messages.
- A batch in another worker's name is refused.
- With four workers, replace a silent keeper on a new image without
  shrinking the set. Race a stale one-keeper confirmation against rejoin.
- With one keeper and again with two, restart a keeper empty under its
  old identity before a delayed confirmation. Keep the eligible count
  unchanged. Reject the old acknowledgement and retain the obligation.
  Reverse the log order and check the confirmed base and retirement
  before losing the keeper. No model result here verifies both orders.
- With three workers, lose one. A silent named keeper blocks confirmation
  of the old image. After the log changes the set, a new one-keeper image
  may confirm in real time. Test a partition, late acknowledgements, zero
  keepers and restoration to two. Strict outputs wait for both. Preserve
  the control test for takeover and moves between the survivors. Starting
  with only two workers still gives no automatic takeover.
- A worker that is added gets regions.

## Owner decisions

On 2026-12-31 UTC the owner approved B for real-time recovery.
Report permanent loss of all three copies, reopen D2, D4, D7 and D9,
treat protection of strict outputs as a proposal, allow the limited measurement in
Phase 1 and migrate through a complete save. This supersedes the earlier
priority for early submission. The owner also decided on restart from
the last complete save after a full stop, retained the four-member
minimum for region moves and accepted the two real-time keeper costs
above. The local confirmation wait is accepted for the first node code.
The owner selected the narrower Stop rule and operator-controlled
restart from the exact last confirmed image bound to the Stop. The
first-confirmation exception, single pending Stop and comparison by
per-region backup identity apply to the first node implementation.

## Finalization Gate

The architecture separates ordinary crossing traffic from decisions
about authority. A stationary directory must admit no crossing-related
consensus submissions. Model runs support bounded cases only. The
relayed-log experiment measures a different path and cannot establish
the direct crossing latency or the cost of real signatures.

Start with fixed regions and retain the local confirmation wait. The
first direct node refuses loads. Initialize a region empty only outside
a load and with proof of the never-active exception. Before enabling
loads, verify that takeover during filling restores the saved state
and that the log order determines which reports are required.
If a required base is missing, block dependent recovery and follow the
search and Stop procedure in step 3. No destructive remedy is authorized.
Before implementing any such remedy, specify the permanent loss declaration and the treatment of outstanding deliveries and verify recovery from the resulting save. Apply the operator choice above to older saves.

Node integration requires the matching recovery rules in RDR-025. The separate
machine crossing test remains a merge requirement. Enable distributed
saves only after testing publication, proof recovery and ordinary
reload together. Leave the worker comparison and keeper failure tests
in place before extending the deployment.

## Revision History

- 2026-12-30: first draft, with the experiment. Revised the same day after a critique:
  messages between workers, one worker on each machine, how long a gate keeps batches,
  who is present, and no minimum for workers. Incorporated the decisions made
  that day.
- 2026-12-30. Direct handover becomes the design direction. Separated
  the worker-layout evidence from the transfer protocol and identified
  the decisions required in RDR-025.
- 2026-12-31 UTC. Recorded the D4 reopening and Delos takeover decision.
  Separated the two recovery proposals and specified save marks on receipts.
- 2026-12-31 UTC. Recorded the approved decisions and the separate strict
  publication rule. Retained design A for comparison.
- 2026-12-31 UTC. Round two. Specify takeover evidence, stream closure,
  deferred creation and strict phases. Clarify keeper scope, restart
  and the outstanding proof for region moves.
- 2026-12-31 UTC. Round three. Cover buffered creation, strict promises
  across epochs, keeper changes, recovery cost and modelled live moves.
- 2026-12-31 UTC. Round four. Reconcile inherited images, close retry
  slots, fence strict keeper changes and distinguish the open save
  protocol from the restart decision.
- 2026-12-31 UTC. Round five. Use only confirmed bases, retain evidence
  across successors, define save abandonment and separate fixed real-time
  requirements from extensions.
- 2026-12-31 UTC. Round six. Align the fixed-region trial with draft
  PR #557, distinguish control checks and specify save validation work.
- 2026-12-31 UTC. Round seven. Record the corrected save model, open
  publication work, local wait decision and outstanding Stop questions.
- 2026-12-31 UTC. Round eight. Adopt the narrower Stop rule and
  operator-controlled restart. Add capture evidence, receipt tests
  and the limits of the model results.
- 2026-12-31 UTC. Round nine. Record merged test logic and corrected
  model bounds. Describe RDR-025's publication proposal and reload tests.
- 2026-12-31 UTC. Round-nine follow-up. Record the event format
  restriction and proposed safeguards for cleanup and discovery.
- 2026-12-31 UTC. Round ten. Align the save list, replay and trial
  scope with b040a4e6d. Update restart and late receipt evidence.
- 2026-12-31 UTC. Align proof sources and ordinary reload with
  35eb2bb18. Require root scans when lists omit marks.
- 2026-12-31: Gate round 2 — PASSED (0 Critical, 0 Significant, 0 ship-blocker(s)); blob `e7e27ad83910`; critique `Luciferase_rdr/027-gate-critique-2026-12-31-r2`.
- 2026-12-31 UTC. Amend takeover step 3 for first confirmation and
  pending Stop requests. Match captured backup identities per region
  and record the bounded checks and required regressions.
- 2026-12-31 UTC. Restore the load exception in takeover step 3 and
  require tests on both sides of the last region's fill.
- 2026-12-31 UTC. Allow an operator to request takeover of seeded
  regions whose assigned node has never opened a run.
- 2027-01-01 UTC. Keep the keeper identities fixed for each image.
  Require a fresh acknowledgement after a keeper restarts and count
  outstanding images across keeper runs.
