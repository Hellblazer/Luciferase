# Distributed Coordination Patterns

**Last Updated**: 2026-12-16
**Status**: Current for the patterns listed.
**Owner**: Simulation module maintainers

## Overview

The `simulation` module coordinates bubbles with four patterns:

1. Timing and polling inside Prime-Mover `@Entity` classes, using `Kronos.sleep`.
2. Membership changes from Fireflies, delivered as view changes.
3. Committee voting on migrations, gated on the current view id.
4. Clock injection, so that tests control time.

Each pattern is described below with the classes that implement it at HEAD. Where a class exists only as a library component, the section says so.

---

## 1. Event-driven polling with `@Entity`

Prime-Mover transforms `@Entity` classes into non-blocking state machines. The existing code uses a static nested `@Entity` class and polls with `Kronos.sleep`, not `Thread.sleep`.

`scheduling/BucketScheduler.java` is the reference:

- `BucketSchedulerEntity` is a `public static` nested class annotated `@Entity`. Its comment says the nesting avoids generic-type problems in the bytecode transformer.
- The poll interval is `POLL_INTERVAL_NS = 1_000_000` (1 ms), and the loop calls `Kronos.sleep(POLL_INTERVAL_NS)`.
- Getters that the entity exposes are marked `@NonEvent`.

`distributed.migration.CrossProcessMigration` uses the same pattern for its migration state machine (`CrossProcessMigrationEntity`). See [ARCHITECTURE_DISTRIBUTED.md](ARCHITECTURE_DISTRIBUTED.md#entity-migration).

Guidelines drawn from these classes:

- Keep `@Entity` classes static and nested.
- Use `Kronos.sleep`, not `Thread.sleep`, inside an entity.
- Mark getters `@NonEvent`.
- Read time through an injected `Clock` (section 4).

A polling or ticking chain of events is stopped through `tick/EventChain`, one per start. The stop raises the chain's flag; `SimulationBubble` and `BucketScheduler` then wait, on a lock of their own, for the event in flight. The Prime-Mover controller is left running, because a controller stopped and started again can lose events or run two at once (`EventChain`'s javadoc). Whoever made the controller stops it, once, and only where the stop cannot catch an event: after the chain's last event has been evaluated, or, for `SimulationBubble`, while the stopped run's next tick is queued and more than a second off. `SimulationBubble.shutdown()` and `VolumeAnimator.close()` leave that to a thread of their own when they cannot do it within their wait. `BucketScheduler` is given its controller and never stops it. `CrossProcessMigration.stop()` stops its controller only once every event posted to it has been evaluated, and leaves it running otherwise. `tick/ControllerTime` keeps a restarted chain's controller time from falling back; `BucketScheduler` and `SimulationBubble` use it.

---

## 2. Membership from Fireflies

Membership changes come from Fireflies as `MembershipView.ViewChange` values.

- `causality.FirefliesViewMonitor` wraps a `MembershipView`. It counts ticks since the last view change and reports whether the view is stable. Listeners are added with `addViewChangeListener`. The default stability threshold is 30 ticks.
- `von.CrashDetectionCoordinator` registers a view-change listener on a `FirefliesViewMonitor`. When members leave, it maps each departed member to a VON node id and calls `LeaveProtocol.handleCrash`. The member-to-UUID mapping is supplied by the caller.
- `von.FirefliesMemberLookup` discovers members from a Fireflies view.

Neither `FirefliesViewMonitor` nor `CrashDetectionCoordinator` is constructed in `src/main` at HEAD. Their tests drive them directly. Treat failure detection through these classes as not yet wired into the runtime.

There is no periodic heartbeat monitor. `GhostBoundarySync` sends a refresh for unchanged ghosts before they expire at a neighbor; that is a ghost refresh, not a liveness check.

---

## 3. Committee voting gated on the view

`consensus.committee.ViewCommitteeConsensus` runs a vote for a `MigrationProposal`:

1. The proposal's `viewId` must match the current view. A proposal from an old view is rejected before any vote.
2. The committee is `ViewCommitteeSelector.selectCommittee(viewId)`, which calls the Fireflies context's `bftSubset`. The selection is deterministic for a given view.
3. The vote is run by `CommitteeVotingProtocol`, which detects quorum.
4. The view is checked again before the result is returned. A view change during the vote rejects the proposal.
5. `onViewChange` fails the pending proposals.

`ViewCommitteeConsensus` is a library component. `TopologyConsensusCoordinator` and `OptimisticMigratorIntegration` use it. `Manager` and `Bubble` do not.

Leader election is not used. The committee is chosen from the view, so every member that has the same view selects the same committee without a message exchange.

---

## 4. Clock injection

Classes that read time take a `Clock`, defaulting to `Clock.system()`, and expose `setClock`:

```java
public class MyCoordinator {
    private volatile Clock clock = Clock.system();

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}
```

Tests call `setClock` with a `TestClock`. The clock types are described in [H3_DETERMINISM_EPIC.md](H3_DETERMINISM_EPIC.md).

---

---

## Tests

- Use an injected `TestClock` for any test that depends on time.
- Use `FirefliesViewMonitor` with a `MembershipView` test double for view-change tests. The committee tests in `simulation/src/test/java/com/hellblazer/luciferase/simulation/consensus/committee/` show the pattern.
- Do not use `Thread.sleep` to wait for a view change. Wait on the listener or on a latch.

---

## Related documentation

- [ARCHITECTURE_DISTRIBUTED.md](ARCHITECTURE_DISTRIBUTED.md)
- [ADR_001_MIGRATION_CONSENSUS_ARCHITECTURE.md](ADR_001_MIGRATION_CONSENSUS_ARCHITECTURE.md)
- [FIREFLIES_ARCHITECTURE_ASSESSMENT.md](FIREFLIES_ARCHITECTURE_ASSESSMENT.md)
