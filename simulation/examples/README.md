# Luciferase Examples

**Purpose**: Runnable examples for the simulation module, from one process to a multi-process setup

**Last Updated**: 2026-12-18

---

## Overview

| Example | Processes | Status | Start here |
|---------|-----------|--------|------------|
| Predator-prey grid (browser view) | 1 | Runs. Serves a web page on port 7081 (`predatorprey.port`). Bubbles split and collapse live | [simple/README.md](simple/README.md) |
| TwoNode migration | 2 | Runs. Its test is skipped when `CI=true` | [distributed/README.md](distributed/README.md) |
| MultiNode topology | 3-5 | Not implemented. No source file exists | [distributed/README.md](distributed/README.md#multinodeexample-3-5-processes-not-implemented) |
| Docker Compose stack | 2 plus monitoring | Files exist; does not run end to end | [docker/README.md](docker/README.md) |

Requirements: Java 25 (`java.target.version` in the root `pom.xml`), Maven 3.9.1 or later. Docker is needed only for the Docker files.

---

## Build

```bash
cd /path/to/Luciferase
mvn clean install -DskipTests
```

Run the TwoNode commands with `process-classes` before `exec:java`. PrimeMover transforms `@Entity` classes in that phase, and `mvn compile exec:java` fails with a "should have been rewritten" error. The predator-prey demo has no `@Entity` class and does not need it.

---

## Examples

### 1. Predator-prey grid (single process)

```bash
cd simulation
mvn exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo" \
  -Dexec.args="7081"
```

Open `http://localhost:7081/predator-prey-grid.html`. The demo starts with 6 bubbles (the six tetrahedra that fill the world `[0,1024]^3`) (with the demo's behaviours, largest sensing radius 45, the world must be at least 128: a smaller one fails in the `PredatorPreyGridSimulation` constructor with both numbers) and 2,000 entities: 12 loose groups of prey, scattered prey and 71 predators. A bubble holding more than 330 entities splits into 8 child bubbles; 8 sibling bubbles holding fewer than 130 entities in total collapse back into their parent. The groups crowd a few cells (three splits at about 1 s) and then flock freely, with no waypoints, so collapses and new splits follow as they drift, the first collapse at about 39 s. The world, the counts, the group shape and the thresholds are set with `-Dppgrid.*` system properties. The page is a WebSocket view, not a JavaFX window. Details in [simple/README.md](simple/README.md).

### 2. TwoNode migration (two processes)

Test:

```bash
mvn test -Dtest=TwoNodeExampleTest -pl simulation
```

Manual, in two terminals (start both; each waits for its peer):

```bash
cd simulation
mvn process-classes exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.TwoNodeExample" \
  -Dexec.args="Node1 9000 9001"

mvn process-classes exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.TwoNodeExample" \
  -Dexec.args="Node2 9001 9000"
```

Node 1 spawns 50 entities in x 0-50; entities that cross x = 50 move to Node 2 over gRPC. Details in [distributed/README.md](distributed/README.md).

### 3. MultiNode topology (not implemented)

No `MultiNodeExample.java` exists. The planned design is in `distributed/README.md`, marked as planned.

### 4. Docker Compose (not working end to end)

`docker/` holds a Dockerfile, a compose file for two nodes with Prometheus, Grafana and Jaeger, and configuration. The Dockerfile's build stage copies directories that do not exist, and the code does not read the environment variables the compose file sets. The gaps are listed in [docker/README.md](docker/README.md).

---

## Common issues

- **Build fails**: run `mvn clean install -DskipTests` from the repository root, and check `java --version` reports 25.
- **Port in use**: pass different ports in `-Dexec.args` to both nodes. Ports are not dynamic when you run the example by hand; the test picks its own.
- **`should have been rewritten`**: you ran `compile` instead of `process-classes`.

---

## Documentation

- Architecture: `simulation/doc/ARCHITECTURE_DISTRIBUTED.md`
- Performance: `simulation/doc/PERFORMANCE_DISTRIBUTED.md`
- Test practices: `simulation/doc/TESTING_PATTERNS.md`
- Test framework guide: `TEST_FRAMEWORK_GUIDE.md` (repository root)
- Multi-process integration tests: `simulation/src/integration-test/java/com/hellblazer/luciferase/simulation/integration/multiprocess/README.md`
- Deployment: [DEPLOYMENT_GUIDE.md](DEPLOYMENT_GUIDE.md)

---

## Directory structure

```
examples/
├── README.md              this file
├── DEPLOYMENT_GUIDE.md    TwoNode startup, configuration, security notes, Docker
├── simple/README.md       predator-prey grid demo
├── distributed/README.md  TwoNode example and the planned MultiNode example
└── docker/                Dockerfile, compose file, Prometheus/Grafana/Jaeger config
```

Java sources for the examples are in `simulation/src/main/java/.../viz/PredatorPreyGridDemo.java` (launcher), `.../viz/PredatorPreyGridSimulation.java` (simulation) and `simulation/src/main/java/.../examples/TwoNodeExample.java`.
