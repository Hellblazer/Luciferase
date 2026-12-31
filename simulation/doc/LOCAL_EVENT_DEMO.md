# Local event demo

The opt-in RDR-026 viewer starts six hunters and 48 prey with seed 42.
Teal animals flee and orange animals pursue. The simulation chooses their
paths. This is an unscripted workload for the event controller and
[dated spatial queries](../../lucien/doc/TIMED_MOTION.md). The tick demo
and its settings are unchanged.

## Run

Use Java 25 and the repository's usual lab build procedure. Install the
reactor once with `./mvnw install -DskipTests` before selecting a module.
On a machine with a desktop, launch the transformed classes with

```sh
./mvnw -pl simulation process-classes exec:java \
  -Dexec.mainClass=com.hellblazer.luciferase.simulation.viz.LocalEventDemo
```

Drag to orbit, scroll to zoom and press **R** to reset the camera.
**Space** pauses playback. **↑** and **↓** select 1×, 2× or 4× speed.
**S** replaces the in-memory bookmark. **L** returns to the bookmark.
Closing the window discards it.

The frame date is the last completed simulation millisecond. Lag is the
simulated time still owed after a callback. Each callback advances at
most 50 ms times the playback multiplier and carries the remainder
forward. A slow display can delay progress. It cannot skip an event.
Loading a bookmark resets the playback backlog and leaves the camera alone.

## Replay and recovery boundary

`LocalWorld.submitPlayer` admits a command against the last completed cut.
A late request takes effect one millisecond after that cut. The log retains
the original date through the recorded skew. Commands and pushes enter
Prime-Mover through `submit`. Resolution uses the phase, target, seeded tie
and full event identity. To replay, recreate the same initial conditions
and call `replay(inputs, through)`. After loading a save pass only the
suffix beyond the saved input list. Failure, timeout and overload records
are observations supplied by the caller. Neither local mode adapts the
model to load. There is no remote timeout mechanism in this demo.

`save()` produces versioned JSON for the built-in behaviour. `load(bytes)`
checks the CRC32C and reconstructs the index, timers and pending work.
The saved cut includes decision counters, reservations, issued strikes,
outcomes and the input log. The new trace starts at the cut. CRC32C checks
for accidental damage. Use trusted local images only.

The blocked departure fixture exercises a source filing across a face.
It holds an isolated body in its permitted band until it turns home.
This measures local reconstruction only. Distributed handover, durable
publication, keeper recovery and operator restart belong to later phases.

## Measure

The real-time engineering target is 2,000 agents per controller. Keep
10,000 agents per controller as a stress test. Falling behind at that
load does not block distributed experiments. The short local samples
do not establish sustained real-time capacity or change the D9 demo gate.

After the reactor install, run the following through the lab scheduler.

```sh
./mvnw -pl simulation test -Pperformance -Dtest=EventCostTest \
  -Dsurefire.rerunFailingTestsCount=0
```

Compare sparse and crowded runs from identical initial positions and
species. Tick decisions and local events count different work. Compare
elapsed time for a shared simulated duration. Rest, burst and boundary
runs isolate local costs. Rest exercises the 50 ms birth timers with
birth probability zero. Burst and boundary use the same turns at two
cell widths. Allocation includes all test JVM threads. Backlog compares
elapsed time with 50 ms deadlines during an unpaced run. The pair test
uses known, non-grazing encounters and a 1 ms polling reference.

## First lab sample

Revision `44ce124e5`, qwent, lab-4c8g, Java 25. Both tagged tests passed.
One short sample per scene after a 500-agent crowded warmup gives a
capacity check. Run order, JVM warmup and host load can affect these
numbers. No sustained or paced latency claim follows.

The local controller fell behind in all four active 10,000-agent scenes.
In the crowded scene it processed 69,850 events per wall second against
370,000 per simulated second and allocated 2,303 MiB per simulated second.
The tick baseline also fell behind at 10,000. Keep the tick demo as the
default. Profile query allocation and scheduling before raising the load.

Work counts tick decisions or local events. The last two columns give
rates per simulated second and per wall second, respectively.

