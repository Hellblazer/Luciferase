---
title: "One Migration Path: Entity Ownership Transfer on the Fireflies Layer"
id: RDR-025
type: Architecture
status: draft
priority: high
author: self
reviewed-by: self
created: 2026-12-23
related_issues: [Luciferase-ut59r, Luciferase-8znoq.72]
---

# RDR-025: One Migration Path: Entity Ownership Transfer on the Fireflies Layer

> Revise during planning; lock at implementation.
> If wrong, abandon code and iterate RDR.

## Problem Statement

A simulated world is cut into *bubbles*. A bubble owns a region of space and
the entities in it: it runs their behaviour and moves them. A *node* is one
process that hosts bubbles. When an entity moves into a region whose bubble is
hosted on another node, the first node must stop owning the entity and the
second must start. This RDR calls that an *entity transfer*. The node that
gives the entity up is the *source*, the node that receives it is the *target*,
and one try at moving one entity is an *attempt*.

The repository holds three bodies of code that move entities or bubbles between
nodes or servers. They overlap, they fail in different ways, and no production
code constructs any of them. The nodes themselves are not wired together either
(bead `Luciferase-ut59r`). That is the moment to choose one, because nothing
running depends on the other two.

Below all three sits Fireflies, the membership service of the Delos library.
Fireflies tells every node which nodes are alive and gives the agreed list, a
*view*, an identifier. The owner's direction is that the migration path takes
consensus, membership, failure detection and view changes from that layer and
does not rebuild them above it.

The owner decided the following on 2026-12-23.

- **D1.** There is one migration path. This RDR chooses it and says, for every
  class of the other two, whether it becomes part of the path, is reworked into
  it, or is retired. Retiring code is the owner's call: each proposed removal
  below is listed for his approval and is not decided.
- **D2.** Consensus, membership, failure detection and view changes come from
  the Fireflies/Delos layer. Nothing that reinvents them is built above it.
- **D3.** The path meets these requirements: at most one owner at any time; no
  entity lost; a late or duplicated message cannot act on a newer attempt; an
  entity left in doubt by a crash is resolved by establishing who holds it; an
  entity is never unavailable forever, because every attempt ends resolved or
  reported to an operator; RDR-019 is not edited; and the sentence in ADR_001
  that calls the total timeout "an alert, not a limit" gets proposed
  replacement wording here.

Everything else in this document is a proposal.

Line numbers are for `simulation/src/main/java/com/hellblazer/luciferase/simulation`
at commit 04b16278, the head of pull request 444, which is open and not merged.
Paths are relative to that directory unless they start with another module.
Facts that hold only with PR 444 are marked "PR 444". Delos line numbers are
for the 0.5.1 source jars. Everything here was found by reading; no test or
build was run for this draft.

### Enumerated gaps to close

#### Gap 1: Three migration paths overlap and none is used

The state machine path, the two-phase commit path and the bubble migrator each
have their own message set or none, their own log or none, and their own rules
for a failure. Research Findings lists them. No `src/main` class constructs
`EntityMigrationStateMachine`, `CrossProcessMigration` or `BubbleMigrator`.

#### Gap 2: The layer does not agree on who owns an entity, and nothing above it does either

Fireflies agrees on membership. The repository has a committee vote for
migrations, but no `src/main` code sends a proposal, casts a vote or creates
the service that would receive one.

#### Gap 3: The view identifier the repository uses never changes

`FirefliesMembershipView.getCurrentViewId()` returns
`view.getContext().getId()` (`delos/fireflies/FirefliesMembershipView.java:117-119`).
In Delos 0.5.1 that is the identifier of the context, which is set once and
does not change with membership. The identifier that changes is
`ViewChange.diadem()`, and `handleDelosViewChange` (`:129-165`) drops it. Every
check in the repository that compares view identifiers is therefore always true
on a real cluster.

#### Gap 4: A target can own an entity that the source took back

In the state machine path the target makes itself the owner when its view has
been stable for a while (`bubble/EnhancedBubbleMigrationIntegration.java:282-345`)
and the source takes the entity back when its own timer fires. Neither asks the
other. Two owners result when the target's commit and the source's timeout both
happen (review of PR 444, finding F7).

#### Gap 5: Attempts have no identity on the wire or in the log

`migration.proto` names an entity but no attempt, so a late acknowledgement of
attempt 1 is accepted for attempt 2. `DistributedBubbleNode.onViewSynchronyAck`
(`distributed/network/DistributedBubbleNode.java:271-275`) marks the entity
departed without checking the attempt or the state. The event log pairs a
departure with a commit by entity identifier alone.

#### Gap 6: A crash leaves entities in doubt that nobody can resolve

Recovery reads the source's log and reports an entity as in flight. No code asks
the other node, and a remote bubble is always escalated to an operator
(`distributed/migration/MigrationRecovery.java:82-103`).

#### Gap 7: The two migration logs each lack what the other has

`MigrationLogPersistence` records the entity's state and forces every record to
disk but never shrinks. The RDR-019 log shrinks and rotates but records no
entity state, does not force a departure to disk and has no abort record.

### Relationship to Prior RDRs

| Document | What it already decides or proposes | What this RDR does |
|---|---|---|
| RDR-018 (implemented) | A bubble's region is a tetrahedral cell of the partition; split refines a cell and collapse is the inverse | Uses it: the cell that contains an entity decides which bubble should own it |
| RDR-019 (closed) | Recovery replays the whole log; compaction prunes only completed departure and commit pairs; the active segment is sealed first | Keeps all three rules; adds record types and groups them by attempt. RDR-019 is not edited |
| RDR-020 (implemented) | For an entity migration the source is the local member and the target is `owner(bubble)`, computed by a hash over the active view; the committee approves migrations and topology changes | Uses the ownership function to find the target node. Asks whether entity transfers still need the vote (Open Question 2) |
| RDR-021 (implemented) | The fault subsystem is composed at node start, with no recovery strategy registered | Not changed |
| RDR-022 (implemented) | The ownership resolver is composed at node start; it has no consumer | Becomes its first consumer, through `Luciferase-ut59r` |
| RDR-023 (implemented) | gRPC with mutual TLS | Used as the transport |
| RDR-024 (accepted) | The cell decides ownership, the box of the entities is live, and bubbles exchange *ghosts* (read-only copies of nearby entities) each tick by full replacement | Not changed. "Where migration meets RDR-024" says where they touch |
| ADR_001 | Committee vote first, then two-phase commit on quorum; Raft rejected | Follow-up wording proposed; the file is not edited |
| `simulation/doc/TECHNICAL_DECISION_MIGRATION_CONSENSUS_ARCHITECTURE.md` (status Proposed, 2026-01-13) | Four layers: causality, routing between bubbles, distributed coordination, and a new consensus wrapper that votes between prepare and commit | Replaces it if accepted. Of the classes it relies on, `CrossBubbleMigrationManager`, `GhostLayerManager`, `ConsensusAwareMigrator` and `ProcessCoordinator` do not exist in the tree, and neither does the proposed `ConsensusMigrationCoordinator` |

## Context

### Background

The state machine path dates from the phase 7 work of January 2026 and was
built for speed: the target takes the entity before the source knows the
outcome. The two-phase commit path was built for transfers between bubbles that
share a process and was hardened later, bead by bead, for every way a call can
fail. The bubble migrator moves whole bubbles between servers to balance load
and brought the event log with it. PR 444 fixes defects of the first path under
bead `Luciferase-8znoq.72`. Its reviews found that the remaining double-owner
window cannot be closed inside one node, which led to this RDR.

