# Multi-Client WebSocket Streaming Architecture

**Version:** 1.0.0
**Last Updated**: 2026-12-20
**Status:** Implemented in `simulation/src/main/java/com/hellblazer/luciferase/simulation/viz/render/`. Not production-deployed. Gaps are listed under [Known gaps](#known-gaps).

## Overview

The rendering server turns entity positions from upstream simulation servers into ESVO or ESVT voxel structures, one per spatial region, and streams the binary region frames to WebSocket clients. Region builds run on the CPU. Clients receive only the regions inside their view frustum.

## Components

```mermaid
graph TD
    RSV[RenderingServer]
    HTTP[Javalin HTTP and WebSocket]
    RST[RegionStreamer]
    VT[ViewportTracker]
    RC[RegionCache]
    ARM[AdaptiveRegionManager]
    RB[RegionBuilder]
    ESC[EntityStreamConsumer]
    BBP[ByteBufferPool]

    RSV --> HTTP
    RSV --> RST
    RSV --> VT
    RSV --> RC
    RSV --> ARM
    RSV --> RB
    RSV --> ESC

    RST --> VT
    RST --> RC
    RST --> ARM
    RST --> BBP

    VT --> ARM
    ESC --> ARM
    ARM --> RB
    ARM --> RC
    ARM -.->|build completion| RST
```

### RenderingServer

File: `RenderingServer.java`. The public entry point. It implements `AutoCloseable`, and a server instance is single-use: after a failed `start()`, a new instance is needed.

- The constructor creates `AdaptiveRegionManager` and `EntityStreamConsumer`.
- `start()` creates `RegionBuilder`, `RegionCache`, `ViewportTracker` and `RegionStreamer`, wires them together, and schedules a backfill retry on a daemon thread every 10 seconds. It creates the global rate limiter when enabled, the endpoint response cache (`PerformanceConfig.endpointCacheExpireSec`, `endpointCacheMaxSize`), and the auth attempt cache (1 hour idle expiry, 10,000 entries).
- With TLS enabled, `start()` checks that the keystore file exists, then replaces the HTTP connector with an HTTPS connector.
- Routes: `GET /api/health`, `GET /api/info`, `GET /api/metrics`, and the WebSocket `/ws/render`.
- `start()` starts `EntityStreamConsumer` and `RegionStreamer` before it opens the listener. If the listener fails to start, both are stopped.
- `stop()` stops the backfill executor, closes the entity consumer, stops and closes the streamer, invalidates the endpoint cache, and closes the builder, the cache and Javalin.

### RegionStreamer

File: `RegionStreamer.java`. Owns WebSocket sessions and the streaming loop.

- `ClientSession` is a nested static class. Sessions are held in a `ConcurrentHashMap` keyed by WebSocket session id.
- Admission to the session map is checked and inserted under one lock. Sessions at or above `maxClientsPerServer` are closed with 4001.
- `onMessage` checks the message size (UTF-8 bytes), then the per-session rate limit, then parses JSON. It handles `REGISTER_CLIENT` and `UPDATE_VIEWPORT` and sends an ERROR for anything else.
- A single thread named `RegionStreamer-<hash>` runs `streamingCycle()` every `streamingIntervalMs`.
- `onRegionBuilt` is called by `AdaptiveRegionManager` when a build completes. It sends the frame to each STREAMING client that views the region, unless that client is at its pending-send limit; such a region is deferred to a later cycle.
- Frames are encoded with `BinaryFrameCodec` into buffers borrowed from `ByteBufferPool`. Each client has a message buffer that is flushed after 10 frames, or from `streamingCycle()` when at least 50 ms have passed since the last flush.
- `WsContextWrapper` is a nested interface (`sessionId`, `send`, `sendBinary`, `closeSession`) with a static `wrap(WsContext)`. Tests implement it with small fakes.
- `stop()` sends 1001 to every session.

### ViewportTracker

File: `ViewportTracker.java`. Holds the viewport per client.

- `updateViewport` builds a `Frustum3D` from the client's camera with lucien's `Frustum3D.createPerspective`. `visibleRegions` tests region bounds against the frustum.
- The LOD of a visible region comes from distance against `StreamingConfig.lodThresholds()`, from LOD 0 up to `maxLodLevel()`.
- `diffViewport` returns the added, removed and LOD-changed regions since the last cycle.
- `allVisibleRegions()` is the union over all clients. No code on the live path calls it. Pin ownership is tracked by `RegionStreamer` instead.

### RegionCache

File: `RegionCache.java`. Two tiers.

- Pinned tier: a `ConcurrentHashMap`. Entries here are never evicted, and the tier is capped: `pin(key)` refuses a region that would take pinned memory past `maxPinnedBytes` (by default the 10% of `maxCacheMemoryBytes` that the unpinned tier leaves free; `CacheConfig.maxPinnedBytes` sets it) and leaves it in the unpinned tier, evictable. A `put` that replaces a pinned region with a larger build obeys the same cap: if the growth does not fit, the new build goes to the unpinned tier and the old pinned copy is dropped. Refusals are counted (`getPinsRefused()`, `cache.pinsRefused` in `/api/metrics`).
- Unpinned tier: a Caffeine cache with `expireAfterAccess` set to `regionCacheTtlMs`, weighted by region size, with a maximum weight of 90% of `maxCacheMemoryBytes`.
- `put` adds to the unpinned tier. `pin(key)` moves an entry to the pinned tier. `unpin` moves it back.
- Emergency eviction: when total memory is at or above 90% of the limit, the cache evicts down to 75%.
- `RegionStreamer` pins a region while at least one session views it, and unpins it when the last viewer leaves. Viewer sets change under each session's `pinLock`, so a closing session cannot pin.
- The three-argument constructor accepts a Caffeine `Ticker`. `RenderingServer` passes a ticker built from its injected clock (`clock.nanoTime()`, read on every call), so TTL expiry follows `setClock`: a test advances a `TestClock` past `regionCacheTtlMs` and sees the entry expire. A clock that cannot report elapsed time (`Clock.fixed`) leaves expiry on the system ticker. Set the clock before `start()`.

### AdaptiveRegionManager

File: `AdaptiveRegionManager.java`. Tracks entities and region state.

- Regions are keyed by `RegionId` in a `ConcurrentHashMap<RegionId, RegionState>`. `entityRegionMap` maps entity ids to regions.
- `regionsPerAxis = 2^regionLevel` and `regionSize = (worldMax - worldMin) / regionsPerAxis`.
- `updateEntity` and `removeEntity` mark regions dirty. A new entity that would exceed `maxEntitiesPerRegion` causes `IllegalStateException`. `EntityStreamConsumer` logs and skips that entity.
- `scheduleBuild` skips a region with no entities or with a LOD 0 entry already cached. It submits a build to `RegionBuilder`.
- When a build completes, the result is discarded if the region changed during the build (modification count). Otherwise the builder's version counter is incremented, the result is cached at LOD 0, and `RegionStreamer.onRegionBuilt` is called.
- `backfillDirtyRegions` retries dirty regions. It stops early when the build queue is above 80% of `maxQueueDepth`.

### RegionBuilder

File: `RegionBuilder.java`. CPU builds.

- A fixed thread pool of `buildPoolSize` threads runs the builds. Pending work is in a `PriorityBlockingQueue`.
- Admission is serialized by `admissionLock`. When the queue is at `maxQueueDepth`, an invisible build is rejected with `BuildQueueFullException`. A visible build evicts the lowest-priority invisible build if one exists, and is rejected otherwise.
- Each region has a `CircuitBreakerState` (consecutive failures and the time of the last failure). Builds for a region are refused with `CircuitBreakerOpenException` while the failure count is at or above `circuitBreakerFailureThreshold` and less than `circuitBreakerTimeoutMs` has passed since the last failure.
- A build produces an ESVO (`OctreeBuilder`) or ESVT structure, serialized by `SerializationUtils`, then GZIP-compressed when it is 200 bytes or more.
- Metrics: total builds, failed builds, queue depth and average build time.

### EntityStreamConsumer

File: `EntityStreamConsumer.java`. Reads entity positions from upstream simulation servers.

- Connects to each `UpstreamConfig.uri()` with `java.net.http.HttpClient`. Each upstream connection runs on its own virtual thread (`Executors.newVirtualThreadPerTaskExecutor()`).
- Reconnects are scheduled on one scheduler thread named `entity-stream-reconnect`. The delay is `min(2^attempt * 1000 ms, 60000 ms)`.
- After `MAX_RECONNECT_ATTEMPTS` (10) failed attempts, the upstream's circuit opens for 5 minutes. Reconnects are not attempted during that time.
- Entity ids are namespaced as `<label>:<entityId>`.
- Messages are JSON of the form `{"entities":[{"id":"e1","x":1.0,"y":2.0,"z":3.0,"type":"PREY"}]}`. Buffered text per upstream is capped at `PerformanceConfig.maxUpstreamMessageBytes()` (1 MB by default). A message that would exceed the cap clears the buffer, aborts that connection and reconnects with backoff.
- `getUpstreamHealth(URI)` returns `UpstreamHealth(connected, reconnectAttempts, circuitBreakerOpen)`.

### ByteBufferPool

File: `ByteBufferPool.java`. Reuses buffers for frame encoding.

- Four buckets: 1 KB, 4 KB, 16 KB and 64 KB. Each bucket is a `ConcurrentLinkedQueue<ByteBuffer>`.
- `borrow(minCapacity)` returns a pooled buffer of a suitable size, or allocates one.
- `returnBuffer` is called after a frame has been sent (or on the error path).
- `getStats()` returns a `PoolStats` record: the size of each bucket, `borrowCount`, `returnCount` and `allocCount`, plus a hit rate.

### Other classes in the package

- `RateLimiter` (per-IP HTTP, sliding one-minute window), `ClientRateLimiter` (per-session messages, one-second window), `AuthAttemptRateLimiter` (failed auth attempts, one-minute window, package-private).
- `protocol/BinaryFrameCodec` (frame header encode and decode), `protocol/ProtocolConstants`, `protocol/ClientMessage` and `protocol/ServerMessage` (sealed types for the Phase B protocol, see [Known gaps](#known-gaps)).
- `ClientViewport` (validated camera), `ViewportDiff`, `VisibleRegion`, `RegionId`, `RegionBounds`, `EntityPosition`, `SerializationUtils`.
- `RenderingServerConfig` and its sub-records, described in [CONFIGURATION.md](CONFIGURATION.md).

### Classes present but not on the live path

These classes are in the package. `RenderingServer` and `RegionStreamer` do not construct them. Only tests construct them, except where noted.

- `StreamingSession`, `StreamingCycle`, `SubscriptionManager`, `Transport`, `InProcessTransport`, `SpatialIndexFacade`, `OctreeSpatialIndexFacade`, `TetreeSpatialIndexFacade`, `DirtyTracker`, `BuildQueue`, `StreamingCache`. `StreamingSession` calls `BinaryFrameCodec.encodeWithKey`, but nothing in the live path constructs `StreamingSession`.

## Data flow

### Client registration

```
1. Client opens ws://<host>:<port>/ws/render
2. RenderingServer's onConnect checks the key only if an API key is set. The credential is the Authorization header, or a single-use ticket (from POST /api/ws-ticket) offered as `luciferase.ticket, <ticket>` in Sec-WebSocket-Protocol; any other first protocol is refused with 400 before the upgrade
     - MessageDigest.isEqual against "Bearer <key>"
     - failed attempts count per remote IP; blocked hosts close with 4003
3. RegionStreamer.onConnect admits the session under the session-limit lock (4001 if full)
4. Client sends REGISTER_CLIENT with a viewport
5. The viewport is validated (ClientViewport) and stored in ViewportTracker
6. The session moves to STREAMING
7. The next streaming cycle sends frames for the visible regions
```

### Viewport update

```
1. Client sends UPDATE_VIEWPORT
2. Message size check (maxMessageSizeBytes, UTF-8 bytes; 4002 if over)
3. Per-session rate limit (maxMessagesPerSecond; ERROR if over)
4. JSON parse; invalid input produces an ERROR
5. ViewportTracker.updateViewport
6. Next streaming cycle: diffViewport gives added, removed and LOD-changed regions
```

### Streaming cycle

```
Every streamingIntervalMs, for each STREAMING session:
  1. Diff the viewport
  2. For each added region:
       a. Defer the region to a later cycle if pendingSends >= maxPendingSendsPerClient
       b. RegionCache.get at LOD 0
       c. Cached: borrow a buffer, encode the frame, add it to the session's buffer,
          flush if the buffer holds 10 frames
       d. Not cached: request a build in AdaptiveRegionManager
  3. Regions that leave the viewport release their viewer; a region unpins when its last viewer leaves
  4. Flush the session buffer if at least 50 ms have passed since the last flush
```

### Build completion

```
RegionBuilder finishes a build
  -> AdaptiveRegionManager stores the result in RegionCache at LOD 0
  -> RegionStreamer.onRegionBuilt for the region
       -> for each STREAMING session that views the region: encode the frame and buffer it
          (buffer flush rules as above)
```

Build completion does not wait for the next streaming cycle: the frame goes into each viewing client's buffer at once. The buffer is flushed at 10 frames, or by the cycle check once 50 ms have passed since the last flush.

## Performance characteristics

These points are described in [PERFORMANCE.md](PERFORMANCE.md):

- Per-client message buffering (10 frames or the 50 ms check). Each frame is still sent as its own WebSocket message.
- Buffer pooling by size bucket.
- A two-tier region cache with TTL and size-based eviction.
- A one-second cache for the health and metrics responses.

## Security

Authentication, the three rate limits, size and count limits, input checks, and the TLS requirement are described in [SECURITY.md](SECURITY.md). Endpoint and close-code behavior is in [API.md](API.md).

## Configuration

`RenderingServerConfig` is an immutable record with fourteen components: `port`, `upstreams`, `regionLevel`, `security`, `cache`, `build`, `maxEntitiesPerRegion`, `streaming`, `performance`, `worldMin`, `worldMax`, `bindHost`, `allowedOrigins` and `trustedProxies`. Sub-records: `SecurityConfig`, `CacheConfig`, `BuildConfig`, `StreamingConfig`, `PerformanceConfig`, and `UpstreamConfig` for each upstream. Factory methods are `secureDefaults(apiKey)`, `defaults()` (deprecated) and `testing()`. Field defaults and which fields are enforced are in [CONFIGURATION.md](CONFIGURATION.md).

## Testing strategy

### Test seams

- `RegionStreamer.WsContextWrapper` lets tests drive `RegionStreamer` without a Javalin `WsContext`.
- Clock injection: classes hold `private volatile Clock clock = Clock.system()` with a `setClock(Clock)` method, and `RenderingServer.setClock` propagates the clock to its components. `RenderingServer` and `RegionCache` do not use `System.currentTimeMillis()` for their own logic. The `Clock` type is `com.hellblazer.luciferase.common.time.Clock`.
- Package-private access for benchmarks: `RegionStreamer.sessions`, `RegionStreamer.bufferPool`, `RegionStreamer.streamingCycle()`, `RegionStreamer.sendBinaryFrameAsync(...)`.

### Test classes

The classes below are in `simulation/src/test/java/com/hellblazer/luciferase/simulation/viz/render/`. No file or test counts are kept here, since they go stale with every change; see the Testing section of [README.md](README.md) for how to count them:

- Unit: `RegionStreamerTest`, `ViewportTrackerTest`, `RegionCacheTest`, `RegionBuilderTest`, `AdaptiveRegionManagerTest`
- Integration: `RenderingServerIntegrationTest`, `RenderingServerStreamingTest`, `BuildIntegrationTest`, `StreamingE2ETest`
- Security and input: `RenderingServerAuthTest`, `RegionStreamerJsonInjectionTest`, `RegionStreamerValidationTest`
- Concurrency: `RegionStreamerConcurrencyTest`
- Batching and pooling: `RegionStreamerBatchingTest`, `RegionStreamerPoolingTest`
- Benchmarks: `OctreeBuilderBenchmark` (tagged `performance`). It has no recorded results in the repository.

## Deployment

### TLS keystore

`changeit` below is a placeholder: replace both passwords with your own.

```bash
keytool -genkeypair -alias rendering-server \
    -keyalg RSA -keysize 2048 \
    -validity 365 -keystore keystore.jks \
    -storepass changeit -keypass changeit \
    -dname "CN=render.example.com"
```

The keystore path, keystore password and key manager password are constructor arguments of the `SecurityConfig` record. There are no setters. Use the canonical constructor, as in [README.md](README.md#production-style-configuration-api-key-and-tls).

### Monitoring

- `GET /api/health`: uptime, region count, entity count
- `GET /api/info`: version, grid settings, world bounds
- `GET /api/metrics`: builder counters, cache statistics, rate limiter rejections

Metric definitions are in [PERFORMANCE.md](PERFORMANCE.md#key-metrics).

### Resource use

- Region cache: bounded by `CacheConfig.maxCacheMemoryBytes` (256 MiB in `defaults()`, 16 MiB in `testing()`). The unpinned tier is capped at 90% of that value. Pinned regions are not evicted; the pinned tier has its own cap, `maxPinnedBytes`, which defaults to the 10% of `maxCacheMemoryBytes` that the unpinned tier leaves free.
- Build threads: `BuildConfig.buildPoolSize`, which is 1 in `defaults()` and `testing()`.
- Streaming: one thread.
- Upstream connections: one virtual thread per upstream, plus the reconnect scheduler thread.
- Backfill retry: one daemon thread.
- Session memory: not bounded by configuration. Each session has a buffer that is flushed at 10 frames or on the cycle check.
- HTTP server threads: Javalin and Jetty defaults. This code does not set them.

### Scaling

Horizontal scaling is not implemented. WebSocket sessions and the region cache are per process. A deployment with more than one process would need sticky sessions and a separate plan for the cache.

## Known gaps

These statements are from the code at 2026-12-20.

1. Client timeout is not enforced. `StreamingConfig.clientTimeoutMs` is validated and `lastActivityMs` is written, but no code disconnects idle sessions.
2. `StreamingConfig.maxViewportUpdatesPerSecond` is validated and never read. `PerformanceConfig.decompressionBufferSize` is validated and never read.
3. Browser clients authenticate with a short-lived single-use ticket from `POST /api/ws-ticket`, offered as `luciferase.ticket, <ticket>` in the `Sec-WebSocket-Protocol` header, not a URL parameter. The key itself is not accepted there. See [API.md](API.md#authentication).
4. TLS: `SecurityConfig.secure(...)` and `secureDefaults(...)` leave the keystore path null. `start()` then throws `IllegalStateException` ("TLS is enabled but keystorePath is not set") before the port opens. `RenderingServerConfig.validate()` (the check that an API key needs TLS) is called only by `secureDefaults()`. `RenderingServer` does not call it, so a configuration with an API key and TLS off starts without TLS.
5. A change to a region that nobody views leaves its cached frame in place until the periodic backfill rebuilds it (every 10 seconds), so a client that starts viewing the region in that window is first offered a frame up to 10 seconds old, and the rebuilt one follows.
6. The Phase B push protocol (`protocol.ClientMessage` with `Hello`, `SnapshotRequest`, `Subscribe`, `ViewportUpdate`, `Unsubscribe`; and `protocol.ServerMessage` with `HelloAck`, `SnapshotManifest`, `RegionUpdate`, `RegionRemoved`, `SnapshotRequired`, `Error`) is not served on `/ws/render`. The `/ws/render` protocol is the JSON `REGISTER_CLIENT` and `UPDATE_VIEWPORT` messages described in [API.md](API.md).
7. Horizontal scaling and a shared cache are not implemented.
8. Build retries. A region whose build request ends without a build (queue full, circuit open, error) is asked for again at 100 ms doubling to 10 s, twelve times, then left to the backfill. The retry state of a region is kept while the last failure is younger than 10 s, even when no client views it, so a client that looks away and back cannot restart the backoff; a new viewer starts a fresh run only after that. The circuit breaker's timeout is configured apart from this schedule (see [CONFIGURATION.md](CONFIGURATION.md#buildconfig)).

---

**Document Version:** 1.0.0
**Last Updated**: 2026-12-20
