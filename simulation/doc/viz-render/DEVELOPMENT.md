# Development Guide

**Version:** 1.0.0
**Last Updated**: 2026-12-20

## Overview

This guide covers the source layout, how to run the rendering server tests, the test patterns the existing tests use, and how to add configuration or components. For the design, see [ARCHITECTURE.md](ARCHITECTURE.md).

## Project layout

Paths are relative to `simulation/`.

```
src/main/java/com/hellblazer/luciferase/simulation/viz/
  EntityVisualizationServer.java        # separate viz servers; not part of render/
  MultiBubbleVisualizationServer.java
  BubbleBoundsServer.java
  PredatorPreyGridDemo.java             # predator/prey web demo launcher
  PredatorPreyGridSimulation.java       # its simulation: partition grid, live splits and collapses
  dto/BubbleBoundsDTO.java
  render/                               # rendering server (38 files, plus protocol/)
    RenderingServer.java                # entry point; wires components in start()
    RenderingServerConfig.java          # top-level config record and factories
    SecurityConfig.java, CacheConfig.java, BuildConfig.java,
    StreamingConfig.java, PerformanceConfig.java, UpstreamConfig.java
    RegionStreamer.java                 # WebSocket sessions and streaming loop
    ViewportTracker.java                # per-client viewport and frustum culling
    ClientViewport.java, ViewportDiff.java, VisibleRegion.java
    RegionCache.java                    # pinned map and Caffeine tier
    RegionBuilder.java                  # CPU ESVO and ESVT builds
    AdaptiveRegionManager.java          # entities and region state
    EntityStreamConsumer.java           # upstream WebSocket client
    EntityPosition.java, RegionId.java, RegionBounds.java
    SerializationUtils.java             # GZIP and ESVO/ESVT payload serialization
    ByteBufferPool.java                 # buffer pool for frame encoding
    RateLimiter.java, ClientRateLimiter.java, AuthAttemptRateLimiter.java,
    RateLimitExceededException.java
    protocol/                           # BinaryFrameCodec, ProtocolConstants,
                                        # ClientMessage, ServerMessage
    # Present but not constructed by the live path (see ARCHITECTURE.md):
    StreamingSession.java, StreamingCycle.java, StreamingCache.java,
    SubscriptionManager.java, Transport.java, InProcessTransport.java,
    SpatialIndexFacade.java, OctreeSpatialIndexFacade.java,
    TetreeSpatialIndexFacade.java, DirtyTracker.java, BuildQueue.java

src/test/java/com/hellblazer/luciferase/simulation/viz/render/
  (47 Java files as of 2026-12-16, including protocol/ and shared fixtures)

doc/viz-render/
  README.md, ARCHITECTURE.md, API.md, SECURITY.md, PERFORMANCE.md,
  CONFIGURATION.md, DEVELOPMENT.md
```

## Running tests

Run these from the repository root.

```bash
# One test class
mvn test -pl simulation -Dtest=RegionStreamerTest

# One test class, without surefire reruns (faster local iteration)
mvn test -pl simulation -Dtest=RegionStreamerTest -Dsurefire.rerunFailingTestsCount=0

# Whole module
mvn test -pl simulation

# A benchmark-style class (untagged; -Dtest alone selects it)
mvn test -pl simulation -Dtest=RegionStreamerBatchingBenchmark
```

The benchmark classes record no results in the repository.

## Predator/prey grid demo

`PredatorPreyGridDemo` (with `PredatorPreyGridSimulation`) is the browser demo of the partition grid: prey spawn in loose groups, flock freely (nothing steers them toward a point), and the grid splits and collapses its cells as the flocks crowd and leave them. The page is `src/main/resources/web/predator-prey-grid.html`; the walkthrough is `examples/simple/README.md`.

The world, the counts, the group shape and the thresholds are set at start-up with `ppgrid.*` system properties; each defaults to `PredatorPreyGridSimulation.Config.defaults()` (a world of 1024, 2,000 entities in 12 groups of 120 prey plus 489 scattered prey and 71 predators, split above 330 entities, collapse below 130):

```bash
cd simulation
mvn exec:java -Dexec.mainClass=com.hellblazer.luciferase.simulation.viz.PredatorPreyGridDemo \
  -Dppgrid.world=512 -Dppgrid.prey=1000 -Dppgrid.predators=36
```

| Property | Meaning |
|---|---|
| `ppgrid.world` | edge of the world cube, a power of two, 256 or more (below that no cell can split, so the demo refuses it at start-up) |
| `ppgrid.prey` | prey in all, grouped and scattered, 0 to 100,000 |
| `ppgrid.predators` | predators, 0 to 100,000 |
| `ppgrid.groups` | groups of prey, 0 to 64 |
| `ppgrid.groupShare` | fraction of the prey spawned in groups, 0 to 1; refused with `ppgrid.groups=0` and when a group would be empty |
| `ppgrid.spread` | spread of a group, as a fraction of the world edge, above 0 and at most 0.1, checked when given or when there are groups |
| `ppgrid.split`, `ppgrid.collapse` | split and collapse thresholds; collapse must be below split |
| `ppgrid.checkInterval`, `ppgrid.minAge` | ticks between topology checks; ticks a new leaf set cannot collapse |
| `ppgrid.seed` | seed |