### Technical Environment

- Java 25, Maven, gRPC with mutual TLS (RDR-023).
- Delos 0.5.1 (`pom.xml:31`): `fireflies`, `memberships`, `grpc`,
  `cryptography` and `stereotomy` (`pom.xml:151-176`). The Delos modules
  `choam` and `ethereal` are not dependencies.
- *CHOAM* is the Delos service that keeps one totally ordered, durable log
  across a committee. This RDR discusses it as an alternative.
- Entity stores are in memory. A node that restarts has only what its logs hold.

## Research Findings

### Investigation

Read in full or in the parts cited: the Delos 0.5.1 sources of `fireflies` and
`memberships` and the CHOAM documentation; the `consensus`, `delos`,
`causality`, `distributed`, `tumbler` and `persistence` packages; the documents
in the table above; and the review records of PR 444.

#### What the layer provides

Does the layer already provide agreement on an ownership transfer? Partly. It
provides agreement on who is a member, and from that a rule for which node
should own a bubble. It does not provide agreement that a given entity has
moved, and it gives no delivery guarantee for the messages that move it.

| Capability | Where | State in this repository |
|---|---|---|
| Agreed membership view | Delos `fireflies/View.java:73-76` calls it a "stable, virtually synchronous membership view"; `finalizeViewChange` (`:362-420`) needs matching ballots from three quarters of the ring count | Used through `FirefliesMembershipView`; tests `FirefliesMembershipViewTest`, `FirefliesMembershipViewDepartureTest`, `E2ETest` |
| View identifier that changes with membership | Delos `context/ViewChange.java`, field `diadem`; sent to listeners at `View.java:522-548` | Dropped (Gap 3) |
| Failure detection | A member that stops completing gossip is accused, then left out of the next view (Fireflies README) | Seen as `ViewChange.left` in `delos/MembershipView.java:80` |
| Deterministic committee for a view | Delos `context.bftSubset(hash)` | `ViewCommitteeSelector.selectCommittee` (`consensus/committee/ViewCommitteeSelector.java:68`), always fed the constant identifier; `ViewCommitteeSelectorTest`, `CommitteeDeterminismTest` |
| Node that should own a bubble | This repository, from the view: `FirefliesBubbleOwnershipResolver.resolveOwningMember` (`consensus/ownership/FirefliesBubbleOwnershipResolver.java:148-176`) hashes the bubble's cell over the active members (*rendezvous hashing*) | Composed by `NodeBootstrap.assembleOwnershipResolver` (`von/NodeBootstrap.java:445`), no consumer; `OwnershipTest`, `Rdr022MvvIntegrationTest` |
| Application messages delivered within a view | Not provided. `View` has no public method that sends an application message. The gossip helper in `memberships` says of itself "This is NOT reliable broadcast in the formal distributed systems sense" (`messaging/beg/BoundedEpidemicGossip.java:57-61`) | The repository claims otherwise in places; see "Claims the evidence does not support" |
| Agreement on an application value, or a durable decision | Not provided by `fireflies` or `memberships`. CHOAM's README describes "totally ordered transactions on a shared distributed ledger" | CHOAM is not a dependency |

The repository adds two pieces of its own that look like the layer but are not
part of it. *View stability* is a tick counter: `FirefliesViewMonitor` calls a
view stable after 30 ticks without a change
(`causality/FirefliesViewMonitor.java:176`, `:296-310`), and each node counts
for itself. The *committee vote* is a vote counter over the selected committee
(`ViewCommitteeConsensus.java:168-262`, `CommitteeVotingProtocol.java:90-245`,
`CommitteeBallotBox.java:192-194`).

The vote cannot decide a transfer as it stands:

- No `src/main` code constructs `CommitteeServiceImpl`,
  `ViewCommitteeConsensus` or `OptimisticMigratorIntegration`, sends a proposal
  or casts a vote. `submitMigrationProposal` (`CommitteeServiceImpl.java:125`)
  registers a proposal and waits for votes that nothing sends.
- The result reaches only the node that asked. It is kept in memory for 60
  seconds, 1000 entries at most (`CommitteeServiceImpl.java:64`, `:80`).
- With two members one vote is a quorum (`CommitteeBallotBox.java:192-194`), so
  each of two separated nodes can approve its own proposal.
- `inFlightByEntity` is local to one node, so two proposers do not see each
  other.
- Votes carry no signature.

It is well tested as a component: 21 test classes in `consensus/committee` and
8 in `consensus/committee/integration`. Apart from
`FirefliesViewMonitorIntegrationTest`, whose assertion at `:57` expects the
constant context identifier, the tests replace `getCurrentViewId()` with a mock
that does change, which is why Gap 3 was not seen.

What was not established about Delos:

- whether a listener registered before a node joins receives the first view, or
  only later ones (`ViewManagement.java:455` and `:496` call the notifier; a
  test must settle it);
- whether two quick view changes can reach a listener out of order in practice;
  the code runs each notification on its own virtual thread behind a semaphore
  (`View.java:522-548`), which permits it;
- whether CHOAM 0.5.1 is published, how large its cluster must be here, and
  what one transaction costs in time.

One side finding: Delos `View.deregister` (`:173-175`) removes a listener by
value from a map keyed by name, so it removes nothing, and
`FirefliesMembershipView.close()` (`:80-82`) does not stop notifications.

#### Path 1: the state machine path

About 5,700 lines: `EntityMigrationStateMachine`, `MigrationCoordinator`,
`EnhancedBubbleMigrationIntegration`, `DistributedBubbleNode`,
`GrpcBubbleNetworkChannel`, the optimistic migrator, the migration oracle and
three event types.

The intended flow is: the source freezes the entity and sends a departure
event; the target queues updates and, once its view is stable, makes itself
owner; the target acknowledges; the source marks the entity departed. A view
change rolls both sides back.

It has the largest test count of the three (44 test files mention the state
machine). The tests cover the state machine, its timeouts and the channel. None
covers a transfer between two nodes with one of them crashing.

Defects found:

- The target commits without a decision from the source (Gap 4).
- `sendEntityDepartureEvent` (`EnhancedBubbleMigrationIntegration.java:265-273`),
  `sendViewSynchronyAck` (`:506`) and `sendEntityRollbackEvent` (`:520`) build
  an event and log it. They send nothing.
- `DistributedBubbleNode.initiateRemoteMigration` (`:180-213`) never moves the
  entity to the state that starts a transfer.
- The gRPC server answers "accepted" before its listener has run
  (`GrpcBubbleNetworkChannel.java:748-785`), so the answer says nothing about
  the target. No message carries the source node: the server reads it from the
  field that holds the source bubble (`:752`).
- `SendDeferredUpdates` and `StreamMigrationEvents` are declared in
  `migration.proto:127-145` and have no server method.
- `MigrationCoordinator.handleMigratingOutToDeparted` (`:370-415`) marks the
  entity departed, then takes it back when the commit dispatch fails. If the
  commit did arrive there are two owners.
- `MigrationOracleImpl` decides a crossing on a fixed grid of two by two by two
  cubes over the domain 0 to 2. RDR-018 and RDR-024 made the tetrahedral cell
  the owner of an entity, so the oracle's answer is not the ownership rule.
- `onViewChange` (`EntityMigrationStateMachine.java:737-787`) has no caller in
  `src/main`, so no view change reaches the state machine.

