# Contributing to Luciferase

**Last Updated**: 2026-12-16

Thank you for your interest in contributing to Luciferase. This document provides guidelines and best practices for contributors.

## Table of Contents

- [Code Style](#code-style)
- [Testing Guidelines](#testing-guidelines)
- [Writing Time-Dependent Code](#writing-time-dependent-code)
- [Performance Testing](#performance-testing)
- [Pull Request Process](#pull-request-process)
- [Architecture Decisions](#architecture-decisions)

---

## Code Style

### Java Version

- Target: **Java 25**
- Use modern Java patterns: `var` for local variables, pattern matching, sealed types
- The FFM API (Foreign Function & Memory) is available. Its only use in main sources is `render/src/main/java/com/hellblazer/luciferase/esvo/gpu/GPUMemoryAccountant.java`.

### Naming Conventions

- **Classes**: PascalCase (`SpatialNodeImpl`, `Octree`)
- **Methods**: camelCase (`insert()`, `kNearestNeighbors()`)
- **Constants**: UPPER_SNAKE_CASE (`MAX_COORD`, `MAX_REFINEMENT_LEVEL`)
- **Packages**: lowercase (`com.hellblazer.luciferase.lucien.octree`)

### Logging

Use SLF4J for all logging:

```java
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MyClass {
    private static final Logger log = LoggerFactory.getLogger(MyClass.class);

    public void doWork() {
        log.debug("Processing entity with id={}", entityId);  // NOT {:.2f}
        log.info("Operation completed in {}ms", duration);
    }
}
```

**Important**: SLF4J uses `{}` placeholders, NOT Python-style format specifiers like `{:.2f}`.

### Concurrency

- **Prefer concurrent collections over `synchronized`**. `synchronized` appears in about 150 main-source lines (grep on 2026-12-16), so existing code is not a model to copy for new shared state.
- **ConcurrentSkipListMap**: For ordered concurrent access (used by `AbstractSpatialIndex`)
- **CopyOnWriteArrayList**: For thread-safe iteration
- **volatile**: For a field other threads read after another thread sets it. An injected `Clock` is a `final` field (see Standard Clock Injection Pattern); `volatile` with a setter is the exception described there
- **ObjectPools** (`lucien/internal`): Reuse of lists and sets on hot paths

---

## Testing Guidelines

### Test Organization

- **Unit tests**: Test single class in isolation
- **Integration tests**: Test component interactions
- **Performance tests**: JMH benchmarks with `-Pperformance` profile

### Test Configuration

- **Dynamic ports**: Always use random ports in tests to avoid conflicts
- **GPU tests**: Require `dangerouslyDisableSandbox: true` in IDE configuration
- **Test output**: Suppressed only in tests that use `TestOutputSuppressor` (lucien). Set `VERBOSE_TESTS=true` to show it. `VERBOSE_TESTS=1` does not enable it, because the flag is parsed with `Boolean.parseBoolean`.

### Writing Tests

```java
@Test
void testEntityInsertion() {
    // Arrange
    var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 10);
    var position = new Point3f(10, 20, 30);

    // Act
    octree.insert(position, (byte) 5, "entity1");

    // Assert
    var neighbors = octree.kNearestNeighbors(position, 1, Float.MAX_VALUE);
    assertEquals(1, neighbors.size());
}
```

### Flaky Tests

If you encounter a flaky test:

1. **Run in isolation**: `mvn test -Dtest=ClassName#methodName`
2. **Run repeatedly**: Check for timing/probabilistic issues
3. **If passes alone but fails under load** → timing issue

Use `@DisabledIfEnvironmentVariable` to disable flaky tests in CI while keeping them for local development:

```java
@DisabledIfEnvironmentVariable(
    named = "CI",
    matches = "true",
    disabledReason = "Flaky: probabilistic test with 30% packet loss"
)
@Test
void testFailureRecovery() {
    // Test runs locally for development
    // Skips in CI to prevent probabilistic failures
}
```

**When to use**:
- Probabilistic tests (packet loss simulation, random failures)
- Timing-sensitive tests (race conditions, timeout windows)
- Resource-constrained tests (tests that fail under CI load)

---

## Writing Time-Dependent Code

**CRITICAL RULE**: Never use `System.currentTimeMillis()` or `System.nanoTime()` directly in production code.

### Standard Clock Injection Pattern

For regular classes (non-record, non-static):

```java
import com.hellblazer.luciferase.common.time.Clock;

public class MyService {
    private final Clock clock;

    public MyService() {
        this(Clock.system());
    }

    public MyService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    public void doWork() {
        long now = clock.currentTimeMillis();  // Instead of System.currentTimeMillis()
        long nanos = clock.nanoTime();         // Instead of System.nanoTime()
        // ... business logic
    }
}
```

**Why a constructor overload?** The `final` field needs no `volatile`, the clock is never unset, and the existing constructor keeps its signature, so existing callers do not change.

**When a setter instead?** Only where a class hierarchy cannot take the clock in a constructor (`AbstractOptimizationPipeline`): use `private volatile Clock clock = Clock.system();` with `setClock(Clock)`, and read the field once into a local for each timed interval. `DAGBuilder.withClock` is the builder form. Existing setter-style classes keep their setter.

### Record Classes

Records cannot hold a mutable `Clock` field. `VonMessageFactory` is not in the tree. The working pattern is the one in `simulation/src/main/java/com/hellblazer/luciferase/simulation/von/MigrationProtocolMessages.java`: the record carries a `timestamp` component, and an overloaded constructor takes a `Clock` to supply it.

```java
public record PrepareRequest(UUID transactionId, String entityId, long timestamp) {

    public PrepareRequest(UUID transactionId, String entityId, Clock clock) {
        this(transactionId, entityId, clock.currentTimeMillis());
    }
}
```

The real `PrepareRequest` in `MigrationProtocolMessages` has more components. The shape above is the pattern, not a copy of it.

### Test Clock Usage

There is one `TestClock`, `com.hellblazer.luciferase.common.time.TestClock`, in the `common` test-jar (`common/src/test/java/com/hellblazer/luciferase/common/time/TestClock.java`). A module uses it by adding `common` with `<type>test-jar</type>` and `<scope>test</scope>` to its test dependencies. It has one constructor, `TestClock(long)`, which takes the start time in milliseconds (there is no wall-clock constructor), and `advance(long)`, `setTime(long)`, `advanceNanos(long)` and `setNanos(long)`.

```java
@Test
void testTimeBasedBehavior() {
    // Setup deterministic clock
    var testClock = new TestClock(1000L);

    var service = new MyService(testClock);

    // Execute behavior at T=1000ms
    service.doWork();

    // Advance time by 500ms
    testClock.advance(500);

    // Execute behavior at T=1500ms
    service.doWork();
}
```

### Benefits of Clock Injection

- **Reproducible tests**: Control time progression explicitly
- **Time-travel debugging**: Set arbitrary time points for test scenarios
- **Eliminate flakiness**: Remove timing-dependent test failures
- **Consistent CI results**: Tests behave identically across all environments

**See**: [simulation/doc/H3_DETERMINISM_EPIC.md](simulation/doc/H3_DETERMINISM_EPIC.md) for complete architecture and patterns.

---

## Performance Testing

### Running Benchmarks

```bash
# Run the performance-tagged classes, except performance-long (about 8 minutes on 16 cores; some fail today)
mvn clean test -Pperformance

# Run the multi-hour performance-long classes
mvn test -Pperformance-long

# Run specific benchmark (a tagged class runs by name, with no profile)
mvn test -pl lucien -Dtest=OctreeVsTetreeVsPrismBenchmark

# Full workflow for lucien: the performance group (failures do not stop the build), then the
# OctreeVsTetreeVsPrismBenchmark alone, then lucien/target/performance-output/performance-data.csv.
# It rewrites lucien/doc/PERFORMANCE_METRICS_MASTER.md only with -Dperformance.docs.skip=false.
mvn clean verify -pl lucien -Pperformance-full
```

### Important Performance Notes

- **Disable assertions**: Java assertions add overhead to benchmarks
- **Warm-up iterations**: JMH handles warm-up automatically
- **Multiple runs**: Performance varies by hardware, run multiple times
- **CI environment**: CI hardware differs from development machines

### Benchmark Guidelines

```java
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Benchmark)
@Fork(value = 1, jvmArgs = {"-Xms4G", "-Xmx4G"})
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 5)
public class MyBenchmark {

    @Benchmark
    public void testInsertion(BenchmarkState state) {
        state.octree.insert(state.position, (byte)5, "entity");
    }
}
```

**See**: [lucien/doc/PERFORMANCE_METRICS_MASTER.md](lucien/doc/PERFORMANCE_METRICS_MASTER.md) for standardized benchmarking process.

---

## Pull Request Process

### Before Submitting

1. **Run full test suite**: `mvn clean install`
2. **Check code style**: Follow project conventions
3. **Add tests**: All new functionality requires tests
4. **Update documentation**: README, CLAUDE.md, module docs as needed
5. **Performance impact**: Run benchmarks if changes affect hot paths

### Test Floors

CI compares the tests each module executes (tests minus skipped, summed over the CI test jobs) with its floor in `.github/test-floors.json`. A module below its floor always fails: deleting, renaming out of the surefire includes, `@Disabled`, or tagging tests can lower a count. A module above its floor fails when your PR changes test sources, a `pom.xml` or `.github/workflows/maven.yml`: raise the floor in the same PR when you add tests, to the count in the run's table. On a push to `main`, or on a PR that touches none of those files, a count above the floor is only a warning.

A PR that lowers or removes a floor must name the bead that justifies it (`Luciferase-<id>`) in the PR title or description, and in the commit message. CI compares the file with the base branch's and fails without the id. Edit the description, then push a commit, because a re-run reuses the old event payload. A count above the floor on a PR where you added no tests means main's floor moved: rebase and take the count from the run. A merge conflict in the floors file is resolved the same way. A module below its floor by one on a render GL test is a known race (Luciferase-8znoq.77); re-run the job. A failing module is reported with the test classes that have no report and the test sources your PR removed. `scripts/check_ci_coverage.py` has its own minimums (modules, batches, simulation test files) that a module change can also touch. See `TEST_FRAMEWORK_GUIDE.md`, "Executed-Test Floors".

### PR Description Template

```markdown
## Summary
Brief description of changes

## Motivation
Why is this change needed?

## Changes
- List of specific changes
- Breaking changes (if any)

## Testing
- Tests added/modified
- Performance impact (if applicable)

## Documentation
- Documentation updated
- Architecture decisions documented

## Related Issues
- Fixes #123
- Related to #456
```

### Review Process

- At least one approval required
- CI must pass (GitHub Actions)
- Performance benchmarks reviewed for significant changes
- Architecture decisions documented in relevant .md files

---

## Design Review Gate

**IMPORTANT**: Significant architectural changes require design review before implementation.

### When Design Review is Required

- **Phase X Day 1 Work**: Any new phase/epic implementation
- **New Abstractions**: Adding >100 LOC or new design patterns
- **Major Refactoring**: Changes affecting >5 files or >500 LOC
- **API Changes**: Modifications to public APIs or module boundaries

### Process

1. **Before Implementation**: Create design review document from template
2. **Get Approval**: Run plan-auditor agent for architectural validation
3. **Document Decision**: Create ADR if introducing new patterns
4. **Implement**: Reference design review in commits

### Enforcement

- The pre-push hook (`git-hooks/pre-push`) runs the bd pre-push hooks and the full `mvn test`, which takes about 12 minutes. It does not check for a design review.
- Nothing in `.github/workflows`, `git-hooks` or `scripts` checks this gate.

No `DESIGN_REVIEW_PROCESS.md` exists in the repository. The `.pm/` directory holds agent working state, and its `reviews/` subdirectory is absent.


---

## Architecture Decisions

### When to Document

Document architecture decisions when:
- Introducing new patterns or abstractions
- Making trade-offs between alternatives
- Establishing project-wide conventions
- Implementing complex algorithms

### Where to Document

- **lucien/doc/**: Spatial indexing architecture
- **simulation/doc/**: Distributed simulation architecture
- **render/doc/**: Rendering and ESVO architecture
- **Root docs/**: Project-wide decisions (README.md, CLAUDE.md)

### Decision Documentation Format

```markdown
## Decision: [Title]

**Date**: YYYY-MM-DD
**Status**: [Accepted | Superseded | Deprecated]
**Context**: Background and problem statement
**Decision**: What was decided and why
**Consequences**: Trade-offs and implications
**Alternatives Considered**: Other options and why rejected
```

---

## Key Architectural Principles

### Spatial Indexing

- **Generic design**: `AbstractSpatialIndex<Key extends SpatialKey<Key>, ID, Content>`
- **Type-safe keys**: `MortonKey` for Octree, `TetreeKey` for Tetree
- **Thread-safety**: ConcurrentSkipListMap for concurrent access
- **Multi-entity support**: Multiple entities per spatial location

### Distributed Simulation

- **Deterministic testing**: Clock interface for reproducible scenarios
- **Entity migration**: 2PC protocol for reliable cross-bubble migration
- **Ghost layer**: Boundary synchronization using Lucien's GhostBoundaryDetector / GhostCoordinator
- **Bucket scheduler**: Time-based coordination for distributed animation

### Performance Optimization

- **Memory efficiency**: FFM API for native memory management
- **Object pooling**: Reduce GC pressure for hot paths (`ObjectPools`)
- **SIMD operations**: The `lucien/simd` package holds the one SIMD-accelerated geometry class

---

## Questions or Issues?

- **Documentation**: Check [lucien/doc/LUCIEN_ARCHITECTURE.md](lucien/doc/LUCIEN_ARCHITECTURE.md)
- **Simulation**: Check [simulation/doc/ARCHITECTURE_DISTRIBUTED.md](simulation/doc/ARCHITECTURE_DISTRIBUTED.md)
- **Issues**: Open a GitHub issue with detailed description
- **Contact**: hal.hildebrand@gmail.com

---

## License

All contributions are licensed under AGPL v3.0. By submitting a pull request, you agree to license your contribution under the same terms.

---

**Thank you for contributing to Luciferase!**
