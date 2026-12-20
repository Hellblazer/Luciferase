# Predator-Prey Grid Demo (Single Process)

**Purpose**: Single-process predator-prey animation on a bubble grid whose bubbles split and collapse as herds move, shown in a browser

**Last Updated**: 2026-12-18

---

## Overview

`PredatorPreyGridDemo` runs in one JVM. `PredatorPreyGridSimulation` builds a `TetreeBubbleGrid` partition of one cube (`createOneCubeBubbles(worldSize, 10)`): the six Kuhn tetrahedra of the cube `[0,worldSize]^3`. The world size is a setting, `Config.worldSize`, and must be the cube edge of a Tetree level (256, 512, 1024, and so on); any other value is refused. With the demo's behaviours (largest sensing radius R_max 45) the world must also be at least 128: the clearance of a leaf (its cube edge over the square root of 3) must exceed R_max, and a smaller world makes the `PredatorPreyGridSimulation` constructor fail with R_max and the clearance in the message. A leaf is also never split when its children's clearance would not exceed 45; at 512 one refinement level (children of edge 256, clearance 147.8) is fine. The demo's default is 512, which gives 6 level-12 cells that fill the world exactly. The page reads the world size from the server's bubble messages. The demo spawns 1120 entities: three herds of 260 prey, 300 scattered prey and 40 predators. Positions are raw Tetree coordinates; nothing is scaled.

Entity ownership is the grid's router: after every move, `TetreeBubbleGrid.resolveLeafKey` returns the deepest leaf bubble that contains the entity's position, and the entity migrates there through `EntityAccountant.moveBetweenBubbles`.

Topology changes go through `TopologyExecutor.execute`, checked once a second:

- A bubble with more than 150 entities gets a `SplitProposal` and is replaced by its 8 Bey children. A cell is refined one level at most.
- Eight sibling leaves with fewer than 60 entities in total get a `CollapseProposal` and are replaced by their parent. A new leaf set cannot collapse for 15 s after its split, and a collapsed parent cannot split for 15 s.
- The demo never sends a `MergeProposal`. An arbitrary two-bubble merge is rejected by design (RDR-018); `CollapseProposal` is the merge.

Each herd is spawned inside one cell, so the three herd cells split at about 1 s. A herd then steers toward a waypoint that changes every 20 s: it fills a cell, the cell splits, the herd moves on and the children collapse. There are 12 waypoints spread over the six cells of the world. With seed 42 the next split comes at about 23 s (tick 460), after the first waypoint change, and the first collapse at about 24 s (tick 480). (Before ghosts went live these were tick 480 and tick 500; an entity now senses across a leaf face, so the herds move differently.)

Each tick has six phases: snapshot, advertise, send, sense, apply, topology. A bubble that holds entities tells the leaves that touch its own where they are and how far they sense (advertise); each of those leaves answers with the entities that could be sensed from its own (send). The entities of a bubble then sense their own bubble and the ghosts it received, so an entity near a leaf face senses across the face. Ghosts last for one tick; nothing expires them by a clock.

One refinement level only: a child of a split can hold more than 150 entities (a herd of 260 often leaves one child over the threshold) but is not split again. The page shows such a bubble as `AT_CAP`, not as needing a split. A base cell is never shown as needing a merge, because only the 8 children of a split can collapse.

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

`PredatorPreyGridSimulation.Config.defaults()` holds the seed, world size (512; a Tetree level's cube edge), herd count (1 to 12) and size, scattered prey, predators, split threshold (150), collapse threshold (60), topology check interval (20 ticks), minimum leaf age (300 ticks), refinement depth (1 level) and herd hop interval (400 ticks).

---

## Troubleshooting

- **Browser shows nothing**: check the port in the console log, and that the URL uses the same port.
- **Low frame rate**: the entity count and the number of bubbles set the load. The demo does not record performance figures.

---

**Document Version**: 3.0
**Last Updated**: 2026-12-18