PR 444 makes a local timeout and a view change roll back atomically, limits
retries, discards queued updates on a rollback and stops a view change from
rolling back entities that recovery reported as in flight. It does not close
Gap 4 and says so. Its last review found one open documentation defect
(`ARCHITECTURE.md:209`).

#### Path 2: the two-phase commit path

*Two-phase commit* asks the other side to prepare, then tells it to commit.
About 6,000 lines: `CrossProcessMigration`, `MigrationLogPersistence`,
`MigrationRecovery`, the idempotency store, the bubble references and a set of
network messages in `von`.

`CrossProcessMigration` records the entity's state in its log before it removes
the entity from the source (`:1496-1517`), then adds it to the destination,
which is the commit point (`:1704-1773`). If the add throws, it asks the
destination whether it holds the entity and restores nothing when the
destination cannot say (`:1732-1738`, `:1818-1833`). `MigrationRecovery`
settles what a crash left open by asking both stores who holds the entity
(`:316-434`): only the destination means commit, only the source means abort,
neither means rebuild from the recorded state, both or unknown means report it
to an operator.

32 test classes in `distributed/migration` cover it, among them
`CrossProcessMigrationWalOrderingFaultTest`,
`CrossProcessMigrationOutcomeSafetyTest` and `MigrationRecoveryTest`, which
inject failures at each step.

Its limits:

- Both bubbles must be in the process. A remote destination is refused with
  `NO_ENTITY_STORE` (`:1454-1468`), and the comment there names the missing
  remote participant and `Luciferase-ut59r`.
- After a restart the stores are empty, so recovery can only restore at the
  source.
- `MigrationProtocolMessages` in `von` defines prepare, commit and abort
  messages that nothing handles. `MessageConverter` refuses an entity state
  that has a velocity or a type, so they could not carry one (ADR_001:100-103).
- `LocalBubbleReference.getEntitySnapshot` (`:158-171`) always reports epoch
  and version 0. There is no per-entity counter to order attempts by.
- `IdempotencyStore` forgets after five minutes (`:62`). It recognizes repeated
  requests from a caller; it cannot reject a message that arrives after that.
- The log file only grows (`MigrationLogPersistence.java:42`).

#### Path 3: the bubble migrator and the event log

`BubbleMigrator` moves a whole bubble from one server to another for load
balance (`tumbler/BubbleMigrator.java:24-39`). Both servers are objects in one
process. It holds both bubbles' locks, logs a departure per entity, copies the
entities, waits for the neighbours, logs the commits, and closes the source
bubble (`:311-460`). Eight test classes mention it.

The log it uses is the RDR-019 log: `PersistenceManager`, `WriteAheadLog`,
`EventRecovery` and `MigrationRecoveryStateSink`. `NodeBootstrap` composes that
part at node start (`:136`), and recovery runs before anything else starts.
The migrator is the only `src/main` caller that writes migration records to it.

Defects found by reading, not reproduced by a test:

- A rollback writes no abort record (`:448-457`). The departure then stays open
  in the log and the entity is reported as in flight at every restart.
- If a departure is rolled back and a later one commits, compaction prunes the
  first departure and the commit and keeps the second departure
  (`WriteAheadLog.java:499-640` counts per entity). Recovery then reports an
  entity as in flight that has left.
- Replay skips a second departure of an entity as a duplicate of the first
  (`EventRecovery.java:160-182`, `:397-404`).
- If a commit record fails for one entity after others were written, the
  migrator rolls back, and the log says those others have left (`:406-418`).
- A departure is not forced to disk; it waits up to 100 ms for the batch
  (`PersistenceManager.java:188-203`).
- A clean stop deletes the log segments (`PersistenceManager.java:451-458`,
  `PersistenceManagerAdapter.java:107-123`), so an attempt still open at a
  clean stop would be forgotten.

#### What the three duplicate

| Concern | Path 1 | Path 2 | Path 3 |
|---|---|---|---|
| Transfer protocol | Target commits on its own | Prepare, commit, abort; same process only | Copy under both locks; same process only |
| Rollback | State machine, coordinator and view change, separately | Restore from recorded state | Remove copies from the target |
| Timeout | 8 s in the state machine | 100 ms per phase, 300 ms total as alerts | Neighbour wait, caller timeout |
| Retry | State machine limit (PR 444) and channel, 3 each | Caller retries with a token | Cooldown |
| Log | None | Own file | RDR-019 log |
| Recovery after a crash | None | Ask both stores | Report as in flight |
| Network messages | `migration.proto` over gRPC | `von` messages, unhandled | None |

#### Movers that are not among the three

`TetrahedralMigration`, `MultiDirectionalMigration`, the splitter and merger in
`topology`, and the demo's `moveEntity` move an entity between two bubbles of
one grid in one process, inside one tick. They take the record out of one store
and put it in the other under locks. They need no protocol and stay as they
are. This RDR covers the case where the bubble that should own the entity is
hosted by another node.

#### Claims the evidence does not support

`CLAUDE.md` (section "Fireflies Virtual Synchrony") says all messages sent
within a stable view are delivered to all live members. ADR_001:139-140 says
the design uses the Fireflies gossip broadcast and needs no separate remote
calls. The Delos sources show neither. `SocketTransport.sendToNeighborAsync`
(`:262-326` in the `von` transport package) reports success after a stable tick
with no answer from the receiver. The one path must not use it as an
acknowledgement.

### Key Discoveries

- **Verified** (source reading): the layer supplies agreed membership and
  failure detection, not agreement on an entity's owner, and no delivery
  guarantee.
- **Verified** (source reading): the view identifier in use is constant.
- **Verified** (grep over `src/main`): no path is constructed by production
  code. Of their parts, `NodeBootstrap` constructs the event log and three
  examples construct the gRPC channel.
- **Verified** (source reading): Path 2 already has the step that a transfer
  between nodes lacks in Path 1: an unknown outcome is settled by asking the
  holder.
- **Verified** (source reading): the source's log is the only place where a
  single, durable decision about one entity can be made today.
- **Documented** (Delos README): a CHOAM log would supply an agreed and durable
  order.

### Critical Assumptions

- [ ] **A1**: A Fireflies listener gives the changing view identifier to the
  repository at every change. Status: Unverified. Method: Spike, two real views
  with `TestClusterBuilder` (phase 0).
- [ ] **A2**: The mutation lock and entity hold of `CrossProcessMigration` can
  be kept across the steps on one node without holding them across a remote
  call at the source. Status: Unverified. Method: Source search and a test in
  phase 2.
- [ ] **A3**: Three forced log writes at the source and one at the target per
  transfer are affordable when writes are grouped. Status: Unverified. Method:
  Measurement in phase 1.
- [ ] **A4**: Nodes fail by stopping. A node that lies can always keep a copy
  of an entity it gave away; no design here prevents that, and neither would a
  committee vote. Status: Assumed.
- [ ] **A5**: A node's log survives a crash of the process. A lost disk loses
  what it recorded. Status: Assumed.

## Proposed Solution

### Approach

The base of the one path is Path 2's coordinator and recovery. Path 1 supplies
the network channel, the service definition and the per-entity state machine.
Path 3 supplies the log.

The source's log decides a transfer. The source records that it gives the
entity up, and from that record on it will not take the entity back unless the
target has recorded a refusal. The target becomes the owner only after it has
read that decision from the source. So there is one writer of the decision, the
decision survives a crash, and any message can be lost, repeated or late
without creating a second owner.