| Engine | Scene | Agents | Sim ms | Wall ms | Sim s/wall s | Peak lag ms | MiB/sim s | Work/sim s | Work/wall s |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| tick | sparse | 2000 | 100 | 22.61 | 4.422 | 0.00 | 67.55 | 40000 | 176892 |
| local | sparse | 2000 | 100 | 60.52 | 1.652 | 0.00 | 310.70 | 71130 | 117541 |
| local | rest | 2000 | 1000 | 84.32 | 11.859 | 0.00 | 29.08 | 40000 | 474374 |
| local | burst | 2000 | 100 | 64.52 | 1.550 | 0.00 | 212.74 | 82350 | 127625 |
| local | boundary | 2000 | 100 | 61.25 | 1.633 | 0.00 | 229.23 | 88990 | 145292 |
| tick | crowded | 2000 | 100 | 37.32 | 2.679 | 0.00 | 68.51 | 40000 | 107168 |
| local | crowded | 2000 | 100 | 65.64 | 1.524 | 0.00 | 353.24 | 72780 | 110885 |
| tick | sparse | 10000 | 100 | 136.57 | 0.732 | 36.57 | 899.36 | 200010 | 146457 |
| local | sparse | 10000 | 100 | 301.06 | 0.332 | 201.06 | 1609.55 | 357020 | 118587 |
| local | rest | 10000 | 1000 | 201.84 | 4.955 | 0.00 | 116.11 | 200000 | 990902 |
| local | burst | 10000 | 100 | 290.15 | 0.345 | 190.15 | 1040.69 | 412190 | 142062 |
| local | boundary | 10000 | 100 | 254.63 | 0.393 | 154.63 | 1109.94 | 445470 | 174945 |
| tick | crowded | 10000 | 100 | 138.40 | 0.723 | 39.36 | 671.55 | 200010 | 144516 |
| local | crowded | 10000 | 100 | 529.71 | 0.189 | 429.71 | 2302.86 | 370000 | 69850 |

Local event counts and predictions, cancellations and queries are rates
per simulated second. Omitted kinds had zero events. Peak is the largest
pending event count. No network or control messages were involved.

| Scene | Agents | Events by kind | Predictions | Cancellations | Queries | Peak |
|---|---:|---|---:|---:|---:|---:|
| sparse | 2000 | CROSS=1130, CHECK=40000, DECIDE=30000 | 2040 | 10580 | 30000 | 6108 |
| rest | 2000 | CHECK=40000 | 0 | 0 | 0 | 2036 |
| burst | 2000 | CROSS=2350, CHECK=40000, DECIDE=40000 | 3250 | 20740 | 40000 | 6128 |
| boundary | 2000 | CROSS=8990, CHECK=40000, DECIDE=40000 | 12300 | 20800 | 40000 | 6360 |
| crowded | 2000 | CROSS=2780, CHECK=40000, DECIDE=30000 | 4950 | 10570 | 30000 | 6231 |
| sparse | 10000 | CROSS=6220, CHECK=200000, DECIDE=150800 | 13670 | 53540 | 150800 | 30625 |
| rest | 10000 | CHECK=200000 | 0 | 0 | 0 | 10180 |
| burst | 10000 | CROSS=12190, CHECK=200000, DECIDE=200000 | 16540 | 103790 | 200000 | 30645 |
| boundary | 10000 | CROSS=45470, CHECK=200000, DECIDE=200000 | 61700 | 104290 | 200000 | 31829 |
| crowded | 10000 | CROSS=19180, CONTACT=10, STRIKE=10, CHECK=200000, DECIDE=150800 | 33000 | 53630 | 150800 | 31459 |

The 10,000 resting agents generated 200,000 birth checks in one simulated
second. The controller took 201.84 ms, about 1.01 µs per check including
dispatch and rescheduling. The sample excludes successful births.
For 10,000 declared pairs both approaches found 5,000 hits. Prediction
took 3,218 ns per pair and polling took 194 ns. This compares the pair
calculations only. It excludes pair discovery and does not test contacts
shorter than the polling interval.
