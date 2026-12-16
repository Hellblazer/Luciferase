# Fault tolerance benchmarks

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document lists the fault tolerance benchmarks in the code, the targets the project set for them, and the figures
recorded so far. Read [FAULT_TOLERANCE.md](FAULT_TOLERANCE.md) first, in particular its Status section: recovery runs on a
simulated path, so recovery timings measure the simulation, not a real recovery.

## The benchmark class

`FaultDetectionBenchmark` (package `balancing.fault`, under `lucien/src/test/java`) is a JMH class annotated
`@BenchmarkMode(Mode.AverageTime)`, `@OutputTimeUnit(MICROSECONDS)`, `@State(Scope.Benchmark)`, `@Fork(1)`,
`@Warmup(iterations = 3, time = 1 s)` and `@Measurement(iterations = 5, time = 1 s)`. It has nine `@Benchmark` methods:

- `benchmarkHeartbeatRecording`
- `benchmarkStatusTransition`
- `benchmarkPartitionStatusTracking`
- `benchmarkStatusHistoryAccess`
- `benchmarkStalenessCheck`
- `benchmarkHealthCheck`
- `benchmarkMetricsRetrieval`
- `benchmarkSubscriptionCreation`

Each benchmark takes a `Blackhole`. The file has no `main` method and no `@Tag`, so run it through JMH's runner.

The class does not contain benchmarks named `benchmarkDetectionLatency`, `benchmarkSinglePartitionRecovery`,
`benchmarkCascadingFailureTotal`, `benchmarkConcurrentFailureTotal` or `benchmarkCPUOverhead`.

## Clock

Benchmarks and tests inject a clock through `setClock` on the fault handler and the recovery, so that time is logical.
The default is `Clock.system()` from `common`. A test clock makes a timed run repeatable. A JMH run measures real CPU
time per call, not the logical clock.

## Targets

The targets below are design targets. They are not measurements, and no test asserts them except where the test source
says so.

| Area | Target | Notes |
| ---- | ------ | ----- |
| Heartbeat miss to `SUSPECTED` | under 100 ms | Logical time |
| Barrier timeouts to `SUSPECTED` | under 500 ms | Two timeouts are needed |
| Suspect plus failure confirmation | `suspectTimeoutMs + failureConfirmationMs` | 8 s with default configuration |
| Recovery phases (simulated) | DETECTING under 100 ms, REDISTRIBUTING under 500 ms, REBALANCING under 1000 ms, VALIDATING under 100 ms | These phases are `Thread.sleep` stand-ins. See FAULT_TOLERANCE.md, Status. |
| Concurrent failure throughput | more than 50,000 operations per second | Operation rate, not recovery time |
| Detection CPU overhead | under 5 percent | No measurement method is in the code |

## Recorded figures

The figures below come from a baseline called F4.1.6, dated 2026-02-01. The repository does not produce them, so treat
them as an unverified record. `P416PerformanceValidationTest` asserts thresholds; it does not contain these values.

| Measure | Recorded (2026-02-01) | Target |
| ------- | --------------------- | -------------------------- |
| Status transition | 9.22 µs | under 50 µs |
| Health check | 0.06 µs | under 10 µs |
| Metrics retrieval | 0.15 µs | under 50 µs |
| Concurrent operations | 366,152 per second | over 50,000 per second |
| Recovery operations | 22,457 per second | over 10,000 per second |

Give the host, the date and the command with any new figure.

## Running

```bash
mvn test -pl lucien -Pperformance -Dtest=P416PerformanceValidationTest
```

Run `FaultDetectionBenchmark` through JMH. Do not run heavy benchmark work on a shared CI host. For the laptop and lab hosts,
follow the project CLAUDE.md on `lab-run` and `lab-remote`.

## Related

- [FAULT_TOLERANCE.md](FAULT_TOLERANCE.md)
- [DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md): the same kind of guide for DSOC