The layer supplies the rest: which nodes are members, when a member has left,
which view an attempt started in, and which node should own the destination
bubble.

### Technical Design

#### Who does what

| Question | Answered by |
|---|---|
| Which bubble should own this entity? | The partition cell that contains it (RDR-018, RDR-024) |
| Which node hosts that bubble? | The ownership resolver over the current view (RDR-020, RDR-022) |
| Is that node alive? | The view |
| May this transfer happen? | An approval step at the source. What stands behind it is Open Question 2 |
| Has the entity moved? | The source's log |
| Who owns it after a crash? | The source's log, then the target's log |

#### The attempt

An attempt has an identifier, `migration_id`, a random UUID that the source
creates. This is the `proposalId` that `MigrationProposal`
(`consensus/committee/MigrationProposal.java:43-51`) already defines for one
attempt in one view, so an approval and the transfer carry the same identifier.
The attempt also records the identifier of the view it started in, both nodes,
both bubbles and the entity's *snapshot*: position, velocity, type, sensing
radius and behaviour state (`TransactionState.SerializedSnapshot`).

A node has at most one open attempt per entity. While an attempt is open the
node refuses to receive the same entity from elsewhere. That rule and the
source check in step 5 make an attempt counter unnecessary.

#### The six messages

In this list X is the attempt, V the view it starts in. "Records" means a log
record that is forced to disk before the next action.

1. The source checks that the view is stable, that no attempt is open for the
   entity and that the snapshot can be rebuilt. It gets approval. It records
   `ENTITY_DEPARTURE(X)` with the snapshot, then removes the entity from its
   store. The entity is now frozen and still belongs to the source.
2. PREPARE. The source sends the snapshot (`InitiateMigration`). The target
   checks that the source is a member, that V is its own current view, that it
   hosts the destination bubble, that it knows nothing about X and that it does
   not hold the entity. It keeps the prepared entity in memory only and answers
   yes or no. Today's server answers before it checks; that changes.
3. On yes, and if the view is still V, the source records
   `MIGRATION_DECIDED(X)`. This is the decision.
4. COMMIT. The source sends "X is decided" (new call `CommitMigration`). The
   message is a hint and carries no authority.
5. RESOLVE. If the target has no record of X, it asks the source for the state
   of X (new call `ResolveMigration`). The source answers from its log:

   | Answer | Meaning | Target does |
   |---|---|---|
   | UNDECIDED | Step 3 has not happened | Nothing |
   | DECIDED, with the snapshot | The target may own the entity | Records `ENTITY_ARRIVAL(X)` as activated, adds the entity to its store |
   | NOT_OPEN | X was completed or aborted, or never existed | Forgets X. An entity it activated under X stays |
   | REVOKED | An operator overrode the decision | Removes its copy if it has one, forgets X |

6. ACK. The target answers the commit call: activated, or refused. The source
   records `MIGRATION_COMMIT(X)` on "activated". The attempt is closed. The
   record keeps the meaning it has in RDR-019: the target has the entity.

The source removes the entity before the decision because its base code does
(`CrossProcessMigration.java:1512-1517`): a removed entity cannot be moved by a
tick in the meantime.

Step 5 looks redundant when the target still holds the prepared entity. It is
needed for a commit that arrives after the target has forgotten X. Without the
question the target cannot tell "I crashed and lost my prepared copy" from "I
took this entity last week, gave it away, and forgot". The first must activate
and the second must not.

The target may refuse after the decision, for example because it no longer
hosts the bubble. It records `ENTITY_ARRIVAL(X)` as refused before it answers.
The source then records `MIGRATION_ABORT(X)` and restores the entity from the
snapshot. The refusal has to be durable, since a repeated commit could
otherwise activate the entity after the source took it back.

The source answers RESOLVE from its records without taking the entity's lock.
The target waits for that answer while it holds its own lock for the entity, so
a source that also waited could deadlock.

#### What each side keeps, and for how long

| Side | Record or state | Written | May be dropped |
|---|---|---|---|
| Source | `ENTITY_DEPARTURE(X)` | Before the entity leaves the store | With the attempt's closing record |
| Source | `MIGRATION_DECIDED(X)` | Before COMMIT is sent | Same |
| Source | `MIGRATION_COMMIT(X)` or `MIGRATION_ABORT(X)` | On the target's answer, or on an abort before the decision | With the rest of X, at compaction |
| Source | `MIGRATION_ORPHANED(X)` | When the target cannot be reached after the decision | With the rest of X |
| Target | Prepared entity | In memory at PREPARE | At activation or at a view change |
| Target | `ENTITY_ARRIVAL(X)`, activated or refused | Before the entity enters the store, or before the refusal is sent | When RESOLVE answers NOT_OPEN |
| Target | `ENTITY_REMOVED(X)` | When an entity whose arrival is still kept is removed from the world | With the arrival |

A view change is not a safe moment for the target to forget X. The view
identifier is computed from the set of members (Fireflies README), so the same
identifier returns when a member leaves and comes back, and a commit that was
never acknowledged must still be repeatable in a later view.

Before the target drops an arrival it asks the source. A compaction pass can
ask for many attempts at once.

#### Failures before the decision

A refused or failed PREPARE, a timeout, a view change, or a crash of the source
all end the same way: the source records `MIGRATION_ABORT(X)` and restores the
entity from the snapshot. It does not have to ask the target or tell it,
because the target cannot own the entity without the decision record. The target
drops prepared entities at a view change or after a timeout of its own. That
timeout frees memory and has no effect on ownership.

This is why the exchange starts with a PREPARE. Most unreachable or unwilling
targets are found while the source can still take the entity back alone.

#### Failures after the decision

The source repeats COMMIT while the target is a member. The state of the entity
is known: the source has given it up, and only the target can hold it. When the
target leaves the view, or the channel reports it unreachable (three failed
calls, `GrpcBubbleNetworkChannel.java:62`), the source records
`MIGRATION_ORPHANED(X)` and raises a counter an operator can see. The source
resumes by itself when the target is a member again. It does not restore the
entity on its own.

An operator can override an orphaned attempt when he knows that the target is
gone for good. The source then restores the entity and records a forced abort
that it keeps until the target confirms. If the target does return with the
entity, its restart step below learns REVOKED and removes its copy. The entity
has two owners from the override until that answer, so the command must say so.

#### View changes

| When the view changes | Source | Target |
|---|---|---|
| Before the decision, any change | Aborts and restores | Drops the prepared entity |
| After the decision, both still members | Repeats COMMIT | Answers from its record, or asks the source |
| After the decision, target left | Reports the attempt as orphaned, resumes on return | Resolves X when it is back |
| After the decision, source left, entity activated | Resolves on return | Keeps the entity |
| After the decision, source left, entity not activated | The entity is in the source's log | Cannot activate; drops the prepared entity |

A network split therefore delays a transfer and does not double an entity.
Whether the bubbles of a node that left are hosted elsewhere is a different
decision, which belongs to the placement work RDR-020 names and
`Luciferase-ut59r` tracks.

#### Crash and restart

At start a node replays its log before it accepts messages, as RDR-019
requires.

| Log at restart | Action |
|---|---|
| Source: departure, no decision | Restore from the snapshot, record the abort. No question to anyone |
| Source: decision, no commit or abort | Send COMMIT again. The answer says who holds the entity |
| Source: closed | Nothing; compaction may drop it |
| Target: activated, no later departure or removal of the entity | Rebuild the entity from the arrival record, then ask the source about X. NOT_OPEN drops the record and keeps the entity; REVOKED removes the entity |
| Target: refused | Keep until the source answers NOT_OPEN |
| Attempt recorded by an old build, without an identifier | The existing recovery table of `MigrationRecovery`, both bubbles local; anything remote is reported to the operator |

