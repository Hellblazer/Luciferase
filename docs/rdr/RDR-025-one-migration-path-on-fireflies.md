---
title: "One Migration Path: Entity Ownership Transfer on the Fireflies Layer"
id: RDR-025
type: Architecture
status: accepted
accepted_date: 2026-12-23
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
gives the entity up is the *source*, the node that receives it is the *target*.

The repository holds three bodies of code that move entities or bubbles between
nodes or servers. They overlap, they fail in different ways, and no production
code constructs any of them. The nodes themselves are not wired together either
(bead `Luciferase-ut59r`). That is the moment to choose one, because nothing
running depends on the other two.

Below all three sits the Delos library. Its membership service, Fireflies, tells
every node which nodes are alive and gives the agreed list, a *view*, an
identifier. Its consensus service, CHOAM, keeps one ordered log of
*transactions* that every member applies in the same order. The migration path
is to use both and to rebuild neither.

The owner decided the following on 2026-12-23.

- **D1.** There is one migration path. This RDR chooses it and says, for every
  class of the other two, whether it becomes part of the path, is reworked into
  it, or is retired. Retiring code is the owner's call; D11 records which
  removals he approved.
- **D2.** Consensus, membership, failure detection and view changes come from
  the Fireflies/Delos layer. Nothing that reinvents them is built above it.
  Amended on 2026-12-27 (owner: "Yes to all three"; see "Decisions by the owner,
  2026-12-27"): A node may send an entity's state to the node that the log has
  made its owner. The message decides nothing. Who owns the entity, and whether
  its state is still awaited, is read from the log only.
  Amended on 2026-12-31 (owner), to follow D4 as amended that day, in place of
  the sentence of 2026-12-27: Which node hosts a region is read from the log
  only. The node that hosts a region hands an entity that leaves it to the node
  that hosts the next region, by a message that it repeats until a confirmed
  backup of that node holds the entity. The source decides that the entity has
  crossed. No node votes on a crossing. That a node's run is over, and who hosts
  its regions next, only the log decides. "Direct handover" says what
  "confirmed" means and what a new host does after a takeover.
- **D3.** The path meets these requirements: at most one owner at any time; no
  entity lost by a transfer (so read by D6); a late or duplicated message cannot
  act on a newer attempt; an entity left in doubt by a crash is resolved by
  establishing who holds it; an entity is never unavailable forever, because
  every attempt ends resolved or reported to an operator; RDR-019 is not edited;
  and the sentence in ADR_001 that calls the total timeout "an alert, not a
  limit" gets proposed replacement wording here.
  Not changed on 2026-12-31. "How the requirements are met" says how the path
  meets it with D4 as amended.
- **D4.** An entity ownership transfer is decided by CHOAM, Delos's consensus,
  as a transaction on its ordered durable log. Transfers are batched per
  simulation *tick* (one step of the simulation; a node makes 100 a second by
  default), with one consensus submission per batch. (The owner's words: "go
  with CHOAM, batch transfers per tick".) The limit of "durable" is stated in
  D5: with CHOAM 0.5.1 the log lasts as long as enough members stay up.
  Amended on 2026-12-28 for Delos 0.5.5: 0.5.5 can also start a stopped group
  from its stores (see "What happens at a restart").
  Amended on 2026-12-31. The owner's words: "Yes, switch to direct handover,
  with the Delos log deciding takeovers. D4 in RDR-025 is reopened for this."
  This document carries them out as follows: CHOAM decides, as a transaction on
  its ordered durable log, which node hosts a region, and with that every
  takeover and every move of a region. The transfer of an entity from one region
  to another is not a transaction. The node that hosts the first region hands
  the entity to the node that hosts the second. What still goes into the log
  goes in one submission per batch, as before. How a handover survives a crash,
  and what is lost when a node dies together with both holders of its backups,
  he decided on the same day. Both are under "Direct handover".

Later the same day he answered the questions that the previous version of this
document left open. Those answers are D5 to D14, under "Decisions by the owner,
2026-12-23". D15 to D18 followed the first gate round. In those four only the
quoted words are his; what stands under "Proposed realisation" is this
document's, and so is everything outside D1 to D18, apart from what it gives,
with a date, as a decision of his. The Finalization Gate lists the choices
among it that he has not ruled on.

Luciferase line numbers are for
`simulation/src/main/java/com/hellblazer/luciferase/simulation` at commit
04b16278, and paths are relative to that directory unless they start with
another module. Pull request 444, which that commit belongs to, was merged on
2026-12-23 (eda0bd67). Pull request 446, merged later that day (14acc1b8),
changed some of the classes cited; the text says where that matters. Delos line
numbers are for the tag v0.5.1; CHOAM paths are relative to
`choam/src/main/java/com/hellblazer/delos/choam`.

### Enumerated gaps to close

#### Gap 1: Three migration paths overlap and none is used

The state machine path, the two-phase commit path and the bubble migrator each
have their own message set or none, their own log or none, and their own rules
for a failure. No `src/main` class constructs `EntityMigrationStateMachine`,
`CrossProcessMigration` or `BubbleMigrator`.

#### Gap 2: Nothing agrees on who owns an entity

Fireflies agrees on membership only. The repository has a committee vote for
migrations, but no `src/main` code sends a proposal, casts a vote or creates
the service that would receive one.

#### Gap 3: The view identifier the repository uses never changes

`FirefliesMembershipView.getCurrentViewId()` returns `view.getContext().getId()`
(`delos/fireflies/FirefliesMembershipView.java:117-119`). In Delos 0.5.1 that is
the identifier of the context, which is set once and does not change with
membership. The identifier that changes is `ViewChange.diadem()`, a digest of
the members in the view, and `handleDelosViewChange` (`:129-165`) drops it.
Every check in the repository that compares view identifiers is therefore always
true on a real cluster.

#### Gap 4: A target can own an entity that the source took back

In the state machine path the target makes itself the owner when its view has
been stable for a while (`bubble/EnhancedBubbleMigrationIntegration.java:282-345`)
and the source takes the entity back when its own timer fires. Neither asks the
other, so after a slow transfer both nodes run the entity. The review of PR 444
found this.

#### Gap 5: Attempts have no identity on the wire or in the log

`migration.proto` names an entity but no attempt, so a late acknowledgement of
the first attempt is accepted for the second.
`DistributedBubbleNode.onViewSynchronyAck`
(`distributed/network/DistributedBubbleNode.java:271-275`) marks the entity
departed without checking the attempt or the state. The event log pairs a
departure with a commit by entity identifier alone. PR 446 stamps departures
with a Lamport clock, so that a receiver can recognize a resend. The
acknowledgement still names no attempt.

#### Gap 6: A crash leaves entities in doubt that nobody can resolve

Recovery reads the source's log and reports an entity as in flight. No code asks
the other node, and a remote bubble is always escalated to an operator
(`distributed/migration/MigrationRecovery.java:82-103`).

#### Gap 7: The two migration logs are local, and each lacks what the other has

`MigrationLogPersistence` records the entity's state and forces every record to
disk but never shrinks. The RDR-019 log shrinks and rotates but records no
entity state, does not force a departure to disk and has no abort record. (The
bug fix named in D12 changes the last two.) No other node can read either.

### Relationship to Prior RDRs

| Document | What it already decides or proposes | What this RDR does |
|---|---|---|
| RDR-018 (implemented) | A bubble's region is a tetrahedral cell of the partition; split refines a cell and collapse is the inverse | Uses it: the cell that contains an entity decides which bubble should own it |
| RDR-019 (closed) | A write-ahead log per node, replayed at start; compaction prunes completed departure and commit pairs | Entity transfers no longer write to it. RDR-019 is not edited |
| RDR-020 (implemented) | For an entity migration the source is the local member and the target is `owner(bubble)`, computed by a hash over the active view; the committee approves migrations and topology changes | Uses the ownership function once, to seed the placement of bubbles on nodes; the target node is read from the placement (proposed under D15). That replaces part (b) of its contract C3, re-homing on a view change. D4 replaces the vote for entity transfers. Splits and merges keep the vote until their own RDR moves them to CHOAM (D14) |
| RDR-021 (implemented) | The fault subsystem is composed at node start, with no recovery strategy registered | Not changed |
| RDR-022 (implemented) | The ownership resolver is composed at node start; it has no consumer | Becomes its first consumer: the resolver seeds the placement (proposed under D15) |
| RDR-023 (implemented) | gRPC with mutual TLS | Not changed. CHOAM talks through Delos's own router, the one Fireflies uses |
| RDR-024 (accepted) | The cell decides ownership, and bubbles exchange *ghosts* (read-only copies of nearby entities) each tick by full replacement | Not changed. "Where transfers meet RDR-024" says where they touch |
| ADR_001 | Committee vote first, then two-phase commit on quorum; Raft rejected | D4 replaces both for transfers between nodes. Follow-up wording proposed; the file is not edited |
| `simulation/doc/TECHNICAL_DECISION_MIGRATION_CONSENSUS_ARCHITECTURE.md` (status Proposed, 2026-01-13) | Four layers, the top one a new wrapper that votes between prepare and commit | Replaces it if accepted. `CrossBubbleMigrationManager`, `GhostLayerManager`, `ConsensusAwareMigrator`, `ProcessCoordinator` and `ConsensusMigrationCoordinator`, on which it relies, are not in the tree |
| `simulation/doc/FIREFLIES_ARCHITECTURE_ASSESSMENT.md` | `:224`: "Migration doesn't require total order" | D4 takes total order from CHOAM; follow-up note proposed |

Amended on 2026-12-31 (D4): in the rows for RDR-020, ADR_001 and the two
documents under `simulation/doc`, what D4 takes from CHOAM is now the order of
the changes of a region's host, and no longer that of entity transfers. No vote
comes back for an entity transfer. RDR-027 joins the list. The owner accepted it
on 2026-12-31, and it is on main since `0d3876488`. It has the rules by which an entity is
handed over, and this document points to it.

## Context

### Background

The state machine path dates from the phase 7 work of January 2026 and was
built for speed: the target takes the entity before the source knows the
outcome. The two-phase commit path was built for transfers between bubbles that
share a process. The bubble migrator moves whole bubbles between servers to
balance load and brought the event log with it. The reviews of PR 444 found
that the double-owner window of the first path cannot be closed inside one
node, which led to this RDR.

The first draft of this RDR let the source's own log decide a transfer and had
the target ask the source before it took the entity. The owner replaced that
with D4. The rejected design is Alternative 1.

### Technical Environment

- Java 25, Maven, gRPC with mutual TLS (RDR-023).
- Delos 0.5.1 (`pom.xml:31`): `fireflies`, `memberships`, `grpc`,
  `cryptography` and `stereotomy` (`pom.xml:151-176`). `choam` is new.
- Entity stores are in memory. A node that restarts has none of the entities it
  ran before.
- The demo and most tests run on one node.

Amended on 2026-12-28: main has used Delos 0.5.5 since PR 516.

## Research Findings

### Investigation

Read in full or in the parts cited: the Delos 0.5.1 sources of `fireflies`,
`memberships`, `choam` and `ethereal`; the `consensus`, `delos`, `causality`,
`distributed`, `tumbler` and `persistence` packages; the documents in the table
above; the review records of PR 444.

CHOAM was also run. A scratch program outside this repository started four to
seven nodes in one JVM with Delos's in-process router, as Delos's own
`TestCHOAM` does, submitted transactions from every node and recorded when each
node applied them. It used the `choam`, `ethereal` and `tron` builds in the
local Maven repository (0.5.1-SNAPSHOT), whose sources are identical to the tag
v0.5.1, with the released 0.5.1 `memberships` for most runs. The figures below
come from that program on a laptop that was also doing other work. They leave
out any network, and phase 1 must repeat them in this repository.

#### Is CHOAM available here

- *Module.* CHOAM is the Delos module `choam`, artifact
  `com.hellblazer.delos:choam`. Its README calls it "Committee-based State
  Machine Replication". It orders transactions with the module `ethereal`, an
  implementation of the Aleph-BFT protocol.
- *Version.* GitHub Packages lists 0.5.1 for `choam`, `ethereal` and `tron`, in
  the package repository this `pom.xml` already declares. The published jar was
  not downloaded: Maven on this laptop got 401 for lack of a credential.
- *Weight.* Adding `choam` to `simulation` adds four jars, about 1 MB together:
  `choam`, `ethereal`, `tron` (state machines) and `h2-mvstore` 2.2.224 (the
  block store). The SQL layer, `sql-state`, sits above CHOAM and is not needed.
- *Conflicts.* None found. With `choam` in `dependencyManagement` and in
  `simulation`, the enforcer's `dependencyConvergence` rule passed against the
  0.5.1-SNAPSHOT poms.

#### What CHOAM provides

| Question | Answer | Source |
|---|---|---|
| How does an application submit? | `Session.submit(Message, Duration)` returns a future. One committee member queues the transaction | `Session.java:259-300`, `Administration.java:117-154` |
| How does it learn the outcome? | Every node applies each block through the application's `TransactionExecutor.execute`. The submitter's future completes when its own node applies the transaction | `CHOAM.java:742-759` |
| Order | One log. Every node applies the same blocks in the same order | README; seen in every run |
| Who decides | A committee chosen from the members by `bftSubset`, a function that takes a hash and picks one member from each of the view's rings. A *ring* is one of several orderings of all members, and there are enough of them that the honest members outvote the faulty ones. A block is published with a majority of its signatures: 3 of 4 | `Producer.java:233-239`, `Committee.java:94-99` |
| Fault tolerance | One faulty member in four. Two silent members of four stop the log | `memberships` `Context.java:255`, `:504`; run |
| Smallest cluster | Four. Genesis (the first block) needs a committee of at least four | `ethereal` `Dag.validate`; `GenesisAssembly.java:73`; run |
| Membership | The application passes each Fireflies `ViewChange` to `rotateViewKeys`. The new view takes effect at a later block | `CHOAM.java:517-531`; Delos `ProcessDomain.java:125-135` |
| CHOAM's own view identifier | Differs from the Fireflies one: it is derived from a block hash and the diadem | README |
| Pruning | A *checkpoint*, a file the application writes, replaces older blocks | `BlockDispatcher.java:112-117` |
| Joining | A node asks its peers for the log, or for a checkpoint and the later blocks, and applies them | `support/Bootstrapper.java`; run |
| Shipped test harness | None as an artifact: no Delos pom builds a test jar. `TestCHOAM`, `DynamicTest` and `examples/simple-kv-store` show the setup, and it needs only classes from the published jars | Search; the scratch program |

What CHOAM leaves to the application:

- *Repeats.* A transaction can be applied twice. In most runs some were, with
  the same hash and two blocks apart where that was recorded: 176 of 2000 at
  worst.
- *Losses.* A submission can vanish with every node up: 23 of 700 at worst.
  Its future ends in a cancellation or a timeout. The source agrees: a view
  change cancels pending submissions (`Session.java:239-249`), and the
  transactions still queued at the end of a view are dropped
  (`Producer.java:396-401`).
- *Unknown outcome.* A future can time out and its transaction still be applied
  later. With one node down that was common.
- *Origin.* No code in `choam`'s main tree checks the signature of a transaction
  that another node sent. `Session.verify` is called in `Session.submit`
  (`Session.java:272`), on the submitting side. A committee member only checks
  that the submitter is a member (`CHOAM.java:973-987`).
- *Exceptions.* An exception from `execute` is logged and the log goes on
  (`CHOAM.java:754-757`), so an executor that throws leaves its node with a
  different state from the others.

Amended on 2026-12-28 for Delos 0.5.5: the points above were read and run on
0.5.1. From 0.5.4 a transaction names its view and is put into the blocks of
that view once, and the session submits what a view ended without in the next
view (Delos ADR-0022). A member that takes up a view from a checkpoint cancels
what was waiting instead (ADR-0022, item 5). A batch that the application
submits again is a new transaction and can still be applied twice
(`E4RepeatsAndLossesTest`). A submission that no member may have taken ends
with `TransactionFailed` and is not applied while the members are correct. A
committee member also checks now that a transaction's source is the member that
submits it and that the source signed it (`CHOAM.submit` at v0.5.5).

#### What a decision costs

Milliseconds from `submit` until the last live node applied the transaction. In
the settings column *gossip* is the time between two rounds in which a member
passes on what others lack, and *batch* is how long a committee member waits for
transactions to put into its next contribution, both in milliseconds. Each row
covers one or more runs, and the figures are the range over them.

| Situation | Settings | p50 | p95 | Longest |
|---|---|---|---|---|
| 4 nodes, 10 submissions a second per node, 4 KiB | gossip 10, batch 50 (Delos `TestCHOAM`) | 740 to 1410 | 1260 to 2120 | 3080 |
| Same | gossip 10, batch 15 (Delos key-value example) | 670 | 1150 | 1460 |
| Same | gossip 5, batch 5 | 400 to 700 | 920 to 1240 | 1890 |
| 4 nodes, 100 submissions a second per node, 4 KiB | gossip 5, batch 5 | 480 | 1070 | 3020 |
| Same, 64 KiB | gossip 5, batch 5 | 1150 | 1830 | 2730 |
| 7 nodes, 10 a second per node | gossip 5, batch 5 | 470 | 1080 | 1410 |
| 4 nodes, one of them stopped, membership not updated | gossip 10, batch 50 | 8500 to 12500 | 10100 to 16600 | 21100 |
| 4 nodes, two stopped | gossip 10, batch 50 | No decision | | |
| 4 nodes, CHOAM's default settings | gossip 1000, batch 100 | Not active after 60 s | | |

The first and last node applied the same block within 155 ms of each other in
every run, with a median between 5 and 30 ms.

So a decision takes 40 to 140 ticks at 100 Hz at the median and up to about 300
at the tail. A submission per tick from every node is sustained. A member that
stops costs about ten seconds per decision. Phase 1 traced this to Ethereal's
gossip retry and found that a membership change in Fireflies does not end it
(E2 under "Established in phase 1").

Amended on 2026-12-28 for Delos 0.5.5: the ten seconds, here and in the table
above, is a finding on 0.5.1, and so is that a membership change does not end
it. The retry it was traced to is removed by Delos PR 125, merged and in v0.5.2
and later. Four members with one stopped were not re-measured on 0.5.5.

Delos publishes figures too, and they do not settle the matter.
`docs/PERFORMANCE_TUNING.md:40-51` states 80 to 120 ms for a write,
`choam/docs/ARCHITECTURE.md:945-956` a p95 below one second, and
`docs/CAPACITY_PLANNING.md` 200 to 500 ms. No measurement behind them was
found. The measured baseline (`PerformanceBaselineTest`) replaces consensus
with a stub that sleeps for 1 ms.

#### What happens at a restart

| Case | Observed | Read in the source |
|---|---|---|
| One node restarts with an empty block store, the others run | With the same member object, so the same identity, it rejoined and applied the whole log again, 427 of 427 transactions. Its producer first logged a failed check of its own signature | `Bootstrapper.java` |
| One node restarts with its stored blocks | It did not become active in 60 s and applied nothing | The stored genesis block makes `sample()` return at once (`Bootstrapper.java:73-79`, `:368-374`), so the synchronization it should start never does |
| One node restarts with `generateGenesis` still set | It waited to form a new genesis and never rejoined | `support/CombinerFSM.java:147-168` |
| All nodes restart with their stored blocks, `generateGenesis` set | They formed a new genesis. Nothing was replayed | `CHOAM.start` (`:533-542`) does not read the store; `restore()` is called only while synchronizing from a peer |
| Same, `generateGenesis` not set | No committee in 90 s | Same |

Each case was run once or twice. The restarted nodes ran in the same JVM on a
copy of their store file, because `CHOAM.stop()` leaves the file open. Delos's
documents say nodes rejoin by themselves (`docs/DISASTER_RECOVERY.md:392-440`).
The owner, who wrote CHOAM, confirmed that this is a gap in it (D5). The log
lives as long as enough members stay up, and the stored blocks do not bring it
back. How many are enough was not measured then: no run brought back two
stopped members of four. Phase 1 found that two of four do not come back (E3).
D5 names two defects: a stopped cluster does not resume its log, and a node
cannot restart from its stored blocks. The *restart fix* under "Prerequisites"
is for the first. On Delos 0.5.3 the second is repaired up to a limit: a node
restarts from its stored blocks unless the others have accepted two or more
checkpoints since it stopped, when it is stuck. A node that restarts while
others run keeps its block store (owner, 2026-12-27; see "Restart" and
"Decisions by the owner, 2026-12-27"). The table above is what 0.5.1 did.

Amended on 2026-12-28 for Delos 0.5.5: the limit above on a node that restarts
is 0.5.3's and was not run on 0.5.5 (see "A restart with the store kept"). Its
recovery guide starts a stopped group on its own files, each block store with
the `.consensus` directory beside it (`DISASTER_RECOVERY.md`, S-02, at v0.5.5).
The group goes on with its chain if a quorum of the newest committee comes back
with its files; a group stopped within seconds of its first block may not. Not
run here.

What was not established about CHOAM: what it does when the view of a running
cluster falls to three members, or when two of four stop and come back; what
brings the latency down; how it behaves over a real network; whether checkpoints
restore correctly here (no run reached the restore path); how it behaves in this
repository with real Fireflies views. Phase 1 establishes the behaviour that the
design depends on: six questions, E1 to E6, and the assumption A4, all under
"Established in phase 1". A real network comes with `Luciferase-ut59r`. Phase 1
has since reported on E1 to E6 and A4 (where repeats arise, E4, was not
traced); see "Established in phase 1".

#### What Fireflies provides

| Capability | Where | State in this repository |
|---|---|---|
| Agreed membership view | Delos `fireflies/View.java:73-76`; `finalizeViewChange` (`:362-420`) needs matching ballots from three quarters of the ring count. A *ballot* is what one member says the next view should be; the *ring count* is the number of rings | Used through `FirefliesMembershipView` |
| View identifier that changes with membership | Delos `context/ViewChange.java`, field `diadem`; sent to listeners at `View.java:522-548` | Dropped (Gap 3) |
| Failure detection | A member that stops completing gossip is accused, then left out of the next view | Seen as `ViewChange.left` in `delos/MembershipView.java:80` |
| Node that should own a bubble | This repository, from the view: `FirefliesBubbleOwnershipResolver.resolveOwningMember` (`consensus/ownership/FirefliesBubbleOwnershipResolver.java:148-176`) hashes the bubble's cell over the active members | Composed by `NodeBootstrap.assembleOwnershipResolver` (`von/NodeBootstrap.java:445`), no consumer |
| Application messages delivered within a view | Not provided. The gossip helper says of itself "This is NOT reliable broadcast in the formal distributed systems sense" (`messaging/beg/BoundedEpidemicGossip.java:57-61`) | The repository claims otherwise in places; see "Claims the evidence does not support" |

Not established: whether a listener registered before a node joins receives the
first view; and whether two quick view changes can reach a listener out of
order, which the code permits because each notification runs on its own virtual
thread (`View.java:522-548`). `View.deregister` (`:173-175`) removes a listener
by value from a map keyed by name, so it removes nothing.

Amended on 2026-12-28 for Delos 0.5.5: `View.register` states that each
registration is given the views one at a time and in the order they were
installed, and that one made before the start is given the first view.
`deregister` removes the listener, and `getCurrentViewId()` is public
(`View.java` at v0.5.5).

#### The committee vote in this repository

`ViewCommitteeConsensus`, `CommitteeVotingProtocol` and `CommitteeBallotBox`
count votes over a committee selected from the view. `committee.proto` defines
three calls. The vote cannot decide a transfer:

- No `src/main` code constructs `CommitteeServiceImpl`,
  `ViewCommitteeConsensus` or `OptimisticMigratorIntegration`, sends a proposal
  or casts a vote.
- The result reaches only the node that asked and is kept in memory for 60
  seconds (`CommitteeServiceImpl.java:64`, `:80`).
- With two members one vote is a quorum (`CommitteeBallotBox.java:192-194`), so
  each of two separated nodes can approve its own proposal.
- Votes carry no signature.

29 test classes cover it. All but `FirefliesViewMonitorIntegrationTest`, whose
assertion at `:57` expects the constant identifier, replace
`getCurrentViewId()` with a mock that does change, which hid Gap 3. Nothing in
the repository uses CHOAM.

#### Path 1: the state machine path

About 5,700 lines: `EntityMigrationStateMachine`, `MigrationCoordinator`,
`EnhancedBubbleMigrationIntegration`, `DistributedBubbleNode`,
`GrpcBubbleNetworkChannel`, the optimistic migrator, the migration oracle and
three event types. The source freezes the entity and sends a departure event;
the target queues updates and, once its view is stable, makes itself owner; the
target acknowledges; the source marks the entity departed.

It has the largest test count of the three (44 test files mention the state
machine). None covers a transfer between two nodes with one of them crashing.

Defects found:

- The target commits without a decision from the source (Gap 4).
- `sendEntityDepartureEvent` (`EnhancedBubbleMigrationIntegration.java:265-273`),
  `sendViewSynchronyAck` (`:506`) and `sendEntityRollbackEvent` (`:520`) build
  an event and log it. They send nothing.
- `DistributedBubbleNode.initiateRemoteMigration` (`:180-213`) never moves the
  entity to the state that starts a transfer.
- The gRPC server answers "accepted" before its listener has run
  (`GrpcBubbleNetworkChannel.java:748-785`). PR 446 changes that.
- `SendDeferredUpdates` and `StreamMigrationEvents` are declared in
  `migration.proto:127-145` and have no server method.
- `MigrationCoordinator.handleMigratingOutToDeparted` (`:370-415`) marks the
  entity departed, then takes it back when the commit dispatch fails. If the
  commit did arrive there are two owners.
- `MigrationOracleImpl` decides a crossing on a fixed grid of two by two by two
  cubes over the domain 0 to 2, which is not the ownership rule of RDR-018 and
  RDR-024.
- `onViewChange` (`EntityMigrationStateMachine.java:737-787`) has no caller in
  `src/main`.

PR 444 made a local timeout and a view change roll back atomically and limited
retries. It does not close Gap 4 and says so. PR 446 lets a receiver remember
for 30 seconds which departures it took, so that a resend is not delivered
twice. It does not close Gap 4 either. Both work in classes that D11 retires in
phase 3 (R3 and R11; R1 to R11 number the retirements in the disposition tables
under "Existing Infrastructure Audit").

#### Path 2: the two-phase commit path

*Two-phase commit* asks the other side to prepare, then tells it to commit.
About 6,000 lines: `CrossProcessMigration`, `MigrationLogPersistence`,
`MigrationRecovery`, the idempotency store, the bubble references and a set of
network messages in `von`. It records the entity's state in its log before it
removes the entity from the source (`:1496-1517`) and settles an unknown
outcome by asking the stores who holds the entity
(`MigrationRecovery.java:316-434`). 32 test classes in `distributed/migration`
cover it.

Its limits:

- Both bubbles must be in the process. A remote destination is refused with
  `NO_ENTITY_STORE` (`:1454-1468`).
- `MigrationProtocolMessages` in `von` defines prepare, commit and abort
  messages that nothing handles, and `MessageConverter` refuses an entity state
  that has a velocity or a type (ADR_001:100-103).
- `LocalBubbleReference.getEntitySnapshot` (`:158-171`) always reports epoch
  and version 0.
- The log file only grows (`MigrationLogPersistence.java:42`).

#### Path 3: the bubble migrator and the event log

`BubbleMigrator` moves a whole bubble from one server to another for load
balance (`tumbler/BubbleMigrator.java:24-39`). Both servers are objects in one
process. It logs a departure per entity, copies the entities under both locks
and logs the commits (`:311-460`).

The log is the RDR-019 log: `PersistenceManager`, `WriteAheadLog`,
`EventRecovery` and `MigrationRecoveryStateSink`, composed by `NodeBootstrap`
(`:136`). The migrator is the only `src/main` caller that writes migration
records to it.

Defects found by reading, not reproduced by a test:

- A rollback writes no abort record (`:448-457`), so the entity is reported as
  in flight at every restart.
- After a rolled back departure and a committed one, compaction keeps the wrong
  departure (`WriteAheadLog.java:499-640` counts per entity), and replay skips a
  second departure as a duplicate (`EventRecovery.java:160-182`, `:397-404`).
- If a commit record fails for one entity after others were written, the
  migrator rolls back, and the log says those others have left (`:406-418`).
- A departure is not forced to disk for up to 100 ms
  (`PersistenceManager.java:188-203`), and a clean stop deletes the segments
  (`:451-458`).

The owner had the first and the third fixed now, outside this RDR (D12). By its
commit message the fix (branch `fix/bubble-migrator-rollback-records`, e9a3df67,
not merged when this was written) covers the other two as well. It has not been
reviewed for this RDR.

#### Movers that are not among the three

`TetrahedralMigration`, `MultiDirectionalMigration`, the splitter and merger in
`topology`, and the demo's `moveEntity` move an entity between two bubbles of
one grid in one process, inside one tick, under locks. They need no consensus
and stay as they are. This RDR covers the case where the bubble that should own
the entity is hosted by another node.

#### Claims the evidence does not support

`CLAUDE.md` (section "Fireflies Virtual Synchrony") says all messages sent
within a stable view are delivered to all live members. ADR_001:139-140 says
the design uses the Fireflies gossip broadcast and needs no separate remote
calls. The Delos sources show neither. `SocketTransport.sendToNeighborAsync`
(`:262-326` in the `von` transport package) reports success after a stable tick
with no answer from the receiver.

### Key Discoveries

- **Verified** (package listing, enforcer run): CHOAM is published at this
  repository's Delos version and adds four jars without a version conflict.
- **Verified** (run): a decision takes between half a second and a second and a
  half at the median with four healthy nodes in one JVM.
- **Verified** (run, source): transactions can be applied twice and submissions
  can be lost, so the application must repeat and must recognize a repeat.
- **Verified** (run, source): fewer than four members form no committee.
- **Verified** (run, source, confirmed by the owner): the log does not survive a
  stop of all nodes, and a node cannot restart from its stored blocks. Both are
  findings on Delos 0.5.1; on 0.5.3 a node restarts from its stored blocks
  unless it is two or more checkpoints behind, when it is stuck (measured
  2026-12-27, see "Decisions by the owner, 2026-12-27").
  Amended on 2026-12-28 for Delos 0.5.5: that limit was not run on 0.5.5, and
  0.5.5 can also start a stopped group from its stores (see "What happens at a
  restart").
- **Verified** (source): the view identifier in use is constant.
- **Verified** (grep over `src/main`): no path is constructed by production
  code. Of their parts, `NodeBootstrap` constructs the event log and three
  examples construct the gRPC channel.

### Critical Assumptions

- [x] **A1**: A Fireflies listener gives every view change to the repository,
  with its changing identifier. Status: Verified on Delos 0.5.6 (2026-12-29).
  Method: Spike with real views from `TestClusterBuilder` (phase 0),
  `FirefliesRealViewIdentifierTest`: six nodes join in three waves and one is
  stopped. Each listener registered before its node joined received every view
  from that node's first one on, in order, each with its own identifier. A
  listener registered later hears only of later views. A member that has been
  voted out is told of no more; that is from Delos's documentation of
  `View.votedOut()`, and the spike does not vote a running member out.
- [ ] **A2**: Pausing at the distance limit and for the length of the handover
  looks acceptable. Status: Unverified (D7). Method: look at it once phase 3
  works. Phase 1 measured the time of a decision (E1 under "Established in
  phase 1"). Until 2026-12-27 this assumption was about standing still for a
  whole decision.
  Amended on 2026-12-31 (D4): a crossing waits for no decision and for no save.
  What there is to look at is the time that the message takes, and how often an
  entity stands at the distance limit because its last arrival is not confirmed
  yet. The first was measured between two machines on 2026-12-31 ("What a
  handover costs"). The second has not been; there is an estimate from
  recordings ("Moving a region").
- [ ] **A3**: After Fireflies removes a dead member, decisions return to their
  normal time while four members remain. Status: Does not hold on Delos 0.5.1,
  with its in-line gossip retry. Method: Spike with five or more members (E2).
  Removal by Fireflies does not bring the times back; in no run did they return
  before CHOAM had reconfigured to a committee without the dead member (E2
  under "Established in phase 1"). Phase 3 waits for the Delos release under
  "Prerequisites", A3 is measured again on it, and all 12 removal runs
  described there have to pass (owner, 2026-12-24).
  Amended on 2026-12-28 for Delos 0.5.5: the removal runs passed on 0.5.3 and
  again on 0.5.5 on 2026-12-28 (see "The removal gate, run on Delos 0.5.3").
- [ ] **A4**: A restarted node can rejoin and gets the whole decided state.
  Status: Fails on Delos 0.5.1 (A4 under "Established in phase 1"). Method:
  Spike with a checkpoint and an identity read from disk (phase 1). Phase 3
  does not start before it holds.
  Amended on 2026-12-28 for Delos 0.5.5: `A4RejoinTest`'s three cases pass.
- [ ] **A5**: Nodes fail by stopping. A node that lies can keep a copy of an
  entity it gave away, and no log prevents that. Status: Assumed.

## Proposed Solution

### Approach

Superseded on 2026-12-31 (D4) by "Direct handover" below, except for the
placement map. The text of this section describes the path through the log. The
code follows it until phase 3 replaces it.

Each node keeps the *ownership map*: for every entity that ever changed nodes,
the node and bubble that own it. The map is computed from CHOAM's log and from
nothing else, so every node that has applied the same blocks has the same map.
Which node hosts which bubble is recorded in the same log, in the *placement
map*.

At the end of a tick a node puts all entities that crossed into another node's
region into one *batch* and submits it as one transaction. It goes on running
them until it applies the decision. When the batch comes out of the log, every
node updates its map. The source then stops the entities and sends the state of
each to its new owner. The target starts each once it has the source's state.

There is no prepare and no question from one node to another. One message
carries an entity's state from the source to the new owner, after the decision.
It decides nothing. Whoever wants to know who owns an entity looks in its own
map.

This is the order "decide first, hand over last" (owner, 2026-12-27). Until then
this RDR had the source stop an entity before it proposed the move, and the
entity stood still for the whole decision (Alternative 6).

### Direct handover

Added on 2026-12-31, after D4 was amended.

A *crossing* is the way of an entity from its region into one that another node
hosts. The source stops the entity and hands it to the node that hosts the next
region, and that node goes on running it. The handover is *settled* once the
source may forget the entity. No crossing puts anything into the log, and
neither do its repeats and its answers.

[RDR-027](RDR-027-workers-outside-the-delos-group.md) is the one design of
direct handover, and its rules are not repeated here. This document says what
changes in its own parts and points to RDR-027 by heading. The owner accepted
RDR-026 and RDR-027 on 2026-12-31 ("Decisions by the owner, 2026-12-31"). Every
pointer means the accepted text: RDR-027 at commit `be6b9217d`, with its one
erratum on what a keeper holds at `309721332`, and RDR-026 at `cd082e5c3`. Both
were reworded after that to name their sources by file and role (`6cca92060`),
with no rule changed. The last entry on the text in the revision history of
RDR-027 is "Align proof sources and ordinary reload", and after it comes the
record of its second gate round. All of these are on main since the merge of
pull request 561 (`0d3876488`). What RDR-027 still marks as proposed, or as a
proposal for review, stays a proposal. The owner accepted this amendment on the
same day, and it was merged after RDR-027 (`d5ab4b099`). What the owner has
decided is marked as decided.

Later on 2026-12-31 the owner approved three changes to RDR-027, and the changes
here that go with them (the eighteenth of his decisions of that day): what holds
in a region before its first confirmed backup, how a new host asks for a region
to be stopped, and how the narrower rule on stopped regions is told from the
backups. RDR-027 has them since `9cccafcb2` (pull request 565), under "B.
Reconcile on takeover", in step 3 of its procedure and in the passage
"Comparison by confirmed backup". For these three points a pointer means that
text. What they mean for this document is under "Taking over a dead node's
entities".

The log goes on deciding which node hosts each region and the region's epoch
("Moving a region" defines it), the runs, the evictions and takeovers, the moves
of regions, the save marks, and which backup of a run was the last confirmed.
Two entries are new: one stops a region of a dead node after the search for its
confirmed backup has found no copy, and one starts such a region again when an
operator asks for it. Batches in the log renew the leases, as before.

The *keepers* of a node are the members that hold its backups. Each node has
two, on machines of their own. As built that number is a constant
(`Backups.KEEPERS`), and the node picks the two for each backup by rendezvous
hashing over the view, which does not know which nodes share a machine. With one
member for each machine (choice 18) that does no harm. The number stays a
fixed rule of the world, two, because the log judges a confirmation by it; a
number that could be set would have to be in the seeding batch and the
checkpoint. The choice has to learn about machines before two nodes may share
one.

As built the log does not know the keepers. For each backup
`Backups.keepers(node, view)` takes up to two other members of the node's own
view (`Backups.java:81-89`), and the backup is confirmed when all of these have
answered (`:116-128`). The confirmation in the batch is the name of the backup,
its tick and its height, and nothing more (`BackupName.java:12`,
`RegionItems.java:16`, `BackupRecord` in `ownership.proto:121-124`), and that is
what the maps keep (`OwnershipMap.java:230-233`). So a takeover cannot ask the
keepers. Its leader asks every other member of its own view
(`Backups.java:244-262`) and looks at what it keeps itself (`:217`). Nobody can
tell from the log how many members ought to have the confirmed backup.

The rules for the keepers are in RDR-027 ("B. Reconcile on takeover"): the node
names them, the log checks the names when it takes the confirmation, and a
keeper holds a confirmed backup until the next is confirmed. For regions that
run in real time they were agreed on 2026-12-31 among the authors of this
document, of RDR-026 and RDR-027, and of the model. The TLA+ model named under
"How a handover survives a crash" supports them within small bounds. That a
silent keeper is replaced, and that the log refuses a pair with a node that it
has put out, rest on single courses with four nodes and two keepers, not on
complete runs. In the classes here they change the following:

- *The entry.* `BackupName`, `BackupRecord` and `RegionItems` get the keepers,
  each with its run, beside the tick and the height, which is a new format of
  the log. The maps keep the names and the runs.
- *The check.* `OwnershipMaps.applyRegions` takes every confirmation today. It
  has to compare the names and runs with the members that the maps hold at that
  entry, and their open runs. It refuses fewer than two if two others are there,
  a pair with a node that has been put out, and one with a keeper that is in
  another run by then.
- *The keeper's run.* Added on 2026-12-31 after the first gate review of
  RDR-027. A keeper holds backups in memory, so one that starts again has none,
  under the same name. Names alone therefore do not show that the copy exists: a
  keeper can answer, start again empty and be back in the maps before the
  confirmation reaches the log, and with one keeper the source would then retire
  what it owes with no copy anywhere. So a keeper's answer says its run, the
  confirmation names each keeper with that run, and the maps take it only if
  each named keeper is in that run at that entry. The maps keep the runs with
  the names, and a keeper whose run ends counts as silent for the backups it
  held. The order in the log decides. If the keeper's run ends before the
  confirmation, the confirmation is refused, the source goes on owing, and the
  earlier confirmed backup stays the base. If it ends after a confirmation that
  was taken, the source may have retired what it owed already. If then all
  keepers of that backup are lost, and the node too before a new backup is
  confirmed, the state is the one of a node and all its keepers lost together:
  the regions are stopped and their entities are lost. With two keepers one of
  them still has the copy, so it takes the loss of both. The owner decided on
  2026-12-31 that this later loss counts under his decision on a node and all
  its keepers ("yes, the later loss counts"). The run shows only what the log
  knows: a keeper that has failed and is not yet known to have failed still
  counts. To be tested in both orders with a keeper that starts again empty
  while the number of members stays the same, with one keeper and with two,
  following what is retired and which base is chosen, and not only which copies
  are left. Proposed here and in RDR-027. The pure logic has it since pull
  request 559 (merged on 2026-12-31, `ffe80dc99`), with limits that are named
  under "Replan of phase 3 for the owner". A small model of its own supports it
  (the model's page `keepers.md` of 2026-12-31, sha256 begins 59bedefa, not in
  this repository): without the rule an entity is lost although the log knew of
  the restart before the confirmation; with it two complete runs found no fault,
  321,660 states with one keeper and 46,080 with two, and both orders are
  reached. That model has one region and no takeover or change in the number of
  members, and checks which backup is the base, not which one a takeover picks.
- *The name of a backup.* `BackupName` is a tick and a height, and a node that
  starts again counts from the beginning. So a backup is named by the node, its
  run and that name together, wherever the log, a keeper or a takeover refers to
  one, for the node that made it and for each keeper. The first form of the pure
  logic took a node that starts again for another node with a new number, and
  had no way for one to come back. Since pull request 559 it has the run beside
  the number, as the node will have it, and an entry with which a node comes
  back. The same holds for the node that made the backup: a confirmation that
  names a run of its node which has ended is refused, also when the node is back
  in a new run. The epoch of a region catches that only where the region has
  moved on.
- *Every entry that judges a node names its run.* Agreed among the same authors
  on 2026-12-31, during the review of pull request 559. It is in
  no model. The pure logic has it as merged (`ffe80dc99`). An entry judges a
  node if what it says holds for one run only: a confirmation (the keepers and
  the node that made the backup), an entry that calls a node silent or puts it
  out, and a takeover. Each names the run that it means and does nothing to a
  later one; a confirmation and a putting out are refused once that run is over.
  Without this an entry that comes late hits a node that has come back. Two
  courses show it. They were found in the review of that pull request, in its
  state at `12488d8a`, where putting out and taking over named only the node.
  The merged logic refuses the late entry in both. First: node k is put out,
  comes back in run 1, and a repeated entry puts the live node out again.
  Second: region r of k goes to h, k is put out and comes back in run 1, h fails
  and r goes to k, and then a late entry of the first takeover gives r to x and
  takes it from the live k. The first cost time: in the worlds of the pure logic
  no entity was lost or doubled by it, but the log refused the backups of the
  live node, so its entities stopped going on, and what it owed stayed owed
  until its regions were taken over. The second is worse on real machines, and
  it is the reason why the entry of a takeover must name the run: a takeover
  counts on the lease of the dead run being over, and no lease of k's new run
  has ended. So x starts r while k still runs it, and two nodes run one region.
  The pure logic checks only who the host is by the log and cannot show that.
  The one takeover that names no run is that of a node that never opened one
  (the nineteenth decision of 2026-12-31): it names the region's epoch.
- *What the node does already* (read at `d05298e77`). An entry that calls a node
  silent names its run and the number of its beats, and `OwnershipMap.silent`
  refuses it for any other run, also when an operator sent it. A confirmation is
  in a batch of the node that made the backup, and `OwnershipMaps.apply` takes
  no batch of a run that is over; the keepers are not named at all. A takeover
  names the node and the run (`Takeover.node`, `Takeover.run`).
  `OwnershipMaps.applyTakeover` skips it while that run is open, and it has to
  name exactly the regions that the placement map has under that run
  (`PlacementMap.hostedBy`). In the second course r is under the later run of k
  by then, so the late entry is skipped. So for the takeover "refused once the
  run is over" cannot be taken by the letter in the node. A takeover there is
  only for a run that is over, and it may come when the node is back in a new
  run, for regions that the old one still has ("When a machine dies", *The right
  run*). There the rule means that a takeover takes nothing that the named run
  does not have. In the pure logic a node cannot come back while it has regions,
  so the entry of a takeover for an earlier run has nothing left to do, and is
  refused.
- *What a keeper holds.* A keeper keeps the confirmed backup, and beside it
  every later one that it has answered for, until a later one is confirmed. It
  drops a backup only when the log has confirmed a newer one and no base of the
  maps names it, or when its run is over and the maps name that run no more:
  then it drops all that it has of the run. The pure logic already keeps each
  one that may still be confirmed (`DirectNode.keep`), and has a test for the
  course below (`aKeeperKeepsEveryBackupThatMayStillBeConfirmed`). In the node
  as built a member keeps only the newest backup of an open run ("Taking over a
  dead node's entities"), and that is not enough: with backup n confirmed a
  keeper answers for n+1, receives n+2 and drops n+1, then n+1 alone is
  confirmed and the node crashes. The takeover uses the confirmed backup only,
  and nobody has it. The test for it is that course, and n+1 must be there.
  RDR-027 ("B. Reconcile on takeover") has the same rule since its erratum of
  2026-12-31, which the owner approved (commit `309721332`): a keeper's run
  keeps the last confirmed backup and every later one that it has answered for,
  and drops one only when the log confirms a newer one. Before the erratum it
  named the last confirmed backup only. Other tests from the review of RDR-027:
  a keeper that comes back is asked at once and is named again only after a
  fresh answer; when a keeper's run ends before the confirmation, the earlier
  base is unchanged.
- *How much a keeper holds.* While the log confirms nothing, a node goes on
  making a backup a second, its keepers answer for each, and none may go.
  Without a bound a keeper of a busy node would hold one more full backup each
  second until its memory is gone. The owner decided the bound on 2027-01-01
  (UTC), with four as a setting. In the first code four is fixed; it becomes a
  setting when a node first runs the keepers. A keeper is silent when it has
  left a backup unanswered for two intervals and has answered nothing of the
  node's since. The next backup names keepers that are not silent. If there are
  too few of those, the node adds the silent one that it sent something to
  longest ago. A keeper is full when it was sent four backups of the node's run
  that are newer than the last confirmed one. If one of the keepers chosen is
  full, nothing goes out while a backup that all its keepers have answered only
  waits for the log. Otherwise the newest unconfirmed backup that went to
  exactly these keepers, two or a single one, is sent again to those that have
  not answered it, or whose answer names a run that is over or that the node's
  maps do not know yet; so a later run of a
  keeper can answer for it too. Only if there is no such backup does a new one
  go to them. So of one run of the node a keeper that has applied the log as far
  as the node has holds at most, beside those that a base of the maps names, the
  confirmed backup, four more, and one for each further node that it was paired
  with, however often keepers start again and however far the node is behind the
  log. If for a time the log had only one other node, it can be one more. What
  it holds of an earlier run of the node, within the same bound, comes on top
  until the maps name that run no more. A keeper that is behind the log itself
  holds one more for each backup that was confirmed since, about one a second,
  because it drops none before its own maps show a newer one confirmed. The node
  itself holds a copy of each of its unconfirmed backups: with n other nodes at
  most n(n + 2) / 2 while the log asks for two keepers all the time, and
  n(n + 7) / 2 if for a time it had only one other node. If fewer nodes can be
  reached than the log asks for as keepers, the node waits, and reports the age
  of its last confirmed backup. While connections keep failing, that age can
  reach about a minute even while two other nodes can be reached at any moment,
  since these change (in simulated courses in which no node started again and
  the node was up to date with the log). RDR-027 has the same rule under "How
  many unconfirmed images a keeper is sent". The review of the plan also
  proposes that the keepers may drop the unconfirmed backups of a run that is
  over, since these can never be confirmed. That is not in force. It relaxes the
  rule above, by which the backups of a run that is over stay for as long as the
  maps name that run, and would need a sentence in RDR-027.
- *A refused confirmation confirms nothing.* Today a node counts its backup as
  confirmed when the keepers have answered (`Backups.kept`), and on that it
  reports that a region has arrived (`SubmitRule.regionArrivals`), which the
  maps take without looking at a confirmation
  (`OwnershipMaps.applyRegionArrival`). Both have to go by the confirmation that
  the maps have applied. So the arrival of a region names the backup that it
  rests on, by its tick, and it counts only if the confirmed backup of that run
  is at that tick or later. The maps cannot go by the confirmation in the same
  batch: batches of one run can be applied out of order, and an arrival can be
  in a batch that has none.
- *The choice* stays with the node and its own view, as in `Backups.keepers`. A
  silent keeper can be replaced for new backups. A backup that has been made
  keeps the keepers that it was made for.
- *Holding.* `Backups.keep` drops the older backup of a run as soon as a newer
  one comes (`:174-176`). That changes, so for a time a keeper holds two or more
  of one run ("What a keeper holds" above).
- *A node that comes back.* The next backup with two keepers is made at once.
  `Backups.due` goes by the interval alone today.
- *Asking.* A takeover asks the named keepers for that backup by its name, and
  for a region that has moved also its old node ("Taking over a dead node's
  entities"). Today a member that is asked for no name answers with its newest
  backup (`Backups.own`).

Two costs of this the owner has accepted ("Decisions by the owner, 2026-12-31").
Where three machines are left and one of them dies, nothing new is confirmed
until the log has put the dead node out, so an entity crosses once and then
waits. And a world with two machines left goes on with one keeper for each node.
If a node and that keeper die, the entities of the node's regions are lost, and
a further takeover is a step of the operator. Both arise only with workers
outside the log's group (RDR-027, "Workers outside the group").

Two more things follow at once from the direct handover. The pause at a crossing
no longer holds a decision. And the load on the log no longer grows with the
crossings, of which "Each machine gets a stretch of the curve" counts 340 to
1,360 a second in the big world, where 130 decisions a second are the most that
was measured. Where the limit lies is not known.

#### What stands and what does not

| Part of this document | Since 2026-12-31 |
|---|---|
| D2, D4, D7, D9 | Amended in place, by the owner's decisions of 2026-12-31 |
| D10, D16, D18 | Amended in place |
| CHOAM's behaviour, the results of phase 1, member identity, the start modes, a restart with the store kept | Stands |
| Approach; the moves, removals, arrivals and releases in "The transaction"; "The state message"; "The ownership map", except the rules on runs and batches | Superseded. The rules that take their place are in RDR-027, "Direct handover" and "B. Reconcile on takeover" |
| "Entity identifiers" | How they are made stands. The check against the map goes. For a creation that was scheduled when a backup was taken see RDR-027, "Deferred creation" |
| "The placement map" | Stands. It is the one map left |
| "What 'at most one owner' means" | The run rule is replaced |
| "The entity between proposal and decision" | Superseded. The distance limit L stays (owner, 2026-12-30). An entity stops there while its last arrival is not confirmed, and also when its next region has no live host |
| "The node's tick", batching, submitting, giving up | Stand for what goes into the log, superseded for entities |
| "View changes" | Stands |
| "Failures" | The rows on moves are replaced |
| "Restart" | Stands for the regions. No entity comes back from the maps. After a stop of all nodes a new log starts from the last complete save (owner, 2026-12-31) |
| The operator's command and entry point | Stand for regions. The lists by entity go |
| Lease, eviction, takeover | Stand. The new host goes on from the confirmed backup and the reports of all regions, with two exceptions. A region for whose confirmed backup the search finds no copy is stopped until an operator starts it again. One that never had a confirmed backup starts empty, except during a load, when it is filled from the save |
| The table of backups | Replaced |
| Many bubbles on one machine, the curve, splits and merges | Stand. "Moving a region" and "When a machine dies" lose their steps for single entities. RDR-027 proposes rules for the move of a live region and leaves splits and joins unresolved ("Failure comparison and shared rules") |
| "Saving a world", "Loading a world" | The mark and the files stand. What a part holds, what a message carries and how the parts are put together change (RDR-027, "Saves and recovery"). When a save is given up is a candidate rule. How its result is kept is proposed. The result and the files are modelled within small bounds; the list of saves and loading are not ("How a save is published") |
| "Fewer than four nodes" | A crossing counts no members. The rest stands |
| "Where transfers meet RDR-024", the state machine, the requirements | Amended in place |
| Audit, R1 to R11 | The approvals stand. R1 and R10 stay in the tree (owner, 2026-12-30) |
| Phases 0 to 2, 4 to 6 | Stand as built or planned. Phase 3 has a replan ("Replan of phase 3 for the owner") |
| Test plan | I1, I5 and I6 stand, I2 to I4 are reworded, and the scenarios are sorted anew |

#### How a handover survives a crash

Decided by the owner on 2026-12-31: in a region that runs in real time nothing
is saved for the crossing itself, and after a takeover the other regions report
what they have accepted. This is design B of RDR-027 ("B. Reconcile on
takeover"). Its design A, which saves a departure at both keepers before the
entity is sent and an arrival before it is acknowledged, was not chosen. It
stays in RDR-027 for comparison.

The source stops the entity, records it as owed, sends it, and repeats that
until a confirmed backup of the target holds the arrival. The target runs the
entity at once and hands it on only when its arrival is confirmed. After a
takeover every region tells the new host what it has accepted from the dead
node's regions, and the new host runs nothing before all have done so.

Five words and rules, which the rest of this document uses:

- *Confirmed.* A backup is confirmed when all keepers named for it have it and
  the log has recorded it. A node without keepers has no confirmed backup, so
  nothing that others owe it is forgotten, and nothing runs in a region that has
  never had one.
- *Usable.* A takeover uses the last confirmed backup of a run and no other,
  neither an older one nor a newer one that is not confirmed (RDR-027, "B.
  Reconcile on takeover").
- *The first confirmed backup.* Nothing runs, is created or is accepted in a
  region until the log has a confirmed backup that contains it (owner,
  2026-12-31; "Taking over a dead node's entities").
- *The number of a handover.* A source never runs an entity again under a number
  that it has given away. The entity can come back to it only under a higher
  one. After a takeover the new host runs its copy of an entity only if no
  report says that the entity has gone.
- *Who reports.* All regions, until a narrower rule is proven. Two cases are
  taken out: a stopped region, under the rule below, and a region that had no
  confirmed backup yet when the takeover came into the log. A report carries the
  full state of every arrival that is not confirmed, and the new host keeps that
  state with the owed entry until the arrival is confirmed. So the entity is
  still there if the node that reported it dies next.

What this costs, as it was put to the owner:

- An entity cannot cross again until its arrival is in a confirmed backup, which
  takes up to about 2 seconds. Until then it runs on, at most to the distance
  limit L. One that cruises at 31.5 units a second just gets by. One that
  sprints at 120 stands still after about 0.6 seconds.
- Entities at the border of a dead node wait there until its regions run again,
  22 seconds or more.
- A crash loses up to about a second, as today. The deaths and strikes of that
  second are forgotten. That is with keepers that answer; without them it loses
  the age of the last confirmed backup, which was put to the owner later
  ("Taking over a dead node's entities", *Backups*).
- A world that begins without a save has its regions standing until the first,
  empty backup of each is confirmed, 1 to 2 seconds. That was put to the owner
  later, with the plan for the first code.
- A takeover waits for the slowest report. On rented machines a node was up to
  24 to 34 seconds behind.

What it rests on is little. Nothing of this form is built. One small model was
searched completely within its bounds: one entity, three nodes, two handovers
and two takeovers. A second model, written independently, was run about 500,000
times at random, 43,000 of these with a takeover and three or more crossings.
None of the models is in this repository. The prototype in the test sources
(`simulation/doc/DIRECT_HANDOVER_PROTOTYPE.md`) saves before it sends and has
its own failure detector, so its runs say little about this form. Crossings
between machines were measured later (2026-12-31, "What a handover costs"). The
slowest report and a repeated takeover have not been measured.

A TLA+ model of 2026-12-31 by other authors came later and goes
further. It has deaths, two entities, a keeper that is replaced, a region that
moves between living nodes, and one that reports an unconfirmed arrival and then
fails, and it checks that no entity runs without its state. Two searches were
complete and found no fault. One had two entities, three nodes and two
takeovers, without a move of a region (775,379 states). The other had one move,
one crash and one takeover, within narrow bounds (862,416 states; "Moving a
region" has the bounds and what became of each rule for a move when it was left
out). The results are that project's, with its corrections of the same day, and
were not repeated here.

One case bears on whether a new host has to save before it runs anything. A node
dies with handovers under way, and a new host starts its regions. Then that host
and the node that had received an entity die too. In the model the entity then
runs once, at the second new host. That holds in the variant in which the first
new host saves before it starts and in the one in which it does not, and with
and without a seal on the old numbers. If neither of the two had made a backup,
the entity goes on from before the crossing. Within the limits given next, that
is evidence that no save is needed before a new host runs. RDR-027 asks for none
either ("B. Reconcile on takeover").

A second set of runs, of the same day, has fixed regions, RDR-027's new stream
at one after each takeover, reports from all regions, and keepers named through
the log. Births, late repeats, an entity that leaves again after it was taken
back, one keeper left, and a backup that is stored and not confirmed were tried
as courses with many variants, and all held. Complete within small bounds were
two entities (154,422 states), one birth (90,507), two keepers (18,129), and two
crashes with two takeovers (361,593). Random courses with up to four nodes,
three crashes and three takeovers found no fault and were not complete, 2.4 to
5.4 million states each.

Its limits: nodes fail by stopping. The regions lie in a row, and in the first
runs only those within the distance limit reported, and the numbers went on
after a takeover. Not in it are splits and joins, strict regions, strikes and
other effects, and how long anything takes. Saves have runs of their own
("Saving a world"). It says little about whether the world always goes on.

The rules are also written as code without a network or a clock, in pull
requests 557 and 559, both merged on 2026-12-31 (`d05298e77`, `ffe80dc99`). It
is called *the pure logic* below, and `simulation/doc/DIRECT_HANDOVER_LOGIC.md`
describes it. It is in the test sources and no node uses it. It covers a world
with fixed regions, and has no saves, strict regions or moves of regions. For
stopped regions it has an older rule than the one the owner chose, and no way to
start one again ("A node and both its keepers dying together"). Its random
worlds run no entity twice: four hundred with four nodes and two keepers, four
hundred with six nodes and one keeper, and twice four hundred with five nodes
and one or two keepers, in which nodes come back with nothing. In the second of
these two sets the last copy of a backup may be lost too, and confirmations may
come late. They say nothing about time, load or real machines. What the code of
the node must do besides is under "Replan of phase 3 for the owner".

A *strict* region never runs further ahead of its slowest neighbour than a fixed
amount (RDR-026). For such regions the owner took a rule as a proposal only:
effects, promises about time, the input positions and the state needed to honour
them are saved at both keepers before they are released. A successor that cannot
restore that point stops the strict progress and reports it, and a silent keeper
holds up the effects of the strict regions that it backs. There is no strict
replay across a crash. The rule is in RDR-027, "Strict execution". It is not
modelled, and nothing in this document's plan builds it.

#### A node and both its keepers dying together

Decided by the owner on 2026-12-31: the regions of the node are stopped and
reported, and their entities are lost. What the neighbours still owe these
regions is kept. This also holds where they are lost one after the other: a
keeper after a confirmation that the log took, and then the node, before a new
backup is confirmed (owner, 2026-12-31: "yes, the later loss counts"). To put
entities back from the last save of the world is a possible later addition. It
is not designed, and it would have to keep out every entity that has left the
region since that save.

The regions are not started empty. Only a region that never had a confirmed
backup is, because it has held nothing. (During a load it is filled from the
save.) A keeper that the log has put out may still run and have the copy, and no
member can tell it from one that is lost for good. So a region can be stopped
although a copy is still somewhere. Nobody sends to a stopped region.

On the same day the owner decided two things more about stopped regions: "yes,
let's go with the narrower Stop rule and operator-controlled restart".

- *What a later takeover may do without.* A stopped region cannot report, and a
  takeover of another node needs all reports. A region *r* starts after a
  takeover without the report of a stopped region *q* if r's host had applied
  the confirmation of q's last confirmed backup when r's backup was made.
  Otherwise r waits.
- *How a stopped region starts again.* Only under an operator, and from its
  confirmed base, which is its last confirmed backup. It never starts by itself,
  and never from an image that was not confirmed.

The host in the first rule is the node that made r's backup. That this node
applied the confirmation later is not enough, even if r's own backup was
confirmed after that. The reason for the rule, as this document reads it: what r
handed to q after r's backup was made came to q after q's last confirmed backup.
So it did not go on from q, because an entity waits for a confirmed backup
before it does, also inside a node. And q will not start again from an image
that has it. How the new host sees that the rule holds is under "Taking over a
dead node's entities": r's backup names the confirmed backup that q had when it
was made. That is the comparison that the owner approved later on that day, and
the rule itself is the same.

The decision replaces two things. By the first form of the rule r's backup had
to be made after its node had applied the entry that *stopped* q, so every
region with an older backup would have waited. The pure logic has that form. And
the authors had agreed that a stopped region starts by itself when its backup
turns up. Now r waits if the entry for q that is recorded in r's base is
missing, or differs from the base bound to q's stop. How often that is has not
been measured. A region that waits is reported. It goes on when q runs again
under an operator and has reported. If nobody has q's confirmed backup, that
never happens. Then r waits, and is reported, until the world is loaded from a
save, and in the first code of the node, which has no saves, for as long as that
world runs. The owner decided on 2026-12-31 to leave it so for now. A way out
for the operator is designed later. That an operator cannot start r without that
evidence is in RDR-027 ("B. Reconcile on takeover"), and this document follows
it.

A stopped region also stops the saves of the whole world. By the proposal under
"How a save is published" the log refuses every mark while a region is stopped,
or waits after a takeover for a backup of its new host, and a region that waits
for the report of a stopped one does. If nobody has the base of a stopped
region, no operator can start it, and no mark becomes complete any more. The
world runs on, but it has no planned stop with a last save, it cannot be carried
over to another format, and after a stop of all nodes it goes back to the last
complete save, from before the region was stopped. The owner decided that the
entities of that region are lost. These consequences for the rest of the world
were put to him on 2027-01-01, and he decided that a world may be saved without
such a region. How is not designed ("Replan of phase 3 for the owner").

The evidence for the narrower rule is seven complete runs of the TLA+ model
without a fault (the model's page `stopped-regions.md` of 2026-12-31, sha256
begins 7015e5cb, not in this repository). All have three regions, one entity,
one keeper, numbered handovers and the wait inside a node. Three with two nodes
lost, one takeover and one further backup had 168,566, 229,869 and 161,126
states. Two regions on one node had 85,120, two takeovers 401,222, a node up to
two entries behind the log 291,033, and two further backups 3,530,921. The rule
holds only with two conditions, and the model shows a fault without either: a
stopped region is not started from a backup later than its last confirmed one,
and entities wait for a confirmed backup inside a node too. If that wait is
taken away after the first code of the node ("Moving a region"), this rule has
to go or be checked again.

The evidence for the restart is smaller: three complete runs on the same page,
`Op0A`, `Op0C` and `Op0H`, of 584,590, 770,890 and 504,452 states, with one
entity, three regions on three nodes, one keeper, nodes at most one entry behind
and no further backup. The owner was told two of them by the counts of an
earlier form of the model, 930,571 and 707,614, and those limits; the final form
leaves out entries that the log refuses. If the log does not check the restart
entry, an old or repeated one runs an entity twice (`OpAny1`). Four complete
runs add a further backup, the entity making one step of its own. With receipts
in the confirming entry they are `Op2A`, 3,680,033 states, the entity starting
in region 1, and `Op2C`, 6,522,285, in region 2. With receipts that come at any
later time they are `OpRecA`, 3,876,199, in region 1, and `OpRecC`, 6,917,718,
in region 2. With a move of a region the restart is complete too, under one more
rule that is given below. The run of the restart with a save was not completed
and proves nothing. Not covered by any complete run are a stop together with a
save, strict regions, and two entities.

A stop while the region is moving needs one more rule, which holds in the model
and is not built. Without it the model ran an entity twice (run `OpMove2C`,
fault after 8,636,817 states; `stopped-regions.md` and rule 7 of
`region-moves.md`, sha256 begins 7a62c705): region r is on its way from one node
to another that is cut off; its old host still runs r, takes an entity e into
it, and sends the whole state of r; the log stops r, since its host is out and
nobody has its confirmed backup; the region that had handed e over is taken over
from its backup, with e in it, and starts without r's report, as the rule above
allows; the node that was cut off comes back, has read the stop, and installs
the state of r that was still on its way. No restart is in that course. The rule
proposed for it: a node throws away the state of a region that arrives after it
has read that the region is stopped, and nothing but the operator's entry makes
a stopped region run. As built the node installs a moved state only for a region
that the maps give to it in its present run, with a wait that names that sender,
run and epoch (`RegionStates.takeUp`, read at `d05298e77`). A state that comes
early is kept without such a wait, if its epoch is not below the region's
(`useful`), and is not installed before there is one. So the entry that stops a
region has to take away the region's host, its run and its wait, and then a
state on its way matches nothing. The epoch and the base stay in the maps, with
what else the restart needs ("Taking over a dead node's entities"). A stop that
leaves these three and only marks the region is not enough: the state would
still match. With the rule the model's run is complete without a fault
(10,928,511 states: three nodes, three regions, one entity, one keeper, one move
of a region, one crash, one node cut off, one stop, two takeovers or restarts in
all, nodes at most one entry behind, no further backup and no save). The stop
entry is not built, and moves of regions are not built on direct handover. With
the entity starting in region 1 it is complete too (`OpMove2A`, 6,824,292
states). The restart with a save is not complete: its run (`OpSave2C`) was
stopped at its time limit after 24.6 million states, without a fault and with
7.7 million still to look at. It proves nothing, and it is not being run again
now. The owner's decision on the stop rule is not touched by this; it concerns
later work on moves, not the first code with fixed regions.

The stop on request and the regions without a first confirmed backup were
modelled on 2026-12-31, each by itself (the model's page
`stop-and-first-backup.md`, sha256 begins ecf8642b, not in this repository). All
runs have one entity, one keeper, no move of a region and no save. In the model
a new host may ask for a stop at any time, also while somebody has the backup,
and the log may refuse for any reason. The runs of the stop have four nodes, two
regions, two crashes, nodes at most two entries behind and, unless it is said
here, no backup after the first ones. Complete and without a fault are `St1`
with one stop and two takeovers (158,437 states), `St2` with two stops
(385,271), `St3` and `StA` with one stop and three takeovers, the entity in
region 2 or 1 (245,261 and 273,944), `StImg` with one stop, two takeovers and
one further backup (3,283,613), and `ReC` and `ReA` with an operator's restart,
the entity in region 2 or 1 (427,583 each). An entity runs twice if the host
starts the region while its request is undecided (`OffLate`, and `StLate` with a
restart), and also if a second copy of a refused request still counts
(`OffTwice`, `StTwice`). So these two rules carry the safety. That everybody has
answered, and that no other run is open, prevents needless stops.

The runs of the first backup have three nodes, three regions, two crashes, two
takeovers, one further backup, nodes at most one entry behind and no stop,
unless it is said here. With the rule they are complete without a fault: `FrC`,
the entity beginning in region 2 (196,543 states); `FrB`, the entity born in
region 1, which has no backup at first (102,828); `Fr2C` with two further
backups (5,149,210); and `FrCut` with one crash and one node cut off
(5,016,994). If something runs in the region before the first confirmation, an
entity runs twice (`FrBareC`, `FrBareB`). Not covered are several entities, two
keepers, more than two nodes that fail, the two rules together, a node that is
cut off while a stop is asked for, and leases.

What the log and the backups must hold for both, and what the operator does, is
under "Taking over a dead node's entities".

A stop of all nodes ends all backups at once, because they are only in memory.
What that loses, and what has to be built for it, is under "Restart".

#### What the log's protection gave, and direct handover gives up

- *A copy of every entity that ever changed nodes, on every node.* The
  ownership map holds the snapshot of its last move. Such an entity comes back
  even if its node and both keepers die, on nodes that make no backups, and
  after a stop of all nodes that kept their stores. It comes back as it was at
  that move, which can be long ago. An entity that never changed nodes has none
  of this today either. The owner accepted on 2026-12-31 that the entities of a
  node lost together with both its keepers are lost. For a stop of all nodes he
  decided on the same day that the entities return as of the last complete save
  ("Restart"). What becomes of the entities of nodes that make no backups he has
  not decided.
- *A removal that lasts.* Once the removal of an entity that has changed nodes
  is in the log, the entity does not come back. With direct handover an entity
  whose death is in no backup is in the world again after a takeover. Today
  that is so for one that never changed nodes.
- *One answer to who has an entity.* Any node can read it in its map. With
  direct handover only the node that runs the entity knows, or the one that has
  handed it over.
- *One order for all transfers.* Every node skips an outdated move in the same
  way, and a decided transfer is on record. With direct handover the source
  decides alone and the target checks by itself, and nothing outside the two
  and their backups records the crossing.
- *A refusal of an identifier used twice.* The log finds the second use. With
  direct handover two nodes can each run an entity under one identifier until
  one of the two meets the other.
- *A save mark that cuts the world cleanly.* See "Saving a world".
- *Recovery without rules of our own.* Repeating, answering and recovering a
  handover is now this repository's work. For that reason, among others,
  Alternative 1 was rejected under D2. The wording of D2 of 2026-12-31 says how
  far it goes.

#### Until it is built

The nodes built so far transfer through the log, in `format` 6. One world never
uses both ways. The batches and the backups change, so `format` goes up, and
that is a full stop and a new world (choice 15). A running world is carried over
only by a save (owner, 2026-12-31): it is stopped with a last save, which the
old build puts together, and the new world starts from it ("Loading a world").
No code changes with this amendment.

### Technical Design

#### Who does what

| Question | Answered by |
|---|---|
| Which bubble should own this entity? | The partition cell that contains it (RDR-018, RDR-024) |
| Which node hosts that bubble? | The placement map (proposed under D15) |
| Which nodes are alive? | Fireflies |
| Has the entity moved, and in what order did moves happen? | CHOAM's log |
| Who owns it, on this node's knowledge? | The ownership map |

Amended on 2026-12-31 (D4): the last two rows now read:

| Question | Answered by |
|---|---|
| Has the entity crossed? | The node that hosts the region it leaves (RDR-027, "Direct handover") |
| In what order did regions change hosts? | CHOAM's log |
| Who runs the entity? | The host of the region that holds it, by the run rule |

#### The transaction

One batch is one CHOAM transaction. A new `ownership.proto` in the `grpc`
module defines it. Since `format` 4 moves name regions and epochs, and other
things below have changed too: see "What the rules by region replace".

Amended on 2026-12-31 (D4): `moves`, `removals`, `arrivals` and `releases`
leave the batch, and the snapshots with them. The rest stays, and so do the
entries for regions, takeovers and silent nodes. The text on moves, arrived
entries, releases and snapshots below holds for `format` 6 and before. That a
state which never arrives is settled in the log is superseded too: the source
owes the entity until its arrival is confirmed.

The batch gains three things for this, and two entries on the result of a save
mark with the names of its holders ("How a save is published"). The three are
the entry that stops a region, the entry that starts a stopped region again, and
a number that is new with each world, in the batch with its seed. Beside them a
confirmation names the keepers with their runs, and the arrival of a region
names the tick of the backup that it rests on ("Direct handover"). The first
names the region, its epoch, the backup from which it could still start, and the
runs that have answered that they have no copy; the host that asks is named by
the run of the batch itself. The second names the region, its epoch, that backup
and the new host. The log refuses either if the epoch or the backup has changed
("Taking over a dead node's entities"). The number is the identity of the world,
as RDR-027 has it ("Saves and recovery"): a random UUID in the first entry of
the new log. In the code that is the batch with the seed. The UUID comes from a
source of its own and not from the seed of the node, and the maps and the
checkpoint keep it. The plan for the first code and its review have the
identifier of the seeding batch in its place; the UUID holds ("Replan of phase 3
for the owner"). The digest that `loads` holds now does not serve for it. It is
the checksum of the save, so two loads of one save have the same.

| Field | Meaning |
|---|---|
| `format` | The version of the batch format and of the rules that apply it |
| `node`, `run`, `sequence` | The batch identifier. `node` is the *member digest*, the digest in the member's identifier, by which Delos names it; it survives a restart (D17). `run` is a random value chosen when the node starts; `sequence` counts batches in that run. Batch 0 holds no moves and *opens* the run |
| `padding` | In batch 0 only: whether the node is a padding member, one that hosts no bubbles (D9) |
| `placement` | A list of placement entries: the seed, in a batch 0, or the changes of a reassignment. Empty in every other batch |
| `view_id`, `tick` | The Fireflies view and the source's tick. For logs and reports; no rule reads them |
| `moves` | A list of moves |
| `removals` | A list of removals |
| `arrivals` | A list of entries that say *arrived*: the sender owns the entity and has its state |
| `releases` | A list of entries that say *release*: nobody will send the state of the entity any more |
| `loads` | In a batch 0 with a seed only: the save that the regions of the seed are filled from, named by its digest (since `format` 6). None if the world begins empty. See "Loading a world" |
| `mark` | What the batch says about the whole world (since `format` 6; `format` 5 had a yes or no, `save`): nothing, *save*, *stop* (a last save, after which no entity runs) or *go on*. None in a batch 0. See "Saving a world" |
| `seen` | The height of the last applied block in the copy of the maps from which the node filled the batch. Rule 5 reads it |

A *move* holds the entity identifier, the *ownership version* the source
believes is current, the source and target nodes, the target bubble as the
placement map names it, and the entity's *snapshot*: position, velocity, type,
sensing radius, the bucket it was added in, its behaviour memory, and its content
with the content's kind (none, a string or an `EntityType`). These are the fields
of `TransactionState.SerializedSnapshot` (`:162-185`) that the move does not
already hold, less `epoch` and `timestamp`, which are not carried. Content is at
most 4096 bytes of UTF-8. An entity whose content is larger, or of a class with
no kind, cannot be transferred. A *removal* holds the
entity identifier and version. The owner submits it when an entity that is in
the map leaves the world.

A move made by an operator's reassignment also holds `source_run`: the current
run of the lost node, as the submitter's map shows it when the command starts.
For a node that never opened a run the field is present and empty, and matches
only as long as the map has no run for that node.

An *arrived* entry and a *release* entry each hold the entity identifier and the
*handover version*, the version that the move produced whose state is awaited.
A release that an operator's command submits also holds the `source_run` of the
lost node. The two lists are new since 2026-12-27, so `format` goes up by one.

**A snapshot travels in the transaction, and the final state beside it.** The
snapshot in the batch is as old as the proposal. It is the fallback, used when
the source crashed before it sent the final state, or is lost. The final state
is not in the log, since it exists only after the decision. A state that never
arrives is settled by a release in the log, never by a timer. The price is log
size. A snapshot has about 20 small fields; its encoded size has not been
measured, and at 300 bytes 1,000 moves are 300 KB. CHOAM takes 2 MB from one
member per round by default (`Parameters.java:562`), and 64 KiB transactions at
400 a second passed. A batch is cut at a size limit well below 2 MB, and the
rest goes into the next batch.

#### The state message

Superseded on 2026-12-31 (D4); see RDR-027, "Direct handover". The message no
longer follows a decision. It hands the entity over. What stands: it can be
lost, late or repeated, the receiver knows the sender by its TLS identity, and
no timer gives the entity back to the source. A receipt does not end what the
source owes. Only a confirmed backup of the target does.

When the source applies the move, it stops the entity and sends its current
state to the owner that its map names. The message holds the entity identifier,
the handover version, and the fields of a snapshot or the mark "removed" (see
"The entity between proposal and decision").

- The source keeps the state and sends it again until its map no longer waits
  for it. If the entity is reassigned meanwhile, the state goes to the new
  owner. If the entity is reassigned to the source itself, the state that it
  holds is the one it starts from.
- The message can come before the receiver has applied the decision. The
  receiver keeps it and uses it once its map names the receiver as the owner and
  waits for that handover version. A message for an older version than the map
  waits for is dropped.
- It is used only if the sender's TLS identity is that of the node that owes the
  state by the receiver's map.
- When the receiver has taken up a state other than "removed", it puts an
  arrived entry into its next batch, whether or not it runs the entity yet. For
  a state "removed" it submits the removal and no arrived entry. When the
  arrival, or the removal, is applied, the wait ends and the source drops the
  state.

Losing, repeating or delaying the message cannot change who owns the entity. It
can only make the entity wait. Whether messages are batched per target and tick
or sent at once is not decided.

Amended on 2026-12-28: the node takes waiting messages in together and
keeps the newest of each entity from each sender; it does not queue one per
message (`OwnershipNode`).

#### The ownership map

Superseded on 2026-12-31 (D4): no map of entities is kept. What stays is what
the log decides about runs and batches: rule 1, rule 4, the last confirmed
backup of a run, and that the rules read no clock, view, store or message. Rules
2, 3 and 5, the wait of an entity with its table, the snapshots and the
tombstones go. The wait of a region stays ("Moving a region"). The three rows in
bold guard against a second runner. With direct handover that is the work of the
rules in RDR-027, "Direct handover" and "B. Reconcile on takeover".

For each entity that was ever moved, the map holds the owning node, the bubble,
the version, the node that created it, the last snapshot from the log and the
*wait*. The wait names the node that owes the entity's state and the handover
version; it is empty when nothing is owed. It is part of the map's bytes, and so
of the checkpoint. For an entity that was removed it holds a *tombstone*: the
identifier, the version, the creator and the height of the block with the
removal. For each node it holds the current run, the padding mark from the batch
0 of that run, which batches of the run have been applied and their `seen`, and
the runs that are closed. Applying a batch follows fixed rules:

1. If the batch was applied before, or its run is closed, ignore it. If it opens
   a run, close the node's current run, make this one current and record its
   padding mark. Any other batch counts only if its run is the current one. Then
   apply its placement entries, by the rules under "The placement map", then its
   arrivals and its releases, by the table below. An opening changes no wait.
2. For each move, compare the version with the map. An entity that is not in the
   map has version 0 and belongs to the node that created it. That is the source
   of its first move, and the new entry records it as the creator. If the
   version matches, the source is the owner, the target node hosts the target
   bubble in the placement map and has no padding mark, and a `source_run` in
   the move is still the source's current run, set the new owner and bubble,
   store the snapshot and add one to the version. If not, skip the move. A move
   without `source_run`, which is the owner's own, is skipped as well while the
   entity's wait is not empty. The table says what an applied move does to the
   wait.
3. For each removal, check that the version matches and that the batch comes
   from the owner, then replace the entry by a tombstone with the version one
   higher. The wait goes with the entry. A tombstone has no owner, so rule 2
   skips every later move of the entity.
4. Record the batch as applied.
5. Drop a tombstone when the current run of its creator has applied all its
   batches up to one whose `seen` is at or above the height of the removal.

| Event applied | Effect on the wait |
|---|---|
| A move by the owner to another node, nothing awaited | Set to the source and the new version |
| A move by the owner to itself, a withdrawal included, nothing awaited | Stays empty |
| **Any move by the owner while the state is awaited, to itself included** | The move is skipped. An arrival in the same batch counts first |
| **A move of a lost node's entity by an operator** | Kept as it is, with its handover version; if it was empty it stays empty |
| Arrived, from the current owner in its current run, naming the handover version | Cleared |
| Release, from the node that owes the state in its current run, naming the handover version | Cleared. The owner starts from the snapshot in the map |
| Release by the operator's command, naming the handover version, if `source_run` is still the current run of the node that owes the state | The same |
| A removal by the owner | Cleared with the entry |
| **A batch that opens a run** | None |

The three rows in bold are there for safety. In a TLA+ model of this design two
nodes run one entity when any of them is changed ("Decide first, hand over
last"):

- An owner can propose a move of an entity that it does not have yet, one that
  is frozen for placement. A move to itself would end the wait while the source
  still runs the entity. This needs no crash.
- The lost owner may have been waiting for a source that lags and still runs the
  entity, so a reassignment must not end the wait.
- A late opening of an older run can close the run of a source that is alive and
  still has the entity, so an opening must not end it either.

The rules read only the two maps, the batch and the height of its block: no
clock, no Fireflies view, no entity store, and not whether a state message
arrived. That keeps the maps equal, and it also keeps checkpoints equal. The
committee signs the block that names a checkpoint, so every member has to write
the same bytes; entries are written in sorted order.

The map holds the snapshot because of a node that joins through a checkpoint. It
finds that it owns an entity whose batch is no longer in the log, and without a
snapshot it could not run it. The map therefore grows with the number of living
entities that have changed nodes, and shrinks when their tombstones are dropped.

A tombstone keeps a late move from reviving the entity. Without an entry the
version would read 0 again, and a move at version 0 would succeed. Only the
creator ever proposes one, unless an identifier repeats, because every other node
learned of the entity from a move that had been applied. That is why rule 5 looks at the creator alone. Once
it is satisfied, each batch that the creator filled before it applied the
removal has been applied or belongs to a closed run, and rule 1 ignores any
repeat of it. A later batch does not name the entity. This accounts for the
creator's moves only. A second node that made the same identifier has a
version-0 move of its own, and nothing waits for it: if it was submitted before
that node saw the removal and is decided after the tombstone is dropped, it is
applied and its target runs the entity. The limit is accepted. A creator that
has nothing to send submits an empty batch when a tombstone of its entities
waits for it and no batch on its way will release it: none of its undecided
batches, and none that the log has decided above a sequence it has not yet
decided, has a `seen` at or above the height of that removal. If the creator never comes back its tombstones stay. Later
removals add to them, but there is at most one for each entity that it created.

Rule 1 looks redundant next to the version. It is needed once a tombstone is
dropped, against a repeated copy of the first move. The identifiers cost little,
because a node repeats a batch until it is applied: the current run is one
number with the `seen` of that batch and a few exceptions above it with theirs,
and a closed run is one value.

Closing runs covers a crash. A batch that a node submitted before it crashed
can still be waiting in a committee member's queue when the node is back. The
restarted node does not know of it and would run an entity that this batch then
gives to the target. Once the new run is open, the old batch has no effect. A
reassignment is submitted by another node, whose run stays open, so rule 1 does
not stop it; the check of `source_run` in rule 2 does, once the lost node has
opened a new run. If a late opening of an older run closes the run of a live
node, that node sees it in the log, stops running every entity, as it would
have after a crash, and opens a new run. It runs entities again once the batch
that opens the new run has been applied, by the run rule and from its own
memory, which it has kept. The moves and removals of its unapplied batches are
proposed again in a batch of the new run, except those that the node has given
up (see "What the node gives up"). A move that cannot be proposed then is
dropped and the entity runs again. A withdrawal is dropped too, and a
reassignment's contents are computed again. A node whose run is not open,
because its batch 0 is not applied yet or a late opening has closed it, refuses
every removal asked of it and counts the refusal; it holds none. The caller
keeps the entity and asks again once the run rule allows it. A removal that the
node had taken up while its run was open, in a batch not yet applied or held at
the limit or cut for size, is not refused: unless it is given up, it goes into
a batch of the new run.

#### Entity identifiers

Amended on 2026-12-31 (D4): how a node makes identifiers stands. The log no
longer sees an identifier, so it neither records a creator nor refuses a second
use. A node refuses an identifier that it holds itself, for an entity that it
has or has handed over and still owes. What a target does when an entity
arrives under an identifier that it already has for another one is not designed
yet. The passages below on the map, version 0 and tombstones are superseded.

Creating an entity needs no transaction. Until its first move the entity belongs
to the node that created it, no other node knows of it, and it is in no map. The
map learns of it, and of its creator, from that move.

The maps are keyed by the entity identifier, so it has to be unique across
nodes and across restarts of one node (D18). The older identifiers made in
`src/main` are not:

| Made by | Form | Why it repeats |
|---|---|---|
| `entity/StringEntityIDGenerator.java:29` | A prefix and a counter | Each process counts from 0 |
| Counted names in `distributed/grid/GridMultiBubbleSimulation.java:529`, `bubble/EntityPopulationManager.java:111`, `viz/EntityVisualizationServer.java:491-539`, `examples/TwoNodeExample.java:414`, `examples/benchmarks/SimpleCapacityNode.java:160`, `SimpleMigrationNode.java:110` | `"entity-" + i` and the like, in the last one hashed to a UUID | The same |
| `viz/PredatorPreyGridSimulation.java:1625`, `behavior/Offspring.java:44` | A UUID drawn from a seed, or mixed from the seed, the parent and the tick | Two nodes with one seed draw the same values |
| `entity/DistributedIDGenerator.java:39-62`, no user in `src/main` | A 16-bit node prefix and a counter | The counter starts again at a restart, and somebody has to hand out the prefixes |

A node of a cluster with a log therefore *mints* (makes itself) the identifier
of every entity that it creates, a newborn included. No caller, saved world or
seed supplies the identifier of an entity that such a node creates; seeded
identifiers are for runs in a single process (owner, 2026-12-24). The
identifier is a random UUID of version 7 of RFC 9562 (the standard that defines
UUIDs), made by java-uuid-generator's time-based epoch generator (see "Who
mints an entity identifier" for what he said and what is read from it); its
first 48 bits are the minting time, so identifiers sort by it, as far as the
nodes' clocks agree, and those one node mints within a millisecond follow one
another. The generator draws from a secure random source when its clock reads
another millisecond than at the identifier before, and until then adds one for
each identifier. Two nodes are very unlikely to make the same identifier,
because each draws 73 random bits of its own in every millisecond in which it
mints. A clock reading below 0, or of 2^48 milliseconds or more, does not fit
version 7's time field and is refused. A simulation in a single process keeps
the identifiers it has.

One exception (owner, 2026-12-29, with the design of saves): a world that begins
from a save keeps the identifiers of its entities. An identifier used again is a
danger as long as some node still holds a state, a removal or a late message of
its earlier life. So a save is loaded only into a new cluster: its log is empty,
all its nodes start without stores, and it happens once, before any entity runs.
The versions begin at 0 again. The log records which save it was, and a node that
is given another one, or a world that runs already, refuses ("Loading a world").

A plain counter under the node's member identity is not used, because the maps
keep no highest identifier for a restarted node to go on from: an entity that
never moved is in no map, and of a removed one nothing is left once its
tombstone is dropped. The maps do keep each node's closed runs, which could
qualify a counter; it was not chosen (owner, 2026-12-24).

PR 468 (merged `7d46b23d3`) built the creation path, `CreatedEntities` in
`consensus/ownership`. No node calls it yet; phase 3 wires it in. It takes no
identifier for a new entity, and of what decides an identifier, code outside
its package can choose only the clock. Phase 3 is to take from it the
identifier of every new entity of a node with a log, also where code makes one
today: `behavior/Offspring`, `viz/EntityVisualizationServer` and the examples
in the table above. Two runs of such a cluster with one seed therefore name
their entities differently. Tests of a phase 3 node outside that package need a
factory in that package's test sources to seed the names.

If an identifier repeats all the same, the second entity is rejected. The
creation path refuses an identifier that the node's ownership map holds, a
tombstone included. It also refuses one that the node still holds for another
entity it created. The node holds one, in memory, from creation. Phase 3 is to
let it go when the node deletes that entity, never moved, or learns that it has
been removed; a restarted node holds none. A first move of an entity that the
map already holds has version 0 and is skipped by rule 2; if its source is not
the recorded creator, the identifier repeats. A node that finds an entity of
its own, never moved, in the map under another creator, or a tombstone in its
place, stops running it for good, also after the tombstone is dropped: it keeps
the set of identifiers it has rejected. The refusals are reported to the
operator with the identifier and both nodes.

The log does not check who made an identifier, and an entity store accepts any
string. Suppose a node uses an identifier it did not mint, and so one is used
twice. A batch from the first use may still be undecided when the second entity
arrives at the node that sent it. If it names that entity's version, it can
remove the second entity, or move it with the first one's state. And if both
uses leave the same map entry across a checkpoint restore, the node cannot tell
them apart.

An identifier is not a secret: it shows when it was minted, and one tells the
others that its node minted in the same millisecond, so nothing may rely on an
identifier being unguessable (owner accepted, 2026-12-24).

#### The placement map

Amended on 2026-12-31 (D4): this map stands, with the epochs and waits of
regions added on 2026-12-29. "Ownership map" below names the map that goes.

For each bubble the placement map holds its identifier, its cell and the node
that hosts it. It is computed from the log like the ownership map, and a
checkpoint holds both. It is not the ownership resolver: the resolver's answer
changes with the view, nothing moves bubbles to match it (RDR-020:232-238), and
it counts padding members like any other.

- *Seed.* A node that forms the genesis and is not padding puts a seed into
  its batch 0, with one entry for each bubble of the world. It gets the node of
  each bubble from `FirefliesBubbleOwnershipResolver`, which it gives the
  genesis members without the padding members. The map takes the first seed in
  the log and ignores every later one. A node then builds the bubbles that are
  placed on it, with the identifiers from the entries, because
  `TetreeBubbleGrid` gives each new bubble a random one (`:178`, `:421`).
- *Check.* The seed leaves out padding members by the deployment's list, and the
  mark in the map shows what each node says of itself. The two are compared when
  a seed is applied and when a batch 0 is, since either can come first, and
  after a checkpoint is restored. If a bubble is placed on a node with the mark,
  every node reports it and no node runs the bubble. The deployment corrects its
  list, or that node's setting, and starts again.
- *Change.* A view change does nothing to the map. The only change that this RDR
  makes is the one in an operator's reassignment, where the entry also holds the
  lost node and its `source_run`. It is skipped if that run has changed, if the
  bubble is no longer placed on the lost node, or if the receiving node is a
  padding member or has no open run. These rules read no view; the command does,
  when it starts and again immediately before its first batch. Every other
  change belongs to the RDR on bubble placement (D12).
- *A seed with direct handover* (2026-12-31, for the first code of the node).
  Each region that is seeded begins with a wait of its own kind, *no backup
  yet*, which its arrival ends. Until then nothing runs in it ("Taking over a
  dead node's entities"). The batch with the seed also gives the world its
  identity.
- *Accepted on 2026-12-29, not built.* A seed that gives each node a stretch of
  the space-filling curve instead of hashed cells, and moves of whole regions:
  see "Many bubbles on one machine".
- *Lookup.* The node for a position is the one in the entry whose cell
  contains the position. A split refines a cell (RDR-018), so its bubbles stay
  on the node of the entry. Nothing here merges bubbles of two nodes.

The seed is a transaction and not part of the genesis block. CHOAM can carry
transactions there (`Parameters.java:445`), but the members do not certify them:
the block's header hashes the initial view only
(`support/BlockBuilders.java:138-147`), the signatures cover the header
(`ViewContext.java:218`), and Delos's helper signs such transactions with a new
key at each call (`support/BlockBuilders.java:231-240`). Two members could hold
different seeds. The header of an ordinary block hashes its transactions
(`support/BlockProducerImpl.java:116-127`). This was read and not run.

Amended on 2026-12-28 for Delos 0.5.5: a group's founding holds a digest of the
settings and genesis data, and a founder whose own differ takes no part (Delos
ADR-0020), so the reason given here is 0.5.1's. The seed stays a transaction.

#### What "at most one owner" means

Amended on 2026-12-31 (D4). The run rule is now:

- **A node runs an entity only if the placement map gives it the region that
  holds the entity and it has taken up that region's state; only if that state
  holds the entity as present, and neither as handed over nor as dead; and, in
  a world with a log, only while its maps record its own run as current and its
  lease lasts.**

Four more conditions come from the form that the owner chose:

- *After a takeover* the new host runs nothing of the dead node's regions before
  every region has reported that has to ("How a handover survives a crash", *Who
  reports*). Then it runs an entity of its copy only if no report says that the
  entity has gone.
- *Before the first confirmed backup* of a region nothing runs, is created or is
  accepted in it.
- *An entity that has just arrived* runs at once. While its arrival is not
  confirmed it is not handed on, and it stands still at the distance limit L.
- *The lease* is checked again after a pause and before anything is published.
  As built the node reads it at the start of a tick and when it applies a batch
  (`OwnershipNode.look`), and does not read it again before it sends. The text
  under "Taking over a dead node's entities" asks for that second check already.

The source stops the entity before it sends it, and never runs it again under
that number. The two exceptions below stay: an operator who evicts a node that
still runs, and two processes on copies of one identity directory. The second is
a condition for whoever starts nodes: never two processes with one identity on
two machines ("Replan of phase 3 for the owner"). The rule in bold below, and
"frozen for placement", are superseded. What *run* means stands. The rest of the
text below describes the path through the log.

The log's order is the decision. Two nodes apply the same block at different
moments, so "the owner now" has no meaning across nodes by itself. The rule is
local, and it gives the guarantee that matters:

- **A node runs an entity only if its own map names it as owner, or the entity
  is not in the map and this node created it and has not rejected it; only if
  its map does not wait for the entity's state, or this node has the state for
  that handover version, received or still held as its source; only if no
  removal of the entity at its current version waits, in one of its own
  undecided batches or held, and the entity does not stand at the distance limit
  with an undecided move; and only if the placement map gives the entity's
  bubble to this node, which has no padding mark there; and, in a world with a
  log, only while its map records its own run as current and, once the takeover
  is built, while its lease lasts.**

The second to fifth conditions apply in a world with a log. In one
without, nothing is transferred, and a node runs the entities of the bubbles
that its configuration gives it (see "Fewer than four nodes").

The *entity's bubble* in the fourth condition is the placement entry whose cell
covers the cell of the bubble that holds the entity. The entity's own position
does not count. The ownership map can name another bubble for an entity the node
holds, since a node moves entities between its own bubbles without the log; the
run rule goes by the holding bubble. An entity that has left its cell and is not
proposed, because of back-pressure, too few members or an absent target, goes on
running. The bubbles that a split makes lie inside the cell of the entry and
resolve to it. A node of phase 3 neither splits nor collapses a bubble; the RDR
on splits and merges (D14) has to keep this rule, and so does a split inside a
region. For a bubble that covers several regions, "Splits and merges inside one
machine" says which region counts.

*Run* means that the node computes behaviour, moves the entity, or lets anything
act on it. The source stops running the entity before it sends the state, and
the target starts only with that state or after a release. A release comes from
a source that no longer has the entity, or from an operator who says that the
source has stopped. So no two nodes run the entity at once, whichever of them
applies the block first. The rule fails in two cases. An operator reassigns the
entities of a node that is cut off and still running, or releases the states it
owes (see "Reassigning a lost node's entities"), or two processes run on copies
of one identity directory (see "Failures").

A node that owns an entity which it holds in a bubble placed on another node
keeps it frozen and proposes it to the target bubble named below. The entity is *frozen for placement*. This
happens after a reassignment only. A node that comes back after one may host no
bubble that could hold the entity. It keeps such entities in a list of its own,
built from the snapshots in the map and from its own stores, which hold those
that never moved, and proposes them from there. The target bubble is the entry
that the ownership map names for the entity or, if it never moved, the entry
that covers the bubble that held it; the target node is the one on which that
entry is placed. That node can be the source itself, when the bubble the map
names is still its own: it then proposes a move to itself, which builds the
entity again in that bubble and needs no four members.

#### The entity between proposal and decision

Superseded on 2026-12-31 (D4): an entity has no proposal and no decision. The
source runs it up to the crossing and stops it there.

- *L stays*, as one limit for the whole world, from the smallest leaf (owner,
  2026-12-30). An entity whose own arrival is not confirmed runs on up to L
  beyond its leaf and then stands still.
- *No live host.* An entity whose next region has no live host waits at the
  boundary, at the latest at L beyond it. So does one whose next region is
  stopped or has no confirmed backup yet; the maps show both. This changes what
  holds today. As built such an entity is not proposed (`SubmitRule` counts the
  target as absent), and `RunRule` stops an entity at the limit only while a
  move of it is undecided. So it runs on without the limit, as the last sentence
  under "Distance limit" says. That sentence is superseded.
- *A bound on what is owed.* What a region owes is bounded in bytes, and the
  bound is checked before a departure. Beyond it entities stay on their own side
  of the margin.
- *Handed over, and the target is down.* The entity stands until the region has
  a new host. If the region is stopped, it stands until an operator has started
  the region again ("Taking over a dead node's entities").
- *Removals.* The node that runs an entity removes it at once, whether it has
  changed nodes or not. Nothing is frozen for it. An entity that has been handed
  over is no longer the source's to remove. A request to remove it follows it as
  a numbered record (RDR-027, "Direct handover").
  The first node code removes residents only, by a call on the region's own
  node. A region that still owes the entity names the region it is owed to. That
  answer reports no removal, and the caller tries again at that region's node,
  which may be another machine. A removal is done once a region has reported it
  and a backup of that region made afterwards is confirmed under the same epoch.
  The first node code cannot tell the caller yet when that is. If the region is
  taken over before, the entity may be back and the caller tries again. That an
  entity is not found proves no removal. A repeated call does not say whether an
  earlier one removed the entity, so a caller that has lost the answer may give
  up; it then reports "not found", and the entity may still be alive. Removals
  over the network need an identity and a saved outcome first. The caller must
  never use an entity ID again; a repeated removal is harmless only on that
  condition. A request that follows the entity as a numbered record comes with
  removals over the network.
- *The table of pauses* is that of the path through the log.

The text below describes the path through the log.

The source goes on running the entity. Its behaviour is computed, it moves, and
other entities can act on it. The snapshot in the batch ages meanwhile, and the
state message after the decision carries what has changed. If the log skips the
move, the source has never stopped, and nothing has to be undone.

*Distance limit.* An entity with an undecided move may run at most a distance L
beyond its leaf. If its next step would pass L, it stands still until the
decision. RDR-024 needs the largest sensing radius plus the slack of both
bubbles to stay below the clearance of the smaller leaf (see "Per tick: batching
and back-pressure" for slack and clearance). With equal slack on both sides, L
has to be below half of the clearance less the largest sensing radius. For
leaves with an edge of 512 and a radius of 147 that is about 74 units. An entity
at the cruising speed of the demo, 31.5 units a second, covers that in 2.3
seconds; a hunter's sprint, 120.75, in 0.6. Whether L is computed from the
smallest leaf in the world or from the two leaves concerned is not decided.
Entities that have crossed and cannot be proposed (back-pressure, too few
members, an absent target) run without this limit, as before.

*One move at a time.* An entity has at most one undecided move, apart from the
withdrawal of it. An owner does not propose a move of an entity whose state it
still waits for. The map skips such a move in any case.

*Removals.* An undecided removal freezes the entity at its owner. A *frozen*
entity stays in the store, but its behaviour is not computed, its position does
not change, and any effect on it is refused. The owner deletes it from its store
when it applies the removal. If the removal is skipped, because an operator's
reassignment came first, the entity belongs to its new owner. An entity that
never moved is in no map and no batch, and leaves the world without the log.

If an entity is removed, by a predator for instance, while its move is
undecided, the source stops it and holds the removal. If the move is skipped,
the source submits the removal. If the move is applied, the state that the
source sends says "removed", and the target submits the removal. The target
records no arrival of its own for that entity, because the removal ends the
wait. With a separate arrival, a crash of the target between the two would bring
the entity back from the snapshot. If the source crashes before the removal
or the state "removed" has got out, the entity comes back from the snapshot; a
removal that was not yet in the log was lost with a crash before this amendment
too.

*After the decision.* The entity stands still from the block that the source
applies until the target has the state. The source's crash in that time is the
weak spot of this order: the entity then waits for the source's release or for
an operator (see "Failures"). Nothing is lost but what happened since the
proposal.

The pause was simulated, not measured, with 8 nodes, leaves of 512 and L at 74.
"Before" is the design that froze the entity at the proposal.

| Speed | Decision | Mean pause before | Mean pause now |
|---|---|---|---|
| Cruising | 1.1 s | 1.22 s | 0.08 s |
| Cruising | 3 s | 3.13 s | 0.55 s |
| Prey, always sprinting | 1.1 s | 1.21 s | 0.36 s |
| Hunter, always sprinting | 1.1 s | 1.21 s | 0.48 s |
| Hunter, always sprinting | 3 s | 3.12 s | 2.09 s |

While a dead member is still on the committee a decision takes about ten seconds
(E2), so most crossing entities then reach the limit and stand still.

Amended on 2026-12-28 for Delos 0.5.5: the ten seconds is 0.5.1's and was not
re-measured with four members (see "What a decision costs").

#### The node's tick

A node holds the set of bubbles that the placement map gives it: none, one or
many. The repository has no such node. `DistributedBubbleNode` holds one
`final EnhancedBubble` (`distributed/network/DistributedBubbleNode.java:31`),
and its `processTick` (`:113-119`) drives the old migration, delivers messages
and computes no behaviour. The order below follows
`PredatorPreyGridSimulation.tick()` (`viz/PredatorPreyGridSimulation.java:765`),
one of several ticks that compute behaviour, in one process that holds the whole
world.

Amended on 2026-12-31 (D4): the tick stands, with these changes. At its start
the node carries out what the applied batches change about its regions, and
takes in the entities that have arrived. In step 3 an entity that left for a
region of another node is handed over and enters no batch, and a removal
deletes the entity at once. In step 4 the node submits a batch when it has
something about regions, runs, backups or saves to say, or when its lease has
to be renewed, and it repeats the handovers that are not answered.

The node has one tick for all its bubbles. A `RealTimeController` of its own
drives it, since the node may host no bubble to borrow one from. At its start
the tick takes one copy of the two maps, with the height of the last applied
block, and the reports of the batches applied since the last tick (see "Where
transfers meet RDR-024"), carries out their effects on the entity stores and on
the set of bubbles, and reads no other maps. It also stops the entities whose
move has been applied and keeps their states for sending, takes the states that
have been received, and starts the entities that the run rule now allows. Each
step ends for every bubble before the next begins:

1. Snapshot, advertise and send, as in RDR-024, among the bubbles of this node.
2. Sense: behaviour is computed for the entities that the node runs.
3. Apply (the *apply phase*): positions and velocities are written. An entity
   that left its cell for another bubble of this node moves there. One that left
   for a bubble of another node goes on running and enters the batch, but only
   in a world with a log and four members. One with an undecided move whose next
   step would pass the distance limit stays where it is. Births and removals
   happen in this step too; the behaviours ask for them (`Perception.intend`,
   `behavior/Perception.java:244`). A removal of an entity that is in the map
   freezes it and enters the batch, and the node deletes it when the removal has
   been applied. Only an entity that never moved is deleted at once.
4. The node submits the batch, if it filled one, with the arrived and release
   entries that are due, and sends the states that it owes.

RDR-024's code supplies steps 1 and 2: `BubbleSnapshot`, `Perception`,
`EntityBehavior`, `GhostRule`, and `BubbleExchange` with its in-process
implementation. The demo's `tick()` gives the order of the phases and cannot be
used for a node: its phase methods are private, they work on one grid with every
bubble of the world, and three of its nine phases (resolve, remove, birth) are
the demo's own rules. The node's tick has no topology phase, because D14 leaves
splits and merges in a cluster to their own RDR.

#### Per tick: batching and back-pressure

Superseded on 2026-12-31 (D4) for crossings, removals, arrived entries and
releases: none of them is in a batch, so the limit on undecided batches holds
up no entity. The bound on what a region owes takes its place ("The entity
between proposal and decision"). What stands: at most one new batch per tick,
the leaf slack, the small distance beyond the face, and that no second limiter
is added to CHOAM's.

- A node fills at most one new batch per tick, at the end of the apply phase. It
  holds the crossings and removals of the tick, entities that are frozen for
  placement and in no undecided batch, arrived and release entries, and the
  entries, moves and releases of a reassignment that the node was told to make.
  At the limit below, arrived and release entries wait like the rest, and the
  sources hold their states longer. An undecided batch that is
  submitted again, a withdrawal and the batch that opens a run are not counted.
  A tick with nothing to put into a batch fills none, except when a tombstone
  waits for the node and no undecided batch will release it (rule 5). An entity
  frozen for placement calls for a batch only when the node may propose it now.
- With a decision at 40 to 140 ticks, a node with crossings in every tick has
  that many batches undecided. A limit on undecided batches, set from the phase
  1 measurement, keeps this bounded. At the limit a node makes no new batch. A removal
  asked for then is held, its entity stays frozen, and it goes into the first
  batch made after it.
  Entities that have crossed keep running at the source outside their cell and
  enter a later batch. RDR-024 allows for that with the *leaf slack*, the
  largest distance of an owned entity from its leaf, while the slack is small.
  Once sensing radius and slack together reach the clearance of a leaf (its cube
  edge divided by the square root of 3), bubbles whose leaves do not touch can
  miss each other's entities. The simulation counts that case (bead
  `Luciferase-dfwrc`) and does not refuse it. Entities frozen for placement stay
  frozen at the limit and go into the first batch that is made after it.
- An entity whose crossing would only just count is not proposed: it has to be
  a small distance beyond the face. Otherwise an entity that hovers at a face
  pauses again and again.
- CHOAM limits submissions itself and retries when it is told to wait
  (`Session.java:302-399`). No second limiter is added.

#### Submitting until it is decided

Amended on 2026-12-31 (D4): this stands for the batches that are left. The
withdrawal goes. An entity that has been handed over does not come back because
the target has died: the source sends it to the next host of that region, and
sends nothing while the region is stopped.

A future that ends in a timeout, a cancellation or an error says nothing about
the outcome (amended on 2026-12-28 for Delos 0.5.5: `TransactionFailed` is the
exception while the members are correct, ADR-0022; the rule that follows does
not change).
The source submits the same batch again, with the same identifier,
until its map records the batch as applied or its run as closed. The batches of
a closed run leave the set of undecided batches when the new run opens. It does
not wait to execute the batch itself, because a node never executes a batch that
lies inside a checkpoint it restores. Rule 1 makes repeats harmless. The
entities stay with the source, which runs them up to the distance limit. A
timer never gives an entity away or back, because the first submission may still
be decided.

The source can change its mind through the log. If the target leaves the view
while the batch is undecided, the source submits a *withdrawal*: a second batch
that moves the same entities, at the same version, to itself. Its target bubble
is the placement entry that covers the bubble holding the entity, which the
source hosts. If that entry has been placed on another node in the meantime, the
entity is proposed to that node instead. Whichever batch comes first takes the
version, and the moves of the other are skipped. The source runs the entity
throughout. No withdrawal is made for a move that the node has given up.

#### What the node gives up

Superseded on 2026-12-31 (D4) for moves and removals. The outbox then holds
batches about regions and runs only.

A node keeps a record of what it has submitted or still has to submit, its
*outbox*. A move or removal in it was taken up for one entity as the map then
had it. Identifier, version and owner name that entity only while identifiers
are used once, so the outbox does not rest on them alone: once the map's entry
for the identifier has changed, the node gives the item up (PR 466, merged
`e4de77e2c`). It learns of a change from the effects of each applied batch and,
at a checkpoint restore, which delivers no effects, by comparing the entries
before and after.

A held move or removal is given up at once. One in an undecided batch is marked:
the batch is still submitted until it is decided, but the item is not taken out
of it to be proposed again if its run closes, and no withdrawal is made for it.
An arrived or release entry is given up once the map no longer has the wait that
it names. This does not reach a batch already submitted, which the log applies
by identifier, version and owner ("Entity identifiers" says what that allows).
While identifiers are used once, the node submits what it would have submitted
without this rule.

The node counts what it gives up in this way, and held items for an entity that
is no longer its to move. A held one is counted at the next decision, and one
in a closed run's batch at the decision that drops the batch. A marked item
whose batch is decided is not counted. Nor is a move dropped because it cannot
be proposed: that one is counted, if at all, under the refusal that stopped it
(too few members, or a target that is absent or a padding member). The count is
for the operator. It names no entity, and it includes items whose own batch had
taken effect unseen, so it is not a failure count. The caller has nothing to
undo: a behaviour that still wants an entity gone asks again while its node
runs it.

The removals that a tick asks for are identifiers only, so the node cannot tell
a request about an earlier entity of an identifier from one about the present
one. Phase 3 is therefore to pass a tick only removals of entities that the
node still holds after the blocks' effects have been carried out, and never to
carry a request over to a later tick.

#### View changes

Amended on 2026-12-31 (D4): this stands. Before the source hands an entity over
it checks that the node which hosts the next region is in the current view. The
view says who can be sent to. Who hosts a region, and whether it is stopped, is
read from the log. An entity whose next region has no host in the view no longer
stays with its source without a limit: it waits at the boundary, at the latest
at L beyond it.

A batch names a view and does not depend on it. A batch submitted in one view
and decided in the next is valid. The source reads the target node from the
placement map and checks before it submits that this node is in the current
view. If the bubble was placed on another node before the move is applied, rule
2 skips the move; the source still owns the entity, goes on running it and
proposes it to the new node.

A view change leaves every bubble where it is placed. The bubbles of a node that
left stay placed on it until it comes back, an operator reassigns them or, with
the takeover of 2026-12-28, the other members do (D10).
Until then no node runs that region, and entities that cross into it stay with
their sources, which count and report them.

CHOAM has to follow the membership as well. The listener that receives Fireflies
view changes passes each to `CHOAM.rotateViewKeys`, as Delos's `ProcessDomain`
does.

#### Failures

| Event | What happens |
|---|---|
| Source stops before its batch is queued | Its entities are gone with its memory, like every other entity it ran. The map still names it as the owner of those it once received |
| Source stops after its batch is queued, and no state has left it | The batch is decided and the target owns the entities, unless the source is back and has opened a new run first. Then the source keeps those that the map gives it; those it had created are lost with its memory. If the batch was decided, the entities wait at the target. When the source is back and its new run is open, it submits a release for each, and the target starts them from the snapshots in the map. They lose what happened since the proposal, about one decision |
| The same, and the source never comes back | The entities are reported, and wait for a takeover or the operator's command (D10). Before 2026-12-27 the target would have started them |
| Source stops after its state arrived | Nothing. The target runs the entity already |
| Target stops before the decision | The source moves the entities to itself through the log, if that batch comes first |
| Target stops after the decision and before the arrival is recorded | The source goes on holding the state while the map waits, and sends it again when the target is back |
| Target stops after the arrival is recorded, and comes back | It goes on from the snapshot in the map, which is about one decision older than the state it had received, because the final state is not in the log |
| The state message is lost, late or repeated | It is sent again until the map stops waiting. The handover version tells an old one from a new one |
| A state message comes from a node that does not owe the state | It is refused |
| Source and target cannot reach each other, and both reach the log | The entities wait and are reported. Without the message a transfer needed no link between the two |
| A source with states to send falls two or more checkpoints behind and gets no more blocks | It does not see the decision, runs the entities up to the distance limit, and they wait at the target until an operator sets its store aside and starts it again to join (owner, 2026-12-30: the node only reports it; see "A restart with the store kept") |
| Target stops after the decision, or stops with entities it already owned | The map names a node that is not there. The snapshots are in every node's map. The entities are reported, and wait for the node, a takeover or an operator (D10) |
| One member of four is silent | Decisions take about ten seconds (E2 has the cause), and Fireflies removing the member does not end this (inferred from E2's silent member; not timed after the removal). Three are then left in the view, the path stops proposing (D9), and no fourth member is admitted. For the 60 seconds measured the committee of four stayed seated and went on deciding, losing some submissions. In one short-epoch run CHOAM then failed on all three (E3), which is the lost-log case below. Batches already submitted are submitted again until they are decided; their entities stay with the source until then, which runs them up to the distance limit, and are reported. Amended on 2026-12-28 for Delos 0.5.5: a view of three does admit a fourth member again (`E3MembershipLossTest`). The ten seconds, and that removal does not end it, are 0.5.1's: Delos PR 125 (v0.5.2 and later) removed the cause, and four members were not re-measured. |
| Fewer than three of a committee of four, or a network split that leaves no side with three | No decisions. Nothing new is proposed. Entities stay with their sources and run, those in an undecided batch up to the distance limit, except those frozen by an undecided removal or for placement, which stay frozen, those whose state is still awaited, and those of a node whose run is closed and whose new run is not decided, which it has stopped. They are counted and reported. With the takeover of 2026-12-28 all of them stop when the leases end, and go on when the log does. A healed split goes on with the same log; two of four that stopped and came back with empty block stores do not (E3). Amended on 2026-12-28 for Delos 0.5.5: two of four that stopped are not taken back once the other two have voted on a view without them, with stores kept or empty (`E3MembershipLossTest.twoOfFourStoppedAreNotTakenBackWhileTheOtherTwoRun`, Delos ADR-0023). A split into two and two does not heal once both sides have voted (ADR-0023, recovery guide S-03a; not run here). |
| The smaller side of a split | The same, for as long as it is cut off. With the takeover, the larger side takes its entities over |
| A node cannot apply a batch: applying it fails, or its `format` is unknown to the node | The node logs the reason, stops running every entity and exits. The node's executor does this itself: `CHOAM.execute` logs what the processor throws and goes on (`CHOAM.java:742-759`), so a failure left to CHOAM leaves the node running on different maps. Fireflies removes it from the view, it is reported absent, and an operator can reassign its entities (D10). If every node fails on the same batch, all of them exit and the world ends. One node on a build with a new `format` that joins makes every older node exit, when they meet its opening batch. A restart does not bring back a node that exited: it replays the same batch, unless a checkpoint covers it (inferred, not run). Recovery is a repaired build or, for a change of `format`, a new world. Amended on 2026-12-30, phase 3's choice and not put to the owner: a node that cannot write a checkpoint of its maps exits too, though Delos would go on without that checkpoint (`CheckpointManagerImpl.hold`, read on 0.5.6). So a full disk ends the process, and a state that no node can write would end every node at the same block (`ChoamOwnershipLog`; inferred, not run) |
| Two processes are started on one identity directory | They would be one member twice: each opening batch closes the other's run, so each stops when it applies the other's, opens again and closes the other in turn; between the two applications both can run the same entities. The process holds a lock on a lock file in the directory while it runs (`FileChannel.tryLock`), and a second one on it does not start. A copy of the directory on another machine is not caught. Its sign is a node whose run is closed again and again, which is reported |
| The log is lost while some nodes still run, because too few members stayed up; two of four stopped is too few when they come back with empty block stores (E3). With their stores kept, two of four that stopped together came back and the log went on, 6 of 6 (measured on Delos 0.5.3, 2026-12-27) | Transfers end for this cluster. Each node goes on running what its last map gives it, with the takeover only until its lease ends; a node whose last map has its run closed runs nothing. A new log with an empty map would contradict those maps, so it may start only when every node restarts, as a new world. A node told to form a new world refuses to start with a block store, so the stores are removed first. With the release phase 3 takes, the deployment may instead stop every node and start each one to resume; that kept stores recover a log lost this way, with members halted too far behind, is not shown (Delos 0.5.3 has tests that stop a whole committee and start it again on its stores, `RestartFromStoreTest` and `RestartStallTest`; none covers this case). Decided on 2026-12-30 (owner, question 6 of phase 3): where the stores are kept, an operator's procedure stops every node and starts each one to resume, and it has to cover the backups held in memory, which a restart of the whole group loses. A restarted node never forms a genesis by itself. Amended on 2026-12-28 for Delos 0.5.5: the 6 of 6 is 0.5.3 only. Two of four are not taken back once the other two have voted on a view without them, stores kept or not (E3). With the stores kept the way out is to stop all four and start them as one group (recovery guide S-03a); with the stores of those two lost the chain cannot go on and a new world is needed. Neither is run here. |

Amended on 2026-12-31 (D4): with direct handover these rows replace those on
moves, states and entities that wait. The rows on the log, the committee, a
batch that cannot be applied and the identity directory stand, less what they
say about undecided moves. In the row on one silent member of four, "the path
stops proposing (D9)" now holds for moves of regions only. A stop of all nodes
and a resume, which the row on a lost log names, brings back no entity from the
log. With direct handover a new log starts from the last complete save in its
place (owner, 2026-12-31; see "Restart").

| Event | With direct handover |
|---|---|
| Source stops before the entity is sent | No report names the entity. If the backup has it as present, the new host runs it. If the backup has it as handed over, the new host sends it to the present host of the next region |
| Source stops after the entity is sent | The reports say whether the target has accepted the entity. If it has, the new host does not run it, and owes it as long as the arrival is not confirmed. If it has not, the backup decides: the new host runs the entity if the backup has it as present, and sends it again if the backup has it as handed over. The target refuses what still comes from the old epoch |
| Target stops before the arrival is confirmed | The source still owes the entity and sends it to the next host of the region |
| Source and target both stop | Two takeovers. Each new host waits for the report about the other's regions too |
| One keeper does not answer | Crossings go on. No arrival is confirmed until a backup has reached all keepers named for it, so an entity that has just arrived goes no further than L. As built a keeper that has left the node's view is not named for the next backup. With direct handover the node names another live member for new backups if there is one. If not, nothing is confirmed until the log has put the silent one out ("Direct handover") |
| Source and target cannot reach each other, and both reach the log | An entity already handed over stands still, and is reported |
| The next region has no live host | The entity waits at the boundary, at the latest at L beyond it. One already handed over stands |
| One member of four is silent | While the other three go on deciding, the leases go on and so do the crossings (D9). No region is moved. An arrival is confirmed once a backup has reached all keepers named for it |
| The log decides nothing | Crossings go on until the leases end. No arrival is confirmed meanwhile, so an entity crosses once and then goes no further than L. When the leases end all stand still |
| The search for the last confirmed backup of a region finds no copy | The new host goes on looking and reports that. Once the run of every keeper named for it is over, the host has found no copy of its own, and every other node with an open run has answered that it has none, the host asks the log to stop the region (owner, 2026-12-31). The region is reported and starts again only under an operator, from that backup ("Taking over a dead node's entities"). If the node and both keepers are lost for good, the entities are lost (owner, 2026-12-31) |
| A region is taken over that never had a confirmed backup | It has held nothing. Its new host starts it empty, without reports, and nothing runs in it until the first backup is confirmed. During a load it holds what the save has, and the new host fills it from the save again ("Loading a world") |
| A region has to wait for the report of a stopped one whose backup nobody has | It waits and is reported. A way out for the operator is designed later (owner, 2026-12-31) |
| A node that has to report is slow, or dies first | The takeover waits for its report, or for the takeover of its regions |

An entity that waits for the next host of a region stands still for as long as
the takeover takes, 23 to 28 seconds by the estimate under "The times", and
longer if a report is late. Today it waits at the source: up to L if the move is
undecided, and without a limit if no move was proposed.

#### Restart

A node keeps its identity across restarts (D17): its keys, its KERL (the log of
the identifier's key events) and the identifier itself. The two maps name nodes
by member digest, which is part of that identifier (Delos
`ControlledIdentifierMember.java:33-36`), so a node gets its bubbles and
entities back only under the same digest. `NodeBootstrap.resolveNodeId`
(`von/NodeBootstrap.java:74-88`) derives the node UUID from the digest and is
deterministic; it does not keep the digest.

Delos has the parts. `FileKeyStore` writes keys to a file (`stereotomy`
`jks/FileKeyStore.java:26-72`), `UniKERLDirect` keeps a KERL in an H2 database
(`db/UniKERLDirect.java:25-29`), and `Stereotomy.controlOf(identifier)` rebuilds
the identity from both. No Delos code or test does this from disk: its key file
test deletes the file first, and each H2 URL in its Java sources is an in-memory
one. The A4 test is the first use.

Amended on 2026-12-28 for Delos 0.5.5: a node also keeps what it has voted on
in a file (`view.votes` in the test nodes' directories; Delos ADR-0023), and is
never started from an older copy of that file or of its keys (recovery guide
S-01). The statement above about H2 URLs was read on 0.5.1; 0.5.5's sources
also have file URLs (`DemesneImpl`).

A node that comes back with a new identity is a new member. It owns nothing and
hosts nothing. The bubbles and entities of its old identity stay with the old
digest and wait for an operator (D10), who can name the new member as the
receiving node.

A node that restarts while others run starts with an empty map, joins the view
and lets CHOAM bring it the blocks it lacks. It keeps its block store (owner,
2026-12-27: "go with keep the store"). CHOAM gives a checkpoint only to a node
without state (Delos 0.5.3 `CHOAM.requireRecoverable`), so a node with a store
gets blocks and no checkpoint. The map is still empty at the start: the store
holds blocks, and the maps are to be rebuilt by applying them (design only;
that replay is not measured). CHOAM 0.5.1 required an empty store; 0.5.3 does
not. (Amended on 2026-12-28: `requireRecoverable` is the same at v0.5.5.) A
node that is behind the others' stores reports it and removes nothing; an
operator sets its store aside and starts it to join (owner, 2026-12-30; see "A
restart with the store kept" below). A
restarting node must not act on a half-replayed log. So its first act is to
submit the batch that opens its new run. When its map records that batch as
applied, the map contains everything decided before it restarted, and neither a
batch from before the crash nor a reassignment that names its old run can take
effect any more. It then builds the bubbles that the placement map gives it and
the entities that the ownership map gives it, from their snapshots, and starts
to run those that the run rule allows. An entity whose state its map waits for
is not run before the state or a release comes. For every state that the map
says the node itself owes, it submits a release, because its memory is gone. It
does that only once its new run is open. Both maps come back the same way, from
the log or from the checkpoint.

A running member can be given a checkpoint too: CHOAM's stall recovery
synchronizes again and restores one into it (`RecoveryCoordinator`). That was
read on 0.5.1. On 0.5.3 a node with state asks for the blocks it missed and is
refused a checkpoint (`CHOAM.recover`, `requireRecoverable`; the same at
v0.5.5), so what follows applies to a node that is restored from a checkpoint,
at a start. A checkpoint delivers no effects. After a restore, at a start or
while running, the node tells its outbox, which needs the maps from before the
restore and the restored ones (see "What the node gives up"), and before it
decides again brings its stores to what the maps hold. It keeps an entity that
they give it, and one that it created and that they have no record of. It also
keeps one that it created and that they record another creator for, and rejects
it. If they wait for this node to send an entity's state, and it still has the
entity, it stops it and keeps the state for sending; if it does not have it, it
submits a release. It drops the rest, and builds from its snapshot each entity
that they give it, unless it already holds the entity and their entry for it
(creator, version, bubble, wait and snapshot) is the one that the maps held
before the restore. The version alone does not tell, because it starts again
when an identifier is used again.

The node does not ask `CHOAM.active()` whether it has caught up. After a rejoin
through a checkpoint that call turns true at the first reconfiguration block,
possibly with later blocks still queued (Delos PR 117 investigation, 2026-12-23,
on Delos main `14642eae`; reported, not reproduced here). `currentHeight()` is
the height of the node's own head (`CHOAM.java:431-434`, read at v0.5.1). Phase
1 tests whether a rejoined node has caught up by comparing the node's height
with the heights that other members report (A4).

Amended on 2026-12-28 for Delos 0.5.5: PR 117 is merged and in v0.5.2 and
later. Whether `active()` still turns true early was not checked; the node's
rule does not change.

The log recovers less than a whole world. It gives back who owns each entity
that an applied move has put in the map, and its state at the last such move.
It does not give back what the entity did since, nor any entity that no applied
move has put in the map. By D6 that does not violate D3, which speaks of
transfers. Storing entities durably is future work in an RDR of its own, and
nothing here prepares for it.

If all nodes stop, CHOAM 0.5.1 loses the log (D5). The whole world is then gone
from memory as well, and a new log for a new world is consistent. Phase 3 waits
for a Delos release with the *restart fix*, the change that lets a cluster that
stopped completely resume its log (see "Prerequisites"). With it a phase 3 node
keeps its block store after a full stop, and the entities that it held in
memory are lost (owner, 2026-12-24: "yes"). Once the batch that opens its new
run is applied, the node rebuilds the entities that the maps assign to it from
the snapshots they hold, by the rule that a checkpoint restore uses. What is
lost for good is every entity that no applied move has put in the map, newborns
and entities whose first move is still undecided included (D6). An entity that
has moved comes back with its state at the last applied move and nothing later,
and a removed one stays removed. A node that restarts while others run keeps
its store too, and loses the same entities.

Amended on 2026-12-28 for Delos 0.5.5: the release main uses has a way to
resume after a full stop (recovery guide S-02; see "What happens at a
restart"). Amended on 2026-12-30: `NetworkNodeTest` does it with four members
in one process, a clean stop and no checkpoint that holds a batch, and checks
that the earlier batches are in the log again. `AnimalNodeStartsTest` starts
five stopped processes again, the first of which has lost its store, and checks
that all run, not what the log holds.

Amended on 2026-12-31 (D4): with direct handover the log gives back the
placement map and no entity. A node that restarts while others run gets its
regions back by a takeover of its own earlier run, from the last backup, unless
the others have taken them over first ("What the rules by region replace").

A stop of all nodes ends the backups too, which are in memory. Decided by the
owner on 2026-12-31: the world then starts a new log from its last complete
save, and what has happened since that save is lost. A planned stop loses
nothing, because it makes a last save first. While a region is stopped there is
no last save, because every mark is refused then ("A node and both its keepers
dying together"). The first code of the node has no saves, so there every stop
of all nodes loses the entities, and such a world refuses to resume its log
afterwards (owner, 2026-12-31; "Replan of phase 3 for the owner"). Which saves
count as whole with direct handover is proposed under "How a save is published".
That the world refuses to start if there is no save is this document's addition.
RDR-027 ("Saves and recovery") has both rules.

Part of this is built: a new world starts from a save ("Loading a world"). A
kept store is of no use for it. A node with its store that is told to resume
gets the regions and no entity. If it is given a save too, it refuses any but
the one that its log began from (`OwnershipNode.load`), and it takes nothing
from that one once the world is loaded. A node that is told to form a new group
refuses to start while a store is there (`NetworkNode`), so the stores are set
aside first. The start mode *resume* stays for a node that comes back while
others run.

To be built. The first three are proposed in RDR-027 ("Saves and recovery"),
where the clean cut is still open. The last is proposed in this document:

- *The refusal.* As built nothing asks for a save. After a stop of all nodes the
  nodes would resume the old log and start a world without entities, with no
  error, and a new world without a save starts with none of the old entities.
  For the first code, which has no saves, the owner has decided the refusal to
  resume (2026-12-31).
- *A clean cut.* `WorldCut` is changed, every message and every receipt carries
  the mark, and each part has what "Saving a world" lists.
- *No message from before the load.* The identifier of each handover holds a
  number that is new with each load, set by the log entry that starts the load,
  and packets from earlier loads are refused. RDR-027 makes it a random UUID in
  the first entry of the new log ("Saves and recovery"), because a counter in
  the log could repeat when one save is loaded twice. The first code has it too,
  for a world that no save begins.
- *One place for the parts.* The parts of a save are written on separate
  machines. Nothing of our own brings them together. By "How a save is
  published" each node sends its part to two others.

The operator's procedure for the whole group (owner, 2026-12-30) uses the resume
mode. By his decision of 2026-12-31 it stops every node and starts a new log
from the last complete save instead, as in RDR-027 ("Saves and recovery", "What
changes in RDR-025"). The passages above that rebuild entities from the maps,
and those on releases for owed states, describe the path through the log. So do
the passages in this document by which all nodes resume the old log after a stop
of the whole group.

##### A restart with the store kept

Each statement is marked *measured* (PR 500's measurement tests on hellmini,
Delos 0.5.3, 2026-12-27; figures under "Decisions by the owner, 2026-12-27"),
*existing test*, or *design only* (decided here, nothing built or run).

- *Existing test, measured*: a member keeps its seat on the committee when it is
  fewer than `epochsHeld` epochs behind as its CHOAM starts. The Delos default
  is 5: four behind keeps the seat and five halts (`E5RejoinSignatureTest`).
  The window is counted in epochs. In seconds it depends on the deployment's
  epoch length and on its Fireflies gossip interval, which sets how fast the
  member is removed and admitted again. In the test cluster at epoch length 33
  a member down for up to 5 seconds kept its seat at 10 ms gossip, and a member
  restarted at once lost it at 30 ms. At epoch length 11, which is Delos's
  default (`ethereal/Config.java:152`), a member away 2.1 seconds at 10 ms
  gossip had halted in 3 of 3 runs. What costs the seat is the number of
  epochs that pass while the member is away and catching up (Delos ADR-0014,
  "Halted members"), so at the default a restart may lose it. `epochsHeld` can
  be set from 2 to 100 and must be the same on every member, which nothing
  checks; each epoch held costs memory. A deployment that wants a planned
  restart to keep its seat sets it above the epochs that pass in its longest
  downtime plus catch-up, measured under its own load. No value above 5 was
  run on 0.5.3.
  Amended on 2026-12-28 for Delos 0.5.5: the figures in this point are 0.5.3's,
  with 5 epochs held, and so is what it says about losing the seat and about
  setting `epochsHeld`. CHOAM holds 50 epochs by default (0.5.4: 30; 0.5.3: 5),
  and a member that has lost epochs takes them from more than f of the
  others and goes on in the same view (Delos ADR-0014), so passing epochs no
  longer cost the seat. Shown by `E5RejoinSignatureTest`: a member five behind
  with 5 held counts again
  (`aMemberRestartedFiveEpochsBehindTakesTheLostEpochsAndCountsTowardsTheQuorum`);
  20 behind at the default loses none; 50 behind at the default takes the lost
  epochs and counts again (added 2026-12-29); with fewer than f+1 others to
  give them, the member stays halted and answers UNAVAILABLE. By Delos's rule
  a member holds an epoch until it opens the one `epochsHeld` later, so 50 is
  the first distance that loses one; 49 behind and more than 50 behind are not
  run here.
- *Measured*: a member that halts and is left running holds a seat again in a
  later view, with no operator and no wipe: 34 of 36 did, and the other 2 still
  read `halted()` when they were checked.
- *Measured*: a kept store catches up when the others have accepted at most one
  checkpoint since it stopped. Members keep the blocks since their last
  checkpoint but one (Delos ADR-0016, "Limits an operator needs"), which is
  one to two times `checkpointBlockDelta` blocks, 10 to 20 at the default of
  10. The runs here set it to 1, the smallest, so their seconds away do not
  carry over to another setting. It is a founding setting, chosen before
  genesis; a larger one gives a stopped node more time. At two or more it is stuck: its height does not
  move, and no CHOAM call reports it. `halted()` is empty, no failure is
  reported, `active()` is true and the member reads as a committee member, in a
  view that is not the others'. Its submissions get no answer. Its log fills
  with "Rejected pending block" warnings, 526 to 714 in each stuck run and none
  in a run that caught up. With an empty store the same member catches up.
  Amended on 2026-12-28 for Delos 0.5.5: `checkpointBlockDelta` counts views,
  not blocks, and defaults to 170, so members keep the blocks of 171 to 342
  views (Delos ADR-0016). The runs here set it to 1 on 0.5.3 and were not
  rerun. "No CHOAM call reports it" is 0.5.3 only: 0.5.5 reports a node that
  cannot go on from its store, and logs `Cannot go on from the store` (recovery
  guide S-01; not run here). What is done about such a node was decided on
  2026-12-30, two points below.
- *Measured*: a member that has caught up can have its submissions refused for
  up to 14 seconds, and can wait up to 45 seconds for its seat. A node therefore does not read
  "my opening batch is not applied yet" as being stuck.
- *Decided on 2026-12-30, report only* (owner, question 4 of phase 3): a node
  that is behind the others' stores reports it and removes nothing. CHOAM
  reports the height of a block that the node needs and that more members than
  can be faulty have dropped (`CHOAM.behindTheStores()`), the node passes it on
  (`NetworkNode.behindTheStores()`), and an operator recovers it, one node at a
  time: stops it, sets aside the block store and the `.consensus` directory
  beside it together, never one alone (Delos ADR-0019, which names the node's
  SQL state too; these programs keep none for the log, and the database under
  `identity/` holds the key event log and stays), and starts it to join. The
  node then starts with both empty: it never puts back an older copy of either.
  It keeps its identity only while it has the identity's key; a node that has
  lost the key takes a new identifier, and is then a new member that owns
  nothing (D17).
  These two conditions are the Delos maintainers' reading of the 0.5.3 code,
  given on 2026-12-27; neither was measured here. The directory holds the member's
  key for the view, so the node gives up its seat in the present view and
  waits for a later one. This replaces a rule, design only, by which a node
  worked out from the other members' heights and views that it was stuck and
  removed its store itself; the nodes do not exchange them. A kept store that
  caught up did so 0.67
  to 1.57 seconds after its CHOAM started. A node whose store had been removed
  followed 1.3 to 2.6 seconds after its restart in the stale runs and about 7.3
  seconds after it in the from-disk runs. Log lengths differed: a few blocks
  in the from-disk runs, about 30 to 500 in the kept-store catch-ups, 800 to
  1,000 in the stale runs. Catch-up of a long log was not measured.
- *Amended on 2026-12-28 for Delos 0.5.5, files lost* (recovery guide S-01; not
  run here): a node that has lost its key or its `.votes` file, or has only an
  older copy, is not started again, and a new member joins in its place. One
  that has lost its block store, `.consensus` directory or SQL state sets all
  three aside and starts with its key and `.votes` file.
- *Amended on 2026-12-28 for Delos 0.5.5, voted out*: a running node that the
  others vote out of the Fireflies view is told so if it asks them before their
  view has changed once more (`View.votedOut()`). Its `View` is then final: the
  node stops it and joins with a new one, and keeps CHOAM and its store. It
  counts and reports each vote against it, and if it cannot join again it fails
  and the process exits (owner, question 3 of phase 3). The programs try three
  times, which is phase 3's choice, not put to the owner. This removes no store.
  A node that has itself shunned
  all the others does not ask them (Delos ADR-0023), so it is never told, even
  in time; a network partition is where that happens. A node that is not told
  stays out until it is restarted. Shown for one node of five suspended
  (`OwnershipNodesTest`). A partition, and an absence of more than 50 epochs,
  are not run here.
- *Measured*: while one committee member is halted or without its seat, stopping
  a second stops the log for as long as the second is away. If the second is
  back within 0 to 2 epochs the log goes on. If it is back seven epochs later
  it halts too, and the log did not go on in the 60 seconds watched; that case
  was run only beside a first member that had halted. Two of four or five
  missing is more than CHOAM tolerates, a halted member makes no more units in
  that view, and nothing built or tested gets the cluster out (read in Delos
  0.5.3, not run further here). It is an outage. Three to six epochs were
  not run, and every run was at epoch length 33.
  Amended on 2026-12-28 for Delos 0.5.5: this point is 0.5.3's. "A halted
  member makes no more units in that view" is false on 0.5.5: it takes the lost
  epochs and goes on in the view, unless fewer than f+1 others can give them
  (Delos ADR-0014). With 5 epochs held, a second member five behind beside one
  that took its lost epochs takes them too, and both count
  (`E5RejoinSignatureTest.besideAMemberThatTookLostEpochsASecondFiveEpochsBehindDoesTooAndBothCount`).
  A second stop while the first is still halted: not run here.
- *Design only*: so the deployment stops or restarts no member of the current
  view's committee while another member of that committee is away, halted or
  without its seat. A member whose view is not the others' counts as without
  its seat, whatever role it reads for itself. An operator who sets
  aside the store of a node that is behind the others' stores is exempt, one node
  at a time: the others exclude such a node as a
  validator (read in their logs, not measured as a seat). How a
  deployment learns the state of the other members, and how it serializes
  restarts, is not designed. The rule cannot bind a crash. A second member that
  crashes is the case the kept store is for: it comes back with its blocks.
  Amended on 2026-12-28 for Delos 0.5.5: in a view of four this holds while
  three of the four run. Once two are down and the other two have voted on a
  view without them, they are not taken back, with stores kept or empty (E3;
  Delos ADR-0023). The case with a first member halted: not run here.
- *Design only, not measured*: a process that crashes (every stop measured was a
  clean close in one JVM), a crash between setting the store aside and joining
  again, a damaged or lost store, a partition, and the replay of the kept chain
  into the node's maps.

The deployment tells each node at start which of three *start modes* applies:
it forms a new world, it joins a running one with an empty block store, or it
resumes a stopped one with its block store kept (owner, 2026-12-24: "yes"). A
node that restarts while others run also starts with its store kept (owner,
2026-12-27). That is the resume mode. Amended on 2026-12-30, phase 3's choice
and not put to the owner: after all the nodes have stopped, the deployment also
tells each that the others are stopped, and which node starts the view. That
node, which kept its store, starts it and the others join it (`others-stopped=N`
of `AnimalNodeMain` and `OwnershipNodeMain`). A node so told goes on only once
its view holds more than half of the members of the plan, so that nodes told
different starters cannot each go on alone. A stopped node cannot tell whether
the others still run, so it does not choose between joining and resuming itself.
It refuses to start when the mode contradicts what it finds. Told to form or to
join, it refuses if it finds a block store or the `.consensus` directory beside
it. Told to resume, it refuses unless it finds the block store, that directory
and the file of its view votes; it does not check what is in them, or that they
are its own and current. Told to form, `AnimalNodeMain` and `OwnershipNodeMain`
also refuse a node that has joined the others before, whether or not its store
has been set aside, since it would make its entities a second time (phase 3's
choice, not put to the owner). A node that has lost its votes and is told to
join is not caught: a new member has none either. One store is removed by a
start itself. This is phase 3's choice, made while building it and not put to
the owner: the programs mark a block store before they make it and remove the
mark just before CHOAM starts, and a later start told to form or to join removes
a marked store and the `.consensus` directory beside it, keeping the view votes
and the identity, so that a start that ended in between can be made again
(`NodeStart`).

For a world with direct handover two things are added (2026-12-31). In the first
code of the node, which has no saves, a node that is told that all others are
stopped refuses to resume (owner; "Replan of phase 3 for the owner"). And
whoever starts nodes never runs two processes with one identity on two machines
at once. The lock file in the identity directory prevents that on one machine
only.

Whether the world has a log and whether this node is a padding member are
inputs of the deployment too. A node does not work any of these inputs out from
what it finds. For a new world, every genesis member is told to form it and is
given the list of genesis members with the padding members marked, and CHOAM's
`generateGenesis` is set from that. Every start that neither forms a world nor
resumes one is a join. A restart is not a join since 2026-12-27: the node has
its store. CHOAM 0.5.1 cannot resume a stopped log, and phase 3 does not run on
it.

A world of fewer than four genesis members has no log. In such a world CHOAM is
not started and `generateGenesis` is set on no node, and a node that joins it is
given the same input. Otherwise a log could begin when a fourth member joins:
with the flag set, a started CHOAM forms a genesis once its context has as many
members as rings (Delos `support/CombinerFSM.java:147-167`; read, not run).

Amended on 2026-12-28 for Delos 0.5.5: there is no `generateGenesis`. A group
names its founders in a `Founding` before it starts, a member forms the genesis
if it is named, and one that is not needs only the founding's digest (Delos
ADR-0020). A member that is not named forms no genesis, whenever it joins.

#### Reassigning a lost node's entities

Replaced on 2026-12-29: the command now evicts the node and takes its regions
over in one entry (see "What the rules by region replace"). The warnings and the
checks of the view below still hold.

Amended on 2026-12-31 (D4): the command stands for regions. It evicts the lost
node and names the one that gets its regions. Moves and releases of single
entities go. The new host goes on as after any takeover: from the confirmed
backup and after the reports, with the exceptions given in "Taking over a dead
node's entities".

This section is the operator's command (D10). Since 2026-12-28 members also do
it by themselves (see "Taking over a dead node's entities"). He names the lost
node and the node that gets its entities. The member that takes the command (see
"The operator's entry point") submits ordinary batches, one per tick. Placement
entries in the first put the lost node's bubbles on the receiving node, so that
the entities have somewhere to run, and the moves have the lost node as their
source, with the versions and snapshots from the submitter's map. Both carry the
lost node's current run as `source_run`. The receiving node creates the bubbles
empty and fills them from the snapshots. Rule 2 compares the source of a move
with the map and does not ask who submitted the batch. Entities that never moved
are not in the map and cannot be reassigned.

The same command releases the entities whose state the lost node still owed to
others (D10, amended 2026-12-27). For each entity whose wait names the lost node
it submits a release with the handover version and the `source_run`, and the
owner starts the entity from the snapshot in the map. The command goes on until
nothing waits for the lost node, because a late move by that node can start a
new wait. The moves keep the wait of the entities they reassign: the receiving
node waits for a third node's state as the lost node did.

The lost node can come back while the reassignment is undecided. The log then
settles which of the two counts. If the reassignment comes first, the lost node
applies it before its own first batch, finds that the entities belong to another
node and does not run them. If its first batch comes first, its run has changed
and the entries, moves and releases are skipped: it submits its own releases,
keeps its bubbles and entities, and the command reports that they were not
reassigned.

A reassignment of any size goes on until no move is left to make: every entity
the submitter's map still gives the lost node is left out. The first batch holds all placement
entries. Until it is applied the command puts nothing into later batches and
does not decide whether to stop. Later ones take the entities that did not fit
and those that a move gave to the lost node between the filling of the first
batch and its place in the log. Every batch carries the `source_run` with which
the command started. An entity whose bubble is placed on a third node is left
out, and so is one whose bubble is placed on the lost node again after the first
batch; a later command takes it. The command stops when the submitter's map shows another run for the lost
node, or still places a bubble of the first batch on it, because the entry was
skipped. The report at the end lists what was not reassigned. The lost node can
come back between two of these batches. Then it hosts no bubble and still owns
some entities, which it proposes to the receiving node. A node that comes back
after a reassignment hosts no bubbles until another reassignment or the RDR on
bubble placement gives it some.

The operator has to make sure that the lost node has stopped. A node that is cut
off and still running goes on running its entities, also those that it has given
away in the log without seeing it, and does not learn of the reassignment before
it sees the log again. Until then two nodes run them. This is a way around "at
most one owner", and the command says so before it does anything. It also reads
the current Fireflies view when it starts, and again immediately before it
submits its first batch. At either check it refuses a lost node that is in the
view, unless the request carries an explicit override apart from `confirm`, and
it refuses a receiving node that is not in the view.

A cluster of four that has lost one node has three members, and D9 applies to
the reassignment too: it has to wait until a fourth member has joined. If that
member is the lost node itself, nothing has to be reassigned, and the second
check refuses the command unless it carries the override. A node that exited on
a batch that it cannot apply is not that member, because it exits again on the
same batch (inferred, not run); its entities wait for another one. On Delos
0.5.1 no member is admitted to a view that has fallen to three (E3), so in a
cluster of four this wait does not end. A cluster therefore runs with five or
more members. A test that only needs a transfer may start four, the least a log
allows; a runnable example starts five. Five members tolerates the loss of one.
Losing two leaves three, which admits nobody (E3); this follows from E3 and was
not run.

Amended on 2026-12-28 for Delos 0.5.5: a view of three does admit a fourth
again, with the old identity or a new one (from 0.5.2; `E3MembershipLossTest`,
`E3ViewBelowItsRingCountTest`). That five members tolerate the loss of one
stands. How many of five or more may stop together on 0.5.5 is not established
here.

Added on 2026-12-29: five members also tolerate one loss after another only once
the committee has been chosen anew in between. The four seats of the committee
that orders the log are given for one of its terms. A member that cannot be
reached while the committee is chosen gets a seat without a key
(`ViewAssembly.complete` in Delos) and has no say for that whole term, also when
it is back a second later. If another member dies in that term, two of the four
seats are silent, nothing is decided, and so no next committee is chosen either:
the log stands still until the dead one comes back, though four of five nodes
run. A takeover does not help, since it needs the log. `NetworkNode.seats` tells
which seats have no key, and a node writes them down with each committee. The next
committee is chosen while the present one is in office. So the group stands a
second loss only once a committee has begun after the member was back, with a key
in every seat; a present committee with all its keys is not enough.

#### Taking over a dead node's entities

Added on 2026-12-28 (owner; see "Decisions by the owner, 2026-12-28"). The rules
of the lease and the eviction are built and tested as pure logic (`Lease`,
`SilenceWatch`, the silent entry in `OwnershipMaps`), and so is the takeover
(`Takeovers`). The backups are built too (`Backups`), and the nodes of the tests on
CHOAM use all of it since 2026-12-29. The members of a world do by themselves what the section before leaves to an operator. The operator's command
stays.

A member cannot tell a dead node from one that is cut off. So a node holds a
*lease*, renewed through the log, and stops its entities by itself when it
cannot renew it.

*Renewal.* Every batch of a node's current run that is applied renews its lease,
batch 0 included. A node that has nothing to submit submits an empty batch, so
that it submits one at least every 2 seconds. The map counts the applied batches
of each node's current run, its *beats*.

*The node's side.* The lease lasts 20 seconds from the moment the node *first
submitted* the batch, and it counts only once the node has applied that batch.
The time is not that of a repeated submission nor of the application: another
member can have applied an earlier copy long before. A node whose lease is over
runs no entity and sends nothing about any. It keeps them in memory, goes on
applying the log, and runs them again when a later batch renews the lease, if
the maps still give them to it. The check stands at the start of the tick and
again before anything is sent. This is one more condition of the run rule.

*The members' side.* Each member notes, on its own clock, when it applied the
last batch of every other node. After 22 seconds without one it puts a *silent*
entry into its next batch, with the node, its run and its beats. The entry
counts only if run and beats are still those of the map at its place in the log;
a new beat clears the entries against the node. The second entry that counts,
from a second member, *evicts* the node: its run is closed. A member submits no
silent entry before three batches of its own, each submitted after the silent
node's last beat was applied, have been applied. Without that, members would
evict each other when a log that stood still goes on.

*Why no entity runs twice.* A member applies a batch after its source submitted
it, so it counts from a later moment than the source, and 22 seconds of its
count end after the 20 of the source. If a newer beat precedes the silent entry
in the log, the entry has no effect. If the entry comes first, the beat belongs
to a closed run and renews nothing. No synchronized clocks are needed, only
clocks that run at about the same rate; the 2 seconds are for that. The second
member is there against one bad clock, and is not needed for the argument.

*What can still break it.* A machine that is suspended as a whole can wake up
with a monotonic clock that stood still. The node compares its monotonic clock
with its wall clock and stops running when they disagree. Members and viewers
drop what comes from a closed run. Such a node may compute for a moment, and
nobody takes it up. Fireflies dropping a node from the view is no evidence that
it has stopped, and no rule here reads it.

*The takeover.* The member whose silent entry evicted the node *leads*. The map
records it. It asks the other members for the newest backup of the evicted run
(see below), waits a second at most, or up to five if the map says that a backup
was confirmed and no answer has it or a newer one, and submits ordinary reassignment batches
with the evicted run as `source_run`:

- each bubble of the evicted node goes whole to one member, the one that hosts
  the fewest bubbles, and among equals one that hosts a neighbouring bubble.
  Choice 22 replaces this rule: see "Many bubbles on one machine".
  Unlike an operator's command, a takeover can have several receiving nodes.
- each entity goes to the member that gets the bubble which held it, by the
  backup, or by the map where the backup does not have the entity.
- each state that the evicted node owed is released.

The rules for a wait are those of an operator's command: a takeover keeps it. If
the leader is evicted, whoever leads that takeover finishes the first as well.
The refusal below four members (D9) does not apply to a takeover: the log
decides it or does not. Note of 2026-12-31: the log needs its committee for
that, as for every entry. Workers outside the group are never counted for it.
The log asks for no further count when it applies the takeover. Before that, the
lost node has to be put out, and for that two other nodes have to call it
silent, or an operator ("Fewer than four nodes"). A node that never opened a
run cannot be put out and needs no putting out: an operator gives its regions
away (the nineteenth decision of 2026-12-31).

Amended on 2026-12-31 (D4): the lease, the silent entries, the eviction, the
leader and the entry that takes the regions over stand. No entity is reassigned
and no state is released by the log. That a member takes no more backups of a
closed run, and only then answers for it, was added on 2026-12-29 and stands. So
does that one backup and one takeover entry serve all regions of a dead node.
What the takeover adds is in RDR-027, "B. Reconcile on takeover". How the gaps,
the messages kept beside them and the owed entities of the dead node are settled
is there under "Reconciling a failed sender", and what becomes of a creation
that the backup holds as scheduled under "Deferred creation". For this document
it means:

- Every node that applies the takeover refuses the old epoch of these regions
  from then on, and only then reports, for each region that it hosts, what that
  region has accepted from them.
- The new host runs nothing of the regions before all regions have reported. Two
  cases are excepted: a stopped region, under the rule of the owner ("A node and
  both its keepers dying together"), and a region without a first confirmed
  backup, as below. If a node dies before it has reported, the new host waits
  until that node's regions have been taken over too.
- An entity that a report names is not run. If its arrival is not confirmed yet,
  the new host owes it, with the state from the report, until it is.

*A takeover without a usable backup* does not start a region that has had a
confirmed one. As built it does. `Takeovers.of` counts a backup older than the
last confirmed one as none, and makes the takeover without a backup then. The
maps skip a takeover that names an older backup and apply one that names none
(`OwnershipMaps`). And `Backups.forTakeover` ends its search as soon as all
members of the view have answered, and otherwise after one second, or after up
to five if the map names a confirmed backup and none so new has come. It keeps
to what it has found by then. The snapshots and the owed states in the maps
cover that today. With direct handover the maps hold neither, and the regions
would start empty although they had entities.

So the rule becomes: when the search for the confirmed backup of a region has
found no copy, an entry in the log stops the region, and it is reported. Nobody
sends to a stopped region, and what others owe to it is kept. As built any
backup will do if the run had called none confirmed. That goes. A region that
still waits for the state of an earlier run ("When a machine dies") starts from
the confirmed backup of that run, and needs the reports as well. A region that
never had a confirmed backup is started, as the next rule says.

The owner approved the next two rules and the comparison further below on
2026-12-31, as amendments to RDR-027 and to this document. RDR-027 has them
under "B. Reconcile on takeover", in step 3 of its procedure and in the passage
"Comparison by confirmed backup", as merged at `9cccafcb2`.

*Before the first confirmed backup.* Nothing runs, is created or is accepted in
a region until its host has applied the confirmation of a backup that contains
the region. At the start of a world that takes one backup and one entry in the
log, 1 to 2 seconds. In a world that begins without a save this backup is empty.
The maps show whether a region has ever had a confirmed backup, of its own or
from an earlier host. If it never had one, and the world is not being loaded, it
has held nothing, because the rule let nothing in. Then its new host starts it
empty and without reports, under the same rule. It owes no report either to the
takeover of another region or to a restart by an operator, if the entry of that
takeover or restart is in the log before the region's first confirmation. What
counts is the place of that entry, so a confirmation that comes just after it
changes nothing: by then its host has applied the takeover and refuses the old
epoch. A copy that is missing, or a history in the maps that is not complete,
proves none of this. The region stands then, and is reported. A sender hands no
entity over while the next region has no confirmed backup, as it does for a
stopped one. The entity waits at the boundary, at the latest at L beyond it
("The entity between proposal and decision").

*When a region's backup counts as confirmed.* If the log records the
confirmation of a backup and the regions in it in separate entries, a region's
backup counts as confirmed only once both have been applied: the confirmation,
and the entry that says that the region is in that backup (the region's
arrival). This holds for the first confirmation of a region, for its base, and
for who owes no report. It holds as well where an entity's arrival in the region
has to be confirmed: before its sender may forget it, and before it may cross
again. While a region still waits, the confirmation alone changes none of this.
It is no new condition for running a region that was taken over with a kept
backup. Once its host has the copy and the reports and the other conditions for
running hold, that region may run and accept entities before its own arrival.
Until that arrival the senders keep what they sent, because if the host fails
before it, the region starts from the kept backup again. Births, deaths and
other changes in the region itself since the kept backup are then lost, as after
any crash.

*During a load* it is different. A region that is to be filled has no confirmed
backup yet and still has entities, those of the save. If it is taken over before
its first confirmation, its new host fills it from the save again and does not
start it empty ("Loading a world"). Nothing runs in the world until all regions
are filled, so a takeover whose entry in the log comes before every region is
filled needs no reports. What counts is the place of the entry in the log, and
not whether the new host still sees the load as open: a takeover just after the
last region is filled needs its reports, since the old host may have run the
region by then. This rests on reasoning; no model has a load. The first code of
the node refuses loads, so this concerns later work. Step 3 in RDR-027 has the
same exception since `47ff530c9`.

To tell the case from others, a region that is seeded begins with a wait of its
own kind, *no backup yet*, which its arrival ends, as for a region that was
taken over. The last confirmed backup of its node would not show it, since that
one can be from before the region came to the node. A confirmed backup that
ought to have a region and lacks it is a fault, and is reported.

*When the new host asks for a stop.* The takeover comes first, because the log
cannot know whether anybody still has the confirmed backup. The new host looks
for that backup by its name, and is reported as looking for it. No person is
needed for the stop, and no timeout decides it (owner, 2026-12-31). The host may
ask the log to stop the region once three things hold:

- The run of every keeper that the confirmation names is over, by its maps. This
  has no exception: if the host is itself one of these keepers, and still in the
  run that is named, the log refuses the stop.
- It has found no copy of its own.
- Every other node with an open run has answered, in that run, that it has no
  copy. Another new host of the same dead node may have fetched one. Such a host
  keeps the fetched backup whole for as long as its maps name that run, also
  when its own regions no longer need it, and answers with it. Its copy does not
  make it a keeper. The host asks the nodes that the maps name and not those of
  its view, or the log would refuse again and again. A padding member is no
  keeper, and it has to answer like any other node. The log's side of this is in
  the code, and the asking comes with the node.

A node that does not answer is put out in the end, and then no longer counts.
The entry names the region, its epoch, its base and the runs that answered. The
host's own run stands apart from these answers: it is the run of the batch that
carries the entry. When the log applies the entry it looks at all of this again.
It takes it only if the host still waits for that base in its open run, epoch
and base are the same, the runs of all named keepers are over, and every open
run but the host's is among those that answered. Otherwise it refuses.

- *Having asked, the host waits.* It does not start the region until it has read
  that the log refused, and then only if everything else that a start needs
  holds. A copy that turns up in the meantime changes nothing.
- *One request, applied once.* At most one request for a region is undecided,
  and the log decides each once, also when it refuses. In the node the same
  request goes out again only as the same batch, as `SubmitRule.takeovers` does
  for takeovers, so the maps need no number for it. An opening batch that
  carries a stop is refused, and a batch of a closed run is refused as a whole.
  A stop that is refused in any other batch skips only its own item.

An answer can be out of date when the stop is applied. A node that has said no
can still get the copy from a keeper that has been put out, for another region
of the same dead node. That does no harm. A copy that is found later serves only
a restart by an operator.

The stopped region stays stopped until an operator starts it again (owner,
2026-12-31, "A node and both its keepers dying together").

*What the entry that stops a region leaves behind.* It takes away the region's
host, its run and its wait. In the maps and in their checkpoint these stay with
the region, for as long as it is stopped: its epoch; its *base*, the last
confirmed backup from which it could still start, by node, run and name; the
keepers of that backup with their runs; and the epoch at which the run of the
base had the region, by which the region is found in the backup
(`Backup.region`). The base holds its run in the maps, as the wait of a region
does today (`OwnershipMaps.names`), so a member that has a copy does not drop
it. What reads the host of a region today without asking whether there is one
has to be gone through (`RegionStates`, `Takeovers`, `OwnershipMaps`), and a
dead run whose regions are all stopped must not ask for its takeover for ever.
That form comes from the plan for the first code and its review. RDR-027 asks
for the epochs, the base and its keepers with their runs as well.

*What the comparison needs.* Each backup records, for every region, the
confirmed backup from which the region could then be started, by node, run and
name, as the maps had it when the backup was made. So the record has one entry
for each region, also where several regions share one backup. r may proceed
without the report of a stopped q if the entry for q in r's base names exactly
the base bound to q's stop. If that entry names another backup or is missing, r
waits. Positions in the log are not compared, so whole blocks and relays need no
rule of their own.

The node takes the record and the state of its regions under one hold of the
log's lock (`OwnershipNode.tick` holds it for the backup today), so both show
one state of the maps. The comparison is made for each pair of regions, since
the regions of one node can start from different backups: that r may do without
q says nothing about another region on r's new host. The names are compared only
within one world. A tick of one node is never compared with that of another.
What r's new host has read by then does not count, and only r's base does. A
stopped region always has a base, because one that never had a confirmed backup
is started empty and not stopped.

*A region that was taken over and has no confirmed backup of its new host yet*
goes on from the backup of an earlier host. The record names that backup for it,
from the wait of the region, and never the last confirmed backup of its present
host: that one may lack the region. The same backup is its base if it is
stopped, or if it is taken over again. By the reasoning given with the rule it
does not matter which host made the base, since what came to q later was not
confirmed. That is this document's argument. The model compares in the same way,
by the base itself for q and for r. It covers the case in part: a stopped q with
only an earlier host's backup, next to which r starts without its report, occurs
in the run with two takeovers, and an r with an earlier host's backup next to
such a q in a complete run with four nodes, three crashes and three takeovers
(`EarC`, 412,880 states, no fault). That run has no backup after the first ones,
so r never has to wait there because of a later backup of q. With one further
backup the same course is complete without a fault as well (`Ear2C`, 10,111,786
states, the entity starting in region 2, and `Ear2A`, 6,403,467, in region 1;
both with four nodes, three regions, one entity, one keeper, three crashes).

Until this change the document compared places in the log, the height of a
backup with that of a confirmation. No run of the model covered that. The record
of the names is what the model compares.

*An operator starts a stopped region again.* Decided by the owner are the
operator, the confirmed base, and that nothing else starts the region. The steps
are proposed here and in RDR-027, and nothing of them is built:

1. The operator sees which regions are stopped, with the epoch and the base of
   each, and which members have a copy of exactly that backup. They are asked
   for it by its name.
2. He names the region and the new host. The member that he asks refuses if
   nobody has that copy. A later copy, an older one or an empty region is not
   offered.
3. An entry goes into the log with the region, the epoch and the base of the
   stop, and the new host. The maps take it only if the region is stopped with
   just these and the new host has an open run. So an entry that comes twice or
   late changes nothing. It raises the epoch and gives the region the same wait
   for its base as a takeover does.
4. From then on it goes as after a takeover: every node refuses the old epoch
   and reports for each of its regions that has had a confirmed backup by the
   restart's place in the log, and the new host fetches the base, settles what
   is open and runs the region only when all reports that are due are there and
   its lease holds. A region that waits for q's report reports too, so the two
   do not wait for each other.
5. If the new host does not find the copy after all, an entry stops the region
   again, with the new epoch and the same base, under the conditions for a stop
   above. If the new host dies, its regions are taken over as any others.

Until a stopped region runs again no node may forget what it has accepted from
it since the base, or what it owes it. By the rules on late repeats below that
is so, because only a newer confirmed backup of that region ends either.

This is not a start of the world. The number of the load stays, no save is read,
and the other regions run on. After a stop of all nodes no backup is left, and
the whole world starts from the last complete save ("Restart"). After a stop a
copy can be left at a keeper that was put out while it was only cut off, or at a
node that got it after it had answered. If nobody has the base, the region stays
stopped, and only a load of the whole world from a save brings it back, which
takes all other regions back to that save as well.

An entry that gives a stopped region up for good belonged to the agreement that
the owner's decision replaces. This document leaves it out. The owner decided on
2026-12-31 that a region which waits for the report of a stopped one whose
backup nobody has waits and is reported, and that a way out for the operator is
designed later. Whether that is such an entry, and what then becomes of what
others owe to the region, is open.

Only the confirmed backup is usable, and the takeover entry names it (RDR-027,
"B. Reconcile on takeover"). To use a later one that all its keepers have is
deferred: it would need a decision in the log that every later new host shares.
`Takeovers.of` and `OwnershipMaps.applyTakeover` take a backup whose tick is at
or above the confirmed one today. They have to ask for the confirmed one itself.
So the search can go by its name, and it has nothing to look for when a run has
confirmed none.

Whom to ask is a question of its own once regions move. By the same corrections
it is not enough to ask the keepers that the confirmed entry names: the copy
that the old node of a moved region still holds has to be asked for too ("Moving
a region", rule 2). As built both are covered. `Backups.forTakeover` asks every
member of the leader's view for the backups of the dead run. A region that this
run had not yet reported as arrived is still awaited from its old node in the
placement map, and the next host gets the state from there
(`OwnershipMaps.applyTakeover`). If the search is narrowed to the named keepers,
the second way has to stay.

*A second takeover before a backup of its own.* A node takes over regions of a
dead one and dies before a backup that holds them beside its own is confirmed.
RDR-027 ("B. Reconcile on takeover") then looks up for each region the backup
from which it starts, and keeps these until the combined one is confirmed. That
was agreed among the authors on 2026-12-31; RDR-027 has the
rule. The text of the TLA+ model has a backup for each region too. As built, on
the path through the log, both hold. The placement map has a wait for each
region, which names the first node, its run and the backup, until the new host
has reported the arrival. `Takeovers.of` marks a region as arrived only if the
backup of the second dead node has it at its present epoch, and
`OwnershipMaps.applyTakeover` leaves the older wait of every other region as it
is. A member drops the backups of a closed run only when no region waits for it
any more (`Backups.applied`, `OwnershipMaps.names`).

Four things are missing. Nothing collects the reports again for such a region,
on the basis of the older backup. The mark "arrived" is set by any backup whose
tick is not below the confirmed one, also by one that is not confirmed. The
arrival ends the wait without a check that the log has taken the confirmation
("Direct handover"). And the reports have to be matched by entity and handover
number across all regions of the dead node and all the backups that they start
from, as RDR-027 and the pure logic do, because an entity can have been in
another region of the same node. Today each region is filled by itself
(`RegionStates.takeUp`), and the entry in the map of owners says which copy
counts.

*What is kept from a dead run.* Every change of region has a number and the
wait, also inside a node ("Moving a region"). For that the two rules on
forgetting under *Backups* below are enough, and nothing is kept for a dead run
as such. A form in which entities go from region to region inside a node without
a number is rejected. To keep all evidence until every region of the dead run
has a new confirmed backup does not save it: a random run of the model with four
nodes, two keepers, three crashes and two moves of regions still ran an entity
twice. The new host of one region knew only that it owed the entity, and reports
name what was accepted.

*Backups.* Once a second a node sends the state of all its entities, taken at
one tick, to two other members, which keep the newest complete one in memory and
confirm it. (With direct handover they keep more: "Direct handover", *What a
keeper holds*.) The two are chosen by rendezvous hashing over the view. A backup
holds the node, its run, its tick, the height of its maps, and for each entity
the identifier, version (0 for one that never moved), bubble, state, and whether
its removal is undecided. It also holds the states that the node holds for
sending, with their handover versions. The leader uses it by these rules:

| Entity | It goes on from |
|---|---|
| In the backup with the version that the map has | The backup |
| In the map as the evicted node's, with another version or not in the backup | The snapshot in the map |
| In the backup with version 0, and not in the map | The backup. The move names version 0 |
| In the backup with version 1 or more, and not in the map or with a tombstone | It has left the world, and is left out |
| Awaited from the evicted node | The state in the backup, if it has that handover version, carried by the release; otherwise the snapshot in the map |
| Awaited from a third node | The state that this node still holds, which it sends to the new owner |
| In the backup with its removal undecided | It is left out if it never moved. Otherwise its new owner removes it |

Replaced on 2026-12-31 (D4). A backup then also holds, for each region, what it
has handed over and not settled, what it has accepted, and for each ordered pair
of regions the numbers sent and received. For every region of the world it
records the confirmed backup from which that region could be started (*What the
comparison needs* above). By RDR-027 ("B. Reconcile on takeover", point 2) two
rules say how long:

- An accepted entry stays until a confirmed backup of the sender was taken after
  the departure and no longer owes the entity. No backup from which the sender's
  region can start then has the entity as present. The first half alone does not
  do when the numbers start at one after a takeover: the model has a course in
  which the new host still owes the entity under a new number. A backup that is
  only taken, and not confirmed, is not enough either, since a takeover could
  still use an older one. An entity that has died keeps its number in the list
  until then.
- Old handover numbers stay refused after that, by a number without gaps for
  each ordered pair of regions: all handovers up to it have been received. What
  has come beyond a gap is kept beside it. Both are in the backup for as long as
  the epoch lasts. The highest number received would not do, since an earlier
  handover can still be on its way.

*Late repeats.* A new host sends what it still owes under a new number and can
forget it, once the arrival is confirmed, while the message is still on its way.
If the receiver has forgotten the entity too, the entity runs twice. RDR-027
closes the numbers against that ("Reconciling a failed sender"): from the
sender's confirmed backup the receiver learns which numbers are done. For
regions that run in real time that was agreed among the authors on
2026-12-31, and RDR-027 has the rule. The TLA+ model supports it
within small bounds, and without such a rule an entity runs twice there or comes
back from a confirmed death. Messages do not carry the lowest number still owed.

In the classes this means: `Backup` holds for each ordered pair the count of the
numbers given and those still owed. The message by which a sender tells of its
confirmed backup is new. It names the epoch and the backup and carries both, for
the receiver that it goes to. The receiver holds it until its own maps have that
confirmation (`OwnershipMap.confirmed`). Then it moves its number without gaps,
and drops what it kept for the closed numbers. The check stands in the new code
at the target ("Phase 3: The node", increment 2). `Takeovers` has no part in it,
since it receives no messages and only makes the entry of a takeover. A takeover
that is interrupted is repeated under the entry that is then in force, with the
evidence that was kept.

The new host uses the backup by these rules:

| Entity | It goes on from |
|---|---|
| Present in the backup, and no report names it | The backup |
| Present in the backup, and a report says that another region has accepted it since | Nothing here. The new host does not run it. While the arrival is not confirmed it owes the entity, with the state from the report |
| Handed over, by the backup, and not settled | The new host sends it again, to the present host of the next region, or keeps it while that region is stopped |
| Arrived after the backup | Its source still owes it and sends it again |
| Dead since the backup | The backup. It is in the world again |
| Born since the backup | It is lost, unless another region has accepted it. For a creation that the backup holds as scheduled see RDR-027, "Deferred creation" |

An entity goes back to the backup: about a second while the keepers answer, and
longer when they do not (see below).

An entity that never moved, moved then, was removed and lost its tombstone could
come back from an old backup. So the `seen` of a batch is no higher than the
height in the last backup that both members have confirmed. Which batches rule 5
then has to wait for is under "When a machine dies": with regions that move, the
creator alone is not enough.

Superseded on 2026-12-31 (D4): without tombstones the limit on `seen` has
nothing to protect.

A node that is cut off would run on until its lease ends, and all of that is
undone by a takeover. It therefore also stops running when for 5 seconds no
member has confirmed a backup and none of its batches was applied. This only
limits what is lost, and the argument above does not use it.

Amended on 2026-12-31 (D4): a node that reaches the log and none of its keepers
runs on, since an applied batch is enough for this rule. What it does then is in
no backup, and with direct handover the log has no older copy either. As built
the node runs on, and it calls no backup confirmed when it has no keeper
(`Backups.made`). That stands. Nothing may retire the only copy from which an
entity can be recovered, so while nothing newer is confirmed its sources go on
owing what it has accepted, and what has arrived goes no further than L. A
backup with one keeper counts as confirmed as built, when the view has only one
other node. With direct handover the log takes a confirmation with one keeper
only if it holds no other member ("Direct handover"), and the world reports that
its protection is reduced.

What a crash costs is therefore the age of the last confirmed backup, and not
the second or so of a healthy interval. A node that reaches the log and no
keeper for a minute and then crashes takes a minute of motion, deaths and
effects back for its regions. The stop after five seconds needs the log and the
backups both to fail. Each node reports the age of its last confirmed backup,
and the test withholds all traffic to the keepers while the lease goes on, then
crashes the node. The owner decided on 2026-12-31 that there is no limit on that
age for now ("no limit on backup age for now"). So a node that reaches the log
runs on, and reports the age. A limit later is not ruled out.

Added on 2026-12-29: a member keeps only the newest backup of a run that is
open, and takes none of a run that is closed. (With direct handover the first
half is replaced by *What a keeper holds* under "Direct handover". The second
stands.) A leader and a new host keep what they were sent in answer, so that
others can ask them too. A member drops the backups of a closed run when its
maps no longer name that run. A backup is one message, so it has to fit into one
call: gRPC takes 4 MB unless it is told otherwise. How many entities that is was
not measured.

*A node that comes back.* If its opening batch is applied before the eviction,
nothing is taken over. If it is applied during a takeover, what is left of the
takeover is skipped, as with an operator's command. In both cases the node asks
the members for the newest backup of its last run and goes on from it, by the
table, for what the maps still give it and for entities that never moved and are
not in the map. After a takeover it hosts no bubble, and is the first choice for
the next one. A node that was only cut off finds its run closed, opens a new one
and drops what others own. An entity that it still has and that no map knows
stands in a bubble placed elsewhere, so it is frozen for placement and proposed
to that bubble's node.

Amended on 2026-12-28 for Delos 0.5.5: a node that the others voted out is in
the view again only if it is told and joins anew, and one that is cut off and
has shunned all the others is never told and stays out until it is restarted
(see "A restart with the store kept").

*A lost quorum.* No beat is applied, so every lease ends and the whole world
stands still with its entities in memory. It goes on when the log does. If the
lost members do not come back, an operator has to save the world from the
members that are left and their backups, and start a new one from it. That is a
design of its own.

Amended on 2026-12-28 for Delos 0.5.5: in a group of four, once the others have
voted on a view without the lost members, those are not taken back, and the log
goes on only after all are stopped and started as one group (Delos ADR-0023,
recovery guide S-03a; not run here). That start needs a quorum of the committee
with their stores, three of four, so the store of at least one lost member too.
In a takeover the lost machines may be dead: if neither store can be had, the
chain cannot go on, and a new founding begins another.

*The times.* 2, 20, 22 and 5 seconds and one backup a second are settings to
start with. The lease has to be longer than the longest time in which the log
decides nothing after a member stops, or the other members stop too. Measured on
five machines with two cores each, in single short runs: at most 2.0 seconds on
Delos 0.5.5 and 1.2 on its main branch (a336571) after one of five was killed.
Without a failure it was up to 4.0 and 7.6 seconds, and on nodes that had just
come back 10.9 and 12.8 on the main branch. On 0.5.5 a killed node left the view
after 8 to 9 seconds, against 2 to 3 on 0.5.3. With 20 seconds the entities are
expected to run again 23 to 28 seconds after the death (estimated from decision
times of 1 to 2.5 seconds).

Measured on 2026-12-29 with these times, in three runs with five nodes and 200
entities in one process, on a machine with four cores and with a stand-in for the
signatures: all entities ran again 22.7 to 23.0 seconds after the death, and those
of the dead node went back by 0.6 to 0.7 seconds.

So 20 seconds are enough after a death. They are not enough for a stall in the
block store: H2 compacts its file while it holds the lock that storing a block
needs. The Delos project reproduced this and saw one block wait 30.3 seconds, and
at most 39 ms without the compaction. It can happen on any node at any time. The
rules stay safe then. The node stops its entities, and they run again by
themselves once it applies a recent batch of its own. If its batches don't reach
the others either, it is evicted and its entities are taken over. But a part of
the world stands still without need. So no node uses the lease before Delos has
fixed this, or the lease is made longer than the stall.

Delos main has a fix (ea75595a). On the same five machines with 800 entities, in two
runs of about nine minutes with one restart and one crash each, a node that
stayed up went at most 1.9 seconds without progress in the log, and one that had
just returned 2.9 seconds. Not measured are a network cut, a longer run and a
much larger block store. A returning node needs 13 to 27 seconds until its log is
active. That is no lost log: it has no lease before its first batch is applied.

#### Many bubbles on one machine

Proposed on 2026-12-29 at the owner's request (see "Decisions by the owner,
2026-12-28"). He accepted choices 18 to 24, which sum it up, on 2026-12-29.
Nothing of this section is built.

A world has far more bubbles than machines. This section says which machine
hosts which, how one machine divides its share, and how a share moves. Four
words:

- A *region* is one cell of the placement map with the bubble or bubbles in it. A
  bubble can also cover several regions of one machine (see "Splits and merges
  inside one machine").
- A *machine* is one member of the cluster. Where the text above says node, a
  machine is meant here.
- A *worker* is one operating system process on a machine that runs regions.
- A *stretch* is a set of regions that follow one another along the tetrahedral
  space-filling curve, the order in which `TetreeKey` numbers the cells of one
  level. It is made of whole regions. In a replay of the demo by the addressing
  study (below), cuts at the borders of split bubbles instead left 4 to 6% of
  the bubbles across two stretches once bubbles had joined again, and cuts at
  the borders of unsplit cells none.

*Two separate sizes.* Two things are chosen independently for the most part:

| | How many machines | How a machine is divided |
|---|---|---|
| Chosen for | Surviving a crash | Processors, bandwidth, batching, isolation |
| A crash loses for a while | The machine's whole share, 1/M of the world with M machines | One worker's regions |
| Seen by the log | Yes: one member, one vote, one lease, one batch per tick | No |
| Fixed cost | The member's traffic, about 1.1 MB a second whatever the number of entities (measured on Delos 0.5.5, five rented machines, 50 to 800 entities) | A process |

They meet in three places. A bigger machine is a bigger loss. The other machines
need room for a dead one's share, so none may be filled beyond (M−1)/M of what
it can carry, 80% with five. And a region has to fit into the room that a
receiver has left, so regions must stay small against a machine's share.

*The processes of one machine are not members.* They die together, and CHOAM
picks its committee by a hash that knows nothing of machines
(`Context.bftSubset` in Delos). If each of two processes on each of five machines
were a member, one machine would hold two of the four votes in about 62% of the
committees, and its death would stop the log (computed for a uniform choice).
More members do not help before there are 20: the committee stays at four.

##### Inside a machine

One small *host process* is the member. It has the identity, the log, the maps,
the lease and the backups. The workers run the bubbles and compute the ticks.
They have no identity and no vote, and the log does not know them.

- *Isolation.* Host and workers talk over Unix domain sockets, or over VM
  sockets where a worker runs in a virtual machine of its own. The messages are
  the same. The kernel separates the memory of the processes; Delos adds nothing
  to that.
- *An entity that crosses between two workers* passes through the host process,
  which decides at once. It needs no batch. Its borders are handled like those
  between machines, with ghosts. With direct handover it has a number, and the
  entity waits for a confirmed backup before its next crossing (owner,
  2026-12-31, for the first code of the node; "Moving a region").
- *The lease.* A worker asks the host how much of the lease is left and counts
  from the moment it asked, so the answer can only be too short. It also stops
  when its connection to the host ends.
- *A worker that crashes or hangs.* The host ends the process, waits until the
  operating system reports it gone, and starts its regions in another worker. The
  host knows that it is dead, so no lease has to run out. Each worker gives the
  host its state once a second, which is also what the host sends as the backup.
  About a second of movement of that worker's entities is lost.
- *The host process crashes.* That is the crash of the machine. It is kept small
  for that reason.
- *Which worker runs which region* is the machine's own business. It may change
  this at any time and without the log. Dividing its stretch into shorter
  stretches, one for each worker, keeps neighbours together at this level too.

A machine with one worker is the node of phase 3 divided in two. Choice 10, one
tick for all bubbles of a node, would then hold for each worker.

*Delos.* What it has was read in its source and documentation on 2026-12-28:

| Piece | State |
|---|---|
| Child domains (`ProcessContainerDomain`, `DelegatedDomain`) | Do not fit, and do not work yet by Delos's own list of known issues. A child runs inside its parent's process, also in a GraalVM isolate, so it is not protected from a crash of that process. It is made to be a member of a group of its own, with its own log. Children on different hosts form no group today |
| Unix domain sockets | Work, with gRPC over them and tests. Delos does not check which process is at the other end, so the permissions of the socket file are the protection |
| VM sockets | The transport exists, for Linux, with tests. No gRPC was found on top of it. They join a virtual machine and its host, not two virtual machines |

##### What a handover costs

| An entity goes | Log | Time |
|---|---|---|
| Between bubbles of one worker | No | None: the same tick. With direct handover the entity then waits for a confirmed backup before its next change of region, 0.45 to 1 s at the median and about 2 s at most, and runs on in its region meanwhile, at most to L (owner, 2026-12-31, for the first code of the node; "Moving a region") |
| Between workers of one machine | No | 0.1 ms for one entity, 0.36 ms for 1,000, 1.9 ms for 10,000 (median; 300 bytes each, over a Unix domain socket with the answer, a small benchmark on a shared 4-core machine), and the wait for the next tick, 10 ms at 100 ticks a second |
| Between machines | Yes | Median pause 0.51 s and decision 1.04 s (five rented machines, Delos 0.5.5) |

The benchmark has no gRPC and no simulation in it. The step that matters is the
one to the log, so regions that exchange many entities belong on one machine.

Amended on 2026-12-31 (D4): between machines a crossing no longer uses the log.
Its time is that of the message. A measured crossing between two machines is a
condition for merging the code of the node. It was measured on 2026-12-31 (the
measurement's page `RESULT.md`, sha256 begins 99f0c635, not in this repository):
156,868 direct crossings between five rented machines in seven runs, with test
code on the node program and not the code of the node, none lost or doubled,
also with one machine cut off for 5 s four times. In one data centre the pause
from the stop to the first step on the other machine was 31 to 34 ms at the
median, 68 to 85 at the 95th percentile and 114 to 195 at the 99th; 77 to 88%
were under one tick of 50 ms and 96 to 98% under two, and the message with its
answer was under one tick for 94 to 97%. About 25 ms of the median is the wait
for the next tick of the receiver. The path through the log, in the same runs,
took 63 to 73 ms at the median, 212 to 269 at the 95th percentile and 732 to
1,175 at the 99th; the two pauses were not taken in the same way. With 80 ms
between the machines 6% of the pauses were under one tick, and the median was
109 ms against 525 through the log. The workload had the tick of the prototype
and its 300 bytes for an entity (2,000 in the run `big`), the order of design B,
random targets at a fixed rate, and no splits or joins; the machines had two
shared cores at about 70%. No machine died, so nothing is measured for a
crossing during a takeover. The owner accepted this on 2026-12-31 as enough for
the gate on merging the code of the node (RDR-027's assumption A6, "less than
one tick in the prototype workload"), as measured and with the limit of distance
recorded: regions that exchange many entities belong in one data centre. The
advice stands for the traffic and for ghosts.

##### Each machine gets a stretch of the curve

The seed as planned hashes each cell (`RendezvousOwnershipFunction`), which
spreads neighbours over all machines. Instead, the seed sorts the regions along
the curve and cuts the line into one stretch for each machine that is not
padding, of about equal load, or of equal numbers of regions where the load is
not known. The members are taken in the order of their digests, so everyone who
computes the seed gets the same one.

Whether this is worth it was measured on the demo simulation, with the cells of
edge 512 dealt to machines in several ways. The big world has an edge of 2048,
384 cells and about 7,800 entities, two runs of five minutes. The small one has
an edge of 1024, 48 cells and about 2,000 entities, one run of ten minutes.

| Five machines | Entities changing cells that also change machine: big, big, small | Busiest machine against the mean |
|---|---|---|
| Each cell hashed | 80%, 80%, 83% | 1.20, 1.20, 1.50 |
| Groups of 4 along the curve, hashed | 44%, 44%, 40% | 1.32, 1.32, 1.86 |
| The same, at most 1.25 times the mean load at the start | 44%, 44%, 39% | 1.27, 1.24, 1.68 |
| Groups of 16 along the curve, hashed | 28%, 28%, too few cells | 1.57, 1.58 |
| **One stretch for each machine** | **20%, 17%, 34%** | 1.30, 1.28, 1.57 |
| The best grouping a search found that knew the whole run | 11%, 11%, 21% | 1.26, 1.26, 1.47 |

With ten machines in the first big run it was 90% hashed, 27% for stretches and
18% for the search. The search is not proven to be the best possible.

The number matters. In the big world about 1,700 entities changed cells each
second, so 80% are 1,360 decisions a second and 20% are 340. The most that was
measured on the rented machines is 130 a second, and where their limit lies is
not known. The count takes every change of cell, also of an entity that goes
back and forth at a border.

Does a stretch work with Luciferase's keys?

- *One range of keys.* At one level, yes: the regions of a stretch are one range
  of `TetreeKey`s. The key of a cell is the key of its parent with six bits
  added, checked for all 3,072 cells of edge 256 in the big world. All cells below a region
  are therefore one range at each level, and a split changes no border.
- *Regions of different size.* `TetreeKey.compareTo` compares the level first.
  It does not give the order along the curve for keys of different levels. The
  seed uses one level, so this does not arise in it. Where levels mix, the
  study proposes a second order next to `compareTo`, which stays as it is: shift
  each key to level 21, compare without sign, and put the coarser key first when
  they are equal.
- *Compact.* Mostly. The five stretches of the big world had one or two pieces
  each that hang together through faces, and up to three with ten machines.
  Burstedde, Holke and Isaac give a bound for tetrahedra that grows with the
  depth of the refinement (at most 2L + 1 pieces, "Bounds on the number of
  discontinuities of Morton-type space-filling curves", Theorem 2). It is for
  one root tetrahedron. The world is a cube of six, so the bound does not cover
  it directly; the study found at most 10 pieces at level 4. Mesh codes
  divide their work in this way, with weights for uneven load (t8code; Holke,
  "Scalable Algorithms for Parallel Tree-based Adaptive Mesh Refinement with
  General Element Types", arXiv 1803.04970, section 3).

*Open: how a place is addressed.* The owner has asked whether a hierarchical
address in the manner of Ted Nelson's tumblers fits the curve, with a bubble as
a span on one global line. A study of this, done on 2026-12-29, proposes to keep
the `TetreeKey`s as addresses, with the second order above, and he has not ruled
on it. Until it is settled this section fixes only that the regions have an order
along the curve and that a machine is not part of a region's address. The
placement map goes on naming a machine for each region, so it can hold any
layout.

*Consistent hashing* is the other candidate, and the owner asked for it too. It
needs no agreement on the seed, and when a machine dies only that machine's
regions move. A stretch has both properties here, because the placement is in the
log in any case. Hashing groups of cells keeps neighbours together, but groups
large enough to come near the stretches make the load uneven, and a load bound
mends only part of it. It stays where locality has no value: rendezvous hashing
goes on choosing the two members that hold a machine's backup.

##### Who arranges the layout

The members do, without a central scheduler. Two ways were weighed:

- *Compute alike.* Every member computes the same layout from the same figures
  in the log. A small change in the figures can then move many regions at once,
  and a machine may have to give up a region that it is not ready to give.
- *Propose and order.* A machine proposes one move of its own regions, and the
  log accepts it if nothing about those regions has changed since.

The second is chosen (choice 21). Only the machine that runs a region can close
its border and back it up, and the check needs no more than the region's epoch (below). So
that the proposals are sensible, every machine puts a few figures into its
batches: entities and time per tick for its share, and what crosses each end of
its stretch. No rule reads them, so a wrong figure can cause a bad proposal and
never a wrong owner.

*Balance.* Two machines that are neighbours on the curve shift the border
between them: the busier one gives regions at that end to the other, all in one
batch. To keep it from going back and forth, a border rests after a shift, a
machine takes part in one shift at a time, a shift has to relieve the busier one
by a set part of the mean load, and no receiver is filled beyond the room that is
kept for a crash.

Replayed with a rest of 30 seconds and a gain of a tenth of the mean, this made
3.6 shifts a minute in the big world, of about 200 entities each. Crossings
stayed the same (20% and 18%), but the balance hardly improved: from 1.30 to
1.20 in one run and from 1.28 to 1.27 in the other. It did not come to rest in
five minutes. A search that let every machine give away any single cell was
worse; crossings in the small world rose from 34% to over 50%. So the stretch
itself does nearly all of the work. Automatic shifts come last, after shifts that
an operator asks for.

##### Moving a region

By the rules above, moving a region means one move for each of its entities,
because the ownership map names a node for each entity. A thousand entities are
300 KB in the log. With the change below it is one entry for each region.

- *The owner follows the region.* The ownership map names the region of an
  entity, and no longer the node. The owner is the machine on which the
  placement map puts that region. For an entity that never moved, it is the
  region that holds it.
- *Epoch.* The placement map holds for each region its machine, that machine's
  run when it got the region, an *epoch* that goes up by one with each move, and
  a wait like that of an entity: who owes the region's state, from which run,
  for which epoch.
- *Fence.* Every move and removal of an entity names its region and the epoch.
  The log skips it if the epoch is not the current one. That stops an old host
  from giving away what it no longer has.

A machine moves regions, one or many, in these steps:

1. It *closes the border* of each of them. An entity that crosses one from now on
   goes through the log, even to another region of the same machine, and also
   between two regions that move together. Otherwise the state sent and the last
   backup could disagree about the region of an entity that never moved. If the
   machine dies while its receiver is being replaced by two, one of these can
   start from the state and the other from the backup, and both have the entity.
2. It waits until none of its own moves is undecided, no entity in its regions
   waits for a state, and a backup taken after step 1 is confirmed.
3. It proposes one batch: for each region the epoch and the receiver, and a
   short correction for each entity in them, or placed in them by the ownership
   map, that is in another region than the map says. The log takes all of it or
   nothing.
4. It runs the regions until it applies the batch. Then it stops them and sends
   the states of all of them together.
5. The receiver starts them when it has the states. It reports the arrival once
   a backup that holds them is confirmed.

A crossing into a region that has moved meanwhile is still valid, because it
names a region and not a machine. An operator can ask a machine to give away all
its regions before maintenance; that is the same entry many times.

The pause of a moved region is one message long, plus the start at the
receiver. It has not been measured.

Amended on 2026-12-31 (D4): that the owner follows the region is now all there
is to ownership, and the log names no entity. The fence of a region move
stands: an entry with an old epoch is skipped.

How a region moves between living nodes under direct handover is a proposal in
RDR-027 ("Failure comparison and shared rules"): the closed border and the
backup after it, both named there as this document's proposal, and rules 1 to 4
for a live region. The first trial there keeps the regions fixed, and splits and
joins are unresolved. RDR-027 is accepted and still marks these rules as
proposed, and nothing is to be built from them before they are settled. That a
move needs four members stays (owner, 2026-12-31; "Fewer than four nodes"). For
the steps above it means:

- *Step 1.* While a border is closed, each crossing of it is a handover, also
  between two regions of one machine. What a crossing inside a machine needs
  at other times is the same, see below.
- *Step 2.* The machine waits until a backup taken after step 1 is confirmed. It
  waits for no single entity, because what is not settled goes with the region
  (rule 3). So a busy border does not hold the move up. The same is meant for a
  split and a join of regions, which no model has.
- *Step 3.* The batch holds the epoch and the receiver of each region. The
  corrections go.
- *Steps 4 and 5.* The state that is sent (`RegionState`) has to hold all that
  rule 3 lists. Today it holds the region, its epoch and its entities only.
- *As built, below.* "Not in one batch" and the correction for an entity that
  leaves late concern moves in the log, and go.

What the rules mean for the classes that are built:

- *Rule 1, who reports.* Nothing built makes a report. A node will have to
  report for the regions that its own maps give it, and the new host of a region
  only once it has the state.
- *Rule 2, the old backup.* As built a backup of the old node also holds the
  regions that it has given away and still keeps for sending (`Backup.given`),
  and the receiver reports the arrival only once a backup of its own with them
  is confirmed (step 5). That meets the rule as long as `given` also has what
  rule 3 lists.
- *Rule 4, the old node dies first.* As built the takeover of the dead run also
  takes in the regions that it had given away and not sent
  (`OwnershipMaps.applyTakeover`). What is new is that their new host waits for
  the reports.

The evidence is the TLA+ model of 2026-12-31 ("How
a handover survives a crash"), with its authors' corrections of the same day.
The old node sends the whole state of the region once it has applied the move.
One search was complete, with 862,416 states, within these bounds: three nodes,
three regions in a row, one entity, one keeper for each backup and a distance
limit of one region; at most one crash, one takeover, one move of a region, one
more backup with its confirmation, one death and two steps, and no node more
than one entry of the log behind. So it is no evidence for two keepers. It has
the later rules: numbers that start at one after a takeover, and reports from
all regions. In the model a keeper keeps the confirmed backup when a later one
arrives, which the code does not do today, so the results hold only with that
change. Random courses with two entities, four nodes, one or two moves and up to
three crashes found no fault and were not complete (2.5 to 4 million states
each). Nor did five random runs with four nodes, region moves, saves and births,
with the wait everywhere (2.6 to 4.1 million).

Leaving out any of rules 1 to 3 gives a fault. Rule 2 was shown on one path only
and not in the complete run. Without rule 4 nothing is lost or doubled, but the
region gets no host again. One more rule has to be built: the new host takes no
handover for the region before it holds the region's state. The model takes that
for granted, and leaving it out was not tried. These runs have no closed border
and no wait for a backup, so they say nothing for or against the first two
steps. Splits, joins and strict regions are not in them.

*Moves of an entity between two regions of one node.* Today such a move has no
number, no entry in the log and no wait (`RunRule.java:143`,
`OwnershipNode.java:825`). With direct handover every change of region is a
numbered handover, and the entity waits for a confirmed backup before it goes on
to another region, also inside a node. The owner accepted that wait for the
first code of the node on 2026-12-31 ("Decisions by the owner, 2026-12-31").
Whether it is taken away later is not decided. RDR-027 ("Failure comparison and
shared rules") and the pure logic have the same form.

What it costs was estimated from four recordings of the predator-prey demo, each
of 80 seconds with 7,000 to 7,700 entities (the model's page `held-in-a-node.md`
of 2026-12-31, sha256 begins 80e583c1, not in this repository). The cells were
spread over five nodes, with a backup every second and a distance limit of 64
units. Confirmation was taken as 0.3 s and as 1 s after the backup.

| Cell edge | Crossings inside a node, for each entity and minute | Held | Of all these crossings, standing still at the limit |
|---|---|---|---|
| 1024 | 4.1 to 4.2 | 6 to 11% | 0.2 to 1.2% |
| 512 | 11.2 to 11.6 | 11 to 21% | 0.3 to 2.4% |
| 256 | 22.9 to 25.7 | 23 to 48% | 0.6 to 5% |

An entity that is held runs on in its old region and stands still only at the
limit. A wait takes 0.45 to 1 s at the median and about 2 s at most. The limits
of the estimate: no node fails in it, so it says nothing about the 22 seconds
and more at the border of a dead node. The recordings have one position a
second, joined by straight lines, which leaves out short turns at a border, so
there are more crossings and holds than counted. Entities cross exactly at the
border, without a margin, which makes it fewer in practice. What else it costs
an entity to be held was not measured.

To keep the number and drop the wait inside a node is the one later form that
remains. It holds in the model only if one entry in the log takes over all
regions of a dead node: with separate entries a complete run with three nodes
and one crash ran an entity twice, and three random runs with one entry found no
fault. A region may then also leave its node only after a confirmed backup from
after its border had closed. As built one takeover entry already takes all
regions of a dead run. The form with the wait holds with separate entries too
(76,216 states with one crash, 747,508 with two). Moves without a number are
rejected ("Taking over a dead node's entities", *What is kept from a dead run*).

As built (`RegionsToGive`, `OwnershipNode`), with what the steps leave open:

- *Requests.* `give` names regions and a receiver, `empty` gives all regions of a
  node to the others in pieces of the curve, and `fill` gets a node, one that has
  come back for example, as many regions as the others have: the stretch that
  leaves these the most alike. Nothing calls `fill` by itself (choice 24). They
  are methods of the node; the operator's entry point below is not built yet.
- *Each region by itself.* Regions asked for together go as soon as each is ready,
  so they may go in several batches. A batch has one receiver, and one such batch
  of a node is undecided at a time.
- *Before it goes.* Once the backup is confirmed the node proposes no further
  move out of the region. An entity that leaves it then goes with the region, and
  a correction tells the log where it is.
- *Not in one batch.* An entity may not go into a region in the batch that gives
  the region away. The log would move the entity first, and the state sent with the
  region would not have it. The first tests on CHOAM found this.
- *A receiver that is lost.* If it leaves the view, or its run ends, before the
  batch is proposed, the node keeps the region and opens the border again. If the
  batch is undecided, it waits for the log.
- An emptied machine can get regions again, in a takeover, for as long as it runs.

##### When a machine dies

The takeover above keeps its lease, its eviction and its backups. Three things
change:

- *The same entry.* A dead machine's regions change hands by the entry of a
  region move, all in one batch, instead of one move for each entity. The entry
  names one backup by its run and tick, and all new hosts start from that one.
  It keeps a wait for a third machine, unless the backup shows that the state had
  arrived.
- *The right run.* The placement map says in which run a region was given to its
  machine, and the takeover uses a backup of that run. A machine that restarts
  and dies again before it has its regions back would otherwise leave an empty
  newer backup, and its entities would be lost. The takeover as designed on
  2026-12-28 asks for the backup of the evicted run, or for that of the last
  run, and has this gap. The two members that hold backups therefore keep the
  newest complete one of each run, not only of the last. (With direct handover,
  for each run the confirmed one and every later one that they have answered
  for: "Direct handover", *What a keeper holds*.) They drop that of an earlier
  run once the maps name the run no more: no region is recorded for it, and no
  state is awaited from it. If the run left no backup, the takeover still
  happens, and goes on from what the maps hold.
- *The wait goes on until the state is safe again.* After a takeover each new host
  waits for the state in the backup named, as it would for that of a machine, until
  it reports the arrival. The maps name the dead run for as long, so the backup is
  kept, and if the new host dies too, the next one starts from the same backup.
- *Not from an old backup.* A batch says which backup of its run was the last that
  both members confirmed, and the map keeps the newest of these. The log skips a
  takeover that names an older one. A member that was cut off can hold a backup
  from before a region was given away. An entity that never moved can stand in it
  in a region that the dead machine still had, and run at the region's receiver as
  well. The leader takes another member's backup, or none. A member answers the
  leader once it has applied the end of the run, and takes no backup of that run
  from then on, so the one that the takeover names is still there.
- *Which place counts.* A new host takes up an entity from a state only if the maps
  put it on that host at that version, or do not know it and the state has version
  0. The takeover names the region of each entity where the backup and the maps
  differ, as a region move does.
- *When a tombstone goes.* Rule 5 asks the creator alone, because an entity that
  never moved could be nowhere else. That is no longer so: it goes along when its
  region moves, and it is in backups. A tombstone is therefore dropped once three
  things hold. Every run that has a region has confirmed a backup made after the
  removal. No region waits for a state that is older than the removal: that of a
  region move is as old as the move, that of a takeover as old as the backup. And
  for a region that still waits for a machine's state, the run that sent it has
  confirmed such a backup too, because the next one starts from its backup if that
  machine dies first.
- *Who takes over.* "The member with the fewest bubbles" is replaced. The table
  shows the choices, by the same replay in the big world, as the mean over the
  machine that dies and the time.

| Who gets the dead machine's stretch | Busiest survivor against the mean before | Regions that move | Crossings afterwards |
|---|---|---|---|
| Its two neighbours on the curve | 1.71 and 1.73, at worst 2.59 | 20% | 16% and 14% |
| **All survivors, one piece of the stretch each** | 1.27 and 1.33, at worst 1.72 | 20% | 20% and 18% |
| All, with new stretches for everyone | 1.27, at worst 1.30 | 39% and 41% | 16% and 14% |
| Each region by hash | 1.46 and 1.52, at worst 1.98 | 20% | 30% and 29% |

With five machines the four survivors must carry 1.25 on average. One piece for
each survivor comes close to that and moves nothing else, so it is chosen (choice 22): the
least busy survivor gets the longest piece. A machine then has two stretches for
a while. Giving the stretch to the two neighbours would keep the layout tidier
and need up to twice the room on each machine.

Amended on 2026-12-31 (D4): the one entry, the right run, the wait until the
state is safe again, the rule against an old backup, and who takes over stand.
"Which place counts" and "When a tombstone goes" fall away with the entities in
the log. So does the wait for a third machine where it is for a single entity.
What "The right run" says about the newest backup is replaced: a keeper holds
the confirmed backup and every later one that it has answered for. Its last
sentence no longer holds either: the maps hold nothing to go on from. A region
for whose confirmed backup the search finds no copy is stopped, and one that
never had one starts empty, or from the save during a load.

##### What the rules by region replace

Built on 2026-12-29, in `format` 4 (phase 5, step 2). The sections before "Many bubbles on one machine" describe `format`
3. These points of theirs no longer hold:

- *A move names regions, not nodes.* It holds the region that the entity leaves,
  that region's epoch, and the region it goes to. Whoever hosts the target region
  when the log decides gets the entity. `source_run` is gone from every entry, and
  so are the changes of the placement map in an ordinary batch.
- *Nothing is frozen for placement.* An entity is where its region is, so no node
  can own one whose bubble is elsewhere.
- *A closed run is like a stopped process.* A live node whose run is closed, by an
  eviction or by a late opening, forgets its entities, the states that it holds
  and its undecided batches, and opens a new run. It used to keep its memory and
  propose its moves and removals again. The new run gets the regions of the old
  one back by a takeover, from the last backup. So one way serves every end of a
  run. What the old run did after its last backup is lost, as in a crash. That
  includes a removal: an entity that never moved and was deleted after the last
  backup is in the world again.
- *Without a backup* a takeover goes on from the snapshots in the maps, and
  entities that never moved are lost. That is so if no member has one, and always
  on nodes that are set to make none.
- *Takeovers have one form.* The member whose entry evicted the node leads; if it
  has been evicted too, whoever leads its takeover. A node that is back leads those
  of its own earlier runs. The log skips a second takeover of one run. With
  direct handover there is a second form, for a node that never opened a run
  (the nineteenth decision of 2026-12-31).
- *An operator's command* is a silent entry that evicts at once, without a second
  member, and a takeover with the one receiver that he names. It works on a node
  that has opened a run. As built, the regions that a seed gives to a node that
  never opened one stay where they are. With direct handover an operator can
  give them away (the nineteenth decision of 2026-12-31).
- *The last host's state counts.* An entity can come to a region that its host is
  about to give away: the move is decided before the region's, and the host learns
  of both later. It takes up the entity's state and runs it, and the region goes
  before the arrival is in the log. The maps then still await the state from the
  node before. The next host goes on from what came with the region, which is
  newer. The random schedules found this, and the model has it (`Passing`).
- *An entity whose state has not come* is left out of its region's state and of a
  backup, because what the host has of it is an older snapshot.

Amended on 2026-12-31 (D4): that nothing is frozen for placement, that a closed
run is like a stopped process, the one form of takeover and the operator's
command stand. The first point falls away, as no move of an entity is in the
log. So do "The last host's state counts" and the last point, which speak of an
entity that the maps await. "Without a backup" is replaced: a region for whose
confirmed backup the search finds no copy is stopped, and one that never had a
confirmed backup starts empty, or from the save during a load ("Taking over a
dead node's entities").

##### Splits and merges inside one machine

D14 sends splits and merges to CHOAM in an RDR of their own. The owner narrowed
that on 2026-12-29: only those between machines go through the log, and those
inside one machine stay local. How this is done is proposed here:

- *Bubbles change, regions do not.* A machine splits and merges its bubbles as
  it likes and tells nobody. The other machines know its regions and not its
  bubbles. The regions in the placement map stay as they are.
- *Inside a region.* A split has to keep the clearance that RDR-024 asks for, and
  the smallest leaf is fixed for the world, since the distance limit L is
  computed from it.
- *Across regions.* A bubble may cover a cell above the regions if every region
  in that cell is on this machine. An entity in such a bubble belongs to the
  region that its position is in, or, once it has left the bubble's cell, to the
  last one it was in. Backups name the region of each entity, so that a takeover
  can still hand out the regions one by one.
- *Before a region moves.* The machine first splits every bubble that reaches
  across the border it is about to close (step 1 above). The move itself is as
  described.
- *Between machines.* A merge of bubbles on two machines is a move of regions to
  one of them, through the log, and then a local merge. A split whose parts go to
  two machines is a local split and then a move.
- *Finer or coarser regions.* A region is the smallest thing that can move. One
  that is too full for any machine has to be divided in the placement map before
  its parts can go to different machines. Dividing a region, or joining eight,
  goes through the log and stays with the separate RDR.

##### What was checked, and what was not

The rules for moving regions and for the takeover were run in a small model on
2026-12-29, with random schedules: three machines, three regions, one entity,
restarts, up to two crashes or cut-offs, and each machine applying the log at its
own pace.

- With the rules as written: 37,245 schedules with 79,199 proposed moves and
  18,918 takeovers. No two machines ran the entity, and it was running at the end
  of each.
- Earlier versions of the rules failed in 1 to 13 of 10,000 schedules: the entity
  was in the end run by nobody. The rule on the run of a backup and the takeover
  without a backup come from those.
- With one rule broken, the model finds the fault: no epoch, an open border, a
  takeover that ends every wait, an arrival reported before its backup, no
  corrections, states sent one by one, the backup of the wrong run. Without the
  condition in step 2 that no entity waits for a state it found none in 17,453
  schedules, so that condition may be more than is needed.

The model is no proof. It takes the argument for the lease from the section
above, puts the content of the backup into the takeover entry instead of
fetching it afterwards, and has no removals, tombstones, checkpoints or second
entity. A TLA+ model of the full rules comes before any code.
It was made the same day, see below.

Bubbles that cover several regions are not in the model either.

*The TLA+ model* is in `formal/ownership`, with a README that lists its limits. It
has three nodes, two regions and one entity, and adds what the small model lacked:
removals and tombstones, backups that each member holds by itself and that a
takeover only names, the dropping of backups, and the age of a state. It found four
gaps in the rules as they stood that morning: the border between two regions that
move together, the old backup, and two in the dropping of tombstones. Without the
first or the second of the new rules the model runs the entity on two nodes, and
without either of the others it runs a removed entity again. With all rules it
found no fault in any of the configurations listed there. Most of the other rules
were left out in turn, and each time but one the model found a fault. Without the
corrections nothing runs twice and nothing is lost, but an entity goes on from an
old state.
The exception is that states of regions that move together are sent together: with
the new border rule they may also come one by one.

Not measured: workers in separate processes under the real simulation, the state
of a region on the wire, and any of this on more than one machine.

#### Saving a world

Built on 2026-12-29: the rules first, in `format` 5, then the nodes and the files,
in `format` 6. The owner approved the design of saves on that day. What is missing
is at the end of "Loading a world".

The log orders everything that moves an entity between nodes, so a place in it is
a place at which the whole world can be written down without stopping it. This is
a snapshot of a distributed system in the known sense, with the log in place of
the markers on each connection.

- *The mark.* A node to which a save is due sets `mark` in its next batch, or
  submits an empty batch for it. It asks for no second mark while one of its own
  is undecided. The batch identifier names the mark. A repeated batch is ignored
  like any other, its mark with it. Batch 0 cannot be a mark.
- *A node's part.* When a node has carried out the effects of the mark's batch,
  and before those of the next one, it writes down what it would put into a
  backup: the state of each region that it hosts, the regions and the entities
  that it has given away and whose arrival the log does not have yet. So a part
  is a `Backup`, taken at a height that all nodes share. A node that applies
  blocks faster than its stores follow keeps a copy of the maps at the mark. The
  world runs on: nodes come to the mark at different times.
- *Putting it together* (`WorldCut`). All maps are equal at the mark. A region is
  taken from its host if the host has its state, otherwise from the node that
  gave it away. The same holds for a single entity that is on its way; if its
  source has lost it, the snapshot in the map counts, from which its owner would
  go on too. What the maps have at another version is left out, and so is an
  entity whose removal is proposed.
- *What a save is worth.* No entity is missing or there twice, and none is older
  than it was when the mark was decided, unless a node stopped in between. The
  result says which nodes' parts it lacks. One that lacks any is no save.
- *A node that stops around the mark* writes no part. If the maps at the mark
  still name it as a host, that save cannot be completed, and the next one,
  after the takeover, can.

Amended on 2026-12-31 (D4): the mark, a part for each node and the files stand.
The log no longer orders the crossings, so the mark alone is no clean cut. A
node can write its part and then hand an entity over, and the target can take it
before it writes its own part. The entity is then in the save twice. The other
way round, it can be in neither part. RDR-027 ("Saves and recovery") has the
rules for the cut. For this document they mean:

- *Messages.* Every message between regions, receipts and reports included,
  carries the latest save mark that its sender has recorded. A receiver that is
  behind the mark holds the message until its own log has reached the mark, and
  no longer. By then it has its part or never will. So the handover changes too,
  and not only how the parts are put together.
- *Parts.* A part holds, for each region, its epoch, the numbers sent and
  received for each ordered pair of regions with their gaps, and both lists:
  what the region has handed over and not settled, and what it has accepted. By
  RDR-027 it also holds the seals that closed old numbers after a takeover, the
  mappings of what was still owed to new numbers ("Reconciling a failed
  sender"), what became of each creation, and how far the identifiers have been
  given out ("Deferred creation"). For strict regions it holds both phase
  boundaries, the original slot of each promise with its mapping to a new stream
  and slot, the evidence of what has been put in, the phase commits, and the
  effects and promises ("Strict execution"). Evidence that an unfinished save
  still needs stays in the part after it has been acknowledged.
- *Putting it together.* The epochs are checked. An entity counts from the part
  that has it under the highest number. One that has left a part and is in no
  other is taken from what its source owes. A save that does not match is
  refused, and the next mark is tried.
- *Before a load.* The identifier of a handover holds the number of the load
  ("Restart"). What a save holds as pending is restored under the new number,
  with every record that refers to it, and a message from before the load is
  refused.

Saves under direct handover are open again (RDR-027, "Saves and recovery"). A
simple cut loses an entity. The receiver's node writes its part at the mark. The
sender's node has not read the mark yet, hands an entity over, and dies without
a part. If its successor writes one in its place, the entity is in neither part.
The other order can lock up. The takeover comes before the mark, and a receiver
writes its part and sends its report with the new mark. If the new host holds
the report until it has written its own part, it never gets that far.

There is a candidate for the rules, agreed in a first cut among the authors
on 2026-12-31. RDR-027 carries it. The model has checked it
within small bounds, and how a result is kept in a model of its own. How a save
is loaded is in no model yet. How the result is kept is proposed below ("How a
save is published").

- A host makes its part, or refuses, in the step in which it applies the mark,
  and goes on applying its log. A region that still waits for the reports of a
  takeover gets no part.
- Nobody makes a part later. The successor of a dead node does not, and neither
  does a region whose takeover was open at the mark.
- A save that lacks a part for one of these reasons is given up for good, and so
  is one whose parts contradict each other. The last complete save stays,
  nothing that is owed is cleared, and a new mark is taken after the recovery.
- A message is held for a mark only until the receiver's own log has reached it.
  No node waits to hear what became of a save.
- What is owed is matched with what was accepted by the entity and the number of
  its handover, never by the number in the stream.

The TLA+ model has these rules since 2026-12-31 (the model's page `saves.md`,
sha256 begins cf4db2bc, not in this repository). No complete save was wrong in
it, and nothing in the running world waited for a save. The complete runs had
three nodes, three regions, one entity, one keeper, one mark, and no node more
than one entry behind. With one crash and one takeover they had 116,609 states
if reports are made at the takeover entry, and 351,785 if they are made at any
time. With two takeovers it was 1,029,592 and 4,913,560, and 3,571,984 with a
move of a region beside the takeover. A model of the result alone had 138,054
states, with two hosts, two saves, one crash and two restarts. With any of the
rules broken the model finds a fault, for most of them in a single course. That
a region whose takeover was open gets no late part matters only with a second
failure: a region has an entity and records it at the mark, its node fails
before any backup has the entity, and the region that had sent it, whose
takeover was open at the mark, starts with it again. A part made late there puts
the entity into the save twice.

Not in these runs: loading itself, receipts sent directly (these have runs of
their own, see "How a save is published"), effects, strict regions, more than
one open save, two entities in a complete run, a store that fails while it keeps
a result, splits and joins.

What there is today, read in the code on 2026-12-31:

- *How a save begins.* With a batch in the log whose `mark` is SAVE or STOP
  (`Batch.Mark`, `Batch.java:43`). The mark has the name of that batch and its
  height. `OwnershipMaps.applyMark` (`:185-196`) gives it no effect while a
  world is being loaded. Each node whose run is open at that place makes its
  part while it applies the batch, and hands it to its program
  (`OwnershipNode.marked`, `:1278-1298`), which writes it to its own disk
  (`AnimalSaves.write`, `:68-86`).
- *Who puts it together.* No node. The operator copies the parts of all nodes
  into one folder and runs `animal-node complete`
  (`AnimalNodeMain.java:220-243`), which calls `ClusterSaveFiles.complete`
  (`:99-134`) and through it `WorldCut.of`. The save is complete when the
  manifest `world.pb` is written, as the last file
  (`WorldSaveFiles.java:60-76`).
- *How a mark fails.* Nothing records it. `complete` returns what is missing or
  throws, the program prints that and exits with 1, and the next call tries
  again. The maps, their checkpoint and the log have no record of the result of
  a mark, good or bad. `Batch.Mark.GO_ON` ends the standstill and says nothing
  of a save. The file `stopped` says that one node has written its part. A node
  forgets that it asked for a mark when the mark is applied (`:1282`), and
  `SaveTimer` counts from there, so the next mark comes after the interval
  whatever became of this one.
- *A node that was away.* It learns of the marks and of no result, since there
  is none. One that was only cut off reads the blocks that it missed. At a mark
  that lies before the entry that ended its run it still writes its part, late.
  One that starts again reads the old blocks before its new run is open, and
  writes no part for the marks in them. One that gets a checkpoint in place of
  blocks (`OwnershipNode.restore`, `:1327-1348`) does not even learn that there
  was a mark.
- *A late part.* It cannot harm a complete save. Each mark has a folder of its
  own, named by height and batch (`ClusterSaveFiles.write`, `:65-91`), files are
  replaced whole (`SafeFiles.replace`), and a save is read from its manifest
  without the nodes' parts. But a late part can make an old mark whole, at any
  later time. Today that is right, as the part is what the node had at the mark.
  With the candidate the mark may have been refused by then, and nothing would
  keep `complete` from making a save of it, nor `newest`, which only tests call
  so far, from taking it for the last one if no higher mark is whole. The
  operator names the save that a new world starts from, and nothing would warn
  him.
- *What is held at a mark.* Nothing. The part is made in the same step in which
  the mark is applied, under the lock of the log, and no message carries a mark.
  What the node keeps back is a state that comes before its own log has the
  move. It is kept by its version or epoch until the maps show that move
  (`HandoverStates.receive`, `:245`; `RegionStates.receive`, `:165`). That is
  enough as long as the log orders every crossing.

So the end that a mark lacks is this: neither the log nor the maps nor the
folder has a place for "refused", and "complete" stands only in the folder where
someone put the parts together. No node learns either.

Two of the reasons to give a save up can be found from what a part holds today.
A lost part shows as `WorldCut.Missing`: the maps at the mark, equal in all
parts, are the fixed list of regions, hosts and epochs that RDR-027 asks for.
The course above in which the sender's node dies without a part is refused by
that already. But it only stays incomplete, and nobody can tell a lost or
refused part from one that is only late in the copying. A takeover before the
mark shows in the maps as a region that waits for a backup
(`Hosting.Wait.held`). `WorldCut` does not refuse it by that: once the new host
has the backup, its part has the region, reconciled or not, and the cut counts
as whole. The new host itself knows whether it still waits for reports. The maps
know it a little later, because the wait in them ends only with a confirmed
backup of the new host. The proposal below goes by the maps and refuses the few
good marks between the two, since then no node has to say anything. The other
reason, seals and lists that do not match, has nothing in the part to go by.

The lock-up above comes from a part that waits. A node makes its part today
while it applies the mark, and does not wait. That has to stay so, and a node
must never stop applying its log for a mark. Then a message that is held for the
mark is free as soon as the receiver's own log is there, whatever becomes of the
save.

What the candidate needs beyond this was not designed in the first cut: who puts
a save together and tells the log, where the result is kept and which record
counts, what a checkpoint and a node that connects again say about it, and what
each class has to change. RDR-027 leaves this to this document. The proposal is
under "How a save is published" below.

RDR-027 also has the five cases of the model in a table. Against `WorldCut` as
built: the first, a sender that dies before its part, stays incomplete, without
a final result. The second, a takeover open at the mark, is refused only while
the new host has not taken the backup up. The third, a confirmation or a summary
that crosses the mark, and the fifth, a retry in a new stream, cannot be seen at
all, since a part has no lists and no numbers. The fourth, late parts, a new
start of the program and the next mark, fails, because no result is kept. A new
start of the program alone does no harm today: it makes the same save from the
same parts.

What stands is how a save is loaded: what is owed is matched by the entity and
the number of its handover, and never by its number in the stream. In the model
matching by the stream brought an entity back twice, even where a save with
streams of different epochs was refused.

RDR-027 names the values that `WorldCut` has to check. Where slots are recorded
one by one, a slot is buffered, put in, carried over to a new number, or closed
without use; the first trial with fixed regions does without such records and
without seals, and has no saves. A creation is reserved, delivered or retired
("Reconciling a failed sender"). Parts that contradict each other in these are
refused, and so is a save in which only one end has recorded the seal of a
stream. For a promise an original slot counts as done only with the evidence
that this input was put in, directly or through the mapping, and all others are
still open after a load. `WorldCut.Missing` can name only a state that is not
there. Parts that disagree need a finding of their own.

`WorldCut` as built does not see such a fault. `isComplete` looks only at
missing states, and no main code reads `repeated`. An entity that crossed
directly and is in no part is missed by nobody. For an entity that the maps have
and no part has, `WorldCut` takes the snapshot in the map, which can be from an
old logged move. That goes too. All this changes before the first direct
handover in a world that is saved. The sentence that no entity is missing or
there twice then rests on the new rules.

A save takes the place of the one before it only once it has been put together
and checked. Until then the earlier one is the last complete save. In the folder
where the parts come together the files do this already: each mark has a folder
of its own, its manifest is written last, and `SaveRetention.clear` counts only
whole saves. Two things are missing, and both are proposed under "How a save is
published". The check has to cover the handovers, as above. And a node clears
its own folder by age, without knowing which saves became whole
(`SaveRetention.clearOwn`), so after a day of saves that did not, it can delete
its part of the last one that did.

The random schedules take every block for a mark and put the world together at
each one for which the parts are there. In 600 schedules that gave about 9,400
whole worlds. Among them were 1,960 entities and 177 regions that were on their
way at the mark. Leaving out what is on its way, or taking the parts before the
effects of the batch, fails them. The search in which identifiers are used again
is not checked, because the check cannot tell the two lives of one apart.

As built on the nodes (`OwnershipNode`):

- *Who asks* (`SaveTimer`). A world can be saved every so often, by default every
  five minutes from the last mark. The first member of the view asks for the mark.
  Each further one asks if there is none ten seconds after the one before it was
  due. Two marks do no harm. `OwnershipNode.save` asks at once.
- *A planned stop* (`OwnershipNode.standStill`). The mark *stop* is a save, and from
  it on no node runs an entity, proposes a crossing or removes anything. So the
  save has all that ever happened. The nodes go on applying the log and renewing
  their leases until they are stopped. If the save fails, a batch with *go on* sets
  the world going again. Whether the world stands is in the maps and in their
  checkpoint. Two operators who ask two nodes for a stop and for going on at the
  same time get them in the order of the log. The regions of a node that is dead are
  taken over while the world stands, and a save asked for after that is a last save
  as well.
- *Writing it down* (`ClusterSaveFiles`). A node hands its part to its program,
  which writes it on another thread, with a checksum, into a folder that is named
  after the mark. When the parts of all nodes that the maps at the mark ask for are
  in one folder, any program puts them together, writes the world in the format of
  a world on one machine (`world.proto`) and its manifest last. Without a manifest
  the folder is no save. Only the parts asked for count, so whoever does it
  makes the same save.

##### How a save is published

Proposed on 2026-12-31 by this document for worlds with direct handover. The
owner has not decided it, and it is not built. The result of a mark and the
order of the files are modelled within small bounds (the end of this section);
the list of saves, the folders that are kept aside and loading are in no model.
It says who puts a save together, where the result of a mark is kept, what
happens at each point where something can stop, what a part holds, and what a
load checks.

The proposal in short: the mark names two nodes that put the save together, each
by itself. Each writes the whole save to its disk under a name that no reader
takes for a save, and says so in the log with the checksum. When both have said
the same, the maps call the mark complete, and only then does the save get its
name. Any refusal before that ends the mark for good. So the result is worked
out from the log alone, by the same rule on every node.

*Who puts it together.* There are two ways. In the first the operator keeps
doing it with `animal-node complete`, and the program gets a way to put the
result into the log, by a file in a node's directory as for a stop (`StopFile`)
or by a request. It needs no new messages between nodes. But the saves of every
five minutes would become whole only when somebody collects their parts, and
since only one mark is open at a time, each would hold up the next. After a stop
of all nodes the world would go back to the last time that somebody did it. In
the second way the nodes do it. This document recommends the second, because by
the owner's decision of 2026-12-31 the age of the last complete save is what a
stop of all nodes costs.

What that costs: every host sends its part to two nodes. A part is about as
large as a backup, which goes to two keepers once a second already, so this is
about one more of these in five minutes. The two nodes spend the time and the
memory for putting the world together, outside the lock of the log, and the disk
for the save. The log gets two small entries for each save, in batches that are
sent anyway. None of this has been measured. `animal-node complete` stays, for
repair, as described below.

*The mark.* A batch with *save* or *stop* also names the *holders* of the save,
by node and run: the node that asks for it, and one other on another machine,
which it picks as it picks a keeper (`Backups.keepers`). It names only itself if
no other node has an open run. A mark that takes effect opens and gets the next
number, counted from one in each world. At most one mark is open.

- While a mark is open, a further *save* has no effect, as a mark has none today
  while a world is being loaded. Two nodes that ask at the same time do no harm.
- A *stop* always takes effect on the running of the world. If a mark is open,
  the *stop* ends that one as refused and opens itself.
- Two open marks might be safe as cuts, since each has its own parts. No run of
  the model has had two, and with one the maps have one result to keep and a
  message one number to carry.

*Refused at once.* When the mark is applied, the maps look for a reason why
there can be no whole save. They are the same on every node, so all come to the
same answer and no message is needed. The mark is then refused without having
been open, and nobody makes a part. The reasons are these:

- A region has been taken over, and no confirmed backup of its new host has it
  yet (`Hosting.Wait.held`). That is a little stricter than the rule of the
  model, by which the reports have to be in. It costs the marks of about the
  first two seconds after a region starts again. In exchange no node has to say
  anything, and a region that is in a confirmed backup of its new host has had
  all reports that were due, because no backup is made before.
- A region is on a node whose run has ended, or that has not opened one.
- A region is stopped. Its entities are in no part, and the last complete save
  may be the only place that has them. When an operator has started it again,
  the first reason in this list holds until its new host has a confirmed backup.
  So a stopped region refuses every mark, and if nobody has its base, no mark is
  ever complete again in this world ("A node and both its keepers dying
  together"). The owner decided on 2027-01-01 that it does not stand: a world
  may be saved without such a region. Until that is designed, the refusal holds.
- A holder has no open run, or there is only one although a second node has an
  open run.

*Refused by a node.* If the mark has opened, every host makes its part in the
step in which it applies the mark, or refuses in that step. It refuses if the
maps name it as the host of a region that it does not run and that is not on its
way to it from another node, or if it cannot write its part down. A refusal is
an entry in the node's next batch, with the number of the mark and the reason. A
node that refuses sends no part for that mark, then or later. A holder refuses
too:

- if the run of a host whose part it lacks has ended by the log. The successor
  makes no part, and a part that comes from such a run afterwards is not taken;
- if the parts contradict each other;
- if it cannot write the save;
- if a part is missing 60 seconds after the mark. After 120 seconds any node may
  refuse. Both times are guesses to be measured. They have to be shorter than
  the time between two saves. They do not affect what is right, since the log
  decides whether the refusal or the save came first.

*The result.* The maps keep the open mark and what the holders have said. The
first of these to happen ends it, and nothing that comes later about the same
mark has an effect:

| Applied while mark *n* is open | What the maps make of it |
|---|---|
| *Prepared(n, checksum)* from a holder, in the run that the mark names, and the other has not said it yet | Noted. The mark stays open |
| The same from the last holder, with the same checksum | *n* is complete, with that checksum |
| The same with another checksum | *n* is refused: the holders disagree |
| *Refused(n, reason)* from any node with an open run | *n* is refused |
| The run of a holder ends, because it is put out or opens a new one | *n* is refused |
| A *stop* | *n* is refused, and the *stop* opens the next one or is refused at once |
| Any of these entries with a number that is not open | Nothing |

A host that has refused has sent no part. So the holders cannot have prepared
the save, and a refusal by one node and parts from the others cannot end in a
complete save. A refusal for lateness can meet a save that is just being
prepared. Then the order in the log decides, and a holder that has prepared in
vain throws its files away.

*What the maps and the checkpoint hold:* the number of the last mark that
opened; the open mark, with its batch, height, holders and what they have said;
the last complete one, with its batch, height, checksum and holders; and the
last refused one with its reason, for the reports. That is of fixed size. By it
a node can say how some marks ended. One that is newer than the last complete
one, not open, and not newer than the last that has opened in these maps, was
refused. Of one that is older than the last complete one, and of one that these
maps have not reached, they say nothing, and nothing may be deleted on that
ground (*After a cut, a restart or a checkpoint* below).

*Which one counts.* The log is the authority on the result, and the maps are
what it says. The files follow it.

A *proof* is a record on a disk of how a mark ended. It has two forms, and this
document means either wherever it says proof:

- `result.pb` in the folder of the mark: the number of the load, the mark, its
  height, its holders, and complete with the checksum or refused with the
  reason.
- the entry with a result for that mark in a node's list of saves, `saves.pb`
  (*The list of saves* below): the load, the mark, the holders, and the same
  result.

Only a node writes a proof, and only when it applies the entry that ends the
mark in the log of this load, or from the maps of a checkpoint of that log which
it has checked against the chain and installed. No program of the operator
writes one, and none is made up from files that are found or from the other
form. It says nothing about the node that wrote it, so one form from any node is
enough, also when the other form is lost. It is checked against the load, the
mark and the checksum of the manifest. An entry without a result is no proof. A
`world.pb` counts as a save only with a proof that says *complete* with the
checksum of this manifest, and a copy of that proof lies beside it. If the two
do not agree, the folder is no save. The checksum is the one that already names
a save when it is loaded (`SavedWorld.id`).

If two proofs for one mark contradict each other, the mark is not loaded, also
when the operator names it. All its files and both proofs are kept, and the
contradiction is reported. Nothing is deleted on a contradiction.

*The order of writes:*

1. Each host writes its part to its own disk, as today, and sends it to the
   holders until they say that they have it or the mark is no longer open.
2. Each holder waits for the parts of all hosts that the maps at the mark name
   (`WorldCut.writers`), checks them, puts the world together, and writes
   `part-0.pb` and then the manifest as `world.pb.prepared`. `SafeFiles.replace`
   returns only when a file is on the disk.
3. Then it submits *prepared* with the checksum of the manifest. Both make the
   same bytes, since the parts asked for are fixed by the maps and equal worlds
   give equal files (`WorldSaveFiles`).
4. When a node applies the entry that ends the mark, it writes the proof: the
   entry in its list, and `result.pb` if it has a folder for that mark.
5. If the result is *complete*, a holder then renames `world.pb.prepared` to
   `world.pb`. If it is *refused*, every node deletes what it has of that mark
   except the proof.

So a `world.pb` exists only after the log has called the mark complete. No
earlier save is touched on the way, and one is deleted only under *Retention*
below. Where something stops:

| What stops, and when | What there is then | What the others and a restart do |
|---|---|---|
| A host, before a holder has its part | The mark is open | The host's run ends in the log, and a holder that lacks the part refuses. The host finds the mark refused when it is back, and deletes its part. The next mark is taken after the recovery |
| A host, after both holders have its part | The mark is open | Nothing changes. The part is from the mark and stays good, and the save can become complete |
| A holder, while it collects parts, puts them together or writes | The mark is open; perhaps files without a valid name | Its run ends, and the maps refuse the mark. When it is back it deletes the files |
| A holder, after `world.pb.prepared` and before *prepared* is in the log | The same | The same. Nobody reads that name |
| A holder, after it has submitted *prepared*, with no answer yet | The entry is in the log before the end of the run, or never | Before it: the entry counts, and the mark is complete if the other has said the same, otherwise refused. A repeat has no effect |
| A holder, after the log has called the mark complete and before it has written a proof | Both have `world.pb.prepared` | The other holder publishes. This one reads the entry again, or finds the mark in the checkpoint as the last complete one, and does steps 4 and 5 |
| A holder, between the proof and `world.pb` | The proof, and `world.pb.prepared` | The same. `animal-node complete` can also do step 5, without the log |
| All nodes, before the log has decided | Parts, perhaps `world.pb.prepared`, no result | The mark is no save. The new log starts from the last complete one |
| All nodes, after the log has decided and before `world.pb` | `world.pb.prepared` on two disks, and a proof on those nodes that got that far | With a proof of any node that says *complete*, `animal-node complete` publishes the save. If no node wrote one, the mark is no save, and the last complete one before it is used. One more interval is lost, and never the older save |
| The operator's program, at any point | Whatever it had written | It is run again. It never writes a proof |

Where a store fails:

| What fails | What follows |
|---|---|
| The disk of a holder, before it has said *prepared* | It refuses the mark. If it cannot, the time runs out |
| The disk of a holder, after the mark is complete | The other one has the save. The node reports that there is one copy only. The next save has two again |
| The disks of both holders, after the mark is complete | If the holders host no regions, the hosts still have their parts of the last complete mark, with a proof, and `animal-node complete` makes the save again from them and publishes it only if the checksum is the one in the proof. A holder that hosts regions loses its own parts with its disk, and a save needs all parts, so that save is lost and an older one is used (model run `A1l2`). A copy of each part on a third node would change that; it is not proposed here |
| The disk of the first holder just after it has published, and all nodes stop before another node has written a proof | The second holder has the whole file, but nothing on a disk says that it is complete. It is no save, and an older one is used. One interval is lost, as after a stop of all nodes, and this can happen to a save that could be read before (model run `A1hl`; the model has `result.pb` only). With the list of saves every node that applied the entry has a proof, so the save is lost only if none had applied it |
| The block store of one node | It gets the log or a checkpoint from the others, with the last complete mark in it |
| The log decides nothing any more | The mark stays open and nobody publishes. The last complete save stands |
| A file is damaged | Its checksum shows it, the folder is no save, and the copy of the other holder is used |

*After a cut, a restart or a checkpoint.* A node that was only cut off reads the
blocks it missed. It makes its part when it comes to the mark, sends it, and
then reads the result. If its run had ended by then, the holders have refused
already. One that starts again reads the old blocks in a run that is over, and
makes no part. One that gets a checkpoint skips the marks before it and takes
the last complete one and the open one from the maps. For every folder of its
own without a proof on this node it does what the maps say: the open mark is
left alone, the last complete one gets its proof, and what is newer than that,
not open, and not newer than the last mark that has opened in its maps is
deleted as refused. A folder of a mark that its maps have not reached is left
alone until they reach it. A folder without a proof, of a mark older than the
last complete one, is kept aside and not cleared (changed on 2026-12-31 after
the review by the author of RDR-027). The maps no longer say how that mark
ended, and a missing decision proves neither a refusal nor a complete save. The
course that shows it: A and B prepare mark 1, B publishes, A crashes before it
writes the result, and a host H writes its `result.pb` for mark 1. C and D
complete mark 2. A starts again from a checkpoint that knows mark 2 only. If A
clears its prepared mark 1 and the disks of B, C and D are then lost, no world
can be loaded, although A's prepared file and H's result together were a save.
So the folder stays until one of three things: a proof from another node says
*complete*, and the folder is finished; one says *refused*, none contradicts it,
and the folder is deleted; or the rule of retention lets it go, which needs a
newer whole save read back on this node. A node that never holds a save has none
to read back, so there the folder stays until a proof is found, and is reported.
The model of publication clears such a folder and has to be changed with this. A
refused mark followed by another mark, with a holder that starts again and still
has the folder, holds in two complete model runs with two nodes, two marks and
one crash: `E_replay0`, 193,264 states, in which the first mark is refused at
once or because its holder ended, and `E_replay`, 2,413,658 states, which adds a
node's own refusal. Without this limit a holder that starts again and reads the
log from an older checkpoint calls a complete save refused, writes that in
`result.pb` and deletes the files (model run `Bad_readsAhead`, `publish.md`
4252f5e9). A node with a checkpoint from after a mark counts as having reached
it, so messages with the number of that mark are free.

*A late part* cannot revive a refused mark. A holder takes a part only while the
mark is open in its own maps. In a folder that the operator puts together,
`animal-node complete` does nothing without a proof, and with one that says
*refused* it says so and ends with 1. If only the parts were copied and no proof
is given with them, the mark counts as undecided and is no save.

*What the operator does.* The saves are in the folders of the holders, and the
proof on every host names them. For a planned stop he waits for the file
`stopped` on a holder and then stops the processes. As built every node writes
it once its own part is on the disk. It would be written only when the log has
called a mark complete that was taken while the world stands, and on a holder
only when `world.pb` is there. If the *stop* is refused, the world goes on
standing. If the reason is a stopped region whose base nobody has, it stays, and
there is no last save. Once the reason is gone a node asks by itself for a
*save*, which in a world that stands is a last save as well, as built. It does
not repeat the *stop*, because that could come after a *go on* of the operator
and stop the world again. *Go on* ends the standstill as today. `animal-node
complete` is for the cases in the tables. It finishes a save that the log has
called complete, and it makes none from parts alone.

*When the next mark is asked for* (`SaveTimer`). After a complete one, when the
interval is over, as today. After a refused one, 10 seconds later at the
earliest and once the maps show none of the reasons for which they would refuse
it at once. As built the timer rests while the world stands. It would go on
until there is a complete save from after the standstill. As long as a mark is
open nobody asks for a *save*.

*What a part holds.* Beside what is in it today (the maps at the mark, the
settings, and the node's backup with each region's entities):

- The number of the load and the number of the mark.
- For each region its epoch, and for each entity in it the number of the
  handover by which it came last, 0 if it never went anywhere.
- What the region owes: the entity, the number of the handover, the target
  region, the slot in the stream, and the state, or that it died.
- What it has accepted and not yet forgotten: the entity, the number, the
  source, the slot, and what became of it since, whether it is there, has gone
  on, or has died.
- For each stream, in both directions: the epoch of the source, the highest slot
  given out or taken in, and the gaps.
- The creations: which identifiers are reserved, and which have been delivered
  and where.

A part is a backup taken at the mark, so all but the number of the mark is in
every backup too, and has to be there for the takeover anyway. For regions on
their way to another host (`Backup.given`) the same goes along.

*Putting it together* (`WorldCut`). All parts have to name the same load, mark,
maps and settings, and each region the epoch that the maps have. Then for each
entity the highest handover number in any part counts:

- If a region has the entity as present under that number, it is there.
- If a region owes it under that number, and no part has accepted that number or
  a higher one, it goes into the target region, in the state that was sent. If
  what is owed is a death, it is left out.
- If a part has accepted that number and says that it died, or that it has gone
  on, it is not brought back from what somebody still owes.

The slot in the stream takes no part in this. It is used for a check only. The
parts contradict each other, and the holder refuses, in these cases:

- An entity is present twice, or is present under a number below one that
  another part has accepted.
- A target has taken in a higher slot than the source had given out in the same
  epoch. A message has then crossed the mark forwards.
- A source counts a slot as settled that the target has not taken in, in the
  same epoch. A receipt or a confirmation has then crossed the mark, and the
  entity may be in no part.
- Two parts have the same entity and number with another target or another
  content.

Not every loss shows in this way. An entity that died and was forgotten on both
sides looks like one that was lost. So the check comes on top of the rules for
the mark and does not replace them, and the tests count entities apart from it.

*What the save holds.* The world as `world.proto` has it now: regions, and
entities with a region and a state. What is owed is resolved when the save is
put together and is not carried. After a load none of the old nodes, streams or
epochs exist, and the new number of the load keeps their messages out, so a
carried handover would have nobody to answer it. It costs nothing that a crash
at that moment would not cost: the entity stands in the target region as it was
when it left. The numbers of the handovers start again at 0. An identifier that
was reserved and not delivered is not in the save. The birth has not happened,
and after a load it can happen under a new identifier. New identifiers must not
repeat old ones: they are drawn at random as today, or contain the number of the
load. The manifest gets `format` 2 with a record of where it comes from: the
load, the mark, its height, and whether the world was stopped with it.

*Scope: the world of ticks only.* `format` 2 as described here is for the world
as it is built, in which an entity has a region and a state and nothing else is
pending. It is not a save of the event-driven world of RDR-026. There a creation
that is reserved can outlive the death or the handover of its parent, and
events, timers and effects are pending with their identifiers, delays and order
(its D7). Resolving what is owed into the target's state and leaving out a
reserved identifier would lose or reorder those. Such a world needs a format of
its own, with a record for each pending event and each reserved birth, written
in a fixed order, and the rule for what is owed has to carry the pending records
of an entity with it. Until that format exists, a mark is refused before any
part is made if the world runs events (proposed here with the author of RDR-026,
and in RDR-027 too, "Recovery after holder rotation"; not modelled).

Both holders get the same file because nothing in the putting together reads the
running world. A part is fixed when the mark is applied. An entity that is owed
goes in with the state in the part of the region that owes it, and not with what
the target has or makes of it later. `WorldSaveFiles` writes regions by cell and
entities by identifier. A format with pending events needs the same: every
record from a part fixed at the mark, and an order that does not depend on the
holder.

*Messages at the mark.* Every message between regions says the number of the
load and of the last mark that opened in its sender's log: handovers, reports,
the state of a region that moves, the news of a confirmed backup, and receipts.
A receiver whose log has not come to that number keeps the message until it has,
and no longer, whatever becomes of the save. The number of the mark is compared,
not the height, because a block can hold batches before and after the mark.

A *receipt* is the message by which a target tells the source that a confirmed
backup has the arrival. The source could also read that in the log, and the
first version can do without receipts. If they are used, two rules hold. The
receipt says the last mark of the target, and the source does not clear what it
owes before its own log is there. And it names the epochs of both regions, and
is dropped if either has changed when it is used, also after it was kept for a
mark. Without the first rule a save can lack an entity: the source, two entries
behind, hands it over, the target has made its part already, the receipt comes
back, and the source clears the entity and only then makes its part. The model
shows that course. With the rule the model found no fault (the model's page
`receipts.md` of 2026-12-31, sha256 begins 8f95f6bc, not in this repository), in
complete runs with one entity, three regions on three nodes, one keeper and one
mark. There are four of them with nodes up to two entries behind: with one
crash, 235,869 states if reports are made at the takeover entry and 630,496 if
at any time; with two takeovers, 1,834,697; and with a takeover and a move of a
region, the entity making one step of its own, 7,286,931 (`RcMSinE2`). Two
others had nodes one entry behind, where the fault cannot arise, so they show
nothing about the mark: one with a takeover and a move of a region, 3,579,764
states, and one with two takeovers, 1,030,562. They show only that receipts as
such did no harm there. Of the second rule the sender's epoch is shown to be
needed: without it an entity is lost in a run with two entities, because the
sender's stream numbers begin again after a takeover and an old receipt then
fits another entity (`R2_anySender`). With both epochs a complete run with two
regions and two entities found no fault (`R2_sent`, 1,517,143 states). Nothing
shows that the receiver's epoch is needed, and nothing that it can go. Receipts
that come late hold with a save mark and two entries of lag (`LateSave`, 248,886
states) and with a move of a region (`LateMove`, 267,352), each complete with
three regions, one entity and one backup; without the mark on a late receipt a
save lacks an entity (`LateNoMark`). With a stop they are covered only in the
two runs of the operator's restart named with the stop rule (`OpRecA`,
`OpRecC`). Not covered: late receipts with a save and a stop at once, and two
entities with a save.

*Loading.* `prepare from=SAVE` reads the save, copies it beside the plan with
its proof, and puts its checksum into the plan, as today. The number of the load
is a random UUID, as RDR-027 asks ("Saves and recovery"). The node that submits
the batch with the seed draws it, from a source of its own and not from the
node's seed, and it is in that batch beside `loads`. The maps and the checkpoint
keep the one of the seed that counts. It is not the identifier of that batch. So
two loads of one save, and two starts from one plan with the stores set aside,
have different numbers. A world without a save gets a number too.

| Checked | When | If it fails |
|---|---|---|
| A proof is beside it, says *complete*, and has the checksum of this manifest (`format` 2) | `prepare`, and each node at its start | Refused, with the reason. If the save can be finished, it says that `animal-node complete` does that |
| The checksums of the manifest and of its files, and the counts | The same, as built | Refused as damaged |
| Each entity once, in a region of the save, with a valid identifier; each region once | The same, as built | Refused |
| The checksum is that of the plan, and that of `loads` in the log | At the start of a node, as built | The node does not start |
| The folder that the save comes from, or the list of saves of a node, names a newer complete one | `prepare` | Refused unless the operator names the older save (proposed under "The list of saves"; as built, a warning) |
| A message or a backup has another number of the load | While the world runs | It is dropped and counted |
| No save is given after a stop of all nodes | At the start | Refused (proposed under "Restart") |

A save of `format` 1 from a cluster has no proof, and none is asked for. It was
made in a world whose log ordered every crossing, and is read as today. Its
parts have to be put together with the build that wrote them. That is how a
running world comes over to direct handover, for which the owner has decided
that only a save does it (2026-12-31).

*Retention.* Each node decides by the proofs and the maps:

- What belongs to a mark goes at once when a proof says *refused* and none
  contradicts it. The small `result.pb` stays until its folder is older than 24
  hours, so that a part copied there later is not taken for an undecided one.
- A host keeps its part of the last complete mark until a newer one is complete,
  whatever their age, and its part of the open mark. A part of an older mark
  goes when a proof says that the mark was complete or refused. A part of a mark
  for which this node has no proof is kept aside with its folder, by the last
  rule here. As built `clearOwn` goes by age and can delete the part of the last
  good save.
- The whole saves on a holder follow the rule of `SaveRetention.clear`: all of
  24 hours, one a day for 30 days, the newest twelve, and each that the world
  was stopped with. A holder deletes none before its newest one has been read
  back and found whole. The holders can change from mark to mark, so the twelve
  are counted on each node.
- A prepared file is guarded like a published one. A folder that is kept aside
  without a proof goes only when one is found, or when this node has read back a
  newer whole save. One with proofs that contradict each other stays until the
  operator has dealt with it. Both are reported while they are there. A node
  that has no room for it reports that and deletes nothing undecided.

*The list of saves, and finding the newest after a stop of all nodes.* Proposed
here on 2026-12-31, after the same review, and neither modelled nor built.
RDR-027 has the same rules as a proposal ("Recovery after holder rotation").
Every node, holder or not, keeps a small file `saves.pb` in the root of its
saves. When it applies the entry that opens a mark it adds the load, the mark
and the two holders with their runs, and when it applies the entry that ends the
mark, the result and the checksum. The entries come from the log, so all nodes
that got that far have the same ones, and the file is written with
`SafeFiles.replace`. An entry is a few dozen bytes and stays for the life of the
load, so the list outlives the folders, the change of holders from mark to mark,
and the maps, which keep only the last complete mark and the open one.

An entry with a result is one of the two forms of the proof. This makes the case
smaller in which all nodes stop after the log has decided and no proof is on a
disk: any node that applied the entry has one, and no longer only a node with a
folder for that mark. A node writes both forms with `SafeFiles.replace` before
it goes on in the log. If it stops between the two, it has one, and writes the
other when it applies the entry again. A save that is finished or loaded on the
strength of an entry keeps the bytes of that entry, or a reference to them that
is only read, beside the world. The tests have to tell the loss of one form from
the loss of both.

A node that takes a checkpoint of this load's log and has checked it against the
chain finds in its maps the last complete mark with its checksum, and the open
one. The maps are the state of the log, so it writes both forms for the last
complete mark from them. A program that runs without the log may not do that.
The model of publication has a part of this: there a node with restored maps
writes `result.pb` from them. It has no list of saves. A node that starts again
from a checkpoint gets no entries for the marks it skipped; its list has a gap
there and says so.

After a stop of all nodes `prepare` does not take the newest folder of the node
it runs on. It is given the nodes of the world, reads the list of each that it
reaches, and looks on the holders named there, the earlier ones too, for whole
files, prepared files, results and parts. It also looks through the save roots
of every node it reaches for folders that no list names, because all lists can
have a gap at the same mark: nodes that started again from a checkpoint skipped
it. A candidate counts if a proof says *complete* and a file has that checksum.
Candidates are ranked by the number of the mark within one load; numbers of
loads have no order. It reports the nodes it did not reach, gaps in the lists,
proofs that contradict each other, and every mark that a list calls complete and
for which no whole file was found. If a node was not reached, a list has a gap
after the newest candidate, a folder is found that no list names, or such a
newer mark exists, then a newer mark cannot be ruled out, and it does not go
back to an older save by itself: the operator names the older save, and the plan
records that an older one was chosen. A save chosen on purpose from the past is
the same request. The restart stays the operator's.

Open in this: what `prepare` does when the lists themselves are lost with the
disks, beyond reporting it, and how long a list may grow. How `prepare` gets at
the lists and the save roots of other nodes is not designed: there is no message
or service for it, and no row in the table below. That it refuses by default,
where it only warns today, is a change for the operator. The owner decided on
2027-01-01 that it refuses by default. That is not built yet.

What changes, class by class. A new `format` of the log, 7 at the earliest,
covers the first five rows. As built is what was read in the code above.

| Class | As built | Proposed |
|---|---|---|
| `Batch`, `ownership.proto` | `mark` is one of *none*, *save*, *stop*, *go on* | With *save* and *stop* the holders by node and run. Two entries: *prepared* with the number of the mark and the checksum, *refused* with the number and the reason. In the batch with the seed the number of the load |
| `OwnershipMaps`, `Checkpoint` | `applyMark` says whether to save, and keeps only whether the world stands | It opens or refuses the mark by the rules above and applies the two entries. The end of a run in `ownership.open` and `silent` ends a mark that has a holder in it. The checkpoint gets the number of the load, the number of marks, the open one, the last complete one and the last refused one. `ApplyResult` says that a mark opened, or how one ended |
| `OwnershipNode` | `marked` makes the part and gives it to the program by `Watch.saved`. It asks for one mark at a time of its own | In the same step it makes the part or refuses. It tells the program of a result by a new call beside `saved`, also after `restore`, which skips marks. It keeps a message until its own maps have the mark that the message says |
| `SubmitRule`, `SaveTimer` | A node waits for its own undecided mark (`SubmitRule.java:694`). The timer counts from the last mark | No *save* while the maps have an open mark or a reason to refuse. The timer counts from the last complete mark, or 10 seconds from a refused one, and goes on in a world that stands without a complete last save. *Prepared* and *refused* go into the next batch and are repeated until the mark has ended |
| `NodeMessageRecord`, `StateMail` | Backups, answers and states | A part for a holder and its answer. The number of the load and of the last mark on every message between regions. Receipts, if they are used |
| `Backup`, `RegionState`, `SavePart`, `NodePart` | Regions with entities and versions, regions and states on their way | What is under *What a part holds*. `NodePart` gets the numbers of the load and the mark, and `format` 2 |
| `WorldCut` | Goes by the versions and owners in the map, fills gaps from its snapshots, and names what is missing | Goes by the handover numbers in the parts, takes nothing from a snapshot, and names the contradictions beside `Missing`. `writers` stays, for hosts and for regions on their way |
| `ClusterSaveFiles`, `WorldSaveFiles`, `world.proto` | `complete` puts together and publishes in one call. `exists` asks for `world.pb` | `prepare` writes up to `world.pb.prepared`; `publish` needs a proof that agrees, in either form, puts a copy of it beside the world, and renames. `exists`, `newest`, `read` and `copy` go by `world.pb` and a proof in either form, and `copy` writes `world.pb` last. New: `saves.pb`, with writing, reading and gaps. Manifest `format` 2. `WorldSave` of one machine stays in `format` 1 |
| `AnimalSaves` | Writes the part, then clears by age. `stopped` says that the part is written | Writes the proof in both forms while the entry is applied. On its own thread also: sends the part, collects and puts together on a holder, publishes. `stopped` says that the save is complete |
| `SaveRetention` | `clear` for whole saves, `clearOwn` by age | As under *Retention*. `clearOwn` gets the maps and the proofs, keeps the parts of the last complete mark and the open one, and never deletes a folder without a proof or with two that contradict each other, except by the last rule there. The folders kept aside are reported |
| `AnimalNodeMain`, `AnimalPlan` | `complete` makes saves of parts; `prepare from=` takes any folder with `world.pb` | `complete` finishes only what a proof calls complete, in either form. `prepare` checks as in the table above |

What the model and the tests have to cover before this is taken as settled. For
all of them: a mark has one result; a folder that can be loaded belongs to a
mark that the log has called complete, with that checksum; once there has been a
complete save, one that can be loaded exists at every moment while nodes run or
after the operator's step, unless the disks above are lost (between the log's
decision and the new name nothing newer can be loaded, and the older save stays,
since a holder drops one only when it has a newer whole one); each entity is in
a complete save once, unless it was dead; and no node of the running world waits
for a save.

Modelled on its own on 2026-12-31 (`PublishSave.tla`, page `publish.md`
4252f5e9, three nodes, a save being a checksum only): cases 1 to 6 hold for the
result and the files in complete runs of up to 5,799,334 states, except a part
copied into a folder by hand. Four larger runs were stopped unfinished at 11.1
to 23.5 million states without a fault. Not covered: what a load makes of the
entities, case 7 beyond "refused at once", case 12, damaged files, retention by
age, and a checkpoint that lacks a mark which some disk still has.

1. Each row of the table of stops, with one holder and with both, and with a
   stop of all nodes at each step. After each a load of what is there.
2. Each row of the table of stores that fail, the loss of a disk between two
   steps among them.
3. *Prepared* and *refused* for one mark in both orders, repeated, and late
   after the next mark has opened. The end of a holder's run just before and
   just after its *prepared*.
4. Two holders with different checksums.
5. A mark that is refused, for each of the reasons, then a second one that
   becomes complete, and a load of each: the first is refused, the second has
   every entity once.
6. A late part: before the result, after a refusal, after the next mark, from a
   run that has ended, from a node that was cut off over the mark, and one that
   the operator copies into the folder of a refused mark.
7. A mark at each step of a takeover, before and after the confirmed backup of
   the new host, with a second failure; at each step of a move of a region; and
   with a region that is stopped or was started again.
8. A mark at each step of a handover and of a second one of the same entity,
   with two entities, and with an entity that is born or dies around it. The
   load compared with a count kept apart from the parts.
9. A handover, a report, a summary and a receipt from after the mark that come
   before it, with nodes two and more entries behind, and with two marks between
   sender and receiver. A receipt whose source or target has been taken over,
   moved or stopped while it was kept.
10. A node that starts again, one that was cut off and one with a checkpoint,
    each with a part of an open, a complete and a refused mark, and with a
    folder of a mark that its maps do not decide. The course with the holders A,
    B, C and D above: the mark is finished from A's file and the host's proof.
11. A *stop* while a *save* is open, a *stop* that is refused and the *save*
    that follows it, and *go on* before the result.
12. Two loads of one save, and one of an older save, with messages from the
    world before. A save of `format` 1.
13. Each of the rules left out once, to see the fault.
14. Only one form of the proof left, each of the two; none left; two that
    contradict each other, where nothing is loaded and nothing deleted; a stop
    between the writing of the two; a gap in every list at the same mark.

What the model still needs most are the seventh case beyond a mark that is
refused at once, a stopped region together with a save, the twelfth, and the
rules that came after it: the folders kept aside and the list of saves. The
model of publication clears such folders and has no list. The loading needs the
transfer model with a second world that starts from the entities that the rules
under *Putting it together* give.

Left open here: strict regions, whose saves have to carry promises and effects
and for which this format is not enough; effects between entities that are on
their way at the mark; splits and joins; whether a world may be saved without a
region that is stopped, since by this proposal it cannot be saved until an
operator has started that region again, and if nobody has its confirmed backup
that never happens; and a way to copy a save to a third machine by itself.

##### Loading a world

A new cluster begins from a save. Its nodes may be others, more or fewer, and its
regions need not be those of the save. All its nodes are given the same save.

- *The log.* The batch that seeds the regions names the save. From there on each
  region is *to be filled*, and as long as there is such a region no entity runs, no
  region is moved and no mark counts.
- *Filling.* Whoever hosts a region to be filled puts into it the entities whose
  places it covers. If no region covers a place, the cell of the region that had the
  entity decides. Since nothing runs, what the save has holds until the end: a node
  that starts again, or that takes a region over from one that died, fills it from
  the save again.
- *The end.* A region is filled once its host has a confirmed backup of it from after
  the seed, or, after a takeover, once the new host reports its arrival, which it
  does only with such a backup. So once anything runs, no entity depends on the save
  any more, and a node that starts again later takes nothing from it.
- *What it needs.* Nodes with leases and backups. Without them there is nothing to
  tell that a region is filled, and loading is refused.

Tested on a log driven by hand: worlds stopped at random moments, with batches
undecided and one node dead, load into clusters of four to seven nodes with every
entity one step on from where it was saved, and so do worlds whose regions are of
another size. Nodes that die or start again during the loading are covered too. On
CHOAM, in one process, with 200 entities: five nodes of which one dies, then four;
and four, then five. By hand, `AnimalNodeMain` with a process for each node: 245
animals on five nodes, then on six. Not tested: separate machines, and a save of
many entities.

`simulation/doc/ANIMAL_NODES.md` has the commands of `AnimalNodeMain` for a stop, for
making a save of the parts and for a start from it. `SaveRetention` says which saves are
kept: all of 24 hours, one a day for 30 days, and each that a world was stopped with.
Not built: a way of its own to bring the parts of different machines together. A program
that keeps more than entities, like the counters of the predator/prey run, gives it
as settings that are alike on all nodes; what differs between nodes has no place
in a save yet.

#### The operator's entry point

Phase 3 gives every node an HTTP entry point for the operator. It is not left
to phase 4, because the lists and the command read the node's maps and the tests
of a reassignment go through it; phase 4 starts it with the node. Four classes
under `viz` already serve HTTP with Javalin (`viz/BubbleBoundsServer`,
`EntityVisualizationServer`, `MultiBubbleVisualizationServer`,
`viz/render/RenderingServer`), and this is one more, with these requests:

| Request | Answer |
|---|---|
| `GET /api/ownership`, `/api/placement`, `/api/batches`, each with an optional identifier | The List, Info and Verify columns of "Day 2 Operations", from the maps and the undecided batches of the node that is asked. The digest of a map comes with the node's current height. For an entity whose state is awaited, `/api/ownership` shows the wait |
| `GET /api/reports` | The counters of "Failure Modes" and the latest reports, entities that have waited too long for their state among them. How long that is, is a setting that decides nothing |
| `POST /api/reassign`, with the lost node and the receiving node | What it would move and release, whether each of the two nodes is in the view, and the warning above. With `confirm` it starts the command, whose progress and end are in the reports, or refuses it, at the start or just before the first batch, as described above. A lost node that is in the view needs the override as well |

Amended on 2026-12-31 (D4): with direct handover `/api/ownership` lists what the
asked node runs, what it has handed over and not settled, and for how long. It
cannot say where an entity of another node is. `/api/placement` shows the
regions, and for each stopped one its epoch, its base and who has a copy. `POST
/api/reassign` shows and moves regions. The reports name handovers that are not
settled in place of states that are awaited. One request is added, which starts
a stopped region again on a named node, with `confirm` as for a reassignment. It
names the epoch and the base that the operator was shown, and is refused if
either has changed ("Taking over a dead node's entities"). There is none that
lets a takeover go on without a report that the rule asks for; a way out for a
region that waits for good is designed later (owner, 2026-12-31). The regions
whose confirmed backup is still looked for, and those that wait for the report
of a stopped one, are shown as such. In the first code of the node the
operator's commands are methods of the node and files of the test program, and
these requests come later.

- *Which node.* Any node answers for its reports and its undecided batches. The
  maps and a reassignment need a member that has applied its opening batch. It
  answers from its own maps, which can lag behind those of another node.
- *Who.* The server listens on 127.0.0.1 only. It refuses a request with a
  `Host` that is not loopback, as `RenderingServer` does (`:452-465`), and one
  with an `Origin`, so that a web page open on that machine cannot send the
  command. It asks for no credential. Whoever can connect on a member's machine
  can reassign entities, and the batch names the member that submitted it and
  not who asked for it. This is a stated limit. Nothing further on checks it:
  CHOAM asks only whether the submitter is a member (`CHOAM.java:973-987`), and
  rule 2 does not ask who submitted.
  Amended on 2026-12-28 for Delos 0.5.5: CHOAM also checks that the member
  signed the transaction (`CHOAM.submit` at v0.5.5). Neither check says who at
  that machine asked.
- *Reports.* Wherever this document says that something is reported (D3), the
  node that finds it logs a warning, raises a counter and adds the report to
  `GET /api/reports`. Nothing is pushed to the operator. Watching the node's log
  output is up to the deployment.

Commands on standard input, which `examples/TwoNodeExample.java:286-323` reads,
were the other pattern at hand. A node under a service manager has an empty
one, as the comment there says.

#### Fewer than four nodes

One node has nobody to transfer to, and CHOAM is not started. This covers the
demo and most tests, which keep their in-process movers.

Two or three nodes cannot form a committee. The path refuses to transfer in such
a cluster (D9): entities stay at their source beyond their cell, and the refusal
is counted. A cluster that starts with fewer than four members runs without a
log and so has no placement map; its nodes take their bubbles from their own
configuration, as the two processes of `examples/TwoNodeExample.java` do now. No
other way of deciding is offered, since that would be the second path D1 rules
out. The leaf slack described above then grows as far as entities wander, so
such a cluster suits only a world whose entities stay near their nodes.

Amended on 2026-12-31 (owner, D9): a crossing counts no members. Each node
checks its own lease, and hands an entity over or takes one only while it holds
it. Crossings stop when the leases run out.

What follows from that: where the log still decides with three of four members
up, the leases go on, and so do the crossings. Where it decides nothing, no
batch renews a lease, and within 20 seconds everything stands.

Decided by the owner on 2026-12-31: "yes, region moves keep the four-member
minimum". The authors read it as four members of the log's committee,
with workers outside the group not counted, and by their messages of that day
found no contradiction to his decision on crossings (C). In the wording of D9
this parts two counts that were one: the members of the committee, which a move
of a region needs, and the workers, whom no minimum of the log counts. A
takeover is an entry in the log, so it needs the committee to decide it. No
minimum of workers is asked for, but a worker is put out only when two others
have called it silent, or an operator does it. With two workers left, only an
operator can. A crossing counts nobody.

As built `SubmitRule` asks for four in CHOAM's membership and in the view before
it proposes a move, of an entity as of a region. For entities that check goes
with the move. For regions it stays. RDR-027 ("Workers outside the group")
proposes both counts, four seated in the committee and four present in the
control group's own view, for the planned move of a region and for a
confirmation with fewer keepers. The second count is there because a committee
can stay seated after a member is lost. That was measured on Delos 0.5.1 (E3)
and not again since. It is proposed and not designed: a worker outside the group
has no such view, and who gives it to the worker is open. The gate is a
candidate. A takeover is left out: a group of four that loses one has a view of
three, and the check would hold up the takeover of that very node. As built no
takeover is refused for that either.

A world without a log is not affected: it has no placement map to hand over by,
and no transfers. The text above and below on refused transfers of entities
describes the path through the log.

The check needs four members in two places. The first is CHOAM's own membership
(`CHOAM.context()`, `CHOAM.java:346-348`), which is what D9 speaks of. The
second is the current Fireflies view. A running CHOAM replaces its membership
when it processes a block that changes the committee
(`support/ReconfigurationCoordinator.java:105-110`), and a cluster that falls
from four to three does not get a working one: in phase 1 its committee of four
stayed seated, or in one run the change to three failed and CHOAM shut down
(E3); the view shows the loss as soon as Fireflies has removed the member. The
check applies to a larger cluster that shrinks below four as well. It stops new
moves to another node. A node still submits an undecided batch again, and still
submits a withdrawal or a removal, in case the log decides them.

A world is started with a log or without one, by the deployment's input (see
"Restart"), and stays that way. When a fourth member joins a cluster that runs
without a log, transfers stay refused. A log begun there would need a seed that
places every bubble on the node that already hosts it, and no node can write
one: each knows only the bubbles of its own configuration. The entities of such
a world also have identifiers that can repeat (see "Entity identifiers"). To
get transfers, the cluster is stopped and started as a new world. A log needs
four genesis members (D9); a cluster runs with five or more (owner,
2026-12-24), so the new world starts five or more.

A cluster runs with five or more members (owner, 2026-12-24, after E3), so a
deployment on fewer than five machines can add padding members, which host no
bubbles, on any of the machines. That is a choice at deployment. A padding
member says that it is one in its batch 0, and the seed places no bubble on a
padding member that the deployment's list marks. Its failure mode: with two
committee members on one machine, losing that machine leaves two of the four,
and no batch is decided while two are stopped. In phase 1's cluster of four the
log did not go on after two members came back with empty block stores (E3);
with their stores kept it did (measured on Delos 0.5.3, 2026-12-27). The
entities on the other machines keep running.

Amended on 2026-12-28 for Delos 0.5.5: the founders named in a founding number
3f + 1 or 3f + 2, f at least 1 (Delos ADR-0020), and `Founding` refuses a list
of any other length. The members of a world may be more than its founders: of
five, the test nodes name four (`GroupMember.founders`). Which members found a
world is not decided here.

Amended on 2026-12-28 for Delos 0.5.5: the kept-store result is 0.5.3 only.
Neither an empty nor a kept store brings back two of four once the other two
have voted on a view without them (`E3MembershipLossTest`); all four are
stopped and started as one group, which needs the kept stores (recovery guide
S-03a; not run here). E3's is a group of four, all on the committee; for five
or more it is not established here.

#### Where transfers meet RDR-024

Amended on 2026-12-31 (D4):

- *Trigger.* The entity is handed over in the apply phase and enters no batch.
- *Applying.* This stands for the changes of regions.
- *Ghosts.* The source goes on advertising the stopped entity until the
  handover is settled, so its neighbours still sense it.
- *Two senders.* This can still happen between the target's start and the end
  of the handover at the source. The rule below reads the wait in the map,
  which is gone. How a neighbour then tells the two apart belongs to the
  exchange of ghosts between nodes, which is not designed yet.

The text below describes the path through the log.

- *Trigger.* In the apply phase an entity that left its cell moves to the bubble
  that owns its new position. When the placement map names another node for that
  bubble, the entity enters the batch of this tick instead. This replaces the
  migration oracle's cube grid.
- *Applying.* Blocks arrive on CHOAM's thread. The map changes there. The
  effects on the entity stores and on the set of bubbles are queued and carried
  out at the start of the next tick, with the copy of the maps that holds them
  and before the node decides what to submit, so the behaviour of a tick sees
  one state, as RDR-024 requires. CHOAM's thread holds one lock while it
  applies a block, and queues a report of each batch it applies, with the
  batch's effects. A restore is queued among the reports, in its place, with
  the maps as they were before it and a copy of the restored ones. The tick
  holds the lock to copy the maps and take the queued reports, gives them to
  its outbox in order, and decides on the copy without the lock. The node
  refuses to decide when the number reported differs from the number the maps
  have applied.
- *Ghosts.* The source runs the entity and advertises it until it applies the
  decision. It goes on advertising the stopped entity while its map waits for
  the state, so its neighbours still sense it. A bubble that takes ownership
  drops any ghost it holds of that entity, as RDR-024 phase 5 says.
- *Two senders.* Between the target's start and the block with the arrival, both
  have the entity in their stores. No ghost goes from node to node in this RDR,
  so no third node sees it twice. The exchange of ghosts between nodes, which
  RDR-024 leaves as future work behind `BubbleExchange`, will need a rule for
  it. While the map waits, accept an entity's ghosts from the node that owes its
  state and from the owner. Once the owner has sent one, only the owner's count.
  Otherwise accept them only from the owner. RDR-024 itself does not change.
- *Not supplied.* An entity can be transferred before ghosts are exchanged
  between nodes, but bubbles on different nodes will not sense each other's
  entities until then.

#### The state machine's role

`EntityMigrationStateMachine` stays as the per-entity state that the physics
code reads. It no longer decides anything.

| Event | Source state | Target state |
|---|---|---|
| Entity put in a batch | MIGRATING_OUT (still run by the source) | |
| Move applied | DEPARTED | MIGRATING_IN (owner, waiting for the state) |
| State received, or a release applied | | OWNED |
| Moved back to the source by the log, or skipped with the source still the owner, if no other undecided batch of the source names the entity at its current version | ROLLBACK_OWNED, then OWNED | |

The condition in the last row keeps an old batch that is skipped late from
ending MIGRATING_OUT for a newer one. Timeouts and view changes no longer roll
an entity back.

Amended on 2026-12-31 (D4): the states follow the handover.

| Event | Source state | Target state |
|---|---|---|
| The source stops the entity at the crossing | MIGRATING_OUT, then DEPARTED once it is recorded as owed | |
| The target takes the entity | | MIGRATING_IN, then OWNED when it runs it |

An entity that has been sent is not taken back, so nothing leads from there to
ROLLBACK_OWNED. The class allows DEPARTED only after MIGRATING_OUT. No save is
awaited between the two, so both fall into one step.

#### How the requirements are met

| Requirement (D3) | Met by |
|---|---|
| At most one owner | One order of moves for all nodes; the source stops before it sends, and the target starts only with what it sent or after a release. Limits: a reassignment or a release while the lost node still runs (D10), and two processes on copies of one identity directory |
| No entity lost by a transfer | A snapshot is in the log and in every map before the source stops the entity, and the source keeps the final state until its map no longer waits for it. Limits: a source that crashes before the final state arrived loses what happened since the proposal; the log lasts as long as enough members stay up (D5); it survives a stop of all of them only with the restart fix and the kept block stores; and a crash loses what was only in memory (D6) |
| A late or repeated message cannot act on a newer attempt | Batch identifier and ownership version; the state message names the handover version |
| In-doubt entity resolved by who holds it | The log says who owns it. A restarted node reads the log up to its own first batch before it acts |
| Never unavailable forever | A batch is repeated until it is decided. A state is sent until it has arrived, or a release ends the wait. Batches without a decision, entities that wait for a state and entities whose owner is absent are reported |

Amended on 2026-12-31 (D4). D3 is unchanged. With direct handover it is met so:

| Requirement (D3) | Met by |
|---|---|
| At most one owner | The log orders the hosts of each region. The source stops before it sends, and never runs the entity again under that number. The target takes a handover once. After a takeover no node accepts anything from the old epoch, and the new host runs nothing before the reports. Limits as above |
| No entity lost by a transfer | The source owes the entity until a confirmed backup of the target has it, and an entity goes on only after that. A reported arrival that is not confirmed comes back to the new host with its state. Limit: a node and both its keepers lost together (owner, 2026-12-31) |
| A late or repeated message cannot act on a newer attempt | The number without gaps for each ordered pair of regions, the epoch, and the number of the load |
| In-doubt entity resolved by who holds it | The other regions report what they have accepted |
| Never unavailable forever | A handover is repeated until it is settled, to the present host of the region, and reported when it takes too long. A region for whose confirmed backup the search finds no copy is stopped and reported until an operator starts it again from that backup. A takeover waits for the report of each region, for the takeover of a node that is dead, or, for a stopped region that the rule does not excuse, for its restart by an operator. If nobody has the backup, only a load of the world ends that, and in the first code nothing does (owner, 2026-12-31: it waits and is reported, and a way out is designed later) |

#### What happens to the RDR-019 log

Entity transfers write nothing to it. Departure and commit records duplicate
what the CHOAM log says, and a record that says less than the log can only
disagree with it. The log keeps its other readers and stays composed at node
start. `BubbleMigrator` still writes migration records to it and is not part of
this RDR (D12).

#### Not provided by the Fireflies layer

"The layer" here means Fireflies and CHOAM together. These are the pieces this
path adds.

| Added | Evidence that the layer does not provide it |
|---|---|
| The ownership map and its rules | CHOAM orders opaque messages; the application supplies the `TransactionExecutor` |
| The placement map | No record of it exists in either. Fireflies knows members and not bubbles, and the resolver in this repository computes an owner that hosting need not match (RDR-020, contract C3) |
| Batch identifier | Repeats seen in the log, and nothing in `Producer.processTransactions` (`:302-332`) removes them. Amended on 2026-12-28 for Delos 0.5.5: it does remove a repeat of one transaction (ADR-0022), not a batch submitted again |
| Submitting again after a failed future | Losses seen; `Session.java:239-249` and `Producer.java:396-401` |
| Tombstones | The map is this repository's own; CHOAM keeps no application state |
| Ownership version | A batch that was proposed before another one was decided can come after it in the log |
| The state message | CHOAM carries what was submitted before the decision, and the final state exists only after it. Fireflies agrees on membership and delivers no application messages |
| The wait, and the arrived and release entries | The log is the only record that all nodes read alike, and CHOAM does not know that a state is owed |
| The distance limit, and freezing the entity for a removal | The layer knows nothing of the simulation |
| Runs, and the batch that opens one | A submission can wait in a committee member's queue after its sender has stopped. And a node cannot ask CHOAM whether it has caught up: in one run `active()` answered true when the node had applied 25 blocks of a log of more than 71 (on 0.5.1; amended on 2026-12-28: not checked on 0.5.5) |
| Reports for an operator, and his entry point | Not a concern of the layer |

What the first draft and the memo before it had, and D4 makes unnecessary:

| Piece | Now |
|---|---|
| Attempt identifier in every message | The batch identifier marks repeats of a batch. The one message, with the state, names the handover version, which is in the log |
| Decision, abort and arrival records on a node's own disk | None. The log is the record; since 2026-12-27 it also holds arrivals |
| Asking the target or the source who holds the entity | None. Each node reads its own map |
| Table of rejected attempts | None. The version check rejects them |
| Timeout for a silent target | None. The target is never asked |
| Vote before the transfer | None. The decision is CHOAM's |

Amended on 2026-12-31 (D4): the rows on the ownership map, tombstones, the
ownership version and the arrived and release entries fall away. In their place
this path adds the handover with its identifiers and repeats, the record of
what a region has handed over and accepted, and the reports after a takeover.
Neither Fireflies nor CHOAM carries messages of an application from node to
node, so the layer does not provide them. In the second table, the identifier
in every message and the question of who holds an entity after a crash come
back in part. A timeout that decides, a table of rejected attempts and a vote
do not.

### Existing Infrastructure Audit

This is the disposition table that D1 asks for. "Part" means used as it is or
nearly so, "rework" means its function moves into the one path and the class
changes, "retire" means removal in phase 3, after the new path works. The owner
approved R1 to R9 and R11 on 2026-12-23 and held R10 (D11); each row says so.
The reason for a removal is that the one path does the same job; the lack of a
caller is not the reason.

New code is small and has one job each: an `OwnershipLog` interface (submit a
batch; deliver applied batches in order; state CHOAM's membership and the height
of the last applied block) with a CHOAM implementation in main code and a
scripted one in the test tree; the ownership and placement maps with their
rules; the node's tick over a set of bubbles, which fills a batch and applies
decided ones; the operator's entry point; and the bootstrap that starts a member
process.

#### Path 1

| Class | Disposition | What happens |
|---|---|---|
| `EntityMigrationStateMachine`, `EntityMigrationState`, `MigrationStateListener` | Rework | Per-entity state, driven by the map |
| `DistributedBubbleNode` | Rework | Its one `EnhancedBubble` becomes the set of bubbles placed on the node. `processTick` becomes the tick described under "The node's tick" and no longer calls `EnhancedBubbleMigrationIntegration` (R3). It holds the two maps and the undecided batches |
| `GrpcBubbleNetworkChannel`, `BubbleNetworkChannel` | Rework | Lose their migration calls (R11). The channel with its mutual TLS (RDR-023) stays |
| `GhostStateListener` | Not changed | RDR-024 leaves its fate to the owner |
| `EnhancedBubbleMigrationIntegration` | Retire (R3), approved 2026-12-23 | Its target self-commit is what Gap 4 describes |
| `MigrationCoordinator`, `CrossProcessMigrationProtocol` | Retire (R4), approved 2026-12-23 | A second coordinator that takes an entity back after a commit of unknown outcome |
| `OptimisticMigrator`, `OptimisticMigratorImpl` | Retire (R5), approved 2026-12-23 | The target does not run the entity before the decision, so there are no updates to queue |
| `EntityRollbackEvent`, call `RollbackMigration` | Retire (R6), approved 2026-12-23 | A return to the source is a move in the log |
| Calls `SendDeferredUpdates`, `StreamMigrationEvents` | Retire (R7), approved 2026-12-23 | Declared without a server method; served R5 |
| `MigrationOracle`, `MigrationOracleImpl`, `CubeBubbleCoordinate` | Retire (R8), approved 2026-12-23 | A second ownership rule that disagrees with RDR-018 and RDR-024 |
| `EntityDepartureEvent`, `ViewSynchronyAck`, calls `InitiateMigration`, `AcknowledgeViewSynchrony` | Retire (R11), approved 2026-12-23 | The log decides and records the arrival; the state goes in the state message of this path |

Amended on 2026-12-31 (D4): the dispositions and the approvals stand. The
reasons that name the log now read: the target does not run the entity before
the source has stopped it and handed it over (R5), a handover is not taken back
(R6), and the message of RDR-027, "Direct handover", takes the place of these
events (R11).

#### Path 2

| Class | Disposition | What happens |
|---|---|---|
| `TransactionState.SerializedSnapshot` and the code that takes and rebuilds a snapshot | Rework | The content of a move |
| `EntityStoreOperations`, `BubbleReference`, `LocalBubbleReference` | Part | How the node reaches a bubble's store |
| `CrossProcessMigration`, `MigrationRecovery`, `MigrationTransaction`, `MigrationPhase`, `MigrationResult`, `MigrationConfig`, `MigrationMetrics`, `RemoteBubbleProxy`, `IdempotencyStore`, `IdempotencyToken` | Held (R10), 2026-12-23: not approved | Stays in the tree, unwired. (Amended on 2026-12-31: until then "unwired and unchanged"; PR 458 changes `CrossProcessMigration`. The owner decided on 2026-12-30 to keep it, see below.) Goes back to the owner with phase 1's results. The case for removal: between nodes the log decides, and between two bubbles of one node the movers named above do the job in one tick |
| `MigrationLogPersistence` | Retire (R1), approved 2026-12-23. Kept with R10 since 2026-12-30 | Its record is the CHOAM log |
| `von/MigrationProtocolMessages`, `von/TransportMigrationMessage`, their cases in `MessageConverter`, the migration handler in `von/Bubble` | Retire (R2), approved 2026-12-23 | A message set for an exchange that no longer exists |

Amended on 2026-12-31: R1 and R10 are not retired. The owner decided on
2026-12-30 to keep both (question 7 of phase 3). The two-phase path stays beside
the path of this document. Its classes stay unwired. They are not left
unchanged: PR 458 changes `CrossProcessMigration`. That path works between two
bubbles of one process and gives an entity back to its source after a timeout. A
handover between nodes never does that. No entity is moved by both. What of
these classes direct handover can use is for RDR-027 ("What changes in
RDR-025"). By RDR-027 the code starts from the prototype in the test sources,
and an entity is not given back on a timeout.

R2: there is an exchange of messages again, but this message set belongs to
prepare, commit and abort. The approval stands.

R1 depends on R10. `CrossProcessMigration` (`:164`) and `MigrationRecovery`
(`:158`) hold a `MigrationLogPersistence`, so R1 cannot leave while they stay.
If the owner approves R10 after phase 1, both go in phase 3. Until he does, or
if he keeps R10, `MigrationLogPersistence` stays with it. The rework of
`TransactionState.SerializedSnapshot` must also leave the held classes compiling
and their tests passing.

R1 has one more user. `ghost/MigrationLog`, which the in-process movers use and
which stays, takes an optional `MigrationLogPersistence` (`:111`). Every caller
in `src/main` and `src/test` leaves it out, so removing R1 removes that
constructor.

R11 has users outside the paths. `examples/TwoNodeExample`,
`examples/benchmarks/SimpleMigrationNode` and `MigrationTestNode`, the child
process of the multi-process integration tests, send `EntityDepartureEvent`. In
`src/test`, so do `integration/NodeProcess`, the child process of
`TwoJvmGrpcTest`, `benchmarks/distributed/SimpleMigrationNode`, and
`examples/benchmarks/SimpleMigrationNodeTest`. Phase 3 moves them off it before
R11 goes:

- `TwoNodeExample` and the `SimpleMigrationNode` in `src/main` are runnable
  examples that show or measure transfers. Each is started as five members,
  three of them padding. The `SimpleMigrationNode` in `src/test`, which a
  benchmark in the test tree starts, is a test node and is started as four
  members, two of them padding.
- `MigrationTestNode`, a test node, is started as four members (see phase 3).
- `NodeProcess` holds no simulation and sends one event. Its test starts the two
  processes without a log, no longer shows a transfer, and checks that they
  reach each other over gRPC.
- `SimpleMigrationNodeTest` connects two halves of the program in memory. Its
  cases that send the event go with R11.

#### Path 3

| Class | Disposition | What happens |
|---|---|---|
| `PersistenceManager`, `WriteAheadLog`, `EventRecovery`, `PersistenceManagerAdapter`, `MigrationRecoveryStateSink` | Not changed | See "What happens to the RDR-019 log" |
| `BubbleMigrator`, `BubbleMigratorAdapter` | Outside this RDR (D12) | Two defects are fixed separately, on `fix/bubble-migrator-rollback-records`. Direction for the placement design: re-host the empty bubble, move its entities in a few batches |
| `SpatialTumbler` | Not changed | |

#### The layer's neighbours

| Class | Disposition | What happens |
|---|---|---|
| `FirefliesMembershipView`, `MembershipView`, `FirefliesViewMonitor` | Rework | Expose the changing view identifier (phase 0); pass view changes to CHOAM |
| `FirefliesBubbleOwnershipResolver` | Part | Seeds the placement map (proposed under D15) |
| `OptimisticMigratorIntegration` | Retire (R9), approved 2026-12-23 | The vote before an entity transfer, which D4 replaces |
| `ViewCommitteeConsensus` and the rest of `consensus/committee` | Not decided here | `TopologyConsensusCoordinator` uses it for splits and merges (RDR-020) until their own RDR moves them to CHOAM (D14) |

### Decision Rationale

D4 is the owner's. What this RDR adds is the smallest design that uses it. With
one order for all moves, each question that the three paths answer with a
protocol has its answer in the log: who decided, whether the other side knows,
what a crash left open. What remains for this repository is to say when to
propose, what a move means, and who may run the entity.

Amended on 2026-12-31 (D4): this is the rationale of the path through the log.
With direct handover the log answers who hosts a region and when a run is over.
Whether the other side knows, and what a crash left open, is answered by the
two nodes, their backups and the reports. The section "What the log's protection
gave, and direct handover gives up" lists the price.

None of the three paths is the base any more. Path 1 supplies the states and
the node, Path 2 the snapshot and the access to the stores.

## Alternatives Considered

### Alternative 1: The source's log decides

**Description**: The first draft of this RDR (commit 5525f2fd). The source
records the entity's departure, prepares the target, forces a
`MIGRATION_DECIDED` record to its own disk and tells the target. The target
asks the source before it takes the entity (a RESOLVE call), so that a late
message cannot act. An arrival record, a refusal, an orphan report and an
operator's override cover the failures.

**Pros**: no new dependency; works with two nodes; a transfer costs three
exchanges on the network and a few disk writes, where CHOAM takes about a
second; the decision is on disk and survives a stop of all nodes, which CHOAM
0.5.1's log does not (D5). (Amended on 2026-12-28: 0.5.5 has a way to start a
stopped group from its stores, not run here.)

**Cons**: six messages, five new record types, two compaction rules and a
restart protocol, all ours. The outcome cannot be read while the source is
down.

**Reason for rejection**: it is a decision and recovery protocol of our own
above the layer, which D2 rules out. The owner chose D4 in its place.

Amended on 2026-12-31: D4 as amended goes back to one part of this alternative,
that the source decides a crossing. It does not go back to the rest: no
question to the source before the target takes the entity, no log of decisions
on a node's own disk, and no operator's override for a single entity. A
takeover is still the log's. The objection under D2 applies to the part that is
taken up. The wording of D2 that the owner took on 2026-12-31 says how far that
goes.

### Alternative 2: Path 1 or Path 3 as the one path

**Description**: Keep the state machine flow and repair it, or move entities as
`BubbleMigrator` moves bubbles.

**Pros**: Path 1 has the most tests and its calls exist. Path 3's log is wired.

**Cons**: Path 1's rule for who owns an entity is the defect. Path 3 needs both
bubbles in one process.

**Reason for rejection**: either would need the whole of Alternative 1 added.

### Alternative 3: A protocol above the transport

**Description**: The design memo that preceded this RDR added to Path 1 an
attempt number, an abort call, a table of rejected attempts cleared at a view
change, and a probe of the target after a crash.

**Pros**: smaller change to Path 1.

**Cons**: the table cannot be cleared at a view change, because the identifier
is computed from the members and returns when the same members do. The abort
call has to reach the target at the moment the target is failing.

**Reason for rejection**: D2, as for Alternative 1.

### Alternative 4: Let the repository's committee vote decide

**Description**: Build what ADR_001 and RDR-020 describe: a quorum for each
migration.

**Pros**: uses code that exists.

**Cons**: no senders, no voters, no publication, no memory beyond 60 seconds,
and one member of two is a quorum. Supplying those is building a consensus
service.

**Reason for rejection**: D2 and D4.

### Alternative 5: Keep running the entity until the source sees the decision

**Description**: No freeze. The source runs the entity while the batch is
undecided, and the target starts from the snapshot in the batch.

**Pros**: no pause.

**Cons**: the target starts from a state about a second old, the entity jumps
back by that much, whatever happened to it in the meantime is undone, and for up
to 155 ms in the measured runs both nodes run it. The last point breaks D3.

**Outcome**: rejected on 2026-12-23, and adopted on 2026-12-27 with two repairs:
the source sends the state after it has stopped, and the target waits for it.
That needs the message that D2 now allows.

### Alternative 6: Freeze the entity until the decision

**Description**: The design of this RDR until 2026-12-27, and what phase 2
built. The source stops the entity before it submits the batch, and the target
starts it from the snapshot in the batch when it applies the block.

**Pros**: no message between nodes, no wait in the map and no log entry after
the move. The entity does not depend on the source once the batch is decided.

**Cons**: every crossing entity stands still for a whole decision, about a
second as measured, and about ten while a dead member is on the committee (E2).

**Reason for rejection**: the pause (D7, amended 2026-12-27).

### Alternative 7: Let the target start before the decision, and roll back

**Description**: The target runs the entity at once, and undoes that if the log
decides otherwise, as optimistic simulation (Time Warp) does.

**Pros**: no pause at any speed.

**Cons**: in a small model two nodes run one entity when the target is cut off
and the source withdraws the move. Entities sense their neighbours in every
tick, so an undone entity undoes others with it, on other nodes too.

**Reason for rejection**: D3, and the cost of the rollback.

### Alternative 8: Decide first, hand over last

Added on 2026-12-31, when D4 was amended.

**Description**: The design of this RDR from 2026-12-27 to 2026-12-31, and what
the nodes are built on. A batch in the log moves each entity, and the source
sends the state after the decision.

**Pros**: what "What the log's protection gave, and direct handover gives up"
lists. It is built and tested.

**Cons**: one decision for each crossing, on every node. An entity that is fast
against the time of a decision stands still at the distance limit.

**Reason for rejection**: D4, amended 2026-12-31.

### Briefly Rejected

- **State beside the transaction, only a digest in the log**: a source that is
  lost would leave no state to start from. The snapshot stays in the log.
- **One transaction per entity**: D4 says batches. It would also multiply
  signatures and submissions for the same decisions.
- **`sql-state` as the replicated state**: a SQL database per node, with its
  modified H2 and Liquibase, for a map that a sorted table in memory holds.
- **CHOAM for every tick's state**: a decision takes many ticks.
- **Raft or another log**: D2.

Amended on 2026-12-31 (D4): the first point no longer describes the design. No
snapshot is in the log, and a source that is lost leaves its state with its
keepers. When these are lost too, its entities are lost (owner, 2026-12-31). The
second point stands for what goes into the log.

## Trade-offs

### Consequences

- One path, with one kind of message between source and target, which decides
  nothing. It needs a direct link between any two nodes that exchange entities.
- Two small log entries besides the move: an arrived entry for each move, and a
  release after a crash of the source.
- Every node holds the map of all entities that ever changed nodes.
- An entity that crosses between nodes stands still while its state travels, and
  before that if it reaches the distance limit. One that changed nodes before
  and leaves the world stands still for a decision.
- A source that crashes after the decision and before its state has arrived
  holds up entities that it has already given away, until it is back or an
  operator acts.
- The region of a node that left stands empty until the node is back, an operator
  acts or, once the takeover is built, the other members have taken it over.
- With the takeover, a node that cannot reach the log stops its entities after 20
  seconds, and a lost quorum stops the whole world.
- Transfers need four members, and stop when a quorum is gone; with two of four
  stopped they do not go on when the two are back with empty block stores (E3),
  and did go on when the two were back with their stores (2026-12-27).
  Everything else in the simulation goes on.
  Amended on 2026-12-28 for Delos 0.5.5: that last result is 0.5.3's. Two of
  four are not taken back even with their stores once the other two have voted
  on a view without them (E3; see "Failures").
- Placement is fixed when the world starts. A member that joins later hosts no
  bubble, unless an operator reassigns those of a lost node to it, until the RDR
  on bubble placement.
- After a restart, and in phase 3 after a full stop, a node gets back the
  entities it had received, as they were when their last move was proposed; an
  entity that no applied move has put in the map is lost.
- Most of Path 1 goes in phase 3. Path 2 stays until the owner decides on R10.

Amended on 2026-12-31 (D4):

- The points on the map of all entities, on the two small log entries and on
  what a crash of the source holds up are superseded. No node holds a map of
  entities. The message between source and target hands the entity over.
- An entity that crosses stands still while the message travels, and at L if it
  wants to go on before its arrival is confirmed. One that leaves the world
  waits for no decision.
- An entity whose next region has no live host waits at the boundary, at the
  latest at L beyond it. Until now it ran on.
- Crossings go on while the log stands still, until the leases end. In that time
  an entity crosses once.
- A crash can bring back entities that have died in the last second or so.
- A takeover takes as long as the slowest report.
- If a node and both its keepers are lost, so are its entities.
- A region that needs the report of such a region waits too, for good if there
  is no save (owner, 2026-12-31).
- A world stands for 1 to 2 seconds at its start, until each region has its
  first confirmed backup.
- With workers outside the log's group: when three are left and one dies, an
  entity crosses once and then waits until the log has put the dead one out.
  When two are left each has one keeper, and losing both loses the entities
  (owner, 2026-12-31).
- After a stop of all nodes no entity comes back from the log. The world starts
  a new log from the last complete save, and what has happened since is lost
  (owner, 2026-12-31; see "Restart").
- Crossings count no members. They stop when the leases do.
- Path 2 stays (owner, 2026-12-30).

### Risks and Mitigations

- **Risk**: the pause is too long to look at. **Mitigation**: phase 1 measures
  it before phase 3 starts (E1), and since 2026-12-27 an entity runs on during
  the decision (D7).
- **Risk**: a change to a rule of the wait lets two nodes run one entity, and no
  counter shows it. **Mitigation**: the three rows in bold under "The ownership
  map", each with a scenario in the Test Plan.
- **Risk**: CHOAM 0.5.1 loses its log when too few members stay up.
  **Mitigation**: accepted for now (D5). The fix belongs in Delos, and phase 3
  waits for a release that has it. With it, a phase 3 node keeps its block
  store after a full stop (owner, 2026-12-24). A node that restarts while
  others run keeps its store as well (owner, 2026-12-27).
  No node forms a genesis by itself.
  Amended on 2026-12-28 for Delos 0.5.5: 0.5.5 has a way to start a stopped
  group from its stores (recovery guide S-02 and S-03a), not run here. Amended
  on 2026-12-30: a stop of the whole group and a resume from the kept stores is
  now run (`NetworkNodeTest`); S-03a is not.
- **Risk**: a kept store that is two or more checkpoints behind is stuck, and
  no CHOAM call reports it; its log fills with "Rejected pending block"
  warnings (measured on 0.5.3, 2026-12-27). **Mitigation**: the
  node reports it, and an operator sets its store aside and starts it to join
  (owner, 2026-12-30; "A restart with the store kept").
  Amended on 2026-12-28 for Delos 0.5.5: 0.5.5 reports a node that cannot go on
  from its store, so "no CHOAM call reports it" is 0.5.3 only.
- **Risk**: a second committee member stops while one is halted or without its
  seat, and the log stops (measured). **Mitigation**: the restart rule for
  planned stops, and the kept store for a crash; a second member that stays
  away seven epochs is not recovered by either.
  Amended on 2026-12-28 for Delos 0.5.5: seven epochs is 0.5.3's figure. With 5
  epochs held, lost epochs are taken from the others (E5 shows five behind).
  Seven with a halted first member: not run here.
- **Known gap** (accepted by the owner on 2026-12-28):
  `E5RejoinSignatureTest.aMemberRestartedInTheEpochTheOthersAreInCountsTowardsTheQuorum`
  failed once in about 125 runs on Delos 0.5.5, with nothing decided 22.5 s
  after the restart. The cause is not established. The test now waits about 30
  s there, marked as a workaround, and the longer wait is not shown to be
  enough.
- **Risk**: two limits of CHOAM beside D5's, reported by the Delos PR 117
  investigation of 2026-12-23 on Delos main `14642eae` and not reproduced here.
  A member that accepts a new checkpoint deletes blocks that a joining node was
  still told to fetch, and the joining node then fails for good. PR 117, neither
  merged nor released, repairs this for one checkpoint of lag; at two or more it
  stays. And a node that failed to join was seated on the next committee without
  a consensus key, after which no block was accepted, so one such node can stop
  transfers for the whole world. Phase 1 did not see this on 0.5.1 (A4).
  **Mitigation**: A4, which holds phase 3 back while the Delos version in use
  does either. The owner directed both repaired in Delos; the work is in
  progress and unreleased (the session's report, 2026-12-23).
  Amended on 2026-12-28 for Delos 0.5.5: PR 117 is merged and in v0.5.2 and
  later, and so is the second repair, in PR 119. By PR 117's description a
  member keeps the blocks back to the preceding checkpoint, where it had
  deleted them; what a member two or more checkpoints behind does on 0.5.5 was
  not run here. By PR 119's description a committee forms when at least 2f+1 of
  its 3f+1 seats have a consensus key, and a seat without one counts as one
  fault.
- **Risk**: phase 1 finds behaviour that this design cannot live with.
  **Mitigation**: phase 3 waits for E1 to E6 and A4, and for A3 measured again
  (see "Prerequisites"), and nothing is removed before.
- **Risk**: a dying member stalls all transfers for seconds at the moment when
  the cluster is under stress. **Mitigation**: phase 3 waits for the Delos
  release under "Prerequisites", A3 is measured again on it, and phase 3 does
  not start until the gate there passes, all 12 removal runs (see
  "Prerequisites"). Phase 1 traced the seconds to Ethereal's gossip retry (E2),
  whose fix is on Delos PR 125, not released.
  Amended on 2026-12-28 for Delos 0.5.5: PR 125 is merged and in v0.5.2 and
  later, and the removal runs passed on 0.5.3 and on 0.5.5.
- **Risk**: an executor that differs between nodes splits the map silently.
  **Mitigation**: the rules read no outside state; the map writes a digest that
  tests compare; the executor catches its own exceptions, and the node then
  stops running every entity and exits; a restart does not bring it back (see
  "Failures").
- **Risk**: CHOAM refuses to reconfigure when more than 85% of the heap is in
  use (`support/ReconfigurationCoordinator.java:92-95`, `:145-157`), and a large
  simulation can reach that. **Mitigation**: an alert below that level.
  Amended on 2026-12-28 for Delos 0.5.5: it does not refuse. Above that level
  (85% by default) it logs a warning and reconfigures
  (`support/ReconfigurationCoordinator.java:90-93` at v0.5.5). The mitigation
  is not changed here.
- **Risk**: the constant view identifier has hidden faults in the code that
  compares it. **Mitigation**: phase 0.
- **Risk**: the old paths are half removed. **Mitigation**: phase 3 is not done
  before the approved removals are. The classes held under R10 stay unwired, so
  one path is in use.
- **Risk**: an operator reassigns the entities of a node that still runs.
  **Mitigation**: the command shows a warning, acts only when it is confirmed,
  and refuses a lost node that is in the view unless the operator overrides
  that. The takeover does not rest on an operator's word (D10).
- **Risk**: the log stands still for longer than a lease after a member stops,
  and the other members stop their entities too. **Mitigation**: the time is
  measured before the lease is set, and the entities go on when the log does.

Added on 2026-12-31 (D4). The risk about the rules of the wait falls away, and
these come in its place:

- **Risk**: a fault in the handover or in its recovery lets two nodes run one
  entity, and no map shows it. **Mitigation**: a model with takeovers, moves of
  regions, deaths and several entities before the code; the random schedules
  that exist; and a count over all nodes in the tests.
- **Risk**: a node and both its keepers die, together or one after the other
  before a newer backup is confirmed. **Mitigation**: none for the entities
  (owner, 2026-12-31). The regions are stopped and reported, and the keepers are
  on separate machines.
- **Risk**: a takeover finds no backup, or only one older than the last
  confirmed, and starts the region empty, as the code would do. **Mitigation**:
  such a region is stopped by an entry in the log and reported. Only one that
  never had a confirmed backup starts empty, and nothing has run in it. During a
  load it is filled from the save again (not built).
- **Risk**: a region is stopped although it runs, or a request to stop it counts
  twice. An entity can then run twice; the model shows both courses.
  **Mitigation**: the host does not start a region while its request is
  undecided, and the log decides each request once ("Taking over a dead node's
  entities").
- **Risk**: all nodes stop, and the resumed world has no entities and no error.
  **Mitigation**: a new log starts from the last complete save, and the start is
  refused without one (proposed in RDR-027, not built).
- **Risk**: saves that never became whole push out the last good one, because a
  node clears its own parts by age. **Mitigation**: a save takes the place of
  the one before it only when it is put together and checked (in part built,
  see "Saving a world").
- **Risk**: a save is wrong and passes for complete. **Mitigation**: `WorldCut`
  changes before the first direct handover in a world that is saved.
- **Risk**: a slow keeper leaves arrivals unconfirmed, and entities stand at L.
  **Mitigation**: the waits at L are counted. A node may name another live
  member for new backups ("Direct handover"). With three machines and one dead
  the wait lasts until the log has put it out, which the owner accepted on
  2026-12-31.
- **Risk**: one slow node, or a second dead one, delays every takeover.
  **Mitigation**: the slowest report and a repeated takeover are measured. Fewer
  regions report only once a narrower rule is proven.
- **Risk**: a stopped region holds up later takeovers, because it cannot report.
  It also holds up every save, for good if nobody has its base. **Mitigation**:
  for the takeovers there is the rule that the owner chose, by which it holds up
  only a region whose base does not name the base bound to the stop, and the
  restart by an operator ("A node and both its keepers dying together"). What
  still waits is reported, and a way out is designed later. For the saves there
  is none; that is a question for the owner.
- **Risk**: a keeper's memory fills up while the log confirms nothing.
  **Mitigation**: none yet; a bound is proposed ("Direct handover", *How much a
  keeper holds*).
- **Risk**: a backup records a wrong base for a region, or the record is read
  for another region, and a region starts without a report that it needs. An
  entity can then run twice, and no map shows it. **Mitigation**: state and
  record are taken under one hold of the log's lock, a missing entry means wait,
  each pair of regions is compared by itself, and the tests have regions that
  are still on the backup of an earlier host ("Taking over a dead node's
  entities").
- **Risk**: two processes run with one identity on two machines. The second
  opens a run and the log closes the first, which may not have read that yet.
  The second can get the regions back without waiting for a lease, and entities
  run twice for a while. **Mitigation**: a condition for whoever starts nodes;
  the lock file covers one machine. To wait for the old lease at every return
  would cover it in code, but each ordinary restart would take some 20 seconds
  longer, so it is not added.
- **Risk**: what a region owes grows while its neighbour is down.
  **Mitigation**: a bound in bytes, checked before each departure.

### Failure Modes

- **Visible**: age of the oldest undecided batch, number of frozen entities,
  entities that wait for a state and for how long, entities at the distance
  limit, states held for sending, repeats and resubmissions, moves and removals
  given up, entities whose owner and bubbles whose node are not in the view,
  transfers refused for too few members, repeated entity identifiers, a run
  closed by another opening, a padding mark that disagrees with the placement. A
  node that exits because it cannot apply a batch says so in its log output,
  again after each restart that meets the same batch; the others report it as
  absent.
- **Silent if done wrong**: a timer that gives a frozen entity back, or starts
  one whose state has not arrived; an owner's move, a reassignment or an opening
  that ends a wait; an executor that reads the current view; a node that acts
  before its first batch is applied. The tests target all of them.
- **Recovery**: a node that restarts while others run keeps its block store;
  if it is behind the others' stores it reports that, and an operator sets the
  store aside and starts it to join (2026-12-30); after a
  full stop a phase 3 node is started to resume, with its store kept (replaced
  on 2026-12-31: a new log starts from the last complete save, see "Restart").
  An empty
  store is not enough after two of four have
  stopped (E3). It does not recover a node that exited on a batch that it
  cannot apply; that takes a repaired build or, for a change of `format`, a new
  world.
  Amended on 2026-12-28 for Delos 0.5.5: after two of four have stopped, once
  the other two have voted on a view without them, a kept store is not enough
  either; all four are stopped and started as one group (recovery guide S-03a;
  not run here).

Amended on 2026-12-31 (D4): *visible* gains the handovers that are not settled,
by region and age, the arrivals that are not confirmed, the entities that wait
at a boundary, the regions that are stopped, those whose confirmed backup is
looked for, those that wait for their first one, and those that wait for
reports, with the region that each waits for. It loses the entities that wait
for a state in the map, the moves given up, and the entities whose owner is not
in the view; regions whose host is not in the view stay. *Silent if done wrong*
are now a timer that gives a handed-over entity back, a receipt that ends what a
source owes, a keeper that takes a backup of a closed run after it has given its
copy to a leader, a node that accepts from an old epoch after it has reported, a
region that accepts an entity twice, and a new host that runs a region too
early.

## Implementation Plan

Every phase lands in classes that exist, apart from the new pieces named under
"Existing Infrastructure Audit", `ownership.proto` and the cluster of phase 1
in the test tree. All removals happen in phase 3. Phases 0 to 3 do not need the
wiring in `NodeBootstrap`. Phases 1 and 2 do not depend on each other. Phase 3
needs both, the owner's reading of phase 1's results, and the Delos release
under "Prerequisites", with the gate stated there, 12 removal runs, passed on
it.

### Prerequisites

- [x] The owner has answered the open questions (D5 to D14, 2026-12-23).
- [x] The owner has approved R1 to R9 and R11 and held R10 (D11).
- [ ] Before phase 3: A1 and A4 hold, and E1 to E6 are answered and reported to
  the owner, with R10 for his decision.
- [ ] Before phase 3: a Delos release that contains Delos PRs 124, 125 and 119
  and the restart fix (a cluster that stopped completely resumes its log, D5),
  and A3 measured again on it (owner, 2026-12-24).
- [x] Before phase 3: on that release, the gate on the removal runs passes
  (owner, 2026-12-24: "gate", and "yes" to these criteria). The runs are those
  of the phase 1 test, `E2SilentMemberTest.recoveryAfterAMemberIsRemoved` on
  the branch named under "Established in phase 1" (at `5cc0ce43`). In each a
  member of the committee is stopped. All 12 runs must pass: 5 and 7 members,
  unit timeouts of 1 and 5 seconds, three runs each, at default epoch length. A
  run passes when, within 60 seconds of Fireflies removing the stopped member,
  five transactions in a row are each decided within the limit, which is three
  times the run's 95th percentile from before the stop and never under 1
  second. A run whose 95th percentile from before the stop is already over 2
  seconds is void and is repeated. The 2 seconds is provisional until phase 1
  is rerun on that release, and changing it then goes back to the owner. As the
  test is today it computes that limit, voids no run and asserts nothing about
  recovery; the result is the `normal=` field of its output
  (`target/choam-measurements/e2-removal.txt`), and a run that was already slow
  before the stop can pass (E2). The test is to assert these criteria itself
  before the gate is run. That work is owed with phase 1's pull request.
  Passed on Delos 0.5.3 on 2026-12-26, 12 of 12 runs, with the test asserting
  the criteria through `RemovalGate`; ticked on the owner's word of 2026-12-27
  (see "The removal gate, run on Delos 0.5.3").
  Amended on 2026-12-28 for Delos 0.5.5: the box was ticked on the runs on
  0.5.3. The gate passed again on 0.5.5, the version in use, on 2026-12-28.
- [ ] Before phase 3: on that release, a cluster that has stopped completely is
  shown to resume its log from the block stores its nodes kept.
- [x] How a node learns that it resumes a log is decided: the deployment tells
  it, as one of three start modes (owner, 2026-12-24: "yes"), and a node that
  restarts alone keeps its block store (owner, 2026-12-27; see "Restart"). The
  programs take it as `mode=form|join|resume`; what each refuses is under
  "Restart" (2026-12-30).
- [x] PR 444 is merged. The first draft recommended that, and D4 does not
  change the reasoning: it repaired the state machine, which stays.

### Minimum Viable Validation

Two source nodes, one target and a padding member, each with its own store and
map, share a scripted log in one process. The test chooses the order of batches,
repeats them, loses submissions, delays any node's view of the log and restarts
any node. After every step at most one node runs the entity. At the end every
map is equal, every entity in it is run by its owner or reported, and at least
one move between nodes has been applied. An entity that never moved and whose
node was restarted is gone (D6).

Amended on 2026-12-31 (D4): this was reached for the path through the log.
Direct handover needs the same again: two source nodes, a target and the
keepers, in one process, with messages lost, late, repeated and out of order,
and each node stopped at any step. After every step at most one node runs the
entity, and at the end every entity is run or reported.

### Phase 0: The real view identifier

`MembershipView.ViewChange` carries the identifier from the Delos notification.
`MembershipView.installedView()` returns the *installed view*: the identifier and
all the members of the view last announced, both taken from one notification. It
is null before the first, and it is set before any listener runs. Its members are
the set that the members of the view agreed on, which `activeMembers()`, one
node's own opinion of who is reachable, is not.
`FirefliesMembershipView.getCurrentViewId()` returns that identifier, or null
before the first view (D13). A null refuses a transfer. The identifier names a
set of members, so a membership that returns to an earlier set has that view's
identifier again. Code that must notice any change in between compares the
installed view object, which is new for each announcement, and not the
identifier. The phase settles A1. If a listener does
not get every view change, the phase does not end: CHOAM would miss changes of
its membership too. The finding goes to the owner, and the RDR is revised before
phase 3.

`FirefliesViewMonitorIntegrationTest:57` changes its expectation. The committee
and view tests run against the changing identifier.

### Phase 1: CHOAM in this repository

`choam` and `ethereal` enter the root `dependencyManagement` with
`${delos.version}`, next to the other Delos modules, and `simulation` without a
version and with test scope. In this phase only tests use them, and
`dependency:analyze` fails the build on a compile-scope dependency that only
tests use, as on an unused one (`pom.xml:574-576`). `liquibase-core` enters the
same way, for the identity on disk. Phase 3 changes the scope of all three to
compile together with the first main code that uses them: the CHOAM
implementation of `OwnershipLog`, and the bootstrap.

An in-process cluster of four to seven CHOAM nodes joins the test tree. It is
built like Delos's `TestCHOAM`: `LocalServer` routers, in-memory keys (but for
the member that restarts), an in-memory block store. `TestClusterBuilder`
already builds Fireflies views on the same routers, so the two are joined and
real view changes drive CHOAM. The tests also cover a rejoin with an empty block
store, with and without a checkpoint, which settles A4. The member that restarts
keeps its keys, KERL and identifier in files, and the test builds it again from
the files alone. An executor in the test tree with a small state of its own
writes the checkpoint and restores it, since the maps come in phase 2. E1 also
runs the cluster over loopback gRPC, still in one JVM.

The phase ends when E1 to E6 and A4, under "Established in phase 1", are
answered and reported to the owner. Nothing is retired and phase 3 does not
start before that. R10 goes back to him with the same report. If an answer
contradicts the design, the RDR is revised first. That is the case if A4 fails:
a node that rejoins without the whole decided state cannot be restarted safely,
and the path is not built until Delos is repaired or the restart is designed
again. For the two failures of a joining node that A4 names, it waits for a
Delos release. For A3 it waits for the release under "Prerequisites" and for
the gate on it, all 12 removal runs. Phase 1's test is to assert the gate's
criteria itself before the gate is run; that work is owed with phase 1's pull
request.

### Phase 2: The ownership map

The batch format, the ownership and placement maps, their rules, their
checkpoint form and the scripted log. With them, as pure logic, two functions
that phase 3 calls and does not write again:

- *May the node run this entity, and if not, why?* An undecided removal, a state
  that its map waits for and the node does not have, an undecided move at the
  distance limit, a bubble placed elsewhere, another owner, a rejected
  identifier, the node's padding mark, a removed entity (a tombstone), or a run
  that is not open (its batch 0 not applied yet, or closed by a late opening).
  Inputs: whether the world has a log, the node's identifier and its run, the
  two maps, the node's undecided batches, the states it has received and those
  it holds for sending, whether the entity stands at the distance limit, whether
  the node created the entity since it started, the identifiers it has rejected,
  and the cell of the bubble that holds the entity.
- *What does the node submit now?* A new batch; an undecided one again, each
  time its submission ends, until the map records it as applied or its run as
  closed; a withdrawal; arrived and release entries; or an empty batch for a
  tombstone. Inputs: the same, with the height of the last applied block, the
  crossings and removals of the tick, the entries and moves of a reassignment,
  the entities frozen for placement, which submissions have ended, the members
  of the view and of CHOAM, and the limit on undecided batches.

No CHOAM, no threads, no `DistributedBubbleNode`. The minimum viable validation
passes at the end. It loses submissions, so it needs the second function.

Phase 2 was first built and merged for the design that freezes the entity
(Alternative 6), and was changed on 2026-12-28 to follow the amendment of
2026-12-27. The change is all pure logic, tested on the scripted log: the wait,
the arrived and release entries, the run rule, what the node submits and gives
up, the reassignment, `ownership.proto`, the codec and the checkpoint form, and
a store of states received and held. The simulation of several nodes on one
CHOAM log runs crossings, withdrawals, node restarts and a network split with
it, and no removals, reassignments or changes of placement. The batch and
checkpoint formats of before are not read.

Amended on 2026-12-31 (D4): phase 2 stands as built. Of its logic direct
handover goes on using the placement map, the rules on runs and batches, and
the scripted log. The two functions above lose their conditions on moves and
states.

### Phase 3: The node

The CHOAM implementation of `OwnershipLog` comes first, in main code: the
`TransactionExecutor` that applies batches to the maps, the checkpointer and the
restorer that write and read them, and the listener that passes view changes to
`rotateViewKeys` in the order that E6 finds.

That and a node are built (2026-12-29), in `simulation.consensus.choam`:
`ChoamOwnershipLog`, `NetworkNode` for the member of the group on Delos's mutual
TLS server, `DiskIdentity`, and `OwnershipNode`, which came from the tests of
phase 1. `OwnershipNode` leaves its entities to a `NodeWorld`: that has their
states and moves them, says which are born and which die, and asks before it
moves one. A refused removal is asked for again until the log has decided it.
What is left of this phase: the bubbles of `DistributedBubbleNode` as such a
world, the decision on a copy of the maps, the operator's reassignment and entry
point, padding members, the choice of the start mode and its refusals, and the
tests that move.

Then the node, in `DistributedBubbleNode`: a set of bubbles in place of the one
it holds now, and the one tick described under "The node's tick". With it come
the seed, bubbles built from the placement map, entity identifiers from
`CreatedEntities`, one batch per tick, the state message over the mutual TLS
connections that the nodes already have, the distance limit in the apply phase,
the calls to the logic of phase 2 and the submission of what it returns, the
refusal below four members, limits and counters, the operator's reassignment and
the entry point that lists, reports and takes the command. The node keeps its
block store after a full stop and rebuilds its entities from the maps (owner,
2026-12-24). The state machine follows the map. The suite runs against the
scripted log, and a smaller one against the phase 1 cluster. In both, the
crossings come from entity behaviour computed by that tick; no test of this
phase puts a crossing into a batch by hand.

Then the callers move. The multi-process integration tests
(`simulation/src/integration-test`, 11 tests in five classes) start two or three
processes. A transfer needs four members, so on the new path they start four, of
which some may host no bubbles; with fewer they would exercise only the
refusal. These are tests, which may start four; the runnable examples start
five. The workflow that runs these tests once a week fails if fewer than 11
execute (`.github/workflows/weekly-integration.yml:56`), and that number stays.

Those processes need a bootstrap, and it is a deliverable of this phase. The
phase 1 cluster does not serve: it is one JVM. The bootstrap is a class in main
code, next to the CHOAM implementation of `OwnershipLog`, because
`TwoNodeExample` and `SimpleMigrationNode` are in `src/main` and cannot use one
from the integration tests. It gives a process an identity on disk, whose lock
file it holds while it runs and which it reuses at a restart, its start mode
from the deployment (form, join or resume), with the refusal to start when the
mode contradicts what it finds (see "Restart"), the choice between a world with
a log and without, whether the node is a padding member, the addresses of the
other members, and the list of genesis members with the padding members marked,
and starts its Fireflies view over gRPC, and CHOAM if the world has a log. The
integration tests choose loopback ports at run time and pass them in.
`NodeBootstrap` does not change before phase 4, which calls this class.

When all of that passes, R1 to R9 and R11 leave the tree (R1 as described under
"Path 2"), and R10 if the owner has approved it by then. Their tests go with
them, so the count of the `simulation` module can fall below its floor in
`.github/test-floors.json`, which has to match exactly. A pull request that
lowers a floor has to name a bead (`scripts/check_test_floors.py`) and needs the
owner's approval (`CLAUDE.md`, "CI/CD").

#### Replan of phase 3 for the owner

Proposed on 2026-12-31, after D4 was amended, and brought into line with the
owner's decisions of that day. The owner's answer to it ("yes, you write the
node code") is read here as its approval, as it was put to him; "Decisions by
the owner, 2026-12-31" says how far his words go. Phase 3 is built in five
increments. The text above describes them for the path through the log. For the
first code of the node there is since then a plan of its own (2026-12-31, not in
this repository). It was reviewed by the author of the model and of the pure
logic, and the owner decided six points of it (the seventeenth decision). That
plan is the one of record for the order and the cut of the first code. It was
written before the owner's answers and before this pass, and where it differs
from this document, this document holds. The two places known are named below,
and what the five increments no longer describe is said before the table.

The order is: the model, the pure logic, the acceptance of RDR-027 and of this
amendment, and then the code of the node. RDR-027 is accepted (owner,
2026-12-31). The pure logic with the keepers' runs is merged (pull request 559,
`ffe80dc99`), and no run of the model is open that the first code of the node
waits for. This amendment is accepted ("accept with rewords", owner,
2026-12-31). The author of this amendment writes the code, and the author of the
model and of the pure logic reviews it. The latter also adds the changes of the
eighteenth decision and the restart by an operator to the pure logic, in a pull
request of its own, before the plan's fifth increment needs them. Merging that
code is a step of its own, which none of these answers covers. Increment 1 of
the table below, as it is merged, waits for none of this.

What the first code of the node has, and what waits. The first code has fixed
regions and direct handover between them, with the wait inside a node that the
owner accepted for it. It has all the checks on runs: every entry that judges a
node names its run, a confirmation names each keeper with its run, and a keeper
keeps what it has answered for until a newer backup is confirmed ("What a keeper
holds"). It has the takeover from the confirmed backup, the rule on regions
before their first confirmed backup, the stop that the new host asks for, the
narrower rule for stopped regions, and the restart of a stopped region by an
operator. It has no saves and no moves of regions, and it says so where it would
otherwise do the wrong thing: the log refuses every save in such a world, and a
node refuses to load a save into it, so after a full stop the world is not
reloaded and a new one is started. Later work, each with its own model runs and
review: moves of regions on direct handover, with the rule that a stop ends a
move (rule 7 of `region-moves.md`, under the stop rule above); saves under
direct handover ("How a save is published"), whose restart run is not complete
in the model; splits and joins; strict regions. That a world of the first code
cannot be reloaded after a full stop was put to the owner with the replan, as a
limit that approving it accepts for the first code.

Two things follow for a stop, and the owner has decided both (2026-12-31). The
mark *stop* asks for a last save and makes the world stand, both with one entry
(`Batch.Mark.saves`, `OwnershipMaps.applyMark`). In the first code an operator's
stop still makes the world stand, and only the save part is refused. So the mark
*go on*, which lets it run again, has to work too. That follows the rule that a
*stop* always takes effect on the running of the world ("How a save is
published"). And a world of the first code refuses to resume its log after a
stop of all nodes. As built nothing refuses it, and the world would run without
its entities ("Restart"). A node cannot tell by itself that the others were
stopped too; the deployment says so (`NodeStart.othersStopped`).

Both paths live side by side until saves and region moves work on direct
handover, and the demo stays on the path through the log until saves work
(owner, 2026-12-31). One world never uses both. A world with direct handover has
batches of `format` 7, one through the log keeps `format` 6, and the maps of the
one refuse a batch and a checkpoint of the other. `OwnershipNode` and
`AnimalNode` stop putting entities into batches only in worlds with direct
handover. A running world is carried over by a save, so none can be carried over
to the first code.

The plan of record has nine increments, each with a pull request: the log of a
world with direct handover; the entries for takeover, stop and restart; the
keepers; the crossing logic without failures; the crossing logic after a
takeover; the node on the scripted log while nobody fails; the node with
failures, and the operator's commands; several nodes in one JVM on real CHOAM;
and the processes, the animals and the records for real machines. They take the
place of increments 2 and 3 of the table for the first code.

This document overrides the plan in two places, and adds one item to it, the
takeover for a node that never opened a run (the nineteenth decision of 2026-12-31):

- *Marks.* The plan has a batch of `format` 7 refused if it holds any mark, and
  in its sixth increment the node refuses to let the world stand and go on
  (`standStill`, `goOnAgain`). By the owner's sixth choice in that plan neither
  holds. A batch of `format` 7 takes the marks *stop* and *go on* of an
  operator, and only the save is refused: a mark *save* wholly, and of a *stop*
  the last save. The plan's first increment was first built by the older text
  and has to change before it is merged.
- *The identity of the world.* The plan and its review name a world by the
  identifier of the batch that seeds it. By RDR-027 ("Saves and recovery") it is
  a random UUID in that batch, from a source of its own.

The table no longer describes the following:

- Its order and its cut. The log changes first, and the crossing logic comes
  before the node that uses it.
- What waits. Of increment 2 the first code leaves to later work what goes along
  with a region that moves. Of increment 3 it leaves the clean cut and the start
  from the last complete save.
- The entry point. The operator's commands are methods of the node and files of
  the test program at first, and not requests over HTTP.
- Increments 4 and 5. The callers may use the first code for worlds that need no
  save and no reload. The demo does not move yet, and nothing of the path
  through the log leaves.

| Increment | Before | With direct handover |
|---|---|---|
| 1. The log and the member process | `ChoamOwnershipLog`, `NetworkNode`, start modes, rejoin | The member process is unchanged. The log gets a second kind of world in `format` 7, by the plan of record with the two changes above |
| 2. The node, on the scripted log | One tick over a set of bubbles, batches with crossings, arrivals, releases, withdrawals and removals | First the model and the pure logic (RDR-027, "Phase 1"). The logic is merged in the test sources (pull requests 557 and 559, `d05298e77` and `ffe80dc99`), with the keepers' runs and random worlds of its own, and has no saves and no moves of regions yet. The rule on regions before their first confirmed backup, the stop that the host asks for, the narrower rule for stopped regions and the restart by an operator are not in it; they come in a further pull request. What the code of the node must carry from its review is below. After that the node: the tick, the bubbles from the placement map, the distance limit L, the inbox and the counters stay, and in a world with direct handover `OwnershipNode` stops putting entities into batches, `AnimalNode` with it. In their place come what a region has handed over and accepted, the numbers for each ordered pair, the checks at the target, the wait at the boundary, the bound in bytes, the reports after a takeover, the entries that stop a region and start it again, what goes along with a region that moves, and which node's ghost of an entity counts during a handover |
| 3. The node on real CHOAM, and the operator | Five nodes that stop, restart and are reassigned; the entry point | The same. The operator acts on regions. Added: the clean cut (RDR-027, "Saves and recovery"), the start from the last complete save after a stop of all nodes with its refusal, and the slowest report and a repeated takeover, measured. A crossing measured between two machines is a condition for merging the code of increments 2 and 3; it was measured on 2026-12-31 and the owner accepted it ("What a handover costs") |
| 4. The callers move | The examples and the multi-process tests | The same callers. The demo moves when saves work on direct handover (owner, 2026-12-31). A running world is carried over only by a save |
| 5. The old path leaves | R1 to R9 and R11, and R10 if approved | R2 to R9 and R11. R1 and R10 stay (owner, 2026-12-30). When saves and region moves work on direct handover (owner, 2026-12-31) and no node uses them any more, the classes of the path through the log leave too: `Move`, `Arrival`, `Release`, `Removal`, `Correction`, `HandoverStates`, most of `OwnershipMap`, and their tests. `CreatedEntities` stays, since it makes the identifiers |

What changes in the classes that are built, checked in the code on 2026-12-31:

| Class | As built | With direct handover |
|---|---|---|
| `OwnershipNode.decide` | Collects the entities that have crossed and those that are to be removed, and gives them to `SubmitRule` | Crossings and removals no longer pass through it. It goes on submitting takeovers, the confirmed backup, moves of regions, marks, silent entries and batches that renew the lease |
| `RunRule`, `SubmitRule` | The limit L holds only while a move is undecided. A move of an entity or a region needs four members and a target in the view | L holds without a move, also at a boundary without a live host. The rules for single entities go, those for regions stay. For the move of a region the check counts members of the log's committee and no worker. RDR-027 proposes a second count in the control group's view, and both also for fewer keepers. A takeover needs neither count ("Fewer than four nodes") |
| `Takeovers.of`, `OwnershipMaps` | A takeover without a usable backup is made and applied | No region starts without its confirmed backup, but for one that never had any, which starts empty, or during a load from the save. If the search for the backup finds no copy, the new host asks for the stop under the conditions in "Taking over a dead node's entities", and the maps check these again. Only the confirmed backup is taken, where a tick at or above it is enough today. The maps check the keepers of a confirmation and their runs, and take the arrival of a region only if the confirmed backup of that run is at the tick that the arrival names, or later. With a usable backup the new host first settles what the dead node had open, and a second takeover does so again, for each region from the backup that its own wait names (RDR-027, "B. Reconcile on takeover", "Reconciling a failed sender"). A seeded region begins with a wait *no backup yet*. With each stopped region the maps keep its epoch, its base, the base's keepers with their runs and the epoch at which the run of the base had the region, and for the world its identity, all in the checkpoint too. The entry that starts a region again is checked against its epoch and base |
| `Backups.forTakeover` | The search ends when all members of the view have answered, or after one to five seconds, and its result stays. It asks all members of the leader's view, since nothing names the keepers | The search does not end after a few seconds with nothing. It ends with the confirmed backup or with the entry that stops the region. After that only an operator's request asks for the backup again. It asks the keepers that the confirmed entry names and, before a stop, every other node with an open run in the maps, for that backup by its name. An answer says the run of the node that gives it, which `BackupAnswer` does not have today. It also asks, for a region that has moved, its old node ("Taking over a dead node's entities") |
| `Backups`, `Backup` | One backup for a node and run. `Backups.keepers(node, view)` takes up to two other members of the node's own view for each one. It is confirmed when all of these have answered, and `SubmitRule.Confirmed.of(backup)` goes into the next batch with the backup's tick and height, without the keepers | The same, with the number of keepers a fixed rule of the world, two. A keeper's answer says its run. The confirmation names each keeper with the run in which it answered, and the log checks both. A node may replace a silent keeper for new backups. A keeper holds the confirmed backup and every later one that it has answered for until the log confirms a newer one ("Direct handover", *What a keeper holds*; how many at most: *How much a keeper holds*), that of a stopped region for as long as it is stopped. Each backup records for every region of the world the confirmed backup from which it could be started, taken from the maps under the same hold of the log's lock as the state. The rule for stopped regions compares the entries of that record. A keeper gives out any backup that it holds, by its name, and not only the newest. Each region adds its two lists, numbers and gaps, with the count of the numbers given and those still owed, and what RDR-027 names under "Reconciling a failed sender" and "Deferred creation" |
| `WorldCut` | Puts regions together, and takes one that no part has from the snapshot in the map. It calls a cut whole although an entity that crossed directly is missing or there twice | Reads epochs, numbers, seals, mappings, both lists, the records of creations and, for strict regions, the promise slots (RDR-027, "Saves and recovery"), takes nothing from a map of entities, and refuses parts that do not match, a seal that only one end has among them. It says apart what is missing, what disagrees and what was refused. The result of each mark, complete or refused, is in the log and its checkpoint and beside the save. No running node waits for it. This is a proposal. The cut and the publication each have a model within small bounds; what `WorldCut` itself checks, the list of saves and loading have none ("How a save is published") |
| `StartMode.RESUME`, `OwnershipNode.attach` | After a stop of all nodes the nodes resume the old log. Nothing asks for a save | The mode stays for a node that comes back while others run. After a stop of all nodes a new log starts from the last complete save, with a new load number. The first code has no saves and refuses to resume after a stop of all nodes (owner, 2026-12-31) |
| `SaveRetention` | `clear` counts only whole saves. `clearOwn` deletes a node's own parts by age, without knowing which saves became whole | `clear` stands. `clearOwn` keeps the part of the last complete save until a newer one is complete, that of the open mark, and every folder of a mark without a proof, for which it needs the result of each mark ("How a save is published", *Retention*) |
| `CreatedEntities` | Makes identifiers. It asks the ownership map before it makes one, and the map and the outbox before it forgets one | Stays. These questions go, and what it holds follows what the regions hold. After a takeover see RDR-027, "Deferred creation" |

What the review of the pure logic found that the code of the node must carry
(2026-12-31, on pull requests 557 and 559, merged as `d05298e77` and
`ffe80dc99`; what the node does as built was read at the second):

- *The wait is built on in more than one place.* `DirectNode.mayHandOver` holds
  the entity, but the start of a region after a takeover, the reports, the
  noting of a death, and the taking in and giving away of a region rely on it
  too (`start`, `reports`, `kill`, `take`, `mayLeave`). To drop the wait inside
  a node later means changing all of them together.
- *The entry that stops a region* names the epoch and the confirmed backup that
  the host has looked for, which stays with the stopped region as its base, and
  the log refuses it if either has changed. The log cannot see that a new host
  already runs the region without a confirmed backup of its own. So only the
  host that waits for the backup may ask. It does not ask for a region that it
  runs, and it does not start one that it has asked for until it has read the
  refusal. The code of the node has to enforce that. The pure logic as merged
  lets an operator submit the entry too; the node does not.
- *Two rules on stopped regions are a first form there.* An image holds which
  regions its node knew to be stopped, and a region starts without the report of
  these only (`DirectNode.mayStart`). That is the wider wait. And a stopped
  region never starts again. The code of the node needs the narrower rule, with
  the confirmed backups that each backup records, and the restart by an
  operator. The author of the pure logic adds both there too.
- *Identifiers.* The pure logic counts births within a region and tells from the
  count which have happened. The node mints random identifiers
  (`CreatedEntities`). What the reports say about births has to be carried over
  to these.
- *The directory.* `Directory` holds again what `OwnershipMaps` holds: hosts,
  epochs, closed runs and confirmed backups. In the node the logic has to read
  these from the maps.
- *Runs.* Every entry that judges a node names its run ("Direct handover"). In
  the merged logic the entries that put a node out and take its regions over do
  so too, and each is refused unless the run is the node's present one. A
  takeover there also ends the run: the node is no keeper and gets no region
  until it has come back, and until it is put out it still counts towards how
  many keepers a backup has to name. A region may leave a node only after a
  confirmed backup of the node's present run (`DirectNode.mayLeave`). In the
  node as built both entries name the run already, and the confirmation has to
  name those of the keepers.
- *The end of a run.* The pure logic takes the return of a node (`ComeBack`)
  only when the node has no regions. So a keeper that has regions of its own and
  starts again still counts with its old answers until it is put out or its
  regions are taken over. The code of the node has to record the end of a run by
  itself, before the return. In the maps as built the opening batch of a new run
  closes the earlier one, also when the node still has regions
  (`OwnershipMap.open`), and so does the eviction of a silent node. The check of
  the keepers has to go by that.
- *A node that comes back* has to have applied the log up to the entry of its
  own return before it acts for any region. It also has to know that this entry
  is its own: a process that starts again and lags behind the log can take the
  entry of an earlier process for its own. So the run has to be unique to the
  process, or the process has to read past its own start first. The pure logic
  also takes only the run after the last one. As built a run is a random number
  (`OwnershipNode`, `Outbox.start`) and has no order. The review of the plan
  found that the node needs none: a closed run stays closed in the maps, so an
  opening batch that is repeated changes nothing, and a random run belongs to
  one process. Two conditions go with that. The run comes from a source of its
  own and not from a seed that somebody sets. Today it comes from the seed of
  `OwnershipNode`; the two programs pass a `SecureRandom` value there, but a
  caller with a fixed seed would open a closed run again. And there are never
  two processes with one identity on two machines. Whoever starts nodes has to
  see to that, since the lock file covers one machine only.
- *A live node that was taken over* cannot see in the pure logic that its run
  has ended. It has to learn of it and start again, and something has to know
  that the entry that puts it out is still owed. As built a takeover is skipped
  while the run is open (`OwnershipMaps.applyTakeover`), so the entry that
  closes the run comes first.
- *A takeover that was refused* has to be submitted again, also for a node that
  is out already and still has regions. The random worlds do that only for nodes
  that are not out. Until a takeover is taken the pure logic as merged would
  take a stop of these regions. The maps of the node will not, because only a
  host in its open run that waits for the base may ask for one.

What a model has to cover before the logic is trusted: moves of regions between
living nodes, deaths, several entities, the replacement of a keeper, that the
state of an entity survives a takeover, and a region that reports an unconfirmed
arrival and then fails. The TLA+ model of 2026-12-31 has all of these, within
the limits given under "How a handover survives a crash". How far it supports
the rules for a region that moves is under "Moving a region".

Still to be covered: two keepers for each backup when regions move, which no
complete run has; the closed border; the loading of a save, the list of saves
and the folders that are kept aside ("How a save is published"); late entries
that name a run that is over; a bound on what a keeper holds; a stop together
with a save; a stop that is asked for together with a region that has no backup
yet, or with a node that is cut off; the restart by an operator with a save,
more than one further backup, two entities or a second crash; and splits and
joins. RDR-027 takes fixed regions first, so the moves come last.

What the owner is still asked:

- Decided on 2027-01-01: a world may be saved without a stopped region whose
  base nobody has ("A node and both its keepers dying together"). The save
  records the region as lost. That needs a rule for what others owe to it, and
  somebody has to declare the region lost for good, since nobody can prove that
  no backup is left. Neither is designed; both are designed when direct handover
  gets saves.
- Decided on 2027-01-01: `prepare` refuses by default where it only warns today,
  and the operator names the older save to go on ("How a save is published").
  Not built yet.
- The lower floor for the tests that leave with increment 5, when it comes to
  that. He has decided that the path through the log stays until saves and
  region moves work on direct handover. D11 does not cover these classes, and
  the floor needs his approval in any case.
- A new rental, if the code of the node is to be tested on real machines after
  2027-01-03, 17:00 UTC. Decided on 2027-01-01: the present machines go, and he
  is asked again when increment 8 is reviewed.

Also decided on 2027-01-01, for the first code of the node:

- Direct handover needs two nodes. A backup is confirmed only with a keeper, and
  a keeper is another node, so in a world that never had a second node no backup
  is confirmed and nothing runs. Such a world stays on the path through the log.
  This is not the case of two nodes of which one is lost: regions that have a
  confirmed backup run on there, and nothing new is confirmed.
- A keeper goes on holding all that it has of an ended run until the maps name
  that run no more, the backups that can no longer be confirmed too.
- A region that was taken over and cannot start, because the reports contradict
  one another or its confirmed backup lacks it, is reported as a fault that
  names the region and the crossing or the backup, and it does not run. Both
  come only of a fault in the code. No command for such a region is designed:
  the operator's restart covers stopped regions only, and a stop needs a lost
  backup.

### Phase 4: What `Luciferase-ut59r` must supply

The bead is rewritten first (see "Required follow-up edits by the owner"). It
then supplies, in `NodeBootstrap` and through the bootstrap of phase 3: the
Fireflies view and CHOAM on one router and one identity (CHOAM's genesis casts
its member to `ControlledIdentifierMember`,
`support/GenesisFormation.java:56`); that identity made at the first start and
read from disk at every later one, with its keys, KERL and identifier in the
node's directory; five or more members; the input that gives the start mode
(form, join or resume), whether the world has a log and whether the node is a
padding member; view changes to CHOAM in the order that E6 finds; the address
of each member; and the list of genesis members with the padding members
marked, which the seed needs. A deployment on fewer than five machines adds
padding members (D9; five: owner, 2026-12-24, after E3). `NodeBootstrap` then
starts the node of phase 3, its tick and the operator's entry point on a port
from the deployment; none of the three is built in phase 4.

### Phase 5: The takeover

Added on 2026-12-28. It needs the node of phase 3, except for its first two
steps.

1. Measure the longest time without a decision after one of five members is
   killed, on the Delos version in use, and set the lease from it. Done on
   2026-12-28: 20 seconds are enough after a death, but not for the stall of the
   block store (see "The times"). That has to be fixed in Delos before step 5.
2. The rules, as pure logic on the scripted log: the count of beats, the silent
   entry, the eviction and its leader, several receiving nodes, a release that
   carries a state, the checkpoint form. `format` goes up by one, so this is a
   full stop and a new world. Since 2026-12-29 the takeover is by regions, so
   step 2 of phase 6 is done here too.
   All of it is built, in `format` 4, with step 2 of phase 6, and checked by the
   scenarios, by every order of small cases and by random schedules in which
   regions change hands and nodes die.
3. The lease in the run rule, with an injected clock, and the empty batch. Built,
   and checked on random schedules with drifting and suspended clocks.
4. The backups: sending, confirming, asking for the newest, a node's return from
   its own, and the limit on `seen`. Built, and used by the nodes of the tests on
   CHOAM.
5. The kill test under "Test Plan", first in the simulation of several nodes.
   Built with shorter leases: in one process (`NodeTakeoverTest`), where a node
   dies, starts again at once or later, or is cut off; and with five processes
   (`OwnershipNodesTest`), where one of them is killed for good at the end. The
   latter does not check how far entities went back. Neither checks the bound of
   30 seconds. A node that comes back after a takeover has no region until it
   gets some by a request (step 3 of phase 6) or another takeover.

Amended on 2026-12-31 (D4): phases 5 and 6 stand as built. What changes in the
takeover and in the move of a region, by the amendments under "Taking over a
dead node's entities" and "Moving a region", is part of the replan of phase 3.

### Phase 6: Regions along the curve

Accepted on 2026-12-29 with choices 18 to 24. It comes after phase 5 in this
order, except for the takeover in step 2. The seed of step 1 can go into phase 3
on its own, since it changes no rule.

1. The seed by stretches of the curve.
2. A TLA+ model of the region rules, then the rules as pure logic on the scripted
   log: owner by region, epoch, region wait, the takeover by regions. `format`
   goes up by one. Phase 5 is not built yet, so it builds the takeover in this
   form at once and needs these rules first. There is then one new world instead
   of two. The model (`formal/ownership`) and the rules are done.
3. The move of a region in the node, and the operator's requests to move regions
   and to empty a machine. Built, as methods of the node, and tested on CHOAM in
   one process (`RegionMoveTest`) and with five (`OwnershipNodesTest`). The HTTP
   entry point for them is not built.
4. The figures on load and border traffic in the batches.
5. The host process and its workers over Unix domain sockets.
6. Splits and merges of bubbles inside one machine.
7. Shifts of a border by the machines themselves, if the figures of step 4 show
   that they are worth it.

### After this plan

Named here so that nobody looks for them in a phase: splits and merges on CHOAM,
with how far a collapse may go and the test of a split under a placement entry
(D14; those inside one machine are in phase 6), durable storage of entities (D6), and changes of bubble placement, apart
from a reassignment, a takeover or the moves of phase 6 (D12), each designed on its own; in Delos, the
accessor for the view identifier and the repair of `deregister` (D13; amended
on 2026-12-28 for Delos 0.5.5: both are in that release,
`View.java` at v0.5.5). Resuming
the log after a full stop (D5) is not among these: phase 3 waits for it (see
"Prerequisites"). One node restarts from its stored blocks, the other defect D5
names (owner, 2026-12-27), unless the others have accepted two or more
checkpoints since it stopped; then it is stuck, reports that and waits for an
operator to set its store aside (see "A restart with the store kept").

### Day 2 Operations

Everything marked "In scope" is answered by the operator's entry point, which
phase 3 builds.

| Resource | List | Info | Delete | Verify | Backup |
|---|---|---|---|---|---|
| Undecided batches | In scope: by age | In scope: moves and submissions | Through the log only | N/A | N/A |
| Ownership map | In scope: entities per node, owners not in the view | In scope: one entity's owner, version and wait | Removal batch | In scope: digest per node, with the node's height | Checkpoint |
| Placement map | In scope: bubbles per node, nodes not in the view | In scope: one bubble's cell and node | N/A | In scope: digest per node, with the node's height | Checkpoint |
| Entities that wait for a state | In scope: by the node that owes it, with age | In scope | Release by that node, or by an operator (D10) | N/A | N/A |
| Entities of an absent node | In scope | In scope | Reassignment by an operator, or a takeover (D10) | N/A | N/A |

Amended on 2026-12-31 (D4): these rows replace those on the ownership map, on
entities that wait for a state and on the entities of an absent node.

| Resource | List | Info | Delete | Verify | Backup |
|---|---|---|---|---|---|
| Entities of a node | In scope: at that node | In scope: at that node | By the node that runs it | A count over all nodes | Backup, save |
| Handovers not settled | In scope: by region, with age | In scope | N/A | N/A | Backup, save |
| Stopped regions | In scope: with the last confirmed backup | In scope: epoch, base and who has a copy | Not deleted. Started again by an operator, through the log | N/A | Its confirmed backup, at the members that have a copy |
| Regions of an absent node | In scope | In scope | Reassignment by an operator, or a takeover (D10) | N/A | Backup |

### New Dependencies

| Artifact | Version | Licence | Why |
|---|---|---|---|
| `com.hellblazer.delos:choam` | 0.5.1 | AGPL-3.0 | D4 |
| `com.hellblazer.delos:ethereal` | 0.5.1 | AGPL-3.0 | Its `Config` is part of CHOAM's parameters |
| `com.fasterxml.uuid:java-uuid-generator` | 5.2.1 | Apache-2.0 | Version 7 identifiers; in `simulation` since PR 468 |
| `org.liquibase:liquibase-core` | 4.8.0 | Apache-2.0 | Creates the tables of `UniKERLDirect` from Delos's change log; Delos's `stereotomy` has it in test scope only. It needs `snakeyaml` 2.0 (Apache-2.0) at run time |
| `com.hellblazer.delos:tron`, `com.h2database:h2-mvstore` 2.2.224 | Through `choam` | AGPL-3.0; H2: MPL 2.0 or EPL 1.0 | State machines; block store |

The Delos versions above are those of phase 1. Phase 3 takes the release under
"Prerequisites".

Amended on 2026-12-28 for Delos 0.5.5: main uses 0.5.5 since PR 516.

## Test Plan

Invariants, stated so that a test can check them after every step:

- **I1**: at most one node runs an entity. The exceptions are a reassignment or
  a release while the lost node still runs (D10) and two processes on copies of
  one identity directory.
- **I2**: an entity that is in the map and was not removed is run by one node,
  or waiting for its state at the owner, or stopped at the owner by an undecided
  removal or at the distance limit, or frozen for placement at the
  owner without one, or owned in the map by a node that has not caught up, is
  absent or has the padding mark, with its snapshot in the map. An entity that
  is not in the map is run or frozen by its creator, or held there and not run
  if the creator has the padding mark, until that node stops, and is then lost
  (D6) unless a queued batch still moves it. Either may also be held and not
  run by its owner or creator while that node's run is not open. A duplicate is
  rejected and reported.
- **I3**: once the nodes run and the log accepts submissions, and while four
  members remain and the target of each move is in the view, every batch is
  applied or belongs to a closed run, and no entity stays frozen, by a batch, at
  the distance limit or for placement; and every wait ends once the two nodes
  reach each other or the source has restarted.
- **I4**: a batch that is repeated, or comes late, changes nothing.
- **I5**: two nodes that applied the same blocks have maps with equal bytes, and
  a map restored from a checkpoint equals one built by replay.
- **I6**: in a world with a log, a node runs nothing while its run is not open:
  a restarted node before its first batch is applied, and a node whose run a
  late opening closed until the batch that opens its new run is applied.

Amended on 2026-12-31 (D4). I1, I5 and I6 stand; I5 is about the placement map
and the runs. The other three now read:

- **I2**: an entity that was not removed is run by one node, or stands still
  there at the distance limit, or is held as handed over by its source and not
  settled, or is in the state of a region that is stopped, or that waits for its
  new host, for reports or for its confirmed backup, and is then reported. The
  limits are those of D6 and of a node lost with both its keepers. An entity can
  be back in the state of the last backup after a takeover, also one that died
  since.
- **I3**: once the nodes run and the log accepts submissions, every batch is
  applied or belongs to a closed run, every region has a host that runs it or is
  stopped and reported, and every handover is settled once its source and the
  host of the next region reach each other and that host's keepers answer or are
  replaced. After a takeover every region must have reported, or its node be
  taken over itself, or the rule on stopped regions apply, or the maps show that
  the region had never had a confirmed backup at the takeover's place in the
  log. A region that needs the report of a stopped one whose backup nobody has
  waits, and is reported.
- **I4**: a batch, a handover or an answer that is repeated, or comes late,
  changes nothing.

What is deterministic: everything above the log. The scripted log delivers a
chosen order under a `TestClock`, so the map and the node are tested exactly.
What is not: real CHOAM, which runs its own threads and timers. Tests against
it wait with long deadlines and check agreement and invariants, never an order
or a time.

- **Scenario**: exhaustive. One entity, two batches at the same version from two
  steps of its life, a repeat of each, and every order; a crash and restart of
  source or target between any two steps. **Verify**: I1, I2, I4 and I6 at each
  step. The test asserts the number of schedules it ran, so that it cannot pass
  empty.
- **Scenario**: randomized. Four nodes, several entities going back and forth,
  seeded loss, repetition and lag. **Verify**: all invariants; a failure prints
  its seed.
- **Scenario**: a move is applied, the entity is removed, and the move comes out
  of the log again, before and after the tombstone is dropped. **Verify**: the
  entity does not return.
- **Scenario**: a removal is decided while a batch of the entity's creator, with
  a move of it at a lower version, is undecided, and that batch is decided
  afterwards. **Verify**: the move is skipped, and the tombstone is still there
  when it comes.
- **Scenario**: an operator reassigns an entity and its new owner removes it,
  while a batch of the lost node that moves or removes it is still undecided.
  Once with the lost node as the creator and once with another. **Verify**: that
  batch changes nothing, the entity does not return and the maps are equal.
- **Scenario**: a removal and a reassignment of the same entity are undecided
  together. Both orders. **Verify**: with the removal first the entity is gone;
  with the reassignment first the new owner runs it; no node runs it before the
  first of the two is applied.
- **Scenario**: entities are created, moved and removed for a long time, and one
  creator stops for good. **Verify**: the tombstones of the others are dropped,
  and those of the stopped creator are never more than the entities it created.
  While tombstones wait for a creator with nothing to send, at most one empty
  batch is undecided for each block that holds a removal, and not one per tick.
- **Scenario**: a future is cancelled and the batch is decided later.
  **Verify**: the source runs the entity until it applies the decision, and the
  target from the source's state on.
- **Scenario**: the target leaves while the batch is undecided, and the source
  moves the entities to itself. Both orders. **Verify**: one owner, the same on
  all nodes.
- **Scenario**: the target applies the block 20 ticks before the source, and
  the reverse. **Verify**: I1.
- **Scenario**: a node restarts in the middle of a long log. **Verify**: it does
  not run an entity that a later block gives away.
- **Scenario**: a source that received an entity crashes with a batch queued
  that gives it on, and restarts. The batch comes out of the log before the new
  run opens, and after. **Verify**: before, the target runs the entity once the
  source's release is applied; after, the batch is ignored and the source runs
  it.
- **Scenario**: a withdrawal wins, the entity is moved on and removed, and the
  first batch comes last, from the entity's creator and from a later owner.
  **Verify**: the first batch is skipped, and the entity does not return.
- **Scenario**: the log stops deciding. **Verify**: entities that are not in a
  batch keep running, those with an undecided move run up to the distance limit,
  no new batch is made, and the counters rise.
- **Scenario**: two or three members, and four members of which one leaves while
  a batch is undecided. **Verify**: no new batch is made and the refusals are
  counted; the entities of the undecided batch stay with the source, up to the
  distance limit, and are reported.
- **Scenario**: a state message is lost, late, repeated, sent by a node that
  does not owe the state, or comes before its receiver has applied the decision.
  **Verify**: I1 at each step, and the target starts the entity once, from the
  final state.
- **Scenario**: the source crashes at every step between proposal and arrival,
  once and twice. **Verify**: I1, and the entity runs in the end, from the final
  state or, after a release, from the snapshot.
- **Scenario**: a late opening closes the run of a source that still has an
  entity whose move is applied. **Verify**: the wait stays, and the target does
  not start before the state or a release comes.
- **Scenario**: an entity that waits is reassigned while its source lags: to a
  third node, and back to the source. **Verify**: the wait stays, the state goes
  to the new owner, and the source starts from the state it holds.
- **Scenario**: an owner that still waits for an entity moves it, on and to
  itself, with and without the arrival in the same batch. **Verify**: without
  the arrival the move is skipped; with it the move counts.
- **Scenario**: the operator releases what a lost source owes, and the source
  comes back before that and after. **Verify**: the owner starts each entity
  once, from the snapshot, and the command ends only when nothing waits for the
  lost node.
- **Scenario**: an entity is removed, or reaches the distance limit, while its
  move is undecided. Both outcomes of the move. **Verify**: a removed entity
  leaves the world once and is not run again; one at the limit does not pass it.
- **Scenario**: the target receives the state "removed" and crashes before its
  removal is decided. **Verify**: the entity does not come back.
- **Scenario**: a running node restores a checkpoint that skips the decision on
  its own move. **Verify**: it stops the entity, sends the state, and the target
  starts it.
- **Scenario**: an operator reassigns the entities of a stopped node, and the
  node restarts while that batch is undecided. The node's opening batch comes
  out of the log before the reassignment, and after it. **Verify**: before, the
  moves are skipped, the restarted node runs the entities and the command
  reports it; after, the new owner runs them and the restarted node does not. At
  no step do two nodes run one, however far either lags, and an entity that
  never moved does not come back.
- **Scenario**: the command is given at the entry point without `confirm`, with
  it, with a `Host` that is not loopback, with an `Origin`, with `confirm` for a
  lost node that is in the view, the same with the override, with `confirm` for
  a receiving node that is not in the view, and with `confirm` in a cluster of
  four whose lost node rejoins while the command waits for a fourth member.
  **Verify**: only the second and the one with the override change a map, the
  others apart from the first are refused, the first shows whether each node is
  in the view, and the end of the command is in the reports.
- **Scenario**: an operator reassigns the entities of a node that is cut off and
  still running. **Verify**: that node stops running them when it applies the
  block, and the maps are equal.
- **Scenario**: two nodes put different seeds into the log, and a third applies
  them late. **Verify**: every map holds the first seed, and no bubble is placed
  on a padding member.
- **Scenario**: the seed places a bubble on a node whose batch 0 has the padding
  mark. Both orders, and once from a checkpoint. **Verify**: every node reports
  it and none runs the bubble.
- **Scenario**: three nodes start without a log, and a fourth joins. **Verify**:
  each node runs the bubbles of its configuration before and after, and
  transfers stay refused.
- **Scenario**: members join and leave. **Verify**: the placement map does not
  change, and an entity that enters the region of an absent node stays with its
  source.
- **Scenario**: a bubble is reassigned while a move into it is undecided. Both
  orders. **Verify**: the entity ends on the receiving node, and one node runs
  it.
- **Scenario**: a reassignment in two batches, and the lost node comes back
  between them, once with its limit on undecided batches reached. **Verify**: it
  hosts no bubble and runs no entity of one placed elsewhere, the entities it
  still owns reach the receiving node, and the command stops and says so.
- **Scenario**: a reassignment that fits one batch, and a move to the lost node
  is decided after the batch is filled and before it is applied. **Verify**: a
  second batch takes that entity.
- **Scenario**: the lost node opens a new run before the first batch of the
  reassignment is applied; and a second operator gives its bubbles to another
  node first. **Verify**: each time the command ends and reports what it did not
  reassign. Repeated for a lost node that never opened a run.
- **Scenario** (direct handover, the nineteenth decision of 2026-12-31): a seeded node
  stays unopened. **Verify**: silence alone changes nothing. Its opening is
  ordered before an operator's takeover, after it, and between two batches;
  each region's epoch, its host and who runs it are checked. A stale request is repeated; a
  target that is not fit is tried with and without a fit submitter; the new
  host fails before its first confirmation. The path is refused during a load
  and for a region with an inherited base.
- **Scenario**: a late opening of an older run closes the run of a node that has
  a move and a removal undecided. **Verify**: the node runs no entity from the
  moment it sees its run closed until the batch that opens the new run is
  applied; both are proposed again in the new run and decided, and the batches
  of the closed run are no longer submitted.
- **Scenario**: two nodes create an entity with the same identifier, and each
  proposes a move of it. Both orders, and with a tombstone in place of the first
  entity. **Verify**: one entity is run under that identifier, and the other is
  not run and is reported. With the tombstone no entity is run under it, also
  after the tombstone is dropped, unless the second node had submitted its move
  before it saw the removal and the log decides that move after the drop; then
  that entity runs (accepted limit).
- **Scenario**: a second process is started on an identity directory in use.
  **Verify**: it does not start.
- **Scenario**: a node restores a checkpoint that contains its own opening
  batch. **Verify**: it starts to run its entities, and does not submit that
  batch again.
- **Scenario**: all nodes stop, and each is told to resume, with its block
  store kept, on the scripted log and on real CHOAM of the release that phase 3
  waits for. **Verify**: the log resumes; each entity in the maps is run once,
  by its owner, from the snapshot, once the batch that opens the owner's new
  run is applied; removed entities, and entities that no applied move has put
  in the map, do not return.
- **Scenario**: every genesis member is told to form a new world and has no
  block store. **Verify**: one genesis is formed and the log begins.
- **Scenario**: one node restarts while the others run, with its block store
  kept. **Verify**: it gets the rest of the log, and runs what the maps give it
  once its opening batch is applied.
- **Scenario**: a node restarts with a store that is two or more checkpoints
  behind. **Verify**: it reports that it is behind the others' stores and removes
  nothing; told to join once its store is set aside, it catches up (amended on
  2026-12-30).
- **Scenario**: a second committee member stops while the first is halted or
  without its seat, and is back within a few epochs with its store.
  **Verify**: the log goes on.
- **Scenario**: a node is told to resume and has no block store. **Verify**: it
  does not start, and no log begins or changes.
- **Scenario**: a node is told to form a new world and has a block store.
  **Verify**: it does not start, and the store is left as it was.
- **Scenario**: a node restarts with a new identity. **Verify**: it hosts and
  runs nothing, and the bubbles and entities of the old identity are reported
  until an operator reassigns them.
- **Scenario** (the node's tick, scripted log): one node hosts no bubble, one
  hosts one, one hosts two and a fourth is a padding member. A behaviour steers
  entities over faces between bubbles of one node and between nodes. **Verify**:
  I1 to I6 after every tick; crossings of both kinds happened, at least one move
  between nodes was applied, and the node without a bubble ticked and applied
  every block.
- **Scenario** (takeover, scripted log and an injected clock): a node stops; is
  cut off and goes on running; is cut off and comes back before the eviction,
  between it and the takeover, and after; restarts at each of these moments; and
  the leader stops during the takeover. **Verify**: I1 after every step, and
  every entity of the last backup that has not left the world is run by one node
  in the end.
- **Scenario**: the same with one rule broken at a time: no lease; a lease
  counted from the application, or from a repeated submission; members that wait
  for less than the lease; a silent entry without the beats; a takeover that ends
  the wait for a third node's state. **Verify**: I1 is seen to fail each time.
- **Scenario**: the log decides nothing for longer than a lease and then goes on.
  **Verify**: no entity runs once the leases are over, nobody is evicted, and all
  entities go on from where they stood.
- **Scenario**: an entity that never moved is in a backup, moves, and is removed;
  its creator dies. **Verify**: it does not come back.
- **Scenario** (five processes, real CHOAM): one is killed. **Verify**: within 30
  seconds all entities run again, none was run by two nodes, none is missing, and
  none went back by more than 2 seconds.
- **Scenario** (phase 6): a machine proposes to move two regions while an entity
  crosses between one of them and a third region that stays. **Verify**: the
  entity runs on one machine only, and is where the border says.
- **Scenario** (phase 6): a machine that has given a region away proposes a move
  of an entity in it, with the old epoch. **Verify**: the log skips it.
- **Scenario** (phase 6): a machine sends a moved region and crashes before the
  receiver reports the arrival. **Verify**: the entities run at the receiver from
  the sent state or from the backup of the sender, and once.
- **Scenario** (phase 6): a machine dies, starts again, and dies before it has its
  regions back. **Verify**: the takeover uses the backup of the run that had the
  regions, and no entity is lost.
- **Scenario** (phase 6, separate processes): a worker is killed. **Verify**: its
  regions run again in another worker, the log has no entry about it, and the
  regions of the other workers did not stop.
- **Scenario** (real CHOAM, in process): five nodes tick, and the behaviour of
  their entities moves them between nodes under load; one is removed from the
  view and one joins. **Verify**: I2 to I5.

Amended on 2026-12-31 (D4). With direct handover the scenarios divide as
follows.

- *Stand*: those on seeds, padding, start modes, block stores, checkpoints,
  identity directories, the lease, the silent entry, moves of regions, workers,
  the entry point's checks, and the node's tick.
- *Fall away*: those on tombstones, withdrawals, a cancelled future, a move or
  removal that is undecided, a wait that is reassigned or released, a state
  "removed", one identifier in two first moves, and a full stop after which the
  entities come from the maps. Those in which a reassignment moves single
  entities become one: the operator takes the regions of a node over.
- *Rewritten*: the exhaustive and the random schedules, a lost or late state, a
  source that crashes at every step, a node that is cut off, a log that stops,
  an entity in a backup that dies, and a region that moves while an entity
  crosses.

New ones:

- **Scenario**: a handover is lost, repeated, late, and overtaken by a later
  one of the same entity that has come back. **Verify**: I1 and I4, and the
  entity is run in the end.
- **Scenario**: source and target stop at every step of a handover, singly and
  together, with separate keepers and with shared ones. **Verify**: I1 and I2.
- **Scenario**: a node is cut off, goes on for the rest of its lease and hands
  entities over, while its regions are taken over. **Verify**: I1.
- **Scenario**: a save mark falls at every step of a handover and of a second
  one of the same entity, with and without a takeover. **Verify**: the save has
  the entity once, or is refused.
- **Scenario**: a host, a holder or all nodes stop at each step of publishing a
  save, a disk fails there, a part comes late, or a mark is refused and the next
  one is not. **Verify**: the cases at the end of "How a save is published".
- **Scenario**: a region moves, and a takeover hits it, with handovers to it
  and from it that are not settled. **Verify**: each is settled with the
  present host.
- **Scenario**: nodes cross entities at different speeds and densities.
  **Verify**: the number of entries in the log does not depend on the
  crossings.
- **Scenario**: a node and both its keepers stop. **Verify**: its regions do not
  start empty and are reported, nothing runs twice, what the neighbours owe them
  is kept, and nobody sends to them.
- **Scenario**: a takeover finds only a copy older than the last confirmed one.
  In turn, a keeper is late while its run is open, or its run is over; another
  node does not answer, or answers and gets the copy after that; the new host is
  a named keeper itself, or has a copy itself. **Verify**: the region is stopped
  only when the runs of all named keepers are over, the host has found no copy
  of its own and every other node with an open run has said no. Until then it is
  reported as looked for, also after a long time. A stopped region stays so
  until an operator starts it, also from the copy that a node got after its
  answer.
- **Scenario**: a stop is on its way and the backup turns up; the stop is
  refused, and the same batch comes again after the region has started; a node
  opens a run after the host has collected its answers; a stop is in a batch of
  a closed run, in an opening batch, or in one with other items. **Verify**: the
  region does not start before the refusal is read, and can after it. The
  repeated batch changes nothing. The stop that leaves out an open run is
  refused. No second request for the region goes out while one is undecided. The
  batch of the closed run and the opening batch are refused as a whole; in the
  last one only the stop is skipped.
- **Scenario**: a node dies before the first confirmed backup of its regions,
  and another node dies next to it. The first confirmation comes just before and
  just after the entry of the other's takeover, and the same with an operator's
  restart. **Verify**: nothing runs, is created or is accepted in the region
  before the confirmation. Its new host starts it empty and without reports. The
  same during a load, once loads work on direct handover: the new host fills the
  region from the save, and no entity of the save is missing. The other region
  starts without its report only if the confirmation came after that entry. A
  region that has had a confirmed backup, now lost, is never started empty, and
  one whose history the maps do not show stands and is reported.
- **Scenario**: the arrival of a region is applied before the batch with the
  confirmation that it rests on, or names an older backup of the run.
  **Verify**: it counts only once the run has a confirmed backup at its tick or
  later.
- **Scenario**: a region is stopped, and another node dies. Its backup was made
  before the confirmation of the stopped region's last backup was applied, after
  it, or before it and itself confirmed after it, each before and after the
  stop. **Verify**: the takeover goes on without the report only where the entry
  for the stopped region in that backup is the base bound to the stop, also if
  the confirmation was applied before the stop. If the entry is missing or
  another one, it waits and is reported.
- **Scenario**: the same with one backup shared by several regions of which only
  some are taken over, with a second confirmation of the stopped region's node,
  with the backup and the confirmation in one block in both orders, over a relay
  that hands over single batches, with a node that has started from a
  checkpoint, and with one of the two regions, or both, still on the backup of
  an earlier host. **Verify**: the same.
- **Scenario**: an operator starts a stopped region again: from its confirmed
  backup, with a later or an older copy only, with none, twice, and with the
  epoch or backup of an earlier stop. The new host dies at each step. Other
  regions wait for the report meanwhile. **Verify**: only the first starts it,
  once and with a new epoch, after all reports that are due; every entity runs
  at most once; what waited for the report goes on; the number of the load is
  the same.
- **Scenario**: all nodes stop, with a last save and without one, and the world
  starts again, while messages from before the stop still arrive. **Verify**:
  each entity of the last complete save runs once; without any save the start is
  refused; the old messages change nothing. The same with two loads of one save.
- **Scenario** (first code): an operator stops a world with direct handover, and
  lets it go on; then all nodes stop and are told to resume. **Verify**: the log
  takes both marks, the world stands and nothing is saved, and it goes on; a
  mark *save* is refused; after the stop of all nodes each refuses to resume,
  with the reason.
- **Scenario**: a node that has to report is slow, or dies first, or dies after
  it has reported an arrival that is not confirmed. **Verify**: the region runs
  only after all reports that are due or after that node's own takeover, and the
  entity is run in the end with the state that was reported.
- **Scenario**: a keeper is silent, late, or replaced during a handover.
  **Verify**: I1 and I2, and no entity is handed on before its arrival is
  confirmed.
- **Scenario**: a keeper answers for a backup and starts again empty under its
  old name, while the number of members stays the same. The end of its run comes
  into the log before the confirmation, and in a second series after it; with
  one keeper and with two, and with one and with both of the two starting again.
  **Verify**: before it, the confirmation is refused, the source goes on owing,
  and the earlier confirmed backup stays the base. After it, the confirmed
  backup stays the base, the keeper counts as silent, and a new backup is made;
  if the node then dies, the regions start from the other keeper's copy, or are
  stopped if there is none. What is retired and which base a takeover picks are
  checked, and not only which copies are left.
- **Scenario**: backup n is confirmed; a keeper answers for n+1 and receives
  n+2; n+1 alone is confirmed, and the node dies. **Verify**: the keeper still
  has n+1, and the takeover starts from it. The same with n+1 never confirmed:
  it has n.
- **Scenario**: a confirmation, an entry that puts a node out and a takeover,
  each for a run of a node that is over, come again after the node is back, with
  and without regions in its new run. **Verify**: nothing changes for the new
  run, and no region that it hosts goes to another node.
- **Scenario**: a node reaches the log and none of its keepers for a minute, and
  dies. **Verify**: it runs on and reports the age of its last confirmed backup,
  and its regions start from that backup.
- **Scenario**: a region is stopped, and a *save* and a *stop* are asked for,
  with and without a copy of its base. **Verify**: each mark is refused with
  that reason and reported, the last complete save stays, and marks become
  complete again once an operator has started the region and its new host has a
  confirmed backup. Without a copy this holds only until saves without such a
  region are designed (owner, 2027-01-01).
- **Scenario**: the next region has no live host, or what the region owes has
  reached its bound. **Verify**: the entity waits, at the latest at L beyond the
  boundary, and goes on when there is a host or room.
- **Scenario**: an entity is removed while it is on its way, and one dies just
  after it has arrived. **Verify**: neither is run again, unless a takeover goes
  back to a backup from before the death.
- **Scenario**: the group shrinks below four, with the log going on and with it
  standing. **Verify**: crossings go on while both nodes hold their leases, and
  stop with them.
- **Scenario**: the same with one of the rules left out at a time. **Verify**:
  I1 or I2 is seen to fail each time.

## Validation

### Testing Strategy

Unit and scripted tests use a `TestClock`, seeded randomness and no sleeping.
The tests against real CHOAM took 2 to 5 seconds to form a cluster on the
laptop. They run in CI as correctness tests with the 60 second guard. Files for
CHOAM's block store are not used in tests, because `CHOAM.stop()` does not
close them. `Session` creates a directory `.delos/nonces` in the user's home
(`Session.java:63-66`), so the tests set `user.home` to a temporary directory.
Each pull request that adds tests raises the floors in
`.github/test-floors.json`. A process that is really killed belongs to the
weekly integration run.

### Performance Expectations

The measured figures are in "What a decision costs". Phase 1 repeats them in
this repository, over loopback gRPC as well, and reports ticks. Phase 3 measures
the pause of an entity from its last step at the source to its first at the
target. All are tagged `performance`.

Amended on 2026-12-31 (D4): with direct handover that pause holds no decision.
It had to be measured between two machines too, before the code of the node is
merged. That was done on 2026-12-31, and the owner accepted it as enough ("What
a handover costs"). The waits at L, the slowest report and a repeated takeover
are still to be measured.

## Decisions by the owner, 2026-12-23

The owner answered every open question of the previous version on this day. The
quotes are his words. D1 to D4 are in the Problem Statement. He has not ruled on
the choices under "Choices for the owner at acceptance". "Established in phase
1" lists what has to be found out and reported to him.

- **D5. The log's durability.** "it's a real gap in CHOAM, accept the limit for
  now". The log lasts as long as enough members stay up; how many are enough is
  for phase 1 to establish (E3). That a node cannot restart from its stored
  blocks, and that a cluster that stopped completely does not resume its log,
  are defects of CHOAM 0.5.1. They are to be fixed in Delos and not worked
  around here.
  Amended on 2026-12-28 for Delos 0.5.5: both have changes in Delos releases;
  what was run on them is under "What happens at a restart" and "A restart with
  the store kept".
- **D6. What "no entity lost" means.** "no entity lost by a transfer, durable
  storage is its own RDR". D3 is read that way. What a crash loses is stated
  under "Restart". Durable storage of entities is future work in a separate RDR.
- **D7. The pause at a crossing.** "stand still for now, add drift if it looks
  bad. thoght that was what dead reckoning was for". Replaced on 2026-12-27
  (owner: "Yes to all three"): An entity keeps running at its source until the
  source applies the decision. It stands still while its state travels, and when
  it reaches the distance limit before the decision. Drift is dropped. On
  2026-12-24, with A3 found not to hold, he said "yes" to "require Delos 124,
  125 and 119 in the release phase 3 waits for, and re-measure the assumption
  on it?".
  Amended on 2026-12-31 (owner), to follow D4: An entity runs at its source
  until it crosses, and stands still while it is handed over. The target runs it
  at once. It also stands still at the distance limit while its own last arrival
  is not confirmed. In a region that runs in real time no decision and no save
  is part of the pause.
- **D8. How CHOAM behaves.** "leave those for phase 1's harness to establish".
  The six questions are the exit criteria E1 to E6 of phase 1. A4 is one more.
- **D9. Small clusters.** "no transfers below four, padding as a deployment
  option". No entity is transferred between nodes with fewer than four CHOAM
  members. Members that host no bubbles may fill a cluster up to four. From
  2026-12-24 a cluster runs with five or more: "run at five or more, Fireflies
  change as its own work". On 2026-12-24 he also said "yes" to "tests may start
  four members, examples start five?".
  Amended on 2026-12-31 (owner), to follow D4: Each node checks its own lease
  before an entity is handed over or taken, and no members are counted.
  Crossings stop when the leases run out.
  That is about crossings only. The move of a region keeps the four-member
  minimum (owner, 2026-12-31). The authors read it as four members of the
  log's committee, workers not counted ("Fewer than four nodes").
- **D10. A lost node's entities.** "operator only for now, automatic with bubble
  placement". Only an operator reassigns them. Automatic reassignment, with a
  rule that makes a node cut off from the log stop by itself, is decided
  together with the placement of whole bubbles (`Luciferase-ut59r`). Amended on
  2026-12-27 (owner: "Yes to all three"): The same command releases the entities
  whose state the lost node still owed to others, and goes on until none waits
  for that node.
  Amended on 2026-12-28 (owner: "yest to all 3"): The other members take over a
  dead node's bubbles and entities by themselves, before bubble placement is
  designed. A node that is cut off from the log stops by itself. The operator's
  command stays.
  Amended on 2026-12-31 (D4): the takeover and the command stand, both by
  regions. The release of single entities, added on 2026-12-27, falls away,
  since the log awaits none.
  Amended on 2026-12-31 (owner: "yes, let's go with the narrower Stop rule and
  operator-controlled restart"): A region that was stopped because nobody had
  its confirmed backup starts again only under an operator, from that backup,
  never by itself and never from an unconfirmed image. Another region starts
  after a takeover without its report if that region's host had applied the
  confirmation of the stopped one's last confirmed backup when its own backup
  was made.
  Amended on 2026-12-31 (owner: "yes, approve all three amendments to RDR-027
  and the corresponding changes to RDR-025."): Whether another region may start
  without that report is told from the entry for the stopped region in its base,
  which has to name exactly the backup bound to the stop. The new host itself
  asks the log for the stop, after its search has found no copy, with one
  undecided request at most. A region that never had a confirmed backup starts
  empty, except during a load, and nothing runs in a region before its first.
- **D11. Removals.** "approve all but CrossProcessMigration, hold that for phase
  1". R1 to R9 and R11 are approved, for removal in phase 3 after the new path
  works. R10 is not approved. It comes back to the owner with phase 1's results.
  Decided on 2026-12-30: R10 stays, and R1 with it (see "Decisions by the
  owner, 2026-12-30").
- **D12. Moving whole bubbles.** "leave BubbleMigrator alone, fix the two
  defects now". `BubbleMigrator` is outside this RDR. The direction for the
  placement design is to re-host the empty bubble on the target and to move its
  entities in a few batches. Two of its defects are being fixed now as ordinary
  bug fixes on the branch `fix/bubble-migrator-rollback-records`: a rollback
  writes no abort record, and a commit that fails part way leaves entities
  logged as departed. No phase of this plan contains them.
- **D13. The view identifier.** "last listener id for phase 0, we'll do the
  Delos accessor, too". Phase 0 keeps the last identifier that a listener
  received. A public accessor in Delos (the method is package-private today,
  `View.java:355`) and a repair of `View.deregister` are planned Delos work, not
  started. This repository switches when it takes that release.
  Amended on 2026-12-28 for Delos 0.5.5: 0.5.5 has both:
  `View.getCurrentViewId()` is public and `deregister`
  removes a listener (`View.java` at v0.5.5).
  Amended on 2026-12-29 (phase 0, on Delos 0.5.6): the sentence "This repository
  switches when it takes that release" is withdrawn. Before the first view the
  accessor returns the *bootstrap identifier* (the one a node starts with), not
  null, so a node with no view would not be refused a transfer. It also returns
  no members, and the installed view needs the identifier and the members of one
  announcement. Phase 0 takes both from the delivered view change.
- **D14. Splits and merges.** "CHOAM for splits and merges too, in their own
  RDR". They move from the committee vote of RDR-020 to CHOAM in a separate RDR
  after phase 3. Narrowed by the owner on 2026-12-29: only splits and merges
  between machines go through the log, and those inside one machine stay local.
- **D15. Bubble placement.** "record placement in the CHOAM log, fix the
  criticals".
  - *Proposed realisation.* Which node hosts a bubble is a fact in the log,
    apart from the resolver. The resolver seeds it once, at genesis, over the
    members that are not padding, and the first seed in the log wins. The seed
    places no bubble on a padding member that the deployment's list marks, and a
    reassignment none on a node with the padding mark. A view change does not
    alter it. No bubble moves in this RDR, with one exception: an operator's
    reassignment gives the lost node's bubbles, along with its entities (D10),
    to the receiving node.
- **D16. Removal.** "design in the three significants too".
  - *Proposed realisation.* Removing an entity that is in the ownership map
    leaves a tombstone there, and an undecided removal freezes the entity at its
    owner. Rule 5 says when a tombstone is dropped.
    Superseded on 2026-12-31 (D4): the log has no entities, so there are no
    tombstones and nothing is frozen for a removal. The node that runs an
    entity removes it. What that gives up is under "Direct handover".
- **D17. Member identity.** "design in the three significants too".
  - *Proposed realisation.* A node's keys, KERL and identifier persist across
    restarts. Its bubbles and entities come back under the same member digest
    only. A node with a new identity is a new member and owns nothing (D10).
- **D18. Entity identifiers.** "design in the three significants too".
  - *Proposed realisation.* A cluster with a log names entities with random
    UUIDs from lucien's `UUIDGenerator`. Creating an entity is not an entry in
    the log. A second entity with an identifier that the ownership map holds is
    rejected and reported.
  - Superseded on 2026-12-24 as to the generator: see "Decisions by the owner,
    2026-12-24".
    Amended on 2026-12-31 (D4): the check against the ownership map goes with
    the map (see "Entity identifiers").

### Established in phase 1

Phase 1 ends when each of these has an answer, shown by a test or a measurement
in this repository, and all are reported to the owner. Until then nothing is
retired and phase 3 does not start. "It cannot be done with 0.5.1" is an answer.
Figures from the scratch runs are the starting point. The design does not wait
for good answers on repeats and losses: it recognizes repeats and submits again
as described above, whatever E4 finds.

Phase 1 ran on 2026-12-23, on the branch `feature/ut59r-phase1-choam-cluster`
(head `5cc0ce43`, not merged when this was written), whose tests are in
`simulation`, package `consensus/choam`. They run CHOAM on real Fireflies
views. Results are on Delos 0.5.1 unless another version is named. Some runs
were repeated on Delos `6314bfe9`, an unreleased commit of the joiner fixes
(Delos PR 119; amended on 2026-12-28: released in v0.5.2 and later). Every
cluster, those of seven members included, had a committee of four, because a
view of up to seven members has four rings. The tests submit with
`Session.submit(Message, Duration)`. hellmini is a lab Mac.

- **E1. Decision time.** Measure the time from submission to the last node's
  apply, in milliseconds and in ticks (median, 95th percentile, longest), for
  several settings of the gossip and batch intervals and of Ethereal's epoch
  length and unit timeout, with four and seven members, in process and over
  loopback gRPC. Show the settings that bring the median below half a second
  with margin, or that none of those tried does. In Ethereal each member adds
  signed *units* to a shared graph, level by level. The *epoch length* is the
  number of levels before a new graph is begun, and the *unit timeout* is how
  long a unit may wait before it counts as stale. So far: 0.4 to 0.7 seconds at
  best.

  Result (`E1DecisionTimeTest.decisionTimes`, hellmini): four and seven
  members, in process and over loopback gRPC, each node submitting ten 4 KiB
  transactions a second, three runs of 10 seconds per case. The figures below
  are the range, over the four combinations of size and transport, of the
  median of the three run medians. With gossip and batch at 2 ms, the fastest
  setting tried, it was 277 to 460 ms (28 to 46 ticks at 100 Hz); the slowest
  single run had a median of 474 ms, the 95th percentile was 814 to 1027 ms,
  and 3% of submissions were not decided. Gossip and batch both at 5 ms gave
  363 to 638 ms, and at those intervals an epoch of 100 levels gave 369 to 543
  ms, a unit timeout of 1 second 487 to 568 ms, and an epoch of 11 levels 582
  to 661 ms with about a fifth of submissions not decided. Gossip 5 ms with
  batch 15 ms gave 543 to 663 ms, gossip 20 ms with batch 5 ms 950 to 1069 ms,
  and Delos `TestCHOAM`'s gossip 10 ms with batch 50 ms 906 to 1133 ms. No
  setting tried brings the median below half a second with margin. What became
  of the undecided submissions is under E4.
- **E2. One silent member.** Measure the decision time while one member of four
  is silent and still in the view, and, with five or more members, how long it
  takes to return to normal after Fireflies removes the member. Show what causes
  the ten seconds, by varying Ethereal's unit timeout (5 seconds by default). So
  far: 8.5 to 12.5 seconds at the median, and no progress in the one run with a
  timeout of 1 second.

  Result, silent member (`E2SilentMemberTest`, hellmini, one of four silent for
  30 seconds, three runs per unit timeout): the medians were 8.4 to 9.4 seconds
  at a unit timeout of 2 seconds, 8.6 to 11.2 at 5 seconds and 8.8 to 9.5 at 10
  seconds, the 95th percentiles 13 to 22 seconds and the longest 39 seconds. At
  1 second two of three runs decided nothing and the third had a median of 11.1
  seconds. The unit timeout does not set the ten seconds. On `6314bfe9`, at 5
  seconds, the medians were 8.5 to 10.2 seconds.

  The cause is in Ethereal's gossip. `ChRbcGossip.gossipRound` retries a failed
  peer on the gossip thread, sleeping 100, 200 and 400 ms, in 0.5.1 and in
  `6314bfe9`. In one instrumented run each (`6314bfe9`, laptop, in process),
  the median was 9126 ms with the retry and 412 ms with a test hook that turned
  it off, with a 95th percentile of 1729 ms. The fix is on Delos PR 125, a
  draft that depends on Delos PR 124; neither is released. Phase 3 waits for a
  release that contains both (see "Prerequisites").

  Result, removal: when a committee member of a cluster of five or seven
  stopped, decision times did not return to normal when Fireflies removed it.
  They returned only when CHOAM reconfigured to a committee without it. With
  default epochs (33 levels, 12 epochs) no run had recovered at the end of its
  window: 12 runs on hellmini after 70 to 93 seconds and 4 on the laptop after
  120 seconds. The seven removal runs on qwent are outside this count. The test
  marked two of them as back to normal, but decisions were already slow before
  the stop, so its criterion was vacuous. With epochs of 20 levels and 2
  epochs, on the laptop, both runs of five members and one of two of seven
  members had recovered after 70 to 80 seconds. The other stopped deciding
  after 70 seconds with "Reconfigure joins: 3 is not BFT"
  (`Producer.java:382`), with Java assertions on; with them off, none of four
  runs of seven recovered within 120 seconds. On hellmini, one run per case
  with a window of 120 seconds, none of four recovered. `6314bfe9` also did not
  recover with default epochs. None of this was measured with the gossip retry
  turned off.
  Amended on 2026-12-28 for Delos 0.5.5: these results are those of 0.5.1 and
  `6314bfe9`. Delos PRs 119, 124 and 125 are merged and in v0.5.2 and later, so
  "a draft" and "neither is released" above no longer hold. Four members with
  one silent were not re-measured.
- **E3. Four members falling to three or two.** Remove one member of a running
  cluster of four from the Fireflies view. Show the state of CHOAM on the other
  three, what happens to batches already submitted, and whether the same log
  goes on when a fourth member joins again. The source suggests a failed state
  (`Producer.java:382`, `ReconfigurationCoordinator.java:205-213`). Then stop
  two of four and start them again with empty block stores, and separately split
  four into two and two and heal the split. Show each time whether the same log
  goes on.

  Result (`E3MembershipLossTest`, `E3ViewBelowItsRingCountTest`,
  `OutcomeMeasurementTest.fourFallingToThree`): after four fell to three under
  load, the three kept the same log and were still deciding 50 to 60 seconds
  later, with the committee of four still seated. With default epochs they
  decided 76 to 115 of 150 submissions per 10 seconds. With epochs of 20 levels
  and 2 epochs single windows fell to 10 of 150, and one such run, with Java
  assertions on, logged "Winner committee: 3 is not BFT". In another, with
  assertions off, a reconfiguration to a committee of three failed on all three
  survivors about 90 seconds after the stop ("Reconfiguration to associate
  failed: 3"), CHOAM shut down on each, and the log ended. A fourth member is
  not admitted again, with the old identity or a new one. Fireflies admits
  nobody into a view that has fallen below its ring count:
  `ViewManagement.java:786-794` lets only a member that bootstrapped the view
  vote then. A view of up to seven members has four rings when the Fireflies
  bias, the setting that raises the ring count, is 3, as in the tests; at bias
  2 four members form a committee of three and no genesis. A view that falls
  from five to four, or from seven to six, admits a member again. On `6314bfe9`
  the fourth was not admitted in four trials of four.

  Two of four stopped and started again with empty block stores do not go on,
  with their identities read from disk or with new ones. A split into two and
  two decides nothing and goes on with the same log once healed.

  Because of this, a cluster runs with at least five members. Changing
  Fireflies is separate Delos work, not started, and phase 3 does not wait for
  it.

  Amended on 2026-12-28 for Delos 0.5.5: the results above are 0.5.1's. From
  0.5.2 a view of three admits a fourth again. Two of four that stopped are not
  taken back once the other two have voted on a view without them, with stores
  kept or empty, identities read from disk (`E3MembershipLossTest`). E3 heals
  its split after about 10 seconds, goes on with the same log, and does not
  check whether a side had voted; ADR-0023 and recovery guide S-03a say that a
  view does not recover once both sides have voted (not run here). From 0.5.4 a
  `View` refuses a bias below 3 (`ChoamClusterTest`). Delos has since changed
  how a view is voted on (ADR-0023). How many of five or more may stop together
  is not established here. Fireflies has been changed, so "not started" above
  no longer holds.
- **E4. Repeats and losses.** Count the transactions applied more than once and
  those never applied, under load, across a view change and across a checkpoint.
  Show that a repeat stands at the same place in every node's log, how many
  blocks apart repeats can be, and where in CHOAM they arise. So far: two blocks
  apart, 176 of 2000 at worst.

  Result: all ledgers were identical, so a repeat stands at the same place in
  every node's log, and repeats were at most three blocks apart. A submission
  that the client gave up on can still be applied, and one submitted again
  after a timeout can be applied twice (`E4RepeatsAndLossesTest`).

  Under load on five members (`LoadMeasurementTest`, hellmini, short epochs so
  that views change often, with checkpoints passing in every run), 25 to 29% of
  submissions were never applied with no member removed, and 29 to 33% with one
  removed. With default epochs and no view change (laptop) it was 2 to 4%. With
  a member stopped, most failures were `TransactionFailed`, "Could not find
  server": the submission went to the stopped member.

  With no member stopped (`E1DecisionTimeTest.whatBecomesOfTheUndecided`,
  laptop, four and seven members, in process and gRPC, 16 runs per setting and
  version), at gossip and batch 2 ms: on 0.5.1, of 8,819 submissions 362 were
  never applied, all answered "cancelled", and 487 were applied twice, all
  answered success; on `6314bfe9`, of 8,822, the figures were 315 and 468. At 5
  ms on 0.5.1, of 8,819, 55 were never applied and 444 applied twice. Submitted
  again, 332 of the 362, 258 of the 315 and all 55 were applied within 20
  seconds.

  Where the repeats arise was not traced. Delos PR 118, a draft, makes Ethereal
  order a unit once, because a unit ordered twice can execute a transaction
  twice. Neither version measured contains it.
  Amended on 2026-12-28 for Delos 0.5.5: PR 118 is merged and in v0.5.2 and
  later.
- **E5. The signature message after a restart.** Reproduce the line
  "Self-produced unit ... failed signature verification" (`ethereal`
  `Creator.java:230`) in a member that rejoins. Show why its own unit fails, and
  that its later units are accepted and batches submitted to it are decided, or
  that they are not.

  Result (`E5RejoinSignatureTest`,
  `OutcomeMeasurementTest.afterTheSignatureMessage`, laptop): the returned
  member makes a new consensus key while the current view still lists its old
  one, so it cannot verify its own unit (`Creator.java:228-233`). A consensus
  key is the key with which a committee member signs its units in one view.
  While it holds that seat the others reject its prevotes (its first votes on
  units), about 10,000 in 20 seconds. In the first 20 seconds 15 of 20
  submissions through it were decided, about as many as through another member.
  30 seconds later there were no more rejections, and 20 of 20 through it were
  decided and applied by it. On `6314bfe9` no unit failed to verify, but the
  member stayed in committee synchronization, so that run shows nothing either
  way. An earlier version of the test, on hellmini (5 trials), had the returned
  member apply none of the 20 submitted through it within 30 seconds, nor any
  of a further 20 submitted after a wait for 30 blocks that did not come; the
  difference is not explained.
- **E6. The order of view changes.** Show whether `rotateViewKeys` has to be
  called with the first view before `start()`, and what happens when two view
  changes arrive close together or in the wrong order, which Fireflies permits
  (`View.java:522-548`). State the order that the repository's listener has to
  enforce.

  Result (`E6ViewChangeOrderTest`): CHOAM does nothing until it is given a
  view, and `rotateViewKeys` may be called after `start()`. An older view
  change delivered last replaces the newer one. 0.5.1 also loses the order of
  pending views (`ImmutablePendingViews` copies them into an unordered map), so
  it can pick an older one; `6314bfe9` keeps the order. The listener has to
  deliver changes one at a time and drop any whose members differ from those of
  the current view. That does not repair the lost order in 0.5.1.
- **A4. Rejoin through a checkpoint.** Stop a member, let the others pass a
  checkpoint, and start it again with an empty block store and its identity read
  from disk. Show that it has the same member digest, that the restorer is
  called and that the member then holds the same state as the others. So far no
  run has reached the restorer. Show also that the member has caught up when its
  state holds the first transaction that it submitted after the restart, by
  comparing its height with the heights that the others report, since `active()`
  does not show it. Then repeat the rejoin two checkpoints behind, and show
  whether the member joins and, if it does not, whether the others still accept
  blocks after the next reconfiguration. Both were reported to fail on Delos
  main (Delos PR 117 investigation, 2026-12-23), with "Insufficient BFT
  validators: 3 remaining of 4"; not reproduced here. If phase 1 finds on the
  Delos version in use that a node two or more checkpoints behind cannot rejoin,
  or that a node that failed to join stops the others from accepting blocks, A4
  fails, and phase 3 does not start until a Delos release repairs it.

  Result (`A4RejoinTest`, `OutcomeMeasurementTest.rejoinOfAStoppedMember`): A4
  fails on 0.5.1, so phase 3 waits for a Delos release. Before any checkpoint,
  a member restarted from disk has the same digest, catches up by the height
  comparison and holds the same state; the restorer is not called. A member
  whose anchor, the block it synchronizes from, is a checkpoint block with an
  earlier checkpoint before it, which the member does not hold, restores the
  state and stays at genesis. Where the anchor was left to chance and the
  others had written a checkpoint (hellmini and laptop together), of 8 trials
  one checkpoint behind 3 caught up, 4 stayed at genesis and 1 failed in CHOAM;
  of 8 trials two behind 5 caught up and 3 failed.

  The second failure did not occur. A joiner that never answers is seated
  without a consensus key, and the others go on deciding, with medians of 7.4
  to 8.8 seconds against 0.5 to 0.6 seconds without it (five runs with it, two
  without). On `6314bfe9` every trial that reached the restart caught up, 4 of
  4 one checkpoint behind and 6 of 6 two behind; in six further trials no
  checkpoint was written in time and nothing was restarted.

  Amended on 2026-12-28 for Delos 0.5.5: these results are 0.5.1's, and some
  are of the unreleased commit `6314bfe9` where the text names it. PRs 117 and
  119 are merged and in v0.5.2 and later, and `A4RejoinTest`'s three cases pass
  on 0.5.5.

### Required follow-up edits by the owner

This RDR does not edit these files, nor the bead.

- ADR_001:76-77, proposed wording: "RE-ADD entity to source from snapshot. This
  applies only when both bubbles are in this process. There the total timeout
  (300ms) is an alert, not a limit: an ABORT past it logs the overrun and still
  restores. A transfer to another node has no ABORT and no timeout that restores
  an entity: the CHOAM log decides who owns it, and until it does the entity
  stays with the source, which goes on running it (RDR-025)." The two-phase
  commit code stays for now (D11). If the owner approves R10 after phase 1, the
  note says that the section describes retired code.
- ADR_001:207: the same limit on the sentence about the 300 ms total.
- RDR-020:232-238 (contract C3), a note: part (b), re-homing on a view change,
  is replaced by the placement map (RDR-025, D15).
- ADR_001:130 (vote, then two-phase commit) and RDR-020, for entity transfers:
  "Replaced by a CHOAM decision (RDR-025, D4). The vote remains for splits and
  merges until a separate RDR moves them to CHOAM (RDR-025, D14)."
- ADR_001:139-140 (gossip broadcast, no remote calls) and :146-161 (Raft
  rejected because no log-based consensus is needed): a note that D4 takes a
  replicated log from Delos, which lasts as long as enough members stay up.
- `FIREFLIES_ARCHITECTURE_ASSESSMENT.md:224`, proposed note: "Superseded for
  transfers between nodes: RDR-025 (D4) takes a total order from CHOAM."
- `CLAUDE.md`, section "Fireflies Virtual Synchrony": the claim that all messages
  sent within a stable view are delivered. Fireflies agrees on membership and
  delivers no application messages.
- `TECHNICAL_DECISION_MIGRATION_CONSENSUS_ARCHITECTURE.md`: status, replaced by
  this RDR.
- Bead `Luciferase-ut59r`, rewritten when this RDR is accepted. Four things go:
  `OptimisticMigratorImpl` in item 1 (R5), "re-home on view change" in item 2
  (D15), the two-phase commit wiring in the notes of 2026-12-20 and 2026-12-22
  (`CrossProcessMigration`, `IdempotencyStore`, the two-phase commit
  participant), which is the second path that D1 rules out, and three items of
  the note of 2026-12-23: sending the departure event over the channel,
  `migration_id` on `EntityDepartureEvent`, `ViewSynchronyAck` and
  `EntityRollbackEvent`, and the abort-confirm rule (R3, R6, R11).

Amended on 2026-12-31 (D4), for the wordings above that are still to be
entered:

- ADR_001:76-77, in place of the last sentence of that wording: "A transfer to
  another node has no ABORT and no timeout that restores an entity: the source
  hands the entity over and does not take it back. The CHOAM log decides which
  node hosts a region (RDR-025, D4, amended 2026-12-31)." The note on R10 falls
  away, since that code stays.
- ADR_001:130 and RDR-020, for entity transfers: "Replaced by direct handover
  between the hosts of two regions, which the CHOAM log names (RDR-025, D4,
  amended 2026-12-31)."
- ADR_001:139-140 and :146-161: the note holds for the hosts of regions.
- `FIREFLIES_ARCHITECTURE_ASSESSMENT.md:224`: no note. A crossing takes no
  total order.

## Decisions by the owner, 2026-12-24

The quotes are his words. Of his other decisions of that day, those on the size
of a cluster, of a test and of an example are recorded under D9, and the one
requiring the three Delos pull requests and a new measurement of A3 under D7.
On a removal asked of a node whose run is not open he said "refuse". On a live
node whose run is closed he said "alternative is correct, i believe" and then
"propose them again, as the RDR said". He accepted as built that a removal
asked for at the undecided limit is held, that a reassignment leaves out an
entity whose bubble returns to the lost node after the first batch, and that
the run rule goes by the holding bubble. The rules are under "The ownership
map", "Per tick: batching and back-pressure", "Reassigning a lost node's
entities" and "What 'at most one owner' means".

### The gate on phase 3

Asked whether to gate phase 3 on phase 1's back-to-normal test passing on the
new Delos release, or to measure and record only, he said "gate". Asked then
"may the phase 3 gate be tightened to all 12 runs passing, with a run whose
pre-stop p95 is already over 2 s void and repeated?", he answered "yes". The
criteria listed with the question were: all 12 runs must pass (5 and 7 members,
unit timeouts of 1 s and 5 s, three runs each); the limit stays what the test
computes, three times the pre-stop p95 and never under 1 s; a run whose
pre-stop p95 is already over 2 s is void and repeated. (p95 is the 95th
percentile of the decision times.) He said yes to the session's recommendation,
which was to adopt them with the 2 s figure provisional until phase 1 is rerun
on the new Delos release. The figure is a review's proposal and was not
measured as a threshold. Changing it after the rerun changes criteria declared
in advance and goes back to him.

### Who mints an entity identifier

Asked what to do about an identifier used twice (add to the log's formats a
value that tells two uses of one identifier apart, have the cluster node mint
every identifier, or accept the two cases in which a second use can still do
harm), he asked "why cant we use uniqu uuid generation" (sic) and then said
"yes" to this: the node mints the identifier, not the caller; it uses its
member identity and a counter, taken up again from the maps at a start; and if
the maps cannot give the counter back, cluster nodes use random UUIDs, with
seeded identifiers only in runs in a single process.

It was then found that the maps keep each node's closed runs, which could
qualify a counter. Asked whether to keep random UUIDs all the same, he said
"yes but lets use modern versions". Of the hand-built version 7 layout he said
"check for open source versions, please", and the session chose
java-uuid-generator. Asked whether by "modern versions" he meant version 7,
which puts the minting time at the front, he answered "heh, i think i wrote the
fasterxml one". This RDR reads that as a yes to version 7 with that library.
The session told him so and he did not contradict it.

The session had first chosen a generator that draws random bits for every
identifier. He said "the per call is heavy, no?", and the session changed to
the one that counts up within a millisecond and told him so; he did not object.
Told that one identifier then tells the others its node made in that
millisecond, and that this is the one argument for the other generator, he said
"yes, that is the nature of an identitifier" (sic).

This supersedes the generator that D18's proposed realisation and choice 6
name, lucien's `UUIDGenerator`. No format changes. "Entity identifiers" has the
rule.

### The block store after a full stop

Asked whether, after a full stop, a phase 3 node should keep its block store
and rebuild the entities it lost from the snapshots in the ownership maps, he
said "yes". The store is kept once Delos can restart from it, and the entities
in memory count as lost. He did not choose to discard the store, or to keep it
and have the node wait for an operator.

The question as put to him added that an entity that never moved returns as
created. That is not so in this design: such an entity is in no map, the log
holds nothing of it, and it does not come back (D6). This RDR adds no record of
a creation. He was then asked "Does your yes to keeping the block store after a
full stop still stand, now that an entity no applied move has recorded is known
to be lost?" and he answered yes. His message, "yes, yes, keep", answered three
listed questions in order, and this was the first.

Note of 2026-12-31: for a stop of all nodes the owner replaced this on that day.
With direct handover a new log starts from the last complete save, and no entity
is rebuilt from the maps (see "Restart" and "Decisions by the owner,
2026-12-31").

### How a node is told to start

Asked "should the deployment tell each node at start whether it forms a new
world, joins a running one with an empty block store, or resumes a stopped one
with its store kept?", he answered "yes". The session's recommendation, stated
with the question, was yes, with a node refusing to start when the mode
contradicts what it finds, so that a mistaken restart cannot silently discard a
store or fork a world. The examples he had been given earlier were a node told
to resume with no store, and one told to form a world with one. He was also
told, and not asked separately, that a node restarting alone while the others
run then joins with an empty block store, which CHOAM 0.5.1 requires anyway
(amended on 2026-12-28: 0.5.3 and later do not require it); the session called
that case still undecided afterwards. This RDR takes the empty store as the
consequence of the three modes.

Not decided: the form the mode takes (a flag, a configuration entry or a file),
which contradictions beyond the two examples are refused, and whether a node
that restarts alone could keep its store once Delos can restart from one. The
last was decided on 2026-12-27: it keeps it (see "Decisions by the owner,
2026-12-27").

## Decisions by the owner, 2026-12-27

### A node that restarts while others run keeps its block store

He was shown two options, with the measurements below. Under both, the
deployment stops or restarts no committee member while another is away, halted
or without its seat. (a) The node restarts with an empty block store, as this
RDR said. (b) It keeps its store, and removes it when it finds itself stuck
behind the others. The session recommended (b), because the restart rule cannot
bind a crash, a second member that came back with its store within about 6
seconds let the log go on (9 of 9), and one that came back empty was expected
to stop it (from
`E5RejoinSignatureTest`; not measured here). He answered "go with keep the
store, draft the amendment".

What he was told with the question: the stuck detector is design only, since
CHOAM gives a member no other member's height or view; the seat window and the
two-at-once restart were measured before the test's seat check was tightened
and were not run again; and every stop measured was a clean close inside one
JVM, so a process crash, a damaged store and a partition are not measured.

The measurements are those of PR 500's tests (`RestartMeasurementTest`,
`RestartHazardMeasurementTest`, `Luciferase-ut59r`), run on hellmini on Delos
0.5.3 on 2026-12-27. The tests record and assert nothing about the cluster.
Both reviews of them asked for changes; the figures of the second group below
come from the corrected tests, which were not reviewed again. Test cluster:
CHOAM gossip 5 ms, batch 15 ms.

From `RestartMeasurementTest` at `08bccfe9` (5 and 7 members, unit timeouts of
1 and 5 seconds, epoch length 33, three runs each):

| Fireflies gossip | Down for | Seat kept | Epochs the others opened by its CHOAM start |
|---|---|---|---|
| 10 ms | 0, 4, 5 s | 3 of 3 in each setup | 2 to 4 |
| 10 ms | 6, 8 s | 0 of 3 in each setup | 4 to 6 |
| 30 ms | restarted at once | 0 of 3 in each setup | 5 to 7 |

The count of epochs here can differ by one from the member's distance, so the
boundary is taken from `E5RejoinSignatureTest`: four behind keeps the seat,
five halts. Of the 36 members that halted and were left running, 34 held a seat
again and had it tested; the other 2 read as committee members with `halted()`
still set. From disk, with four members: one restarted, two restarted in turn
and two restarted at once all kept their seats (18 runs); with two of four away
nothing was decided, and the log went on when they were back. A halted member
whose store was then removed was seated again, 6 of 6.

From `RestartHazardMeasurementTest` at `5a439aa1` (5 members, unit timeout 5
seconds, Fireflies gossip 10 ms, three runs per row):

| Checkpoints the others accepted while it was away | Away | Result |
|---|---|---|
| 0 | 2.1 s | caught up 3 of 3 in 0.67 s; all three halted, seat not tested |
| 1 | 6.7 to 6.9 s | caught up 3 of 3 in 0.7 to 1.6 s; none halted |
| 2, 3, 4 | 20 to 44 s | stuck 9 of 9 at height 3 while the others reached 677 to 884 in 60 s |

The stale-store rows ran at epoch length 11 with `checkpointDelta` 1, so that
checkpoints came every few seconds. All nine stuck members showed `halted()` empty, no failure,
`active()` true and a view other than the others'. With the store removed all
nine caught up, in 1.3 to 2.6 seconds.

A member restarted with its store after one view had ended (17 seconds away)
or three (47 to 51 seconds) caught up in 0.8 to 1.1 seconds, 6 of 6. Its own
submissions were refused or unanswered for 2 to 14 seconds and then applied. It
first held a seat after 1.8 seconds in three runs, about 30 seconds in two and
45 seconds in one.

With a first member halted or without its seat, a second member was stopped.
Nothing was decided while it was away, 12 of 12. Back after 5 to 6 seconds, it
let the log go on within 2.2 to 3.5 seconds, 9 of 9. Back after about 14
seconds, seven epochs, beside a first member halted the way
`E5RejoinSignatureTest` halts one, it halted too and nothing was decided in the next 61 seconds, 3 of 3.

Not decided: whether the kept-store restart is the resume mode or a fourth
start mode; the time a node waits before it calls itself stuck; how nodes
exchange heights and views (a node can report its own with
`CHOAM.currentHeight()` and `getViewId()`); how a deployment serializes
restarts; its `epochsHeld` and `checkpointBlockDelta`; the Fireflies
gossip interval, epoch length and checkpoint interval of a deployment, on which
the seat window in seconds depends; which phase builds the stuck detector, the
exchange and the serialization, none of which the implementation plan names
yet; and whether A4, which tests a rejoin with an empty store, also has to
cover a kept store that is two or more checkpoints behind. Note of 2026-12-30:
the kept-store restart is the resume mode (owner, question 6 of phase 3). The
stuck detector and the exchange are not built: a node reports that it is behind
the others' stores and an operator recovers it (owner, question 4 of phase 3).

### The removal gate, run on Delos 0.5.3

`E2SilentMemberTest.recoveryAfterAMemberIsRemoved` was run on hellmini from
main `6ac4f5b1` on 2026-12-26. All 12 runs passed and none was void. The member
was removed after 2.1 to 2.4 seconds, decisions were within the limit again 3.9
to 5.4 seconds after the stop, and the 95th percentile before the stop was 895
to 967 ms. On main the test asserts the criteria itself, through `RemovalGate`.
Delos 0.5.3 contains Delos PRs 124, 125 and 119 (merged before v0.5.2) and
Delos PR 141, "Resume a stopped cluster" (read in the Delos history,
2026-12-27), which Delos ADR-0019 describes: a full stop where at least a
quorum of the committee comes back with block store and `.consensus` directory
together. Asked "Shall I tick the removal-gate prerequisite?", the owner
answered "yes, tick the removal gate and merge 501" (2026-12-27), so the
prerequisite is ticked. The prerequisite before it, the release itself with A3
measured again on it, is not ticked here. The passages above
that call PR 125 unreleased predate 0.5.2.

Amended on 2026-12-28 for Delos 0.5.5: the gate was run again on 0.5.5 on
2026-12-28, from main `51673f2cc` (PR 516) on hellmini, and passed: 12 of 12
runs and none void, 5 and 7 members, unit timeouts of 1 and 5 seconds, three
runs each. The 95th percentile before the stop was 258 to 296 ms, the member
was removed after about 7.0 seconds in every run, and decisions were within the
limit again 8.0 to 8.8 seconds after the stop.

### Decide first, hand over last

Asked whether to accept three changes to this RDR, to D2, D7 and D10, the
owner answered "Yes to all three". The changes as accepted:

- **D2**, added: "A node may send an entity's state to the node that the log has
  made its owner. The message decides nothing. Who owns the entity, and whether
  its state is still awaited, is read from the log only."
- **D7**, replaced: "An entity keeps running at its source until the source
  applies the decision. It stands still while its state travels, and when it
  reaches the distance limit before the decision." Drift is dropped.
- **D10**, added: "The same command releases the entities whose state the lost
  node still owed to others, and goes on until none waits for that node."

D3 keeps its wording. The question was about the design. It did not ask about
building it, nor about merging this text. The rest of the amendment (the wait
and its rules, the two log entries, the run rule, the distance limit) is this
document's way to meet the three.

On 2026-12-31 the owner took new wordings of D2, D7 and D9, to follow D4. They
are at those decisions. The release in D10 falls away with D4, since the log
awaits no entity. The model below checked the path through the log and says
nothing about direct handover.

The design was checked in a TLA+ model, which is not in this repository, on
2026-12-27. The model takes CHOAM's log as given, one order that each node
applies in its own time, and has one entity.

- No two nodes run the entity with three nodes, two moves and two crashes (3.5
  million states), with one crash and two operator steps, and with one crash,
  one operator step and nodes that skip batches by restoring a checkpoint. A
  decided move finishes, with one move and two nodes, and with three nodes and a
  reassignment.
- Two nodes run it when an operator names a cut-off node that still runs. The
  design that freezes the entity has the same exception.
- Two nodes run it when one of these rules is broken: the target waits for the
  state; the map skips an owner's move while the entity waits; a reassignment
  keeps the wait; an opening changes no wait. The entity waits forever when the
  state goes only to the original target, when a state that the source still
  holds does not count after a reassignment to it, or when a restarted source
  does not release what it owes.
- A second review of the model found the rule about an owner's move missing from
  its first version. In its copy, with removals, no two nodes run the entity
  with two moves and one crash, and a removed entity does not come back when the
  target crashes.

Batches of several entities, ghosts, lying nodes and the size of the distance
limit are not in the model. It shows that the design holds within its bounds,
and says nothing about the Java. That a decided move finishes also assumes that
every running node gets the next block, which a node two checkpoints behind does
not.

## Decisions by the owner, 2026-12-28

### Members take over a dead node's entities

In a test on five rented machines (Delos 0.5.3) one node was killed, and 80 of
200 entities stood still to the end. He asked for a design in which the other
nodes take them over, and decided three things on it.

- *Nodes stop when they cannot reach the log.* Asked "Should nodes stop their
  entities when they can't reach the log?", he chose "Yes, stop after about 20
  s", which was explained as: "Dead nodes' entities are taken over by themselves.
  If the group loses its quorum, the whole world stands still until it's back."
  The other option kept entities running through a lost quorum, with a dead
  node's waiting for its return or an operator.
- *The takeover comes before bubble placement.* This amends D10, which had tied
  the automatic rule to it. The load stays uneven until placement is designed.
- *About a second of lost movement is acceptable.* It follows from one backup a
  second.

His words on the design's list of decisions, these three, were "yest to all 3".
The rest of the section "Taking over a dead node's entities" is this document's
way to meet them.

The rules were checked with a small model, which is not in this repository, on
2026-12-28: three nodes and one entity, one log that each node applies in its
own time, and leases counted in steps.

- No two nodes run the entity in all 25 million states with one node that stops,
  restarts or is cut off, and no ordinary moves.
- Nor in 113 million steps of random schedules with ordinary moves, up to three
  crashes and any node evicted. The search of every schedule with ordinary moves
  did not finish.
- Two nodes run it when one of these is broken: there is no lease; the lease
  counts from the application; members wait for less than the lease; the silent
  entry does not name the beats; a takeover ends the wait for a third node's
  state; a takeover ignores that the node has opened a new run.

Backups, bubble placement, clocks of different rates and suspended machines are
not in the model, and it says nothing about code.

### Many bubbles on one machine

He asked for this amendment as a draft for review, with "yes, please". It was
to narrow D14, keep neighbouring bubbles on one machine, and allow planned moves
between machines. He gave these directions with it (his words, 28 and 29
December in UTC):

- *Two sizes.* "we have to scale for machine crash seperately from how we scale
  for bandwidth/batching/concentration and we can also divide each machine
  boundary into multiple processes."
- *Isolation.* "the idea is that we want process isolation, but we can use domain
  and vm sockets".
- *Mobility.* "I think we *also* want to model these processes such that we can
  essentially make them mobile within the cluster? obvously too mobile means
  insanity".
- *Who decides.* "given that each member knows the same map (members) can they
  also not optimize their topology of "hosting"".
- *Hashing.* "can't we leverage consistent hashing for this?"
- *Stretches of the curve.* "this is literally what I was hoping would be at
  least feasable".

These are directions and questions, not rulings. Choices 18 to 24 list how the
section "Many bubbles on one machine" meets them. Later on 29 December he was
asked "Accept choices 18 to 24 in RDR-025, now that PR 519 is merged?" and
answered "Accept all seven". The answer said that the takeover is then built in
the new form, in which all survivors share a dead machine's stretch. How a place
is addressed was not part of the question.

The same day he narrowed D14 further than choice 23 does. He was asked whether to
narrow it "so that only bubble splits and merges between machines go in the
ownership log. Those inside one machine would stay local", and answered yes. The
way this is done, under "Splits and merges inside one machine", is proposed.

## Decisions by the owner, 2026-12-30

His answers to the questions of the phase 3 plan (T2
`Luciferase/rdr-025-phase-3-plan-2026-12-28`, section 4), in the words in which
T2 `Luciferase/rdr-025-phase-3-owner-answers-2026-12-30` records them.
"Question N of phase 3" in this document is question N of that plan. A line
number in an answer is of main `644bd7979`. Questions 8, 9 and 10 were settled
earlier by what merged (Delos 0.5.6 on main, phase 0 as PR 537, gate passed on
0.5.6). Question 11 (the exact lowered floor) is asked at increment 5. This
amendment changes passages for answers 3, 4 and 6 only.

1. *L from which leaf?* (a) the smallest leaf in the placement map: one number,
   the same on every node. (b) the two leaves concerned: more room between large
   leaves, a different number per face. Answer: "(a) one world-wide limit from
   the smallest leaf. Build it as a function of the face so a per-face limit is a
   small change; every node uses the same rule (a coordinated change or a setting
   in the world's plan); keep it out of the save."
2. *`ut59r.4`, a release that arrives after "removed"?* (a) leave as is: the
   entity can come back. (b) turn the removal the target has received but not
   taken into a taken one, so it submits the removal. (c) `takeUp` after every
   block: does not work. Answer: "(b) the receiver turns a removal it has
   received but not taken into a taken one and submits the removal. Inbox read
   against the previous copy of the maps. Changes RDR-025 lines 665-667, the tick
   order, one pinned HandoverScenarioTest scenario. No optimistic rollback mode
   now (owner raised Time Warp; chose b)."
3. *`votedOut()`?* (a) stop the View, start a new one in the same process, CHOAM
   goes on. (b) exit and let the deployment restart. Answer: "(a) rejoin in the
   same process, counted and reported, exit after repeated failures."
4. *`behindTheStores()`?* (a) report it; the operator does S-01, one node at a
   time. (b) the node sets its stores aside by itself, with this signal in place
   of the peers' heights. Answer: "(a) report only; the operator does the
   recovery one member at a time. Drops the height exchange from phase 3; RDR-025
   text amended in the PR that builds it."
5. *Slowest pace?* (a) zero. (b) Delos's default: an idle group rests, and its
   next view can take minutes. Answer: "a setting, zero by default."
6. *Recovery by stopping and starting the whole group, which 0.5.5 needs when two
   of four are gone?* (a) an operator's procedure, tested as full stop and resume,
   with a kept store being the `resume` mode and `join` refusing a store. (b) a
   fourth start mode. Answer: "(a) an operator's procedure using the resume mode;
   five or more members outside tests. The procedure also covers backups held in
   memory, which a whole-group restart loses."
   Note of 2026-12-31: the owner replaced this on that day. With direct handover
   the procedure starts a new log from the last complete save, and not in the
   resume mode (see "Restart" and "Decisions by the owner, 2026-12-31").
7. *R10 (ten classes around `CrossProcessMigration`, about 215 tests) and R1?*
   (a) retire in increment 5. (b) keep both. Answer: "(b) KEEP. The two-phase path
   stays beside the log path; RDR-025's retire list and increment 5 change
   accordingly; draft PR 458 is to be finished, not closed (it is still held; ask
   before touching it)."

## Decisions by the owner, 2026-12-31

*The direct handover.* The owner reopened D4. His words, and how this document
carries them out, are at D4 in the Problem Statement. What follows from it is
under "Direct handover" and in the passages marked with this date.

Later that day he approved six points as recommended:

- *A. The form of a crossing.* No save on the way of a crossing, and reports
  after a takeover, for regions that run in real time. The costs that he was
  told are under "How a handover survives a crash".
- *B. A node and both its keepers lost together.* The regions are stopped and
  reported, and their entities are lost. What the neighbours owe them is kept.
- *C. New wordings of D2, D7 and D9.* They stand at these decisions. For D9:
  each node checks its own lease and no members are counted, and crossings stop
  when the leases run out.
- *D. Strict regions.* The rule for them is a proposal only, and not modelled.
- *E. A measurement.* The model's authors may measure on their rented machines
  before RDR-027 is accepted. The rental is not extended. This is not part of
  this document's work.
- *F. Running worlds* are carried over only by a save.

Later still on that day he gave a seventh decision, "yes to the restart from
save": after a stop of all nodes a world starts a new log from its last complete
save. What has happened since that save is lost. This replaces his answer 6 of
2026-12-30, by which the group is started in the resume mode, and his answer of
2026-12-24 that the entities are rebuilt from the ownership maps. Four things
that it needs are not built: the refusal to start without a save, the number of
the load, the clean cut, and the bringing together of the parts ("Restart").

Two more followed on the same day.

- *Eighth, the move of a region.* "yes, region moves keep the four-member
  minimum". He asked that this be checked against his earlier decisions. "Fewer
  than four nodes" has the reading and what it changes in the code.
- *Ninth, the keepers.* "yes, accept both keeper costs". The first: with three
  workers and one of them dead, a second crossing waits until the log records
  the dead node, which takes about as long as a takeover. The second: a world
  that is down to one keeper for each node goes on and reports that its
  protection is reduced, and it loses the entities of a region if a node and
  that keeper die. He was shown two limits. Both costs arise only with workers
  outside the log's group (RDR-027). And with two workers left a takeover is a
  step of the operator, because calling a worker silent takes two others. So the
  one keeper helps against a second loss only if an operator acts.

A tenth followed on the same day, on the wait inside a node: "yes, accept the
wait inside a node for the first node code". What was put to him is the rule and
the estimate under "Moving a region", with the figures for a cell edge of 512:
11 to 12 crossings inside a node for each entity and minute, 11 to 21% of them
held, 0.3 to 2.4% standing still at the limit, a wait of 0.45 to 1 s at the
median and about 2 s at most, and no failures in the recordings. The answer
covers the first code of the node. The choice he was offered also said that the
wait may go later if a replay shows that it matters. Whether it goes is not
decided, and what else it costs an entity to be held was not measured.

An eleventh followed on the same day, on stopped regions: "yes, let's go with
the narrower Stop rule and operator-controlled restart". The rule: a region r
starts after a takeover without a stopped region q's report if r's host had
applied the confirmation of q's last confirmed backup when r's backup was made.
The restart: a stopped region starts again only under an operator, from its
confirmed base, never by itself and never from an unconfirmed image. He was told
that the rule held in seven complete runs of the model, up to 3,530,921 states
with one entity, and the restart only in two small ones, of 930,571 and 707,614
states, with one entity, three nodes and no further backup. This replaces what
the authors had agreed, that a stopped region starts by itself when its backup
turns up. How the log and the backups carry the rule, and the steps of the
restart, are not part of this decision ("Taking over a dead node's entities").
The first came to him with the eighteenth.

A twelfth followed on the same day: "yes, 026 and 027 are accepted". Both had
passed their gates. The answer covers the two documents, RDR-026 at `cd082e5c3`
and RDR-027 at `be6b9217d`. It does not cover this amendment, a merge, a further
loss, a change of the operator's commands, or the start of the code of the node.

A thirteenth answered two questions: "yes, the later loss counts; no limit on
backup age for now". The first: a keeper is lost after a confirmation that the
log took, and then the node, before a new backup is confirmed. That ends in the
state that he accepted for a node and all its keepers lost together, with the
regions stopped and their entities lost, and it counts under that decision (B
above). The second: a crash costs the age of the last confirmed backup and not
about a second. A node that reaches the log and no keeper runs on, a crash takes
its regions back to that backup, and each node reports the age. For now there is
no limit after which a node stops. A limit later is not decided.

A fourteenth answered two more questions: "yes to both". The first was whether
the measured crossing is enough for the gate on merging the code of the node
(RDR-027's assumption A6). It was put to him with its figures and with what it
lacks: 77 to 88% of the pauses in one data centre under one tick and 96 to 98%
under two, almost none under one tick with 80 ms between the machines, test
code, no splits or joins, and no machine that died. It is accepted as measured,
with the limit of distance recorded: regions that exchange many entities belong
in one data centre. A crossing during a takeover is not covered and needs the
code of the node. The second was the erratum to RDR-027 on what a keeper holds:
a keeper keeps every backup that it has answered for until a newer one is
confirmed. His answer covers that rule only.

A fifteenth named who writes the code of the node: "yes, you write the node
code, and run the GPU probe". The second half is about other work. Put to him
just before, as one decision with a recommendation, was this: the author of this
amendment writes the first code, and the author of the model and of the pure
logic reviews it against both; the first code has fixed regions, direct handover
between them, the checks on runs, the takeover from the confirmed backup, the
narrower Stop rule and the restart by an operator; it has no saves and no moves
of regions, so a world cannot be reloaded after a full stop, and "approving the
plan accepts that limit for the first code"; a test on real machines after
2027-01-03, 17:00 UTC, needs a new rental, which is a question of its own. His
words name the writer. The author of this amendment read them as a yes to the
recommendation as it was put, with the replan and that limit, and told him so in
the same turn. He has not corrected that. The answer does not cover merging this
amendment or the code of the node, a new rental, or saves and moves of regions
on direct handover.

A sixteenth accepted this amendment: "accept with rewords". The question was
whether he accepts it and lets it be merged, and whether it should first name
its sources by role and by page. By the option that he chose it is merged
after its confirmation round, with its sources named in that way. It lands
after RDR-027, which was merged as `0d3876488`.

A seventeenth answered six choices in the plan for the first code of the node:
"yes". They were put to him with the recommendation to take all as proposed, and
they are these. A region is stopped without a person by its new host, once the
log shows that every keeper's run is over and every live node has answered that
it has no copy; no timeout decides it. Nothing lives in a region until its
first, empty backup is confirmed, 1 to 2 seconds at the start of a world, so a
takeover starts such a region empty; that needed a change to RDR-027. A region
that waits for the report of a stopped region whose backup nobody has waits and
is reported, and a way out for the operator is designed later. The path through
the log and direct handover live side by side until saves and region moves work
on the latter. The demo stays on the path through the log until saves work. A
world of the first code refuses to resume its log after a full stop; an
operator's stop still makes the world stand, and only the save part is refused.
The plan had every mark refused, so this choice changes it ("Replan of phase 3
for the owner"). The answer does not cover what was left to the reviewers of the
plan: that runs have no order, the bound of four backups for a keeper, and that
the narrower rule goes by the base and not by a height.

An eighteenth approved three amendments to RDR-027 and what follows from them
here: "yes, approve all three amendments to RDR-027 and the corresponding
changes to RDR-025." He gave it to the author of RDR-027. The three came from
the review of the plan: a region that never had a confirmed backup is started
empty and owes no report; a region has at most one undecided request for a stop,
its host does not start it before it has read a refusal, and each request counts
once; and each backup records the exact base of every region, in place of the
comparison of places in the log. The operator's restart and the rules on keepers
stay as they were. RDR-027 has the three since `9cccafcb2`. That a load is
excepted from the first is in this document, and in RDR-027 since
`47ff530c9`.

A nineteenth permits an operator, and only an operator, to start the takeover
of seeded regions whose node has never opened a run. RDR-027 has the rule since
`2500b8c21` ("Takeover before a node opens its first run"). What was put to him
was that an operator starts it and the log decides; the points below are
RDR-027's text of the rule, which the authors agreed. The case
came from the review of the first increment. In a world started without a save
the seed places regions on a node. If that node never opens a run, the log has
no run to end, so nothing can put the node out, and its regions keep a host
that never runs them.

- *Only an operator starts it.* Nothing in the log tells a late node from one
  that never comes, and no time limit does it for him. The node enforces this:
  the log sees which run submitted an entry and cannot see who asked for it.
- *The entry.* The node that gets the command submits one takeover item for
  each region still placed on the absent node, in one batch if they fit. An
  item names the region, the absent node, the region's epoch and the new host.
  If the submitter fails first, the operator tells another node. A repeat fails on the
  epoch.
- *What the log checks when it applies an item.* The world is the same. The
  region still has the absent node as its host, at the epoch named, with no run
  and no confirmed or inherited base. The new host has an open run and is no
  padding member; if it is not fit, the submitter gets the region under the
  same conditions, as with a takeover today. An item that fails a check is
  refused alone, and the operator is told the outcome of each.
- *The effect.* The region goes to the new host at the next epoch and waits for
  its first backup. It starts empty, without reports, and owes none to a
  takeover or an operator's restart whose entry comes before its first
  confirmation. Nothing runs there before that confirmation, and running still
  needs the node to be the region's host by the maps, and the lease.
- *The absent node after all.* If it opens before an item, the region has a run
  and the item is refused. If it opens after, it opens with the regions that
  the maps still place on it and no others: it applies its own opening and
  goes by the maps after it, never by the seed. Between two batches it keeps
  what is left. With none left it has no region to run until a later takeover
  gives it one, and it can keep backups for others.
- *Not during a load*, and not for a run that failed: those have their own
  rules.

The model's author checked the two orders of the opening and the item: complete
without a fault in 224,812 distinct states, with any delay in reading the log
and at most two takeovers, one opening and three confirmations
(`never-opened.md`, `3c3007c5`). Two nodes run the region if the absent node
goes by the seed. An accepted entity's region goes to another node if the
opening gives back what was given away, or if the log checks neither the run
nor the epoch. The model has one such region and one entity. The condition on
the new host, the batch and who submits follow from the design and are not
modelled; neither are a later failure, several regions, or a load. A failure
of the new host before its first confirmation is the case of a region without
a first backup, which is modelled apart; after that confirmation the usual
recovery applies; that the two fit together is reasoning.

What follows is this document's. The item is the record in the log, with no
further kind of entry. The new hosts are shared out as in a takeover. In the
first code the log's check and the effect come with the takeover entry of a
direct world (second increment); the item is a new form on the wire, since
today's takeover names a run and no epoch for each region. The operator's
command and the report of such regions come with the increment that brings the
operator's commands to the node (seventh). Until then nothing reports them,
though the maps can say which they are. The plan for the first code does not
have this item; this document adds it.

Everything in this document on direct handover beyond D4's two sentences and
these nineteen decisions is this document's or agreed among the authors. He
accepted the amendment as a whole. This document does not take that as a
decision on each point, and what it marks as proposed stays a proposal. The
points that were sent to him for information are part of that, except where a
decision above covers them. For example:

- What the replan of phase 3 says beyond what was put to him with the fifteenth
  and the seventeenth decision, for example the changes class by class and the
  nine increments.
- The wording of D4 beyond his two sentences.
- What a stopped region means for the rest of the world: it refuses every mark,
  and if nobody has its base, no save is ever complete again, a planned stop has
  no last save, and a stop of all nodes goes back to before the region was
  stopped. He has decided the loss of its entities, and this was not put to him.
- How many backups a keeper holds at most, and that `prepare` refuses by default
  where it only warns today.
- What stays in the maps with a stopped region, what its entry names beyond his
  words, the wait *no backup yet* of a seeded region, the steps of the restart
  by an operator, and that an operator cannot start a region without the
  evidence that the rule asks for.
- The wait at the boundary, and the bound on what a region owes.
- The rules for a region that moves, the closed border among them, which RDR-027
  proposes, the rules for saves, and how a save is published, which this
  document proposes.
- What becomes of a node that never gets a confirmed backup. By the rule on the
  first confirmed backup nothing runs in its regions. That holds for nodes that
  are set to make no backups, for a world with direct handover that has one
  node, and for one with no other node that may be a keeper, for example if all
  others are padding members.
- The rules agreed among the authors: late repeats, when an
  accepted entity is forgotten, how the keepers are named and checked, that
  every entry that judges a node names its run, and a second takeover.
- Whether the wait inside a node is taken away after the first code of the node.
- That a world refuses to start without a save, and how the number of a load is
  set. (That the first code refuses to resume after a full stop he has decided.)
- The points marked as not designed.

Of his answers of 2026-12-30: 1 stands, with L for the purpose given under "The
entity between proposal and decision". The case of 2, a release that arrives
after "removed", cannot occur, since there are no releases. A removal that
follows an entity must still not be lost. 3, 4 and 5 stand. 6 is replaced by the
seventh decision above. It is still a procedure of the operator, and it no
longer uses the resume mode, because the maps give no entity back after a stop
of the whole group ("Restart"). RDR-027 says the same. 7 stands.

His answer of 2026-12-24 on the block store after a full stop is replaced in the
same way: with direct handover the maps hold no snapshot from which entities
could be rebuilt.

## Finalization Gate

### Choices for the owner at acceptance

The owner has not ruled on 1 to 17 one by one. Accepting the RDR accepted them. He
accepted 18 to 24 on 2026-12-29.

1. The placement map is seeded once, by the resolver, without the padding
   members, and the first seed in the log wins (D15).
2. A view change does not alter placement (D15). This replaces part (b) of
   RDR-020's contract C3, which re-homes bubbles on a view change.
3. An operator's reassignment moves the lost node's bubbles as well as its
   entities. It is the one change of placement here (D10, D12, D15).
4. A removed entity leaves a tombstone, an undecided removal freezes it, and
   rule 5 drops the tombstone by the `seen` of the creator's batches (D16).
5. A node keeps its keys, KERL and identifier on disk across restarts. One that
   returns with a new identity is a new member and owns nothing (D17).
6. Entities get random UUIDs from lucien's `UUIDGenerator`, and a duplicate is
   rejected (D18). Superseded on 2026-12-24 as to the generator (see "Decisions
   by the owner, 2026-12-24").
7. Creating an entity is not an entry in the log (D18).
8. The operator's entry point is an HTTP server on each node, on the loopback
   address and without a credential; reports go to the node's log output and to
   that server (D3, D10).
9. A world has a log from its start or not at all. A cluster without a log that
   grows gets one by being started again as a new world of five or more members
   (D9; five is the owner's 2026-12-24 decision).
10. The node ticks all its bubbles in one tick, built in phase 3 in
    `DistributedBubbleNode`.
11. The deployment says at each start whether the node forms a new world or
    joins one, whether that world has a log, and whether the node is a padding
    member (D5, D9). Note of 2026-12-24: the owner agreed that the deployment
    tells each node at start whether it forms a new world, joins a running one
    with an empty block store, or resumes a stopped one with its store kept
    ("yes"). Whether the world has a log and whether the node is a padding
    member were not part of that question. Note of 2026-12-27: a node that
    restarts while others run keeps its store (owner: "go with keep the
    store"); whether that is the resume mode or a fourth is not decided. Note
    of 2026-12-30: it is the resume mode.
12. The four members are counted twice, in CHOAM's membership and in the
    Fireflies view, and both must hold (D9).
13. If the log is lost while some nodes still run, transfers end until every
    node restarts as a new world (D5). Note of 2026-12-24: a phase 3 node keeps
    its block store after a full stop, so stopping every node and starting each
    to resume may bring back the old log instead; which the deployment does is
    not decided. Note of 2026-12-30: an operator's procedure stops every node and
    starts each to resume (owner, question 6 of phase 3).
14. A reassignment is refused when the lost node is in the current Fireflies
    view, unless the request carries an explicit override, and when the
    receiving node is not in it. The command checks when it starts and again
    immediately before its first batch (D10).
15. A node that cannot apply a batch stops running every entity and exits. There
    is no rolling upgrade: one node with a new `format` that joins makes every
    older node exit, so a change of `format` is a full stop and a new world. A
    restart does not recover a node that exited, unless a checkpoint covers the
    batch (inferred, not run); it takes a repaired build or a new world. In a
    cluster of four such a node cannot be the fourth member that its own
    reassignment waits for.
16. A node of phase 3 neither splits nor collapses its bubbles (D14).
17. Two processes on copies of one identity directory are the second exception
    to "at most one owner", after a reassignment while the lost node still runs
    (D3, D17).

The next seven were added and accepted on 2026-12-29. They sum up "Many bubbles
on one machine".

18. One member for each machine. Its other processes have no vote and are not in
    the log.
19. The seed gives each machine one stretch of the space-filling curve instead of
    hashed cells. This replaces the resolver in choice 1.
20. The owner of an entity follows the region that holds it, each region has an
    epoch, and one log entry moves a region. This replaces the node in each entry
    of the ownership map.
21. Machines propose moves of their own regions and the log orders them. Nothing
    computes the layout for all.
22. A dead machine's stretch goes in pieces to all survivors.
23. Splits and collapses inside one region need no log. This narrows D14 and ends
    choice 16 in phase 6. Widened the same day from one region to one machine
    (D14).
24. Shifts for balance start as an operator's request and become automatic only
    if measurements show a gain.

Amended on 2026-12-31 (D4): 3 holds for regions, and the entities come with
them. 4 falls away. 12 holds for moves of regions, and no longer for crossings.
For 13 see "Restart": after a stop of all nodes a new log starts from the last
complete save (owner, 2026-12-31). 20 stands without the ownership map that it
speaks of: the node that hosts a region runs the entities in it. The others
stand.

### Contradiction Check

- D4's "durable" and the restarts observed: settled by D5. The log lasts as
  long as enough members stay up. A phase 3 node also resumes it after a full
  stop, from the block store it kept, once Delos can restart from one (owner,
  2026-12-24). Replaced by the owner on 2026-12-31: after a stop of all nodes a
  new log starts from the last complete save ("Restart").
- D3's "no entity lost" and in-memory stores: settled by D6.
- D3's "at most one owner" and a takeover by the other members: settled by the
  lease (owner, 2026-12-28).
- D3's "at most one owner" and an operator's reassignment of a lost node's
  entities: settled by D10. The operator makes sure that the node has stopped.
  The refusal of a lost node that is in the view is choice 14, on which the
  owner has not ruled. The same holds for a release of the states that the node
  owed.
- D2 and the state message: settled by the amendment of D2. The message decides
  nothing.
- The owner approved the removal of `MigrationLogPersistence` (R1) and held that
  of the two-phase commit classes (R10), which use it. So it is removed together
  with them, or stays if they stay.
- The vote of ADR_001 and RDR-020: replaced by D4, follow-up notes above.
- RDR-019 and RDR-024 are not changed.

Amended on 2026-12-31 (D4):

- D2 and direct handover: D2's "Nothing that reinvents them is built above it"
  stands. The wording of 2026-12-31 leaves membership, the end of a run and the
  host of a region to Delos. Recovery of a handover is this repository's own,
  and the owner took that with the form of the handover.
- D3's "no entity lost by a transfer" and the loss of a node with both its
  keepers: settled by the owner on 2026-12-31. That loss is accepted.
- D9 and a crossing without a decision: settled by the amendment of D9.
- R1 and R10: settled on 2026-12-30, both stay.

### Assumption Verification

A1 is settled in phase 0, A3 and A4 in phase 1, before the path is built. Phase
1 found that A3 does not hold on Delos 0.5.1, with its in-line gossip retry,
and that A4 fails on Delos 0.5.1. If A1 or A4 fails, phase 3 does not start and
the RDR is revised; for a node that cannot rejoin, A4 says what phase 3 then
waits for. For A3 the owner decided on 2026-12-24 that phase 3 waits for a
Delos release that contains Delos PRs 124, 125 and 119, and the restart fix
that he had already put in that release, and that A3 is measured again on that
release before phase 3 starts. He also made phase 1's back-to-normal test a
gate on phase 3 ("gate") and said "yes" to its criteria, among them that all 12
runs pass; "Prerequisites" states them. What follows if it does not pass,
beyond that phase 3 does not start, is not decided. For A2 phase 1 supplies the
length of a decision, and phase 3 the picture. A5 limits the claims and is not
tested.

#### API Verification

| API Call | Library | Verification |
|---|---|---|
| `Session.submit(Message, Duration)` | Delos choam 0.5.1 | Source search; run |
| `TransactionExecutor.execute`, `beginBlock`, `genesis` | Delos choam 0.5.1 | Source search; run |
| `CHOAM.rotateViewKeys(ViewChange)` | Delos choam 0.5.1 | Source search; run in phase 1 (E6) |
| `RuntimeParameters` checkpointer and restorer | Delos choam 0.5.1 | Source search; restorer called in phase 1 (A4) |
| `FileKeyStore`, `UniKERLDirect`, `Stereotomy.controlOf(Identifier)` | Delos stereotomy 0.5.1 | Source search; run from disk in phase 1 (A4) |
| `ViewChange.diadem()` | Delos memberships 0.5.1 | Source search |
| `View.register(String, Consumer)` | Delos fireflies 0.5.1 | Source search; first-view behaviour settled on 0.5.6 (A1) |

The Delos rows were checked on 0.5.1. Phase 3 takes a later release (see
"Prerequisites").

Amended on 2026-12-28 for Delos 0.5.5: `View.register` now states that a
registration made before the start is given the first view (see "What Fireflies
provides").

### Scope Verification

The minimum viable validation is in scope and is the exit of phase 2, which
holds all the logic that it needs, submitting again included. It is not deferred
to node wiring. In scope: the placement map, its seed and its change by a
reassignment (proposed under D15), the node's tick, and the operator's entry
point. Out of scope: every other change of placement, moving of whole bubbles,
`BubbleMigrator` and its defects, ghost exchange between nodes, durable
entity stores, and splits and merges. The amendment of 2026-12-29 brings
moves of regions, and splits and merges inside one machine, into scope as
phase 6.

Amended on 2026-12-31 (D4): the rules of the handover are in the scope of
RDR-027. In scope here: what the log decides, the takeover, the node, and the
changes to saves that the node needs. The start of a stopped world from its last
complete save is work of this document. Its refusal without a save and the
number of a load are proposed in RDR-027 ("Saves and recovery"), not built.

### Cross-Cutting Concerns

- **Versioning**: a new proto file. All nodes of a cluster must run the same
  rules for applying a batch, so a change of the rules needs a new `format`
  value, a full stop and a new world. There is no rolling upgrade: one node with
  a new value that joins makes every older node exit, when they meet its opening
  batch. The checkpoint carries the same field. A node that meets a value it
  does not know stops running every entity and exits (see "Failures").
- **Build tool compatibility**: the enforcer passed; `dependency:analyze` needs
  test scope in phase 1 and compile scope with the CHOAM `OwnershipLog` and the
  bootstrap in phase 3.
- **Licensing**: Delos is AGPL-3.0, as this project is. H2 is under MPL 2.0 or
  EPL 1.0.
- **Deployment model**: five or more members; one identity and one router for
  Fireflies and CHOAM.
- **IDE compatibility**: N/A.
- **Incremental adoption**: no path is live; nothing has to be migrated.
- **Secret/credential lifecycle**: member identities, as for Fireflies, kept on
  disk (D17). The key file has a password, which the deployment supplies.
- **Operator access**: the entry point of each node listens on the loopback
  address and asks for no credential. Access to a member's machine is the only
  control over a reassignment, which is a stated limit.
- **Memory management**: the map grows with the entities that changed nodes and
  shrinks when tombstones are dropped (rule 5); the block store shrinks at
  checkpoints.
  Amended on 2026-12-31 (D4): with direct handover the maps grow with the
  regions and runs only. What a region has handed over and accepted is in
  memory and in its backups. What it has handed over is bounded in bytes. When
  an accepted entry may go is under "Backups" in "Taking over a dead node's
  entities".

### Proportionality

The document decides among three migration paths, takes a new consensus
dependency and orders the removal of most of one path, so it is long. The parts
that a reader needs to build from are the Technical Design and the
Implementation Plan. The research on CHOAM and the disposition tables are there
because the owner decides on them.

## Revision History

- 2026-12-23: Draft. The source's own log decides a transfer.
- 2026-12-23: Reworked for the owner's decision "go with CHOAM, batch transfers
  per tick" (D4). The first design moved to Alternative 1. CHOAM examined in
  source and run in process; design, disposition, plan, tests and questions
  rewritten. R10 and R11 added. PR 444 recorded as merged.
- 2026-12-23: The owner answered all open questions. Recorded as D5 to D14; the
  six questions on CHOAM's behaviour became phase 1 exit criteria E1 to E6. R1 to
  R9 and R11 approved, R10 held. The phase for `BubbleMigrator` removed. Added:
  what dead reckoning offers for drift, reassignment by an operator, and the
  case of a log lost while nodes still run.
- 2026-12-23: Gate round 1 — BLOCKED (2 Critical, 7 Significant, 2 ship-blocker(s)); blob `04cead1b6717`; critique `Luciferase_rdr/025-gate-critique-2026-12-23-r1`.
- 2026-12-23: Gate round 2 — PASSED (0 Critical, 3 Significant, 0 ship-blocker(s)); blob `a089f1840267`; critique `Luciferase_rdr/025-gate-critique-2026-12-23-r2`.
- 2026-12-23: Gate round 3 — PASSED (0 Critical, 4 Significant, 0 ship-blocker(s)); blob `58232c214285`; critique `Luciferase_rdr/025-gate-critique-2026-12-23-r3`.
- 2026-12-23: Accepted by the owner ("accept RDR-025, phase 3 waits for the Delos release"). That sentence also rules the A4 gate: if phase 1 finds either joiner failure on the Delos version in use, phase 3 waits for a Delos release that repairs it. Round 3 residuals dispositioned by `675c921d`, `50c6e33d`, `8cb2d837` and `4704bd41`; fix checks `Luciferase_rdr/025-fix-check-29b09516ee81` and `Luciferase_rdr/025-fix-check-0b6cdffa9f9f`.
- 2026-12-24: Amended after acceptance to match phase 2 as reviewed (PR 454, `Luciferase-ut59r`) and the owner's four decisions of 2026-12-23 ("go with your recommendations on the four phase 2 decisions"): the snapshot's content, its kind and the 4096-byte limit; the empty batch for a waiting tombstone; the accepted limit for a repeated identifier after its tombstone is dropped; a move to itself for an entity held in a bubble placed elsewhere. Also stated, with the owner's decisions of 2026-12-24: a live node whose run is closed stops running its entities until its new run is open, and proposes its unapplied moves and removals again ("alternative is correct", "propose them again, as the RDR said"; built by PR 463); a node whose run is not open refuses every removal (owner, 2026-12-24: "refuse"); a removal asked for at the undecided limit is held and its entity stays frozen (accepted as built); a reassignment leaves out an entity whose bubble returns to the lost node after the first batch (accepted as built); the run rule goes by the bubble that holds the entity (accepted as built).
- 2026-12-24: Amended to match PR 463 (`Luciferase-ut59r`, merged `8d30c2dc`) and phase 1's measurements. From PR 463 and its confirmation: a node whose run is not open refuses every removal (owner, 2026-12-24: "refuse"); the run rule, I2, I6, the tick, applying, checkpoint restore and "Failures" say what was reviewed. From phase 1: results for E1 to E6 and A4; A3 does not hold; A4 fails on Delos 0.5.1; the cause of the slow decisions with a stopped member, fixed on Delos PR 125 and not released; the licences under "New Dependencies"; and clusters of at least five members (owner, 2026-12-24: "run at five or more, Fireflies change as its own work").
- 2026-12-24: Two decisions of the owner after phase 1 (`Luciferase-ut59r`). Phase 3 waits for a Delos release with Delos PRs 124, 125 and 119 and the restart fix, and A3 is measured again on it ("yes" to "require Delos 124, 125 and 119 in the release phase 3 waits for, and re-measure the assumption on it?"). Tests may start four members and runnable examples start five ("yes" to "tests may start four members, examples start five?"). Also stated, as a limit and not a decision: five members tolerates the loss of one.
- 2026-12-24: Amended for the gate of phase 3 on the removal runs and its
  criteria (owner: "yes"; all 12 runs, the 2-second void rule provisional);
  identifiers minted by the node as version 7 UUIDs (PR 468), superseding the
  generator of D18 and choice 6; the block store kept after a full stop; what a
  node's outbox gives up once a map entry changes (PR 466); the owner's yes to
  that store once told that an entity no applied move has recorded is lost; and
  the three start modes that the deployment gives each node (owner: "yes").
- 2026-12-27: Amended for the owner's decision that a node restarting while
  others run keeps its block store ("go with keep the store, draft the
  amendment"), with the measurements of PR 500 on Delos 0.5.3
  (`Luciferase-ut59r`): the seat window in epochs, the stuck kept store and the
  rule for removing it (design only), the restart rule for committee members,
  what Delos 0.5.3 keeps behind checkpoints and holds in epochs (ADRs 0014,
  0016, 0019), and the removal gate's result on 0.5.3, its prerequisite ticked
  on the owner's word ("yes, tick the removal gate and merge 501").
- 2026-12-27: Amended for the owner's decision "Yes to all three" on D2, D7 and
  D10 (`Luciferase-ut59r`): an entity runs at its source until the source
  applies the decision, and its state then goes to the new owner in one message,
  which decides nothing. Added: the state message, the wait in the ownership
  map, the arrived and release entries, the distance limit, Alternatives 6 and
  7, and scenarios for them. Alternative 5 is adopted with two repairs. The
  section on drift is removed. Phase 2 as merged implements the design before
  this amendment; no code changes with it.
- 2026-12-28: "Phase 2" says that its code now follows the amendment of
  2026-12-27 (`Luciferase-ut59r`). No decision changes.
- 2026-12-28: Amended for the owner's decisions on a dead node's entities
  (`Luciferase-ut59r`): the other members take them over from backups, and a
  node that cannot reach the log stops its entities ("Yes, stop after about 20
  s"; "yest to all 3"). Added: "Taking over a dead node's entities", phase 5 and
  its scenarios. D10 is amended. No code changes with it.
- 2026-12-29: Proposed, for the owner's review: many bubbles on one machine.
  Added: "Many bubbles on one machine", phase 6 and its scenarios, his directions
  of the day, and choices 18 to 24. D14 would be narrowed to changes of the set of
  regions. How a place is addressed is left open. No code changes with it.
- 2026-12-29: The owner accepted choices 18 to 24 ("Accept all seven"). D14 is
  narrowed, and phase 5 builds the takeover by regions. Added from the study of
  addressing, as proposals: an order for keys of different levels, and what the
  bound on pieces covers. No code changes with it.
- 2026-12-29: The owner narrowed D14: only splits and merges between machines go
  through the log. "Splits and merges inside one machine" replaces the section on
  splits inside a region. A bubble can now cover several regions of its machine,
  and backups name the region of each entity. No code changes with it.
- 2026-12-29: The rules of the lease and the eviction are built (phase 5, step 3
  and part of step 2), and the longest time without a decision is recorded.
- 2026-12-29: The TLA+ model of the region rules is in `formal/ownership`. It led to
  these additions: the border is closed around each region that moves, a takeover
  may not name a backup older than the last confirmed one, a new host waits for the
  backup until it has reported the arrival, and rule 5 asks every run that has a
  region, or that sent one which has not arrived yet, not only the creator. No code changes with it.
- 2026-12-28: Amended for the move to Delos 0.5.5 (PR 516): passages that 0.5.5
  makes false are marked "Amended on 2026-12-28" in place. Lost epochs are
  handed over, two of four are not taken back once the other two have voted on
  a view without them, `checkpointBlockDelta` counts views, a group names its
  founders, 3f+1 or 3f+2 of them, and a voted-out node rejoins if told. The
  removal gate's pass on 0.5.5 is recorded. One known gap is recorded. The
  owner approved the factual corrections and the recovery rule: two of four
  that the others have voted past are not taken back, and all are stopped and
  started as one group. No decision, bound, gate or criterion changes.
- 2026-12-29: The region rules are built as pure logic, in `format` 4 (phase 5,
  step 2, and phase 6, step 2). Added: "What the rules by region replace". A run
  that is closed now loses what it did after its last backup, also on a live node.
- 2026-12-29: The backups are built (phase 5, step 4), and nodes on CHOAM take over
  from one that dies or is cut off (step 5, with shorter leases). A leader waits up
  to five seconds, not one, for a backup that the map knows to exist. Added: times
  measured in one process, and what the kill tests do not check.
- 2026-12-29: The save mark and the putting together of the nodes' parts are built
  as pure logic, in `format` 5. Added: "Saving a world". No rule on who owns an
  entity changes.
- 2026-12-29: Phase 0 is built (PR 537). The text of phase 0 now names
  `installedView()`, A1 is recorded as verified on Delos 0.5.6, and D13's
  "switches when it takes that release" is withdrawn, with the reason. No
  decision of the owner is reworded.
- 2026-12-29: Regions move between running nodes (phase 6, step 3), on request. A
  node that has come back after a takeover can get regions again, and a machine can
  be emptied. Added: "As built" under "Moving a region". No decision changes.
- 2026-12-29: Nodes write their parts of a save, a world is stopped with a last
  save, and a new cluster, of another size if need be, begins from it, in `format` 6.
  Added: "Loading a world". "Entity identifiers" has an exception for a world that
  begins from a save (owner).
- 2026-12-30: Amended with phase 3 increment 1 (`Luciferase-ut59r`) for the
  owner's answer that a node behind the others' stores only reports it and an
  operator recovers it: the rule by which a node removed its own store is
  replaced. Also: the start modes as built, the inputs after a full stop, and
  the exit of a node that cannot write a checkpoint. Added: "Decisions by the
  owner, 2026-12-30". `others-stopped` and the majority it needs, the refusal to
  form for a node that has joined, the removal of an unstarted store, the exit on
  a checkpoint that cannot be written and the three attempts to join again are
  phase 3's choices, not put to the owner.
- 2026-12-31: Amended for the owner's decision to switch to direct handover with
  the log deciding takeovers (`Luciferase-ut59r`), and for his sixteen further
  decisions of that day. D2, D4, D7 and D9 are amended; D10, D16 and D18 lose
  what they say about entities in the log. Added: "Direct handover" with what
  stands, how a handover survives a crash, what is lost with a node and both its
  keepers, and what is given up; Alternative 8; a replan of phase 3 for the
  owner with what changes in the classes; invariants and scenarios; and pointers
  to RDR-027 for the rules. Also: R1 and R10 stay, by his answer of 2026-12-30,
  and the row for R10 no longer says "unchanged". Changed from what is built: a
  takeover without a usable backup stops the regions, an entity whose next
  region has no live host waits at the boundary, a region that moves takes its
  unsettled handovers along, and after a stop of all nodes a new log starts from
  the last complete save. The owner decided the last of these, which replaces
  his answer 6 of 2026-12-30 and the rebuilding from the maps of 2026-12-24.
  What goes beyond D4's two sentences and his sixteen decisions is proposed or,
  for late repeats, the keepers and a second takeover, agreed among the authors;
  a TLA+ model supports part of it within limits. How a save is published is
  proposed; the result and the files are modelled within small bounds, the list
  of saves and loading are not. He also decided when a region starts without the
  report of a stopped one, and that a stopped region starts again only under an
  operator, from its last confirmed backup. Both questions had been open in
  earlier states of this amendment. The heights that the log and the backups
  need for that, and the steps of the restart, are proposed here. The pure logic
  is merged (pull requests 557 and 559) with the keepers' runs and with the
  older rule for stopped regions. RDR-026 and RDR-027 were accepted on the same
  day, and so was this amendment. The owner named who
  writes the first code of the node, and the replan is read as approved with
  that. The first code has no saves and no moves of regions, so a world of it
  cannot be reloaded after a full stop. The crossing measured between machines
  is accepted for the gate on merging that code. The later loss of a node and
  all its keepers counts under his decision on that, and there is no limit on
  the age of a confirmed backup for now. From the critique of this amendment:
  one definition of what proves a complete save, no deletion of a folder whose
  mark nobody has decided, what a keeper holds, the keepers' runs in the plan
  and the tests, and what a stopped region means for all saves, which is a
  question for the owner. Every entry that judges a node names its run, as the
  authors agreed. This amendment lands with RDR-027, or after it. No code
  changes with it.
- 2026-12-31: Amended after the review of the plan for the first code of the
  node (`Luciferase-d9unb.5`), for the owner's seventeenth and eighteenth
  decision of that day, to match RDR-027 at `9cccafcb2`. The comparison of
  places in the log for the narrower rule on stopped regions is replaced: each
  backup records the confirmed backup of every region, and the height of a
  confirmation, the order within a block and the condition of whole blocks are
  gone. The rule itself is unchanged. Added: a region before its first confirmed
  backup, which a takeover starts empty; when and how the new host asks for a
  stop, and what stays with a stopped region; the runs of the model on both;
  what an arrival names; where the identity of the world is kept; the runs
  without an order, with their two conditions; and scenarios for these. A region
  that waits for the report of a lost one waits and is reported. The first code
  refuses to resume after a full stop, and both paths stay side by side; both
  had been open or proposed. The plan for the first code, in nine increments, is
  the one of record for the order and the cut, and the replan says what its
  table no longer describes, and where this document overrides the plan: an
  operator's marks *stop* and *go on*, and the identity of the world. During a
  load a region without a confirmed backup is filled from the save and not
  started empty. No code changes with it.
- 2026-12-31: Amended for the owner's decision on a node that never opens a run
  (the nineteenth of that day): an operator can give its seeded regions to
  other nodes; by RDR-027's rule they start them empty and the log decides each
  item. RDR-027 has
  the rule since `2500b8c21`. Added: who starts it, the entry, what the log
  checks, the effect, the absent node opening before, after and between
  batches, what the model shows, and the increments that build it. No code
  changes with it.
- 2026-12-31: Amended, with the owner's approval of that day, to say when a
  region's backup counts as confirmed: once both the confirmation and the
  region's arrival in that backup are applied. The same paragraph is in
  RDR-027. A region taken over with a kept backup may run before its own
  arrival, as before. A reviewer's 84,000 random courses of the pure logic,
  with the confirmation and the arrival as separate entries, show no fault,
  and show one when a sender forgets, an entity crosses again or a region
  without a backup runs on the confirmation alone. The page on a node that
  never opens a run is cited by the sum of its corrected text, in which one
  line on the cost changed. No code changes with it.
- 2027-01-01 (UTC): Amended for the owner's decision of that day on how much a
  keeper holds: four unconfirmed backups for each keeper as a setting, a silent
  keeper passed over and tried again, the same backup sent again to a full
  keeper and to a later run of it, and a new one only if none went to the same
  keepers. A new host that has fetched a dead node's backup keeps it whole
  while its maps name that run and answers with it. The rule is the model
  author's, changed four times under review by courses that two reviewers and
  the author ran; the code is in the pull request for the keepers of a direct
  world.
