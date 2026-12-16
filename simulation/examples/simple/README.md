# Simple Local Demo (Single Process)

**Purpose**: Single-process predator-prey animation with a browser visualization

**Last Updated**: 2026-12-16

---

## Overview

`PredatorPreyGridDemo` runs in one JVM. It creates a grid of 64 `EnhancedBubble` cells (4 x 4 x 4 on a `TetreeBubbleGrid`), places 1800 prey and 10 predators in them, and advances the simulation with PrimeMover's `RealTimeController` at 50 ms per tick (20 TPS). No network channel is used between the bubbles.

The visualization is a web page served by `MultiBubbleVisualizationServer` over WebSocket. It is not a JavaFX window.

**Source**: `simulation/src/main/java/com/hellblazer/luciferase/simulation/viz/PredatorPreyGridDemo.java`

---

## Running the demo

```bash
cd simulation
mvn process-classes exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo" \
  -Dexec.args="7081"
```

The port argument is optional; it defaults to 7081. Then open `http://localhost:7081/predator-prey-grid.html` (the page is `src/main/resources/web/predator-prey-grid.html`).

The `process-classes` phase is required. PrimeMover transforms `@Entity` classes in that phase, and `mvn exec:java` alone fails with a "should have been rewritten" error.

Stop it with Ctrl+C.

---

## What the demo exercises

- **Spatial indexing**: each `EnhancedBubble` holds its entities in a Tetree index. The grid is a `TetreeBubbleGrid`.
- **Behavior**: `PreyBehavior` and `PackHuntingBehavior` (in `behavior/`) compute the entity updates.
- **Simulation loop**: `SimulationEntity` is a `@Entity` that calls `Kronos.sleep(TICK_INTERVAL_NS)` each tick.
- **Accounting**: `EntityAccountant` (`distributed/integration/`) checks entity counts.
- **Visualization**: bubble bounds and entity positions are sent to the browser through `MultiBubbleVisualizationServer`.

---

## Changing the demo

Constants at the top of `PredatorPreyGridDemo.java`:

- `PREY_COUNT` (1800) and `PREDATOR_COUNT` (10); `TOTAL_ENTITIES` is their sum.
- `TICK_INTERVAL_NS` (50 ms).

The grid is built in `createSpatialGrid(bubbleGrid, 4, 50f, 10)`: grid size 4, cell size 50, target frame time 10 ms.

The class Javadoc gives a 2 x 2 x 2 grid with 900 prey and 100 predators. The constants in the code are the values the example uses.

---

## Troubleshooting

- **Transformation error**: use `process-classes`, not `compile`.
- **Browser shows nothing**: check the port in the console log, and that the URL uses the same port.
- **Low frame rate**: the grid and entity counts set the load. The demo does not record performance figures.

---

**Document Version**: 2.0
**Last Updated**: 2026-12-16