The rebuilt entity has the position it arrived with, so it may jump back.

#### How the requirements are met

| Requirement (D3) | Met by |
|---|---|
| At most one owner | The target activates only on a decided attempt; the source restores only before the decision or after a recorded refusal |
| No entity lost | The snapshot is on disk before the entity leaves the source; the arrival is on disk before the source closes the attempt. The limit is stated at the top of Open Questions |
| A late or repeated message cannot act on a newer attempt | Every message names its attempt; the target checks each activation with the source; the source ignores an answer for an attempt that is not open |
| In-doubt entity resolved by who holds it | The repeated COMMIT and RESOLVE are that question |
| Never unavailable forever | Before the decision the source aborts alone. After it the attempt completes, or is reported and resumes when the target returns |

#### The state machine's role

`EntityMigrationStateMachine` stays as the per-entity state that the physics
code reads. The coordinator drives it; it no longer decides anything.

| Event | Source state | Target state |
|---|---|---|
| Departure recorded | MIGRATING_OUT | |
| Prepared | MIGRATING_OUT | MIGRATING_IN |
| Aborted, or refused | ROLLBACK_OWNED, then OWNED | GHOST or none |
| Activated | MIGRATING_OUT | OWNED |
| Committed at the source | DEPARTED | OWNED |

Three behaviours change: a timeout or view change no longer rolls an entity
back by itself, the last two transitions depend on the log record and no longer
on the stability counter (`:845-848`), and the transition from DEPARTED to
ROLLBACK_OWNED (`:805-810`) loses its only user.

#### Where migration meets RDR-024

- *Trigger.* In RDR-024's apply phase an entity that left its cell moves to the
  bubble that owns its new position. When that bubble is on another node, the
  apply phase starts an attempt in place of the local move. This replaces the
  migration oracle's cube grid.
- *Ghosts.* Only the bubble whose store holds an entity advertises it. During
  an attempt no store holds the entity, so it has no ghost and nothing senses
  it from step 1 until activation. How long that is has not been measured. See
  Open Question 7.
- *Purge.* A bubble that takes ownership drops any ghost it holds of that
  entity, as RDR-024 phase 5 says. Activation must run in the apply phase for
  that rule to hold.
- *Extent.* The box of the entities is computed from the store, so it needs no
  message. Activation and departure change it at the next snapshot.
- *Transport.* RDR-024 leaves the exchange of ghosts between hosts as future
  work behind `BubbleExchange`. This RDR does not supply it. An entity can be
  transferred before it exists, but bubbles on different nodes will not sense
  each other's entities.
- *Split and collapse.* The destination bubble can disappear between PREPARE
  and COMMIT. The target then activates the entity in the local bubble that now
  owns the position, or refuses if it hosts none.

#### The log

The RDR-019 log becomes the one log of a node. A small interface, the
*migration journal*, is extracted from what `CrossProcessMigration` calls today
on `MigrationLogPersistence`, and the RDR-019 log implements it. Changes:

- Five record types are added: `MIGRATION_DECIDED`, `MIGRATION_ABORT`,
  `MIGRATION_ORPHANED`, `ENTITY_ARRIVAL` and `ENTITY_REMOVED`.
- `ENTITY_DEPARTURE` gains the attempt, the nodes, the view and the snapshot,
  and is forced to disk.
- Records that carry an attempt are grouped by it for replay and compaction.
  Records without one keep the RDR-019 rule. An attempt is pruned only when it
  is closed, which is RDR-019's rule applied to attempts.
- One rule is new. A closed attempt that took an entity away is kept while an
  earlier arrival of the same entity is kept. Without it a restart would find
  the arrival, miss the departure, and rebuild an entity that has left.
- A clean stop compacts and keeps the log when an attempt is open or an arrival
  is still kept, and deletes it only otherwise.
- Entity identifiers are strings in the bubbles and UUIDs in this log
  (`PersistenceManager.java:188`). The new records take the string.

An older build reading a new log warns about unknown record types and skips
them (`EventRecovery.java:231-259`), which would lose an open decision. Going
back to an older build with open attempts is not supported. No production log
exists yet.

#### The wire format

All additions are new field numbers in
`grpc/src/main/proto/lucien/migration.proto`:

| Message | Added |
|---|---|
| `EntityDepartureEvent` | `migration_id` = 10, `view_id` = 11, `source_node_id` = 12 |
| `MigrationResponse` | `migration_id` = 8; `accepted` is set after the target's check |
| `ViewSynchronyAck` | `migration_id` = 10, `view_id` = 11, `outcome` = 12 |
| `EntityRollbackEvent` | None. The call becomes unused; see the disposition table |
| New `MigrationCommit`, `MigrationQuery`, `MigrationStatus` | The commit hint, the question, and its answer |
| Service | New `CommitMigration` returning `ViewSynchronyAck`, new `ResolveMigration` returning `MigrationStatus` |

A message with an empty `migration_id` comes from an older sender. It is
refused. No production sender exists. Both calls answer on the same connection
that asked, and mutual TLS (RDR-023) identifies the caller.

#### Not provided by the Fireflies layer

These are the pieces of mechanism the path adds, each with the evidence that
the layer lacks it.

| Added | Evidence that the layer does not provide it |
|---|---|
| The decision that an entity has moved | `fireflies/View.java` agrees on members only. `getContext`, `getNodeId`, `register`, `deregister`, `getShunnedMembers`, `getAccusedMembers` and `shun` are the public methods that bear on a view; none takes an application value |
| Acknowledgement of a message by its receiver | No send method in `View`; the gossip helper disclaims reliable delivery (`BoundedEpidemicGossip.java:57-61`) |
| Durable records | Neither `fireflies` nor `memberships` was found to store application state; CHOAM does and is not a dependency |
| Attempt identifier | A view identifier names a set of members. Two attempts for one entity can fall in one view, and a returning set of members has the same identifier again |
| RESOLVE | The layer has no notion of an entity, so it cannot say who holds one |
| Reporting a target that is a member but does not answer | Fireflies liveness means completing gossip. A process whose migration code hangs still gossips. The channel's existing deadline and failure count are used; no new detector is added |
| Reporting to an operator | Not a concern of the layer |

Nothing is added for membership, failure detection, view changes or committee
selection. The view stability counter stays only as a delay before new attempts
start; no safety rests on it.

### Existing Infrastructure Audit

This is the disposition table that D1 asks for. "Part" means used as it is or
nearly so, "rework" means its function moves into the one path and the class
changes, "retire" means removal is proposed. Every "retire" row waits for the
owner's approval. The reason for each is that the one path has another class
doing the same job; the lack of a caller is not the reason.

#### Path 2, the base

