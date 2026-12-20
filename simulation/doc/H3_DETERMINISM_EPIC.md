# H3 Determinism Epic

**Last Updated**: 2026-12-16
**Status**: Complete for the components listed below
**Epic ID**: H3
**Scope**: Clock injection and deterministic test support in the `simulation` module

---

## Overview

The H3 epic moved time queries in the simulation module behind the `Clock` interface, so that tests can control time and run without wall-clock dependence. Production classes default to `Clock.system()`. Tests replace the clock with `TestClock` or with `Clock.fixed(...)`.

---

## Documentation index

### Clock design

**[ADR_002_CLOCK_FIXED_NANOTIME.md](ADR_002_CLOCK_FIXED_NANOTIME.md)** records the design of `Clock.fixed()`. Its description of `nanoTime()` predates the current code; see [Key decisions](#key-decisions).

**[ARCHITECTURE_DISTRIBUTED.md](ARCHITECTURE_DISTRIBUTED.md)** describes where the clock is used in the bubble runtime and the migration and ghost layers.

### Testing

**[TESTING_PATTERNS.md](TESTING_PATTERNS.md)** covers test patterns with the clock, `TestClock` usage and flaky-test diagnosis.

**[TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md)** (repository root) is the project-wide test reference, including the flaky-test policy in its "Flaky Test Handling" section.

### Source

- `common/src/main/java/com/hellblazer/luciferase/common/time/Clock.java`: the `Clock` interface, `Clock.system()` and `Clock.fixed(long)`.
- `common/src/test/java/com/hellblazer/luciferase/common/time/TestClock.java`: the test clock (test source, shared through the `common` test-jar).

---

## Quick start

### Production code

Inject a `Clock` and default it to the system clock:

```java
public class MyService {
    private volatile Clock clock = Clock.system();

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    public void doWork() {
        long now = clock.currentTimeMillis();  // Not System.currentTimeMillis()
    }
}
```

### Tests

Use `TestClock` when time must advance:

```java
@Test
void testTimeAdvancement() {
    var clock = new TestClock(1000L);
    var service = new MyService();
    service.setClock(clock);

    service.doWork();    // t = 1000 ms

    clock.advance(500);
    service.doWork();    // t = 1500 ms
}
```

`TestClock` has one constructor, `TestClock(long)`, which takes the start time in milliseconds.

---

## Key decisions

### `Clock.fixed()` and `nanoTime()`

`Clock.fixed(long)` returns a constant `currentTimeMillis()`. Its `nanoTime()` throws `UnsupportedOperationException`, with a message that points to `TestClock`. This is the behavior in `Clock.java` at HEAD. ADR-002 describes an earlier version in which `nanoTime()` returned a constant. That ADR is a dated record and has not been changed.

Code that measures elapsed time must use a `TestClock` or the system clock, not a fixed clock.

---

## Migration status

The components that take a `Clock` in the simulation module, checked on 2026-12-16:

- `bubble/RealTimeController.java` (and `lifecycle/RealTimeControllerAdapter.java`)
- `von/MessageFactory.java`, which stamps protocol messages
- `von/transport/SocketTransport.java`
- `distributed/migration/CrossProcessMigration.java` (`setClock`)
- `distributed/migration/IdempotencyStore.java` and `ghost/GhostStateManager.java` (`setClock`, default `Clock.system()`)

Tests that check the clock injection include `InjectableClockTest` and the `RealTimeController*` clock tests in the `simulation` test tree.

---

## Benefits

- Tests that depend on time can run with a fixed sequence of times.
- Production behavior is unchanged: `Clock.system()` delegates to `System.currentTimeMillis()` and `System.nanoTime()`.

---

## Related beads

- Luciferase-d15x (BUG-003): `Clock.fixed()` `nanoTime()` behavior.

---

## See also

- [DISABLED_TESTS_POLICY.md](DISABLED_TESTS_POLICY.md): the module's list of disabled tests.
- [GHOST_LAYER_CONSOLIDATION.md](GHOST_LAYER_CONSOLIDATION.md): ghost layer implementation details.
