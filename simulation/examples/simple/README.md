# Predator-Prey Grid Demo (Single Process)

**Purpose**: Single-process predator-prey animation on a bubble grid whose bubbles split and collapse as flocks of prey form and spread, shown in a browser

**Last Updated**: 2026-12-20

---

## Overview

`PredatorPreyGridDemo` runs in one JVM. `PredatorPreyGridSimulation` builds a `TetreeBubbleGrid` partition of one cube (`createOneCubeBubbles(worldSize, 10)`): the six Kuhn tetrahedra of the cube `[0,worldSize]^3`. The world size is a setting, `Config.worldSize`, and must be the cube edge of a Tetree level (256, 512, 1024, and so on); any other value is refused. With the demo's behaviours (largest sensing radius R_max 45) the world must also be at least 128: the clearance of a leaf (its cube edge over the square root of 3) must exceed R_max, and a smaller world makes the `PredatorPreyGridSimulation` constructor fail with R_max and the clearance in the message. A leaf is also never split when its children's clearance would not exceed 45; at 512 one refinement level (children of edge 256, clearance 147.8) is fine. The demo's default is 1024, which gives 6 level-11 cells that fill the world exactly. The page reads the world size from the server's bubble messages. The demo spawns 2,000 entities: 12 groups of 120 prey, 489 scattered prey and 71 predators. Positions are raw Tetree coordinates; nothing is scaled.

Entity ownership is the grid's router: after every move, `TetreeBubbleGrid.resolveLeafKey` returns the deepest leaf bubble that contains the entity's position, and the entity migrates there through `EntityAccountant.moveBetweenBubbles`.

Topology changes go through `TopologyExecutor.execute`, checked once a second:

- A bubble with more than 330 entities gets a `SplitProposal` and is replaced by its 8 Bey children. A cell is refined one level at most.
- Eight sibling leaves with fewer than 130 entities in total get a `CollapseProposal` and are replaced by their parent. A new leaf set cannot collapse for 15 s after its split, and a collapsed parent cannot split for 15 s.
- The demo never sends a `MergeProposal`. An arbitrary two-bubble merge is rejected by design (RDR-018); `CollapseProposal` is the merge.

Prey spawn in loose groups: each group is a Gaussian cloud (spread 0.05 of the world edge, 51 units at 1024) around a centre drawn from the seed and kept clear of the walls, and about a quarter of the prey are scattered uniformly. After the spawn nothing but the behaviours (flocking, flight from predators, avoidance of the walls) changes a velocity; there are no waypoints. The groups crowd the cells they sit in, so three cells split at the first check (tick 20, 1 s). Flocks drift and spread, and a cell the prey leave collapses: with seed 42 and ghosts on the first collapse is at tick 780 (39 s), and a run of 1,200 ticks (60 s) has 6 splits and 2 collapses. Flocks tighten as the run goes on, so the cost of a tick rises for the first few minutes (see Cost below).

Each tick has six phases: snapshot, advertise, send, sense, apply, topology. A bubble that holds entities tells the leaves that touch its own where they are and how far they sense (advertise); each of those leaves answers with the entities that could be sensed from its own (send). The entities of a bubble then sense their own bubble and the ghosts it received, so an entity near a leaf face senses across the face. Ghosts last for one tick; nothing expires them by a clock.

One refinement level only: a child of a split can hold more than 330 entities (a group of 120 prey beside scattered prey and predators can) but is not split again. The page shows such a bubble as `AT_CAP`, not as needing a split. A base cell is never shown as needing a merge, because only the 8 children of a split can collapse.

The visualization is a web page served by `MultiBubbleVisualizationServer` over WebSocket. It is not a JavaFX window. The simulation ticks every 50 ms (20 TPS) on one scheduler thread; the demo does not use PrimeMover.

**Sources**: `simulation/src/main/java/com/hellblazer/luciferase/simulation/viz/PredatorPreyGridDemo.java` (launcher and web server wiring), `PredatorPreyGridSimulation.java` (simulation), page in `simulation/src/main/resources/web/predator-prey-grid.{html,js}`.

---

## Running the demo

```bash
cd simulation
mvn exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo" \
  -Dexec.args="7081"
```

The port is the first argument, else the `predatorprey.port` system property, else 7081. `-Dpredatorprey.runSeconds=90` stops the demo after 90 s; without it the demo runs until you stop it with Ctrl+C. Open `http://localhost:7081/predator-prey-grid.html`.