| Class | Disposition | What happens |
|---|---|---|
| `CrossProcessMigration` | Rework | Becomes the coordinator. The destination is reached through a participant interface with a local and a remote implementation. The decision record is written for a remote destination |
| `MigrationRecovery` | Rework | Keeps its table for two local bubbles; gains the restart table above |
| `EntityStoreOperations`, `BubbleReference`, `LocalBubbleReference` | Part | |
| `RemoteBubbleProxy` | Rework | Identifies the remote destination and its node; its queries stay |
| `TransactionState`, `MigrationPhase`, `EntitySnapshot` | Part | The snapshot goes into the departure record |
| `MigrationTransaction`, `MigrationResult`, `MigrationConfig`, `MigrationMetrics` | Part | 100 ms and 300 ms stay alerts for local work; remote calls use the channel's deadline |
| `IdempotencyStore`, `IdempotencyToken` | Part | Recognizes repeated caller requests; not used to reject late messages |
| `MigrationLogPersistence` | Rework, then retire (R1) | The journal interface is extracted from it; its file format is redundant once the RDR-019 log implements the interface |
| `von/MigrationProtocolMessages`, `von/TransportMigrationMessage`, their cases in `MessageConverter` | Retire (R2) | A second message set for the same exchange that cannot carry a full snapshot |

#### Path 1

| Class | Disposition | What happens |
|---|---|---|
| `GrpcBubbleNetworkChannel`, `BubbleNetworkChannel` | Rework | Carry the calls; the server answers after the target's check |
| `EntityDepartureEvent`, `ViewSynchronyAck` | Rework | Gain the attempt and the view |
| `EntityMigrationStateMachine`, `EntityMigrationState`, `MigrationStateListener` | Rework | State only, driven by the coordinator |
| `GhostStateListener` | Not changed | Belongs to the older ghost code, whose fate RDR-024 leaves to the owner |
| `DistributedBubbleNode` | Rework | Hosts the coordinator and the participant and receives the channel's calls |
| `EnhancedBubbleMigrationIntegration` | Retire (R3) | Its view listener and tick hook move into the node; its target self-commit is what Gap 4 describes |
| `MigrationCoordinator`, `CrossProcessMigrationProtocol` | Retire (R4) | A second coordinator that takes an entity back after a commit of unknown outcome; the protocol interface has no implementation outside a test |
| `OptimisticMigrator`, `OptimisticMigratorImpl` | Retire (R5) | The entity is not run at the target before the decision, so there are no updates to queue. The approval call moves to the coordinator |
| `EntityRollbackEvent`, call `RollbackMigration` | Retire (R6) | An abort before the decision needs no message; a refusal is an answer |
| Calls `SendDeferredUpdates`, `StreamMigrationEvents` | Retire (R7) | Declared without a server method; served R5 |
| `MigrationOracle`, `MigrationOracleImpl`, `CubeBubbleCoordinate` | Retire (R8) | A second ownership rule that disagrees with RDR-018 and RDR-024 |

#### Path 3

| Class | Disposition | What happens |
|---|---|---|
| `PersistenceManager`, `WriteAheadLog`, `EventRecovery`, `PersistenceManagerAdapter` | Rework | The one log, as described above |
| `MigrationRecoveryStateSink` | Rework | Learns the new record types |
| `BubbleMigrator`, `BubbleMigratorAdapter` | Rework | Keeps the choice of what to move and when. Its copy step uses the one path; see Open Question 3 |
| `SpatialTumbler` | Not changed | |

#### The layer's neighbours

| Class | Disposition | What happens |
|---|---|---|
| `FirefliesMembershipView`, `MembershipView`, `FirefliesViewMonitor` | Rework | Expose the changing view identifier (phase 0) |
| `FirefliesBubbleOwnershipResolver` | Part | Names the target node |
| `OptimisticMigratorIntegration` | Depends on Open Question 2 | Kept as the approval step if the vote stays for entity transfers; otherwise retire (R9) |
| `ViewCommitteeConsensus` and the rest of `consensus/committee` | Not decided here | `TopologyConsensusCoordinator` uses it for splits and merges (RDR-020) |

The examples `SimpleMigrationNode`, `SimpleCapacityNode` and `TwoNodeExample`
use the channel directly. They are changed with the wire format.

### Decision Rationale

Path 2 is the base because it already separates "failed" from "unknown", keeps
the entity's state before removing it, and settles a doubt by asking the
holder. Those are the parts that are hard to get right, and they are the parts
with fault-injection tests. What it lacks is a remote participant, which is a
gap its own code names. Path 1 has the remote calls, but its rule for who owns
an entity is the defect. Path 3 has the better log and a different job.

The source's log decides because the source already owns the entity and no
other node can give it away. That makes agreement among several nodes
unnecessary for one entity: the target has to learn a decision, and does not
have to take part in one.

## Alternatives Considered

### Alternative 1: Path 1 as the one path

**Description**: Keep the state machine flow and add an attempt identifier,
abort confirmation and a question to the holder.

**Pros**: the largest number of tests; the calls exist; the target can compute
the entity's motion sooner.

**Cons**: the target's own commit has to go, since no message can close the
window between it and the source's timeout. What is left needs a log, a
decision record, recovery and unknown outcomes, all of which Path 2 has.

**Reason for rejection**: the kept part would be the names and the states, and
the new part would repeat Path 2.

### Alternative 2: Path 3 as the one path

**Description**: Move entities as `BubbleMigrator` moves bubbles.

**Pros**: the log is wired at node start; one move for many entities.

**Cons**: it needs both bubbles in one process and both locks from start to
end. It moves a bubble whose entities stay in it, while a transfer moves one
entity whose bubble stays.

**Reason for rejection**: a remote version would need the whole exchange above.

### Alternative 3: A protocol above the transport

**Description**: The design memo that preceded this RDR added to Path 1 an
attempt sequence number, an abort call that the source sends first and waits
for, a table of rejected attempts that is cleared at a view change, and a probe
of the target after a crash.

**Pros**: closes Gap 4; smaller change to Path 1.

**Cons**: the table cannot be cleared at a view change, because a view
identifier can return. The abort call has to reach the target at the moment the
target is failing, so the common failure needs a remote answer; with a decision
record the source aborts alone. It took the view identifier as changing, which
it does not. It did not consider the layer or the other two paths.

**Reason for rejection**: more mechanism above the layer for weaker results. Its
snapshot in the departure record, arrival record, attempt identifier and
question to the holder are kept.

### Alternative 4: Let the committee vote decide

**Description**: Treat a quorum for attempt X as the transfer itself.

**Pros**: uses code that exists; ADR_001 already places the vote before the
two-phase commit.

**Cons**: the vote has no senders, no voters, no publication and no memory
beyond 60 seconds, and one member of two is a quorum. Supplying those builds a
consensus service above the layer, which D2 rules out. A quorum also does not
remove the need for a durable record at the source and an arrival at the target.

**Reason for rejection**: D2, and it would not replace any step above.

### Alternative 5: CHOAM

**Description**: Add the Delos `choam` module and record each transfer as a
transaction in its replicated log.

**Pros**: the fullest use of the layer: agreement, order and durability from
Delos. A target or a third node could learn the outcome while the source is
down.

**Cons**: new dependencies whose 0.5.1 release was not found; a committee with
a minimum size and a latency that have not been measured here; every entity
crossing goes through one ordered log. ADR_001 rejected Raft partly because the
simulation "doesn't need log-based consensus" (ADR_001:159). The source must
still record the snapshot and the target must still record its arrival.

**Reason for rejection**: cost for one gain, an outcome that is readable while
the source is down. It stays the direction to take if that gain is wanted. The
decision record sits behind the journal interface, so a CHOAM implementation
could replace it.

### Briefly Rejected

- **No PREPARE**: the source records departure and decision together and sends
  the entity once. It saves a round trip and a forced write. Every unreachable
  target then leaves an entity in doubt that the source could have kept.
