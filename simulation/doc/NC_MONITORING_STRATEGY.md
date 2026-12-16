# Neighbor Consistency (NC) Monitoring Strategy

**Created**: 2026-02-08
**Last Updated**: 2026-12-16
**Bead**: Luciferase-6ae2
**Status**: Planned. Not implemented at HEAD (checked 2026-12-16).
**Owner**: Simulation module maintainers

## Summary

This document is a plan for measuring how well each bubble's neighbor set matches the bubbles inside its area of interest (AOI). No code computes this metric at HEAD, and no monitoring is wired. The plan's thresholds and timings are proposals. None of them has been measured.

## Metric

For a bubble `b`:

```
NC(b) = |b.neighbors()| / |{ o != b : distance(b.position(), o.position()) <= aoiRadius }|
```

- `b.neighbors()` is the bubble's known neighbor set (`von.Bubble.neighbors()`).
- The denominator is the ground-truth count, which only a global view can compute. `von.Manager.getAllBubbles()` provides that view.
- When the denominator is 0, the bubble is alone and NC is defined as 1.0.

The aggregate values proposed are the mean, minimum, maximum and the 50th, 95th and 99th percentiles of NC across all managed bubbles.

## Implementation status

- No method named `calculateNC` exists in `von.Manager`.
- No `NCMetricsCollector`, `enableMetrics`, or `von.nc.*` metric exists in `src/main`.
- Computing NC for a bubble is a loop over all bubbles, so it is O(n) per bubble and O(n²) for all bubbles per sample. That is acceptable for small clusters. A spatial query would be needed for large ones.

## Proposed thresholds

These are proposals, not measurements.

| Metric | Target | Warning | Critical |
|--------|--------|---------|----------|
| NC minimum | above 0.95 | below 0.95 | below 0.80 |
| NC mean | above 0.98 | below 0.98 | below 0.90 |
| NC 95th percentile | above 0.95 | below 0.95 | below 0.85 |

A warning is raised when the minimum stays below 0.95 for a set number of consecutive samples. The number was proposed as 5. Whether 5 samples is meaningful depends on the sample interval, which has not been chosen.

## Proposed sampling

The plan samples every 10 ticks of the simulation clock. The 10-tick figure was taken from the 100 Hz tick rate. The tick rate and the sample interval have not been confirmed in code. Sampling should use the injected `Clock` (see [H3_DETERMINISM_EPIC.md](H3_DETERMINISM_EPIC.md)), not `System.currentTimeMillis()`.

An event-triggered variant was also proposed. It would sample after `Event.Join`, `Event.Move` or `Event.Leave`, with a delay to let the view settle. The delay was proposed as 300 ms. No value has been measured.

## Expected behavior

The plan assumes the following. Each item is an assumption to test, not a result:

- A stable view gives NC near 1.0.
- A membership change may lower NC briefly while leave and join messages propagate.
- A sustained NC below 0.95 with no view change points to lost protocol messages or a membership fault.

The view-stability threshold of 30 ticks comes from `causality.FirefliesViewMonitor`. It is the default in code.

## Related history

Bead Luciferase-y1pd recorded a race in ACK handling, where the view id was read before a send and not after. The bead is closed. The plan cites it as the reason false ACK failures would lower NC. That link was not re-checked against the code for this revision.

## Implementation checklist (not started)

- Add a neighbor-consistency calculation that does not need `calculateNC` on `Manager`, with a unit test on a small cluster.
- Add a collector that samples on the injected clock.
- Choose a metrics sink. The tree has no Micrometer or Prometheus dependency in the simulation module.
- Add alerting rules after a baseline run.
- Add a runbook entry.

## Open questions

- Which sample interval is right for the real tick rate.
- Whether NC should count only bubbles that are in the same spatial level.
- Whether NC should be measured in the Fireflies view-stable state only.
