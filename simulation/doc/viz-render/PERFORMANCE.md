# Performance Design

**Version:** 1.0.0
**Last Updated**: 2026-12-20
**Status:** Implemented. The repository contains no recorded benchmark results for this server, so this document gives none. The benchmark classes are listed in [DEVELOPMENT.md](DEVELOPMENT.md).

## Overview

The server has four mechanisms aimed at the cost of sending region frames to many clients: a per-client frame buffer, a pool of encoding buffers, a two-tier region cache, and one-second caching of the health and metrics responses. It also builds regions on a bounded thread pool and streams on one thread.

## Message batching

### How it works

Each STREAMING session has a `messageBuffer` (an `ArrayList<ByteBuffer>`). An encoded frame is added to the buffer. The buffer is flushed when either of these happens:

- The buffer holds 10 frames. The flush runs inside the same call that adds the tenth frame.
- A streaming cycle runs and at least 50 ms have passed since the session's last flush. The check happens once per cycle, in `RegionStreamer.streamingCycle()`.

Flushing calls `sendBinary` once per frame. Frames are not joined into one message. The batch saves lock and loop overhead, not WebSocket messages.

### Consequences

- A frame waits for the next cycle with at least 50 ms since the last flush, unless 10 frames are already buffered. With the default 100 ms cycle, a lone frame can wait up to about one cycle plus the 50 ms check.
- A build completion does not bypass this. `onRegionBuilt` buffers the frame and does not flush.
- Session buffers are not flushed on a timer. A session that stops producing frames keeps its last partial batch until the next cycle flushes it.

### Configuration

The threshold of 10 and the 50 ms timeout are constants in `RegionStreamer`. They are not configuration fields. The streaming interval is `StreamingConfig.streamingIntervalMs()`.

## Buffer pooling

`ByteBufferPool` keeps four size buckets (1 KB, 4 KB, 16 KB and 64 KB). Each bucket is a `ConcurrentLinkedQueue<ByteBuffer>`.

- `borrow(minCapacity)` takes a buffer from the smallest bucket that fits, or allocates one.
- Encoding writes the frame into the borrowed buffer through `BinaryFrameCodec.encode`.
- `returnBuffer` is called for each buffer after `sendBinary` in `flushBuffer`, and on the error path.

`getStats()` returns a `PoolStats` record with the size of each bucket, `borrowCount`, `returnCount`, `allocCount`, and a hit rate.

## Build completion

`AdaptiveRegionManager` attaches a handler to each build future. When a build completes and the result is not stale, the handler stores the result in `RegionCache` at LOD 0 and calls `RegionStreamer.onRegionBuilt`. `onRegionBuilt` buffers a frame for each STREAMING session that views the region, under the batching rules above. The frame is not sent until a flush runs.

## Two-tier region cache

### Tiers

- Pinned map: `ConcurrentHashMap`. Entries are not evicted, up to `maxPinnedBytes` (default 10% of the cache limit).
- Unpinned cache: Caffeine, with `expireAfterAccess` set to `PerformanceConfig.regionCacheTtlMs()` and a maximum weight of 90% of `CacheConfig.maxCacheMemoryBytes()`.

`put` adds to the unpinned tier. `pin` moves an entry to the pinned map. `unpin` moves it back.

### Current behavior

`RegionStreamer` pins a region while at least one session views it and unpins it when the last viewer leaves or its session closes. Pinned regions are not evicted and sit outside the unpinned tier's weight cap. Other regions stay in the unpinned tier and are evicted by TTL or by weight. `pinnedCount` is the number of regions currently viewed and cached.

### Memory

Above 90% of `maxCacheMemoryBytes`, the cache runs emergency eviction and evicts down to 75%.

### Clock

The production cache's ticker reads the server's injected `Clock` (`clock.nanoTime()`), so TTL expiry follows `setClock`. A clock that cannot report elapsed time (`Clock.fixed`) falls back to the system ticker. Set the clock before `start()`: `setClock` after `start()` throws `IllegalStateException`, because entries stamped on one clock's time base and read on another's would not expire at the right moment. The `RegionCache` constructor that takes a `Ticker` lets a test control expiry without a server.

## Endpoint response cache