- **Paxos Commit** (Gray and Lamport; not verified against the source for this
  draft): replicates the coordinator's decision over several acceptors so that
  a stopped coordinator does not block. That is a consensus service above the
  layer.
- **Reject late messages for a fixed time**: `IdempotencyStore` works this way.
  A message later than the limit is accepted.
- **Order the deadlines so the target gives up first**: works for lost
  requests. A lost acknowledgement leaves the target as owner and the source
  unaware.
- **The four layers of the Proposed technical decision**: adds a coordinator on
  top of the two that exist and relies on classes that are not in the tree.

## Trade-offs

### Consequences

- One protocol, one log and one recovery rule for entity transfers.
- The target no longer runs an entity before the source has decided. A transfer
  takes longer: three exchanges, one of them nested, and four forced writes.
- An entity is out of the simulation while its attempt is open.
- An entity whose target stopped after the decision waits for the target or for
  an operator.
- Entities at rest are still only in memory.

### Risks and Mitigations

- **Risk**: the coordinator is a class of 2,056 lines and changing it breaks
  the local case. **Mitigation**: its 32 test classes stay untouched in phases
  1 and 2; the remote case enters through the participant interface.
- **Risk**: forced writes slow a crowd of entities crossing at once.
  **Mitigation**: writes of several attempts share one flush; phase 1 measures
  it before the design is fixed.
- **Risk**: the constant view identifier has hidden faults in the code that
  compares it. **Mitigation**: phase 0 runs the committee and view tests
  against the real identifier first.
- **Risk**: the old paths are half removed and a fourth remains.
  **Mitigation**: the ordering rule in the implementation plan.

### Failure Modes

- **Visible**: orphaned attempts are counted and logged with entity, attempt
  and nodes. A refused transfer returns a reason.
- **Silent if done wrong**: an arrival dropped too early allows a second
  activation; a departure pruned before the arrival it follows, or a refusal
  that is not on disk, allows two owners. The tests target all three.
- **Recovery**: restart the node; the log settles every attempt or reports it.

## Implementation Plan

Every phase lands in classes that exist. No new class takes the role of a
migrator or coordinator. A phase that moves a function into the one path
removes the duplicate in the same pull request if the owner approved that
removal, and otherwise leaves the duplicate unchanged and unwired. Phases 0 to 4
need no node wiring.

### Prerequisites

- [ ] The owner settles the conflict with D3 and Open Questions 1 to 4.
- [ ] The owner marks R1 to R9 as approved or not.
- [ ] PR 444 is merged or closed (Open Question 5).

### Minimum Viable Validation

Two in-process nodes with separate stores and logs, joined by a scripted
channel, transfer one entity while the test drops, repeats and reorders any of
the six messages and stops either node once at any point. After recovery the
entity is active in exactly one store or is reported.

### Phase 0: The real view identifier

`MembershipView.ViewChange` carries the identifier from the Delos notification
and `FirefliesMembershipView` returns the last one received. Before the first
notification it returns null, and a null refuses to start an attempt. Settles
A1. `FirefliesViewMonitorIntegrationTest:57` changes its expectation. The
committee and view tests run against the changing identifier.

### Phase 1: The log

The journal interface, the new records, grouping by attempt, compaction, the
clean stop rule and the restart scan. Tests first for the compaction and replay
defects listed under Path 3. `CrossProcessMigration` switches to the interface.
Measures A3. R1 follows here.

### Phase 2: Decision and participant, in process

The participant interface with local and remote implementations, the decision
record, RESOLVE, refusal, and the per-entity rule of one open attempt. The
remote implementation runs against the scripted channel. The minimum viable
validation passes at the end of this phase.

### Phase 3: The wire

Proto additions, the channel's server answering after the check, the two new
calls. The minimum viable validation runs again over loopback gRPC with ports
chosen at run time. R2, R6 and R7 follow here.

### Phase 4: State machine and node

The coordinator drives the state machine; `DistributedBubbleNode` hosts
coordinator and participant and passes on view changes; orphaned attempts are
counted. The apply phase starts an attempt for a bubble on another node. R3,
R4, R5, R8 and, depending on Open Question 2, R9 follow here. After this phase
one path is left in the tree.

### Phase 5: What `Luciferase-ut59r` must supply

Construct the node, its log, coordinator, participant and channel in
`NodeBootstrap`; map a bubble to its cell and a member to an address; deliver
view changes; run the restart step before the node accepts calls; place bubbles
so that the hosting node is the one the resolver names. Until placement does
that, the target's check that it hosts the bubble is what protects a transfer,
and a disagreement shows as a refusal.

### Phase 6: Moving a bubble

`BubbleMigrator` uses the path for its copy step, per Open Question 3.

### Day 2 Operations

| Resource | List | Info | Delete | Verify | Backup |
|---|---|---|---|---|---|
| Open attempts | In scope: by state and age | In scope: records of one attempt | In scope: operator override | In scope: restart scan | N/A |
| Log segments | Exists | Exists | Compaction, clean stop | Checked at recovery | Deferred |

### New Dependencies

None.

## Test Plan

Invariants, stated so that a test can check them after every step:

- **I1**: at most one store holds the entity as active. The one exception is
  the time between an operator's override and the target's answer to it.
- **I2**: the entity is active in a store, or named by an open attempt in the
  source's log, or reported as orphaned.
- **I3**: once both nodes run and messages arrive, every attempt closes.
- **I4**: a store activates an entity for attempt X only if the source's log
  holds the decision for X, and at most once for each X.
- **I5**: a message for attempt N leaves attempt N+1 unchanged.
- **I6**: no log holds an abort after a decision without a recorded refusal or
  an operator override, and none holds a decision after an abort.

Scenarios:

- **Scenario**: exhaustive. One entity, one attempt, the six messages, every
  order, any one message lost or repeated, one crash and restart of either node
  before or after any log write. **Verify**: I1, I2, I4 and I6 at each step, I3
  at the end. The test asserts the number of schedules it ran, so that it
  cannot pass empty.
- **Scenario**: randomized. Two and three nodes, several entities moving back
  and forth, seeded loss, repetition and delay across attempts, crashes and
  view changes. **Verify**: all invariants; a failure prints its seed.
- **Scenario**: the entity goes from A to B, back to A, and the first COMMIT
  arrives at B again. **Verify**: B asks, learns NOT_OPEN, does not activate.
- **Scenario**: the entity goes from A to B and on to C while A's attempt is
  still open; the attempt from B to C closes, B compacts and restarts.
  **Verify**: B does not rebuild the entity.
- **Scenario**: the acknowledgement is lost and the source restarts.
  **Verify**: the repeated COMMIT closes the attempt; one activation.
- **Scenario**: the target refuses, stops, restarts and receives COMMIT again.
  **Verify**: it answers "refused" from its log.
- **Scenario**: view A, B, C becomes A, B and then A, B, C during an attempt.
  **Verify**: I1 and I4 with the identifier repeated.
- **Scenario**: the target leaves after the decision and returns. **Verify**:
  reported while away, completed on return.
- **Scenario**: an operator overrides, then the target returns with the entity.
  **Verify**: the target removes its copy.
- **Scenario**: a departure is aborted and a later one commits, then
  compaction and restart. **Verify**: the entity is not reported in flight.
- **Scenario**: a clean stop with an attempt open. **Verify**: it is resolved
  after the restart.
- **Scenario**: an entity is removed from the world while its arrival is kept,
  then the target restarts. **Verify**: it does not return.

## Validation

### Testing Strategy

