# Distributed simulation architecture

**Last Updated** 2027-01-01

**Scope** — The event-driven world in RDRs 025–027, checked against the tree at `32a41ff6c` (PR 587).

Three questions determine what happens when an animal crosses a border.

1. **Where is it?** Its motion in the spatial index gives its position at a simulation instant.
2. **Who may run it?** A regional controller executes it under an assignment recorded by Delos. During a handover there can be an interval when nobody executes it.
3. **Who can recover it?** A confirmed backup and evidence from other regions tell a replacement host which entities to restore and which departures to honour.

The answers can change at different times. In particular, a geometric crossing can precede a change of executor, and the destination can start executing before its next backup confirms the arrival.

## What exists today

| Scope | What the evidence covers | Where to look |
| --- | --- | --- |
| Implemented locally | An unscripted predator–prey workload, event scheduling, indexed motion, playback and local save/load | [Local event demo](LOCAL_EVENT_DEMO.md), [LocalWorld](../src/main/java/com/hellblazer/luciferase/simulation/animals/local/LocalWorld.java) |
| Fixed-region experiment | Two controllers in one JVM, dated observations, border motion and retry scenarios | [Trial and its limits](FIXED_REGION_EVENT_TRIAL.md) |
| Existing multi-process path | Tick-driven animals and log-mediated crossings | [Animal nodes](ANIMAL_NODES.md), [ownership node operations](OWNERSHIP_NODES.md) |
| Direct handover rules | Numbered crossings, keeper confirmations, takeover reports and restoration in the ownership code and tests | [RegionHandovers](../src/main/java/com/hellblazer/luciferase/simulation/consensus/ownership/RegionHandovers.java), [recovery tests](../src/test/java/com/hellblazer/luciferase/simulation/consensus/ownership/DirectRecoveryTest.java) |
| Integration work | Connecting event controllers to direct nodes, carrying pending work and testing the resulting world across machines | [RDR-026 work order](../../docs/rdr/RDR-026-event-driven-simulation-on-a-live-spatial-index.md#order-of-work), [RDR-027 test plan](../../docs/rdr/RDR-027-workers-outside-the-delos-group.md#test-plan) |

The rest of this guide describes the selected design and identifies proposals where the protocol is still open. The [VON bubble runtime](ARCHITECTURE_DISTRIBUTED.md) is a separate implementation. The [segment prototype](DIRECT_HANDOVER_PROTOTYPE.md) explored saving before sending and a different takeover rule. Use [design B](../../docs/rdr/RDR-027-workers-outside-the-delos-group.md#b-reconcile-on-takeover) for real-time recovery.

## How space becomes work

A spatial address identifies a cell. In the hierarchical design a cell can contain another index with its own coordinate frame. A path of cell keys identifies the location across frames. Motion and contact evidence carry their frame so that two positions are compared in common coordinates. The fixed-region trial holds the frame constant.

| Term | Meaning in this guide |
| --- | --- |
| Cell | A spatial subdivision. A fine cell crossing can stay entirely within one region. |
| Region | A unit of spatial placement. RDR-025 uses a placement-map cell. RDR-026 describes the set of index cells served together. |
| Domain or segment | The unit of authority in the log. The prototype calls it a segment. The first event trial maps one region to one domain. |
| Bubble | A simulated region with its logical process in RDR-026. The longer-term placement design allows several bubbles inside a region or one bubble over co-hosted regions. |
| Controller | The single writer of the cells and authoritative entities it manages. It advances a simulation clock and resolves events. |
| Worker | A process that can host several regions. The initial RDR-027 layout uses one worker per machine. |
| Stretch | A consecutive group of whole placement regions along the space-filling curve, used to assign work to machines. |

```mermaid
flowchart TB
    D["Delos directory · assignments and epochs"]
    subgraph X["Worker X"]
        A["Region A · controller A"]
        B["Region B · controller B"]
    end
    subgraph Y["Worker Y"]
        C["Region C · controller C"]
    end
    D --> A
    D --> B
    D --> C
    A -->|direct handover| B
    B -->|direct handover| C
    C -.->|dated observations| B
```

This example shows three regions on two workers on separate machines. It omits the keepers and control members. Even the A-to-B transfer inside one worker observes the first implementation's confirmation rule.

### Placement and change

RDR-025 also explores placing several workers on a machine. [RDR-027 defers that layout](../../docs/rdr/RDR-027-workers-outside-the-delos-group.md#workers-outside-the-group) until the directory accounts for their shared failure. A single machine failure would otherwise remove several supposedly independent copies.

A separate control group is the proposed deployment in RDR-027. Its members order directory changes through Delos CHOAM. Workers outside that group use a control member as a gateway to the log. The direct crossing rule also applies when workers are members themselves.

The placement plan sorts regions by tetrahedral space-filling curve key at a common level. It cuts the ordered list into stretches of roughly equal load, using region count when load is unknown. This groups nearby work while keeping a whole placement region assignable. Neighbours in space can still be far apart in the ordering. Visibility therefore follows geometry.

| Change | What moves | Who coordinates it |
| --- | --- | --- |
| Animal crosses a border | One animal and its pending work | Source and destination directly, while assignments hold |
| Region moves to another host | Responsibility for the region, its residents and outstanding work | The log orders reassignment and changes the epoch |
| Worker fails | Its assigned regions need new hosts and recovery evidence | The log orders takeover and fences the failed run |
| Controller load changes | The proposed local split or join redistributes execution inside a machine | Local scheduling within unchanged assignments. A change to logged domains requires a directory decision. |

The existing placement work includes region moves. Automatic border shifts depend on load and traffic measurements. The fixed trial does not exercise adaptive partitioning. See [placement choices](../../docs/rdr/RDR-025-one-migration-path-on-fireflies.md#many-bubbles-on-one-machine) and [implementation sequence](../../docs/rdr/RDR-025-one-migration-path-on-fireflies.md#phase-6-regions-along-the-curve).

## The agent and its clock

The animals exercise the scheduler with unscripted interactions. Hunters pursue prey, prey flee, and energy, encounters and births change the workload. An agent can also wait for input. The same controller handles autonomous decisions and admitted commands.

The index holds a **leg** with origin, velocity, start, end, version and frame. A query evaluates the leg at the requested time and clamps at the endpoint or wall stop. A turn replaces the leg, invalidates dependent predictions and schedules new ones. A swept contact can occur between two representable instants even when neither endpoint overlaps. The resolver retains the physical contact point and delivers the event at the next representable instant.

At a single instant the resolver follows this proposed order.

1. Account through the instant at the previous rates. Preserve due checks and the evidence for the interval just ending.
2. Apply storage changes and transfers. Resolve retained encounters once, expire legs, admit newly visible observations and predict future contacts.
3. Settle effects and meals before starvation. Deliver reserved births, then run due checks and decisions. A meal and a scheduled check at the same instant produce one birth check.

Within each phase, order by target, seeded tie value and full event identity. Events newly scheduled by the resolver belong to later instants.

A hunter's strike carries the original point and attempt identity. The prey's owner decides the result. A repeated attempt returns the recorded outcome. A committed birth survives the parent's death. These obligations explain why moving only a position and velocity loses simulation state.

See [indexed motion](../../lucien/doc/TIMED_MOTION.md), [agent events](../../docs/rdr/RDR-026-event-driven-simulation-on-a-live-spatial-index.md#d1-an-entity-and-its-events) and [resolution order](../../docs/rdr/RDR-026-event-driven-simulation-on-a-live-spatial-index.md#d8-repeatability).

### What a neighbour can see

A controller reads its own live index and dated, read-only observations from other regions. A viewer can display a newer completed state without making it available to the simulation.

In the fixed trial the clock quantum **q** is 1 ms and observation latency **S** is 50 ms. A decision at 149 ms can use remote observations dated through 99 ms. A turn dated 100 ms becomes visible at 150 ms. A contact ending at 150 ms still uses the preceding view. The new observation governs the next interval. A reaction delay **R** separately determines when an effect reaches its target.

The publisher includes legs that can affect the reader, allowing for sensing range, border slack and travel over S + q. A leg can enter or leave this band without a turn. The design carries enough history to reconstruct the left edge of the interval, including the leg already in force there. Neighbour copies never confer execution authority.

Strict execution aims to repeat a failure-free run with the same inputs, partition and ordering, waiting for the required remote information. Real-time execution admits late work without rewinding and records lateness. Moving a border can change a trace because it changes which observations are local.

## One crossing from A to B

Suppose animal 17 leaves A for B at simulation time 100 ms. Its next decision is due at 110 ms. A cell crossing updates the geometric cell recorded for the animal. Within the border band A can still hold the indexed leg and execute the animal while B sees a dated copy. A turn back can cancel a pending departure.

When departure is due, verify the leg and destination, reserve room for the full outgoing record and stop execution at the cut. The source replaces the resident with the outgoing record under the same lock used for backup capture. A backup sees exactly one of them. If the route or space is unavailable, constrain travel to the allowed distance **L** beyond the boundary. An entity waiting there must remain visible as waiting.

```mermaid
sequenceDiagram
    participant A as Source A
    participant B as Destination B
    participant K as Keepers of B
    participant D as Delos log
    A->>A: Stop animal 17 and record transfer 8
    A->>B: Send 17, number 8, state and remaining delays
    B->>B: Check authority and install once
    A->>B: Retry 17, number 8
    B-->>A: Return the existing outcome
    B->>K: Periodic image covering the arrival
    K-->>B: Acknowledge that image in each keeper run
    B->>D: Submit image confirmation
    D-->>B: Confirmation decided
    B-->>A: Evidence that confirmation covers transfer 8
    A->>A: Retire the outgoing obligation
```

The log records **periodic backup confirmations**. An ordinary crossing, retry or receipt generates **zero consensus submissions** of its own. Where the log orders image confirmation and region inclusion separately, both entries must be applied before that image counts for B. This governs both A’s cleanup and B’s permission to hand the animal on. A lost response never lets A resume execution.

- **Identity.** The world incarnation scopes the animal ID and handover number. Keep that identity on retry. Never reuse an animal ID within a world. An old acceptance could otherwise settle a new animal’s transfer. The worker run distinguishes successive lives of one worker. The region epoch distinguishes assignments. The leg version guards a motion prediction. A reroute can change the envelope while preserving the logical transfer.
- **State.** Carry the agent's own motion history, ending evidence, behaviour counters, energy and reservations. Preserve pending event IDs, ordering keys, guards, cancellation links, attempts and outstanding results. Rebuild local handles and reverse references. Neighbour observations must pass the destination's authority and visibility checks.
- **Time.** The decision has 10 ms left. In strict execution the mapped cut at 100 gives a deadline of 110. In real time, first activation at 125 gives 135. A retry at 130 cannot move it to 140. Resolve work due at the cut before discarding the ending view.
- **Progress.** B may run the arrival within the limit. A second crossing waits until a confirmed backup covers arrival 8, even between regions on the same worker. Receiving a packet proves neither installation nor backup coverage.

## What happens if A fails

The log assigns regions and orders takeover. A lease bounds how long an isolated worker may keep executing. A timeout, a local membership change or agreement among keepers cannot appoint a successor. The first trial keeps the regions fixed except for takeover.

### Keepers and exposure to loss

A worker normally names two other eligible workers on separate machines for an image. All named keepers must retain the same image and acknowledge it in runs that the log can validate. The keeper set is fixed for that image. A replacement set requires a new image.

| Eligible other workers according to the log | Consequence |
| --- | --- |
| Two or more | Require two keepers. On return from reduced protection, report reduced protection until the new pair confirms. |
| One | A new one-keeper image can confirm. Loss of both remaining copies can lose the region's entities. |
| Zero | No new image can confirm. |

A keeper retains the last confirmed image and later images it has acknowledged until the log permits retirement. If 10 is confirmed, receiving 12 cannot discard 11 because the log may still confirm 11. A sender behind the log repeats an image to a keeper whose acknowledging run it does not yet know. It preserves that acknowledgement for validation. A keeper behind the log can accumulate images even when the sender sees confirmations. Monitor retained bytes and backup age separately from lease health.

### Recovering animal 17

1. Fence the failed run at takeover. Fix the reporting regions at that log entry. Restore A's exact selected base and collect the required reports, including explicit empty reports. A timeout supplies no evidence.
2. Compare the restored state with **all** required reports before applying changes. A later accepted handover suppresses the older resident. On contradictory evidence keep A inactive and identify the fault.
3. Reconstruct the obligations below. Resume only after the recovery and authority conditions hold. Execution on the old host remains fenced.

| Evidence for transfer 8 | What the replacement for A does |
| --- | --- |
| B's arrival is confirmed | Suppress the old resident and settle any remaining debt for 8. |
| B accepted, confirmation pending, A's base still owes 8 | Retain the original outgoing record. B deduplicates retries. |
| B accepted, confirmation pending, A's base predates departure | Suppress the old resident. Rebuild the obligation from B's reported state, or record the removal if 17 died there. |
| No acceptance in complete evidence | Retry a saved outgoing record. If the base instead contains the resident with no evidence of departure, restore it once. |

Real-time recovery can lose changes made after a backup. The design protects against two executors and uses acceptance evidence to avoid reviving a departed copy. It does not promise that every unconfirmed action survives a crash.

### When a region cannot start

- **Before first confirmation.** A region cannot run, accept or create until its first covering confirmation is applied. If the directory proves it never had a confirmed or inherited base, a fresh world can initialize it empty. During load, refill it from the same save. Before all regions have been filled on load, nothing runs and a takeover needs no reports.
- **Stopped reporter.** Suppose B is stopped while A recovers. A can omit B's report only if A's selected base recorded exactly the confirmed base later bound to B's Stop. If A learned of it after capture, A must wait. Check this separately for each recovering region.
- **Restart.** Finding a copy does not restart B. An operator initiates restart through the log from the exact image bound to Stop. An older image, a later unconfirmed image or an empty replacement cannot substitute. A timeout does not establish permanent loss.

See [recovery rules and exceptions](../../docs/rdr/RDR-027-workers-outside-the-delos-group.md#b-reconcile-on-takeover), [region recovery code](../src/main/java/com/hellblazer/luciferase/simulation/consensus/ownership/RegionRecovery.java) and the [bounded region model](../../formal/ownership/README.md). The model covers selected schedules and invariants. It cannot establish live network performance.

## Saving the whole world

A keeper protects a worker while the world runs. A distributed save must reconstruct one world across workers, including transfers in flight. For animal 17, the cut must account for the resident, the pending transfer or the accepted arrival exactly once. Simply concatenating each worker's latest backup can duplicate or lose the animal.

The **proposed publication protocol** opens a numbered mark in the log. Hosts freeze their parts at the mark. Each named save holder independently validates the parts, assembles the world and durably prepares the same manifest checksum. The log decides completion or refusal. Loading requires a matching complete result, manifest and verified payloads. Preserve the prior readable save until the replacement is readable. A stopped region still blocks a save under this proposal.

Consider a save mark that B applies before receiving animal 17. B's part excludes the animal. If A clears its outgoing record on a direct receipt before taking its own part, both parts can omit 17. The proposed protocol therefore stamps the receipt with B's latest applied mark. A waits until it has applied that mark and rechecks the assignments before clearing the record. During assembly the holders match outstanding and accepted records by animal and logical handover number across route changes.

After a full stop the operator starts a new log from the last complete save. The new world incarnation fences old traffic. Restore pending work and its references together. This differs from restarting one stopped region inside a running world.

See [save publication and recovery](../../docs/rdr/RDR-027-workers-outside-the-delos-group.md#saves-and-recovery) for holder failure, repair and outstanding validation. The local demo's bookmark and the existing node tools exercise different scopes.