`/api/health` and `/api/metrics` responses are cached in a Caffeine cache for `PerformanceConfig.endpointCacheExpireSec()` (1 second in both factories), with at most `endpointCacheMaxSize()` entries. This keeps frequent polls from recomputing the counters. `RenderingServer.stop()` invalidates the cache.

## Streaming cycle

One thread runs `streamingCycle()` every `StreamingConfig.streamingIntervalMs()` (100 ms by default, 50 ms in `testing()`). For each STREAMING session:

1. Compute the viewport diff (added, removed, LOD-changed regions).
2. For each added region, check the backpressure counter against `maxPendingSendsPerClient` (see the note below), look up the LOD 0 entry in `RegionCache`, and buffer the frame if present. If absent, request a build.
3. Unpin regions removed from the viewport when no other client views them.
4. Flush the session buffer if at least 50 ms have passed since the last flush.

Sessions are processed in turn on that one thread.

### Backpressure

The check in step 2 reads `pendingSends` against `maxPendingSendsPerClient`. The counter covers frames that are buffered or in flight and is released when a send completes. A region at the limit is deferred to a later cycle, not dropped.

## Threads

| Component | Threads | Notes |
|-----------|---------|-------|
| Javalin and Jetty | Jetty defaults | Not configured in this code |
| `RegionStreamer` | 1 | Named `RegionStreamer-<hash>`, runs `streamingCycle()` |
| `RegionBuilder` | `buildPoolSize` (1 by default) | Fixed thread pool |
| `EntityStreamConsumer` | 1 virtual thread per upstream connection | Plus one scheduler thread, `entity-stream-reconnect` |
| Backfill retry | 1 daemon | Runs every 10 seconds |

## Key metrics

All metrics are in `GET /api/metrics`. The table says what each one reports. It gives no target values, because the repository has no measured basis for them.

| Metric | Reports |
|--------|---------|
| `builder.totalBuilds` | Builds completed since start |
| `builder.failedBuilds` | Builds that failed; includes builds refused by the per-region circuit breaker |
| `builder.queueDepth` | Builds waiting in `RegionBuilder`'s queue |
| `builder.avgBuildTimeMs` | Average build duration in milliseconds |
| `cache.pinnedCount` | Entries in the pinned map: regions currently viewed by at least one session and cached. |
| `cache.unpinnedCount` | Entries in the Caffeine tier |
| `cache.totalMemoryBytes` | Memory in use by the cache |
| `cache.caffeineHitRate`, `cache.caffeineMissRate` | Caffeine lookup outcomes |
| `cache.caffeineEvictionCount` | Caffeine evictions |
| `cache.memoryPressure` | Memory in use as a fraction of `maxCacheMemoryBytes` |
| `rateLimiter.rejectionCount` | Requests rejected by the global HTTP limiter. Present only when that limiter is enabled. |

## Tuning

Change one value at a time and measure against your own load. The examples below are configuration shapes, not recommendations.

Shorter streaming cycle for interactive cameras:

```java
var streaming = new StreamingConfig(
    50, 50, 50,                               // cycle ms, clients, pending sends
    new float[]{100f, 300f, 700f}, 3,
    30_000L, 30, true, 100, 65_536);
```

Longer region cache lifetime and a larger cache:

```java
var performance = new PerformanceConfig(
    300_000L,     // regionCacheTtlMs
    1L, 10, 10L,  // endpoint cache expiry, endpoint cache size, HTTP connect timeout
    8_192, 1_048_576);
var cache = new CacheConfig(1L << 30);        // 1 GiB
```

Fewer build threads and a smaller queue:

```java
var build = new BuildConfig(2, 8, 64, 20, 60_000L, 3);
```

## Known limitations

1. The pinned tier is capped (`CacheConfig.maxPinnedBytes`, default the 10% of `maxCacheMemoryBytes` that the unpinned tier leaves free). Regions past the cap stay evictable and are counted in `cache.pinsRefused`; a viewer of such a region can see it rebuilt more often.
2. The streaming interval is global. All sessions are served on the same cycle.
3. Session buffers are flushed only by the 10-frame rule or the streaming cycle check, with no separate timer.
4. Set the clock before `start()`: the region cache's TTL time base is fixed at the first entry.
5. There is no horizontal scaling. One process holds all sessions and the cache.
6. The batch threshold and flush timeout are fixed constants.

---

**Document Version:** 1.0.0
**Last Updated**: 2026-12-20