The tests use a `TestClock`, seeded randomness and no sleeping.
`FakeNetworkChannel` has a delay and a seeded loss rate but cannot drop,
repeat or reorder a chosen message, so phase 2 adds a scripted channel to the
test tree. Reused: `TestableEntityStore`, `ClockedBubble`, `MigrationAwait`,
`MockFirefliesView`, and `TestClusterBuilder` for phase 0. New tests in
`distributed/migration` run in CI batch 3 and those in `persistence` in batch
2. Each pull request that adds tests raises the floors in
`.github/test-floors.json`. A process that is really killed belongs to the
weekly integration run, not to these phases.

### Performance Expectations

No figures exist. Phase 1 measures forced writes per transfer alone and
grouped. Phase 3 measures the time an entity is out of the simulation over
loopback, in ticks. Both are tagged `performance`.

## Open Questions for the Owner

**Conflict with D3, to settle first.** "No entity lost" can be met for the
transfer and cannot be met for a crash in general. Entity stores are in memory,
so a node that stops loses every entity it was not transferring at that moment,
including entities that arrived earlier and whose attempt is closed. A migration
path cannot change that. This draft reads the requirement as "no entity is lost
by a transfer". Options: (a) accept that reading; (b) keep the arrival record
until the entity leaves or is removed, so that an entity that ever migrated
survives a restart at its place of arrival while one that never moved does not,
at the price of a log that grows with the population; (c) store entities
durably, in an RDR of its own. Recommendation: (a), and (c) if node restarts
must keep a world.

1. **Which path is the base?** (a) Path 2's coordinator with Path 1's channel
   and Path 3's log; (b) Path 1 with a log and recovery added; (c) a new class
   with all three retired. Recommendation: (a). The evidence favours it, and
   the question is here because it sets what is retired.
2. **Does an entity transfer need a committee vote?** ADR_001:130 and RDR-020
   put a vote before each migration. D2 forbids building consensus above the
   layer, and the vote is exactly that: it would need senders, voters and a
   published result, all of which are missing. No invariant above depends on
   it. (a) No vote for entity transfers: both ends check the view and the
   ownership function; ADR_001 and RDR-020 get a follow-up note. (b) Keep the
   vote as the approval step and build what is missing. (c) Use CHOAM.
   Recommendation: (a). The vote for splits and merges is not touched here, but
   the same question will arise for it.
3. **What becomes of moving a whole bubble?** (a) Re-host the empty bubble on
   the target and transfer its entities one by one over the path, sharing log
   writes; (b) one attempt that carries all entities of the bubble; (c) leave
   `BubbleMigrator` alone until placement is designed under
   `Luciferase-ut59r`. Recommendation: (c) now and (a) as the direction; until
   then its rollback writes the new abort record, because it writes to the
   shared log.
4. **Which removals are approved?** R1 `MigrationLogPersistence`'s file; R2 the
   `von` migration messages; R3 `EnhancedBubbleMigrationIntegration`; R4
   `MigrationCoordinator` and `CrossProcessMigrationProtocol`; R5
   `OptimisticMigrator` and its implementation; R6 the rollback event and call;
   R7 the two calls without a server; R8 the migration oracle and its cube
   grid; R9 `OptimisticMigratorIntegration`, only with 2(a). Options for each:
   retire in the phase named, or keep unwired. Recommendation: retire all, each
   in the phase that replaces it.
5. **What happens to PR 444?** (a) Merge it after its documentation defect is
   fixed; (b) close it. It improves the state machine, which stays, and also
   `EnhancedBubbleMigrationIntegration`, which would be retired.
   Recommendation: (a). Its atomic transition is kept, its rollback on timeout
   is replaced in phase 4.
6. **May the source take back an entity whose target is gone?** After the
   decision the target may hold the entity on disk. (a) Only an operator may;
   (b) the source does so after the target has been out of the view for a set
   time. Option (b) can give two owners when the target returns, which D3 rules
   out. Recommendation: (a).
7. **Should an entity in transit be sensed by others?** (a) No: it has no ghost
   until it is activated; (b) the source keeps a frozen copy in its snapshot
   until the decision, which shortens the gap and changes when the entity
   leaves the store. Recommendation: (a) until phase 3 has measured the gap;
   RDR-024 is not changed by either.
8. **How does the repository read the current view identifier?** (a) Keep the
   last one a listener received, which may lag or, by the code, arrive out of
   order; (b) add a public accessor to Delos, whose method is package-private
   today (`View.java:355`). Safety does not depend on it; a wrong value refuses
   or aborts an attempt. Recommendation: (a) for phase 0, (b) in the next Delos
   release, together with the `deregister` fix.

### Required follow-up edits by the owner

This RDR does not edit these files.

- ADR_001:76-77, proposed wording: "RE-ADD entity to source from snapshot, only
  when the destination cannot own it: both bubbles are in this process and the
  destination does not hold it, or no MIGRATION_DECIDED record exists for the
  attempt. For these aborts the total timeout (300ms) is an alert, not a limit:
  an ABORT past it logs the overrun and still restores. After a
  MIGRATION_DECIDED record for a destination on another node, the source
  re-adds only on the destination's recorded refusal or an operator's override.
  Without an answer the attempt is reported as orphaned; no timeout re-adds the
  entity (RDR-025)."
- ADR_001:207: the same limit on the sentence about the 300 ms total.
- ADR_001:100-103 (remote participant not built), `:130` (vote, if 2(a)) and
  `:139-140` (gossip broadcast, no remote calls).
- RDR-020: a note on entity transfers, if 2(a).
- `CLAUDE.md`, section "Fireflies Virtual Synchrony": the delivery claim.
- `TECHNICAL_DECISION_MIGRATION_CONSENSUS_ARCHITECTURE.md`: status, replaced by
  this RDR.

## Finalization Gate

### Contradiction Check

- D3's "no entity lost" and in-memory stores: at the top of Open Questions.
- D2 and the committee vote of ADR_001 and RDR-020: Open Question 2.
- RDR-019's rules are kept; the log's record types and grouping change.
- RDR-024's design is not changed; the entity in transit is Open Question 7.

### Assumption Verification

A1 to A3 are open and are settled in phases 0, 2 and 1. A4 and A5 limit the
claims and are not tested.

#### API Verification

| API Call | Library | Verification |
|---|---|---|
| `ViewChange.diadem()` | Delos memberships 0.5.1 | Source search |
| `View.register(String, Consumer)` | Delos fireflies 0.5.1 | Source search; first-view behaviour open (A1) |
| `View.currentView()` | Delos fireflies 0.5.1 | Source search: package-private, not usable |
| `context.bftSubset(Digest)` | Delos memberships 0.5.1 | Source search |

### Scope Verification

The minimum viable validation is in scope and is the exit of phase 2. It is not
deferred to node wiring. Out of scope: placement of bubbles, ghost exchange
between hosts, durable entity stores, and the vote for splits and merges.

### Cross-Cutting Concerns

- **Versioning**: new field numbers; an empty attempt identifier is refused; no
  return to an older build with open attempts.
- **Build tool compatibility**: N/A.
- **Licensing**: N/A, no new dependency.
- **Deployment model**: a node needs a log directory that survives its process.
- **IDE compatibility**: N/A.
- **Incremental adoption**: no path is live; nothing has to be migrated.
- **Secret/credential lifecycle**: RDR-023's certificates.
- **Memory management**: prepared entities are dropped at a view change;
  arrivals when the source has closed the attempt.

## Revision History

- 2026-12-23: Draft.