A bad value, or a `ppgrid.` name that is not listed, stops the demo before it starts with the property and value named and exit status 2. The log line at start-up gives the configuration that is running.

The tick has to fit 50 ms. `PredatorPreyGridExchangeMeasurementTest#measureTheDemoConfiguration` (tagged `performance`) runs the demo's own spawn with the same properties and prints the mean tick, the worst tick, the first split and collapse, the cost of each 100 ticks, and the cost of the tick that makes a split and the tick after it. Run it alone on a quiet machine, a size and a mode at a time:

```bash
mvn test -pl simulation -Dtest='PredatorPreyGridExchangeMeasurementTest#measureTheDemoConfiguration' \
  -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.rerunFailingTestsCount=0 \
  -Dppgrid.world=1024 -Dppgrid.sizes=2000 -Dppgrid.ghosts=on -Dppgrid.ticks=1200
```

What was measured with ghosts on, on the development machine under load from other work, is the cost of `sim.tick()` alone (the demo's frame and status build add 0.4 to 1 ms). In the first minute the default (world 1024, 2,000 entities) averages about 11 ms, its worst ordinary tick is about 20 to 30 ms, and the tick of the first split takes 41 to 49 ms. Flocks tighten as a run goes on, so the mean rises to a plateau of 22 to 29 ms by ten minutes, and isolated ticks of 47 to 170 ms were seen after several minutes (the cause was not isolated). A world of 512 with the same 2,000 entities averages 31.5 ms with a split tick of 48 to 51 ms; 512 with 1,120 entities also fits (about 12 ms at the start, 13 to 15 ms flat over 4,000 ticks). Measure over the length a viewer will watch. The figures behind the defaults are in the T3 note `rdr-024-free-flocking-config-measurement-2026-12-20` (subject `simulation-ghost`).

## Testing patterns

### Test fakes for WebSocket sessions

`RegionStreamer` does not depend on Mockito. It depends on its nested interface `RegionStreamer.WsContextWrapper`:

```java
interface WsContextWrapper {
    String sessionId();
    void send(String message);
    void sendBinary(ByteBuffer data);
    void closeSession(int statusCode, String reason);
    static WsContextWrapper wrap(WsContext ctx) { /* Javalin adapter */ }
}
```

Production code calls the public handler (`onConnect(WsContext)`), which wraps the context and calls the package-private handler (`onConnectInternal(WsContextWrapper)`). Tests call the internal handler directly with a fake. Several test classes define a private nested `FakeWsContext` that records sent messages and frames and the close code:

```java
private static class FakeWsContext implements RegionStreamer.WsContextWrapper {
    final String id;
    final List<String> sentMessages = new ArrayList<>();
    final List<ByteBuffer> sentFrames = new ArrayList<>();
    int closeCode = -1;
    String closeReason;

    FakeWsContext(String id) { this.id = id; }

    @Override public String sessionId() { return id; }
    @Override public void send(String msg) { sentMessages.add(msg); }
    @Override public void sendBinary(ByteBuffer data) { sentFrames.add(data.duplicate()); }
    @Override public void closeSession(int code, String reason) {
        this.closeCode = code;
        this.closeReason = reason;
    }
}
```

### Clock injection

Time-dependent components hold a `Clock` (`com.hellblazer.luciferase.common.time.Clock`) and expose `setClock(Clock)`. Tests use `TestClock` from `com.hellblazer.luciferase.common.time` (the `common` test-jar):

```java
var testClock = new TestClock();
testClock.setTime(1000L);
server.setClock(testClock);           // propagates to components
testClock.advance(1000L);              // move time forward one second
```

Components that take the clock: `RenderingServer`, `RegionStreamer`, `RegionBuilder`, `ViewportTracker`, `RegionCache` (for access timestamps), `AdaptiveRegionManager`, `EntityStreamConsumer` (reconnect timing), `RateLimiter`, and `AuthAttemptRateLimiter`.

`RenderingServer` builds the cache's Caffeine ticker from its clock, so a test that calls `setClock(testClock)` before `start()` and advances the `TestClock` past `regionCacheTtlMs` sees entries expire, without `Thread.sleep` (`RenderingServerTest.testRegionCacheTtl_followsTheInjectedClock`). A clock that cannot report elapsed time (`Clock.fixed`) leaves expiry on the system ticker. A test of `RegionCache` alone can use the three-argument constructor and its own `Ticker`.

### Package-private access for benchmarks and concurrency tests

These members are package-private so that tests and benchmarks in the same package can reach them:

```java
// RegionStreamer.java
final ConcurrentHashMap<String, ClientSession> sessions;
final ByteBufferPool bufferPool;

void streamingCycle() { ... }
void sendBinaryFrameAsync(ClientSession session, RegionCache.CachedRegion cachedRegion) { ... }
```

### Dynamic ports

Tests use `RenderingServerConfig.testing()`, which has port 0. Read the bound port from `server.port()`:

```java
var server = new RenderingServer(RenderingServerConfig.testing());
server.start();
int port = server.port();
// connect a WebSocket client to ws://localhost:<port>/ws/render
```

Do not hard-code a port in a test.

### Build tests

`BuildIntegrationTest` uses the real `RegionBuilder` (built from `BuildConfig.testing()`). It checks build callbacks, backfill and queue behavior. Tests of the circuit breaker use `RegionBuilder.CircuitBreakerState` directly.

### Concurrency tests

`RegionStreamerConcurrencyTest` connects many fake sessions from a thread pool and then checks the session map. The shape is:

```java
var streamer = new RegionStreamer(viewportTracker, regionCache, regionManager, config.streaming());
var executor = Executors.newFixedThreadPool(10);
var latch = new CountDownLatch(100);

for (int i = 0; i < 100; i++) {
    final int id = i;
    executor.submit(() -> {
        var ctx = new FakeWsContext("session-" + id);
        streamer.onConnectInternal(ctx);
        latch.countDown();
    });
}

assertTrue(latch.await(5, TimeUnit.SECONDS));
assertEquals(100, streamer.sessions.size());
executor.shutdown();
```

### Flaky tests

If a test depends on timing or the environment and cannot be made deterministic with clock injection, disable it in CI with the repository's `@DisabledIfEnvironmentVariable` pattern and a reason that names the cause:

```java
@DisabledIfEnvironmentVariable(
    named = "CI",
    matches = "true",
    disabledReason = "Flaky: streaming latency varies with CI runner speed"
)
@Test
void testStreamingLatency() { ... }
```

The full policy is in the repository's [TEST_FRAMEWORK_GUIDE.md](../../../TEST_FRAMEWORK_GUIDE.md).

## Writing new tests

Checklist:

- Use a `FakeWsContext`-style fake rather than Mockito for WebSocket sessions.
- Inject `TestClock` for any time-dependent behavior.
- Use `RenderingServerConfig.testing()` for server instances, and read `server.port()`.
- Assert on the fake's sent messages, sent frames and close code.

## Adding a configuration parameter

1. Add the component to the right record (`SecurityConfig`, `CacheConfig`, `BuildConfig`, `StreamingConfig`, `PerformanceConfig`), with a compact-constructor check if it has a range.
2. Give it a value in `defaults()`, `testing()` and, if it is a security or streaming value, `secureDefaults()`.
3. Update every place that constructs the record. Sub-records have no `with*` methods, so call sites use the canonical constructor.
4. Update the tables in [CONFIGURATION.md](CONFIGURATION.md). Say whether the field is enforced.
5. Use a smaller or faster value in `testing()`.

## Adding a component

1. Create the class with a clock field: `private volatile Clock clock = Clock.system();` and a `setClock(Clock)` method.
2. Construct it in `RenderingServer.start()` (the builder, cache, viewport tracker and streamer are created there) or in the constructor (as `AdaptiveRegionManager` and `EntityStreamConsumer` are), and wire it to the components it uses.
3. Add it to `RenderingServer.setClock(...)`.
4. Add it to the diagram and the component list in [ARCHITECTURE.md](ARCHITECTURE.md).
5. Add it to the project layout above and to [README.md](README.md) if it is part of the main flow.

## Repository workflow

Issue tracking and commit conventions are in the repository root `CLAUDE.md`. This guide does not repeat them.

## Common pitfalls

| Pitfall | Correct approach |
|---------|------------------|
| `System.currentTimeMillis()` in production code | Use `clock.currentTimeMillis()` |
| Hard-coded port in a test | `RenderingServerConfig.testing()` and `server.port()` |
| Mockito on Javalin types | Use the `WsContextWrapper` interface and a fake |
| Forgetting to return a buffer to the pool | Call `returnBuffer` after the send and on the error path |
| Expecting `setClock` to control Caffeine TTL | Use the three-argument `RegionCache` constructor with a `Ticker` |
| Expecting `RenderingServer` to reject an API key without TLS | Call `RenderingServerConfig.validate()` yourself; see [SECURITY.md](SECURITY.md#startup-checks-and-their-limits) |

## References

- [ARCHITECTURE.md](ARCHITECTURE.md): components, wiring and known gaps
- [API.md](API.md): WebSocket and REST behavior
- [SECURITY.md](SECURITY.md): security controls
- [PERFORMANCE.md](PERFORMANCE.md): batching, pooling and cache behavior
- [CONFIGURATION.md](CONFIGURATION.md): config records and defaults
- [H3 determinism notes](../H3_DETERMINISM_EPIC.md)

---

**Document Version:** 1.0.0
**Last Updated**: 2026-12-20
