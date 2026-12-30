# PrimeMover 1.0.6 Upgrade Guide

The project is on Prime-Mover 1.1.0 now. This page is the record of the move to 1.0.6; current notes are in the "Prime-Mover 1.1.0" section of `CLAUDE.md`.

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

This guide records the move to PrimeMover 1.0.6 and the PrimeMover API as the repository uses it at HEAD. The version is set in the root `pom.xml`. The API names below were checked against the 1.0.6 jars in the local Maven repository (`javap`) and against the imports in `simulation/` and other modules.

---

## Version and Artifacts

Root `pom.xml`:

```xml
<prime-mover.version>1.0.6</prime-mover.version>
```

The root `dependencyManagement` pins three artifacts to that property:

| Group | Artifact | Used for |
|-------|----------|----------|
| `com.hellblazer.primeMover` | `api` | `Kronos`, annotations, `Controller` |
| `com.hellblazer.primeMover` | `runtime` | `Kairos`, `SimulationController`, `RealTimeController` |
| `com.hellblazer.primeMover` | `primemover-maven-plugin` | build-time bytecode transformation |

Only `simulation/pom.xml` declares the plugin execution. It binds the `transform` goal to `process-classes`. The plugin jar also provides `transform-test`, which no module in this repository uses.

The artifacts resolve from `https://maven.pkg.github.com/Hellblazer/Prime-Mover`, which is listed in the root repositories after Maven Central.

---

## API in Use

### Simulation clock and entry points

Used in this repository (call sites counted 2026-12-16 by grep):

| Name | Package | Call sites |
|------|---------|------------|
| `Kronos.sleep(long)` | `com.hellblazer.primeMover.api` | 19 |
| `Kairos.setController(Controller)` | `com.hellblazer.primeMover.runtime` | 13 |

Present in 1.0.6 but not called in this repository:

| Name | Package | Notes |
|------|---------|-------|
| `Kronos.blockingSleep(long)` | `com.hellblazer.primeMover.api` | 0 call sites |
| `Kronos.setController(Controller)` | `com.hellblazer.primeMover.api` | 0 call sites. The usage examples in this guide show it. |

### Annotations

`@Entity`, `@Blocking` and `@NonEvent` are in `com.hellblazer.primeMover.annotations`. Counted on 2026-12-16 by grep for the annotation: `@Entity` on 11 Java files, `@NonEvent` on 5, and `@Blocking` on none.

### Controllers

Both controllers are in the `com.hellblazer.primeMover.controllers` package.

Used in this repository:

| Class | Constructor | Methods with call sites |
|-------|-------------|-------------------------|
| `RealTimeController` | `RealTimeController(String name)` | `start()` (in `CrossProcessMigration`, `SimulationBubble`, `VolumeAnimator` and the example nodes); `start(long)` (in `BucketScheduler`); `stop()` (in `CrossProcessMigration`, `SimulationBubble`, `VolumeAnimator` and `TwoNodeExample`); `post(EventImpl)` (overridden in `CrossProcessMigration`); `getTotalEvents()` (in `BucketScheduler`, `CrossProcessMigration`, `SimulationBubble`, `VolumeAnimator` and `TwoNodeExample`); `getCurrentTime()` (in `BucketScheduler` and `ControllerTime`) and `setCurrentTime(long)` (in `ControllerTime`); `getSimulationEnd()` (in `VolumeAnimatorCloseTest` only) |

Present in 1.0.6 but not called in this repository:

| Class | Methods |
|-------|---------|
| `RealTimeController` | `getSimulationStart()`, `getSpectrum()`, `setTrackSpectrum(boolean)`, protected `eventLoop()` |
| `SimulationController` | `SimulationController()`, `eventLoop()` (public, throws `SimulationException`), `setCurrentTime(long)`, `getTotalEvents()`, `getSpectrum()`. The repository has no reference to this class. |

A `RealTimeController` that has been stopped should not be started again. In 1.0.6, `stop()` interrupts the event thread without joining it, so a quick `start()` can keep the old thread, which then fails its next event and can leave the controller running two events at once (`EventChain`'s javadoc has the details).

`RealTimeController` has no no-argument constructor. Its `eventLoop()` is protected, so event loops are driven through `start()` or through a `SimulationController`.

`setTrackEventSources(boolean)` is inherited from `Devi` and is available on both controllers.

The repository also has its own class named `RealTimeController` in `com.hellblazer.luciferase.simulation.bubble`, with `(UUID, String)` and `(UUID, String, int)` constructors. It is not the PrimeMover class. Its imports decide which one a file uses.

---

## Usage Examples

Simulation time advances through `Kronos.sleep`:

```java
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Kronos;

@Entity
public class SimulationEntity {
    public void operation() {
        Kronos.sleep(100);  // advances simulation time by 100 units
        blockingOperation();
    }

    public String blockingOperation() {
        return "result";
    }
}
```

A deterministic test drives a `SimulationController` directly:

```java
var controller = new SimulationController();
Kronos.setController(controller);
controller.setCurrentTime(0);

new SimulationEntity().operation();

controller.eventLoop();
assertEquals(expectedEvents, controller.getTotalEvents());
```

A wall-clock run uses a named `RealTimeController`:

```java
var controller = new RealTimeController("CrossProcessMigration");
Kronos.setController(controller);
controller.start();
```

`RealTimeController` is the controller that `CrossProcessMigration` and `VolumeAnimator` create in `simulation/src/main`.

---

## Clock Injection in Production Code

Production code takes time from `com.hellblazer.luciferase.common.time.Clock`, not from PrimeMover and not from `System.currentTimeMillis()`. `Clock.system()` and `Clock.fixed(long)` are static factories on that interface. Tests use `TestClock` (`com.hellblazer.luciferase.common.time.TestClock`, in the `common` test-jar), with `TestClock(long)`, `advance(long)` and `setTime(long)`.

---

## Maven Plugin Behavior

The `transform` goal rewrites `@Entity` classes at `process-classes`. Run the phase explicitly when you need the transformed classes, for example when running a demo:

```bash
mvn process-classes exec:java -pl simulation -Dexec.mainClass=ClassName
```

---

## What Changed in 1.0.6

The 1.0.6 release notes are on the Prime-Mover GitHub releases page. They are not in this repository, and the 1.0.6 jars in the local Maven cache do not include them. The notes described clock drift fixes, virtual time changes in `RealTimeController`, ClassFile API transformation changes and exception propagation in event evaluation. This repository does not have a test that checks those changes directly, apart from `simulation/src/test/java/.../distributed/integration/InjectableClockTest.java`, which exists but whose current result is not recorded here.

---

## Verification

```bash
mvn -pl simulation -Pci-batch-4 test          # distributed and Delos tests, as CI runs them
mvn -pl simulation -Dtest=InjectableClockTest test
```

For the CI batch layout, see `docs/MAVEN_PARALLEL_CI_OPTIMIZATION.md`.

---

## Related Documentation

- `simulation/README.md`
- `simulation/doc/H3_DETERMINISM_EPIC.md`: deterministic testing patterns and the Clock injection design
- `CLAUDE.md` (repository root): development patterns that use PrimeMover

---

## Version History

| Version | Date | Notes |
|---------|------|-------|
| 1.0.6 | January 2026 | Version in root `pom.xml` until the move to 1.1.0 |
| 1.0.5 | December 2025 | Previous version |
