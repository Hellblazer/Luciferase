# Grafana Dashboards

**Last Updated**: 2026-12-16
**Status**: Directory is empty of dashboards. The Docker stack that would provision them does not run yet (see `../README.md`, "Known gaps").

Grafana loads `*.json` dashboard files placed in this directory when the container starts, if the stack is working. No dashboard JSON is committed.

## Exporting a dashboard

1. Open Grafana (`http://localhost:3000` in the compose stack).
2. Build the dashboard with the Prometheus datasource.
3. Dashboard settings, then JSON Model, then copy the JSON.
4. Save it as `<dashboard-name>.json` in this directory.

## Metric names

The PromQL below uses names that the simulation code does not emit. There is no Prometheus exporter in `simulation/src/main`; the metrics that exist are in-process (`ObservabilityMetrics`, `TopologyMetrics`), and the viz servers serve them as JSON at `/api/metrics`. Use these names only after an exporter that emits them is added, and check the names against that exporter.

```promql
luciferase_entity_count
rate(luciferase_migration_total[5m])
histogram_quantile(0.99, rate(luciferase_tick_latency_seconds_bucket[5m]))
```

The JVM panels (`jvm_memory_used_bytes`, `jvm_gc_pause_seconds_sum`) depend on a JVM metrics exporter, which the stack also does not set up.

## Community dashboards

Grafana.com dashboards for JVM, gRPC and Docker metrics can be imported by ID from Dashboard, then Import.