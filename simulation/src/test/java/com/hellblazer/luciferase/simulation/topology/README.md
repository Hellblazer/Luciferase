# Dynamic Topology Adaptation

**Last Updated**: 2026-12-20
**Status**: Split and merge are implemented in `src/main/java/com/hellblazer/luciferase/simulation/topology/`. Tests in this directory. Multi-node operation is not production-ready (see open beads).

Bubble boundaries adapt to the entity distribution. A bubble splits when it is overcrowded and merges when it is underpopulated. Moving a bubble's boundary to follow an entity cluster is not implemented: `BubbleMover.execute()` returns failure, nothing in `src/main` creates a `MoveProposal`. Each split or merge is proposed, voted on through the committee consensus in `consensus/committee`, and executed with a snapshot and rollback.

Counts as of 2026-12-20: 45 main Java files in the `topology` package tree; 316 `@Test` annotations in 36 test files under this directory (`.java` files only; `git grep -c @Test` also matches this README).

## Quick start: running the demos

`DynamicTopologyDemoTest` is a test class that prints a narrative of its scenario. Run one scenario with:

```bash
mvn test -pl simulation -Dtest=DynamicTopologyDemoTest#demonstrateDynamicEvolution
mvn test -pl simulation -Dtest=DynamicTopologyDemoTest#demonstrateRapidGrowth
mvn test -pl simulation -Dtest=TopologyEvolutionTest
```

## Components

### Detection and metrics (`topology/metrics`)

- `DensityMonitor`: per-bubble density state machine. Approaching split at 90% of the split threshold, needs split above 100%, needs merge below the merge threshold. Clearing a state uses a 10% hysteresis band. Defaults: split at 5000 entities, merge at 500 (from the class javadoc and constructor).
- `ClusteringDetector`: finds entity clusters by wrapping the K-means clustering in `bubble/AdaptiveSplitPolicy`.
- `BoundaryStressAnalyzer`: migration rate per bubble over a sliding window (default 60 seconds).
- `TopologyMetricsCollector`, `TopologyMetrics`, `TopologyMetricsSnapshot`: metric aggregation. Metric names follow Prometheus naming conventions (per the `TopologyMetrics` javadoc).

### Proposals and consensus (`topology`)

- `TopologyProposal`: sealed interface, permitting `SplitProposal`, `MergeProposal`, `MoveProposal`. `CollapseProposal` is also in the package.
- `TopologyConsensusCoordinator`: wraps `ViewCommitteeConsensus` and applies a cooldown (`DEFAULT_COOLDOWN_MS = 30_000L`).
- `TopologyConsistencyValidator` (test tree): cluster-wide agreement checks used by the tests.

### Execution (`topology`)

- `BubbleSplitter`, `BubbleMerger`: perform the entity redistribution for a split and a merge.
- `BubbleMover`: a stub. `execute()` returns failure ("not yet implemented") for every proposal that passes its validation.
- `TopologyExecutor`: orchestrates an operation with snapshot and rollback. `TopologyExecutionResult` reports the outcome.
- `SplitCooldownTracker`: per-bubble cooldown after a failed split.
- `topology/events`: `TopologyEvent` types and `TopologyEventStream`.

`TetreeBubbleGrid` (`bubble/`) provides the bubble grid.
## Safety properties the tests exercise

- Proposals are validated before voting (`ByzantineTopologyTest` covers rejection of invalid proposals).
- `TopologyExecutorSplitTest` covers a split through the executor's public `execute` on a partition grid, and the permanent rejection of `MergeProposal`.
- Entity count conservation is checked after operations (`TopologyConsistencyValidator`, and `EntityAccountant` in `distributed/integration`).

## Performance

No performance measurements are recorded in this file. A benchmark class exists in the test tree: `SplitPlaneBenchmark.java`.

## Test layout

Test classes sit next to the main classes in the same package. Examples:

```
topology/
  DynamicTopologyDemoTest.java      demo scenarios (@Test methods, printed narrative)
  TopologyEvolutionTest.java        split and merge scenarios; the move scenario asserts the move fails as not implemented
  ByzantineTopologyTest.java        invalid proposal rejection
  BubbleSplitterTest.java           split execution
  BubbleMergerTest.java             merge execution
  BubbleMoverTest.java              asserts that a move fails as not implemented
  TopologyExecutorTest.java         orchestration
  metrics/DensityMonitorTest.java   density state machine
  metrics/ClusteringDetectorTest.java
  metrics/BoundaryStressAnalyzerTest.java
  metrics/TopologyMetricsCollectorTest.java
```

Per-class `@Test` counts change as tests are added; use grep to recount.

## Authoring notes

- Use `TestClock` (see `simulation/README.md`) for any time-dependent behavior, not `System.currentTimeMillis()`.
- `TopologyProposal` is sealed. A new proposal kind needs a new permitted subtype and a case in every `switch` over it.