From an IDE or Maven test runner, `PredatorPreyGridWebDemo` (a JUnit class in the test tree) starts the same demo: `mvn test -pl simulation -Dtest=PredatorPreyGridWebDemo`.

The log prints a `PPDEMO` line every 100 ticks with the entity total seen by the accountant, by the bubbles and as distinct ids, the validation result, and the split and collapse counts. The three totals stay equal.

---

## What the page shows

Each bubble is drawn as its tetrahedron, coloured by the state the demo reports for it (`NORMAL`, `APPROACHING_SPLIT`, `NEEDS_SPLIT`, `AT_CAP`, `APPROACHING_MERGE`, `NEEDS_MERGE`). A split flashes the source bubble white; a collapse flashes the 8 child bubbles orange; the new outlines replace the old ones when the flash ends. The panel counts splits and collapses since the page loaded.

---

## Changing the demo

The world, the counts, the group shape and the thresholds are set when the demo starts, with `ppgrid.*` system properties. A bad value, or a `ppgrid.` name that is not in the table, stops the demo before it starts with a message that names the property and the value (exit status 2). The properties and their defaults are also in the class comment of `PredatorPreyGridDemo`.

```bash
cd simulation
mvn exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo" \
  -Dppgrid.world=512 -Dppgrid.prey=1000 -Dppgrid.predators=36
```

| Property | Default | Meaning |
|---|---|---|
| `ppgrid.world` | 1024 | edge of the world cube, a power of two; below 256 no cell can split (the clearance check refuses it) |
| `ppgrid.prey` | 1929 | prey in all, grouped and scattered |
| `ppgrid.predators` | 71 | predators, scattered uniformly |
| `ppgrid.groups` | 12 | groups of prey, 0 to 64 |
| `ppgrid.groupShare` | 0.7465 | fraction of the prey spawned in groups (the rest are scattered); each group gets the same whole number |
| `ppgrid.spread` | 0.05 | spread of a group along each axis, as a fraction of the world edge, above 0 and at most 0.1 |
| `ppgrid.split` | 330 | a leaf with more entities than this splits |
| `ppgrid.collapse` | 130 | 8 sibling leaves with fewer than this in total collapse; must be below `ppgrid.split` |
| `ppgrid.checkInterval` | 20 | ticks between topology checks |
| `ppgrid.minAge` | 300 | ticks a new leaf set cannot collapse and a collapsed leaf cannot split |
| `ppgrid.seed` | 42 | seed of every random source |

`PredatorPreyGridSimulation.Config.defaults()` holds the same defaults, and the refinement depth (1 level), which is not a property.

### Cost

The tick must fit the 50 ms period. With ghosts on, on the development machine (16 cores, a single-threaded tick, a load average near 11 from other work), the default's tick averages about 11 ms over its first 1,200 ticks (60 s), with a worst tick of 19 to 20 ms in two of three runs (32 ms in the third, a load spike). The tick that makes the first split takes 41 to 43 ms (the first topology change after a cold start) and the tick after it 17 to 19 ms; splits later in the run cost 14 to 18 ms in the first minute. Flocks tighten as a run goes on, so the cost climbs: about 14 ms per tick averaged over the first 3 minutes, 19 ms at minute 3, 23 ms at minute 5, and 27 to 31 ms at minute 10 (one tick of 47 ms was seen in a 12,000-tick run). A smaller world or more entities in the same groups costs more: at 512 the same 2,000 entities average 31 ms over 1,200 ticks, and at 256 about 60 ms. The tick cost goes with the number of neighbours an entity senses, which flocks raise by pulling together, so a count that fits in the first minute can miss later. The measurement test is `PredatorPreyGridExchangeMeasurementTest#measureTheDemoConfiguration` (tagged `performance`): it takes the same `ppgrid.*` properties plus `ppgrid.sizes` (entities in all), `ppgrid.ghosts` (`on`, `off` or `both`) and `ppgrid.ticks`, runs the demo's own spawn, and prints the mean tick, the worst tick, the first split and collapse, the cost of each 100 ticks and the cost of the tick that makes a split and the one after it. Run it alone on a quiet machine.

---

## Troubleshooting

- **Browser shows nothing**: check the port in the console log, and that the URL uses the same port.
- **Low frame rate**: the entity count and the number of bubbles set the load. The demo does not record performance figures.

---

**Document Version**: 3.0
**Last Updated**: 2026-12-18
