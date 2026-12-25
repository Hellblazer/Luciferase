# Multi-Client WebSocket Streaming Documentation

**Version:** 1.0.0
**Last Updated**: 2026-12-20
**Status:** Implemented and unit/integration tested in the repository. No production deployment is documented here. Known gaps are listed in [ARCHITECTURE.md](ARCHITECTURE.md#known-gaps).

## Quick links

- [Architecture](ARCHITECTURE.md): components, wiring, data flow, known gaps
- [API](API.md): WebSocket messages, binary frame layout, REST endpoints
- [Configuration](CONFIGURATION.md): config records and their defaults
- [Security](SECURITY.md): TLS, API key authentication, rate limits, input checks
- [Performance](PERFORMANCE.md): batching, buffer pooling, cache tiers
- [Development](DEVELOPMENT.md): layout, test patterns, adding components

## What this is

The rendering server is an ESVO/ESVT voxel server. It reads entity position streams from upstream simulation servers over WebSocket, builds a voxel structure per spatial region on the CPU, and streams the binary region frames to browser or other WebSocket clients on `/ws/render`.

## Features as implemented

- WebSocket streaming of region frames on `/ws/render`. The session limit is `StreamingConfig.maxClientsPerServer` (50 in `defaults()`, 10 in `testing()`).
- CPU builds of ESVO and ESVT region structures in `RegionBuilder`, with a bounded build queue and a per-region failure circuit.
- A region cache with a pinned map and a Caffeine-managed unpinned tier (`RegionCache`).
- Frustum culling and viewport diffing in `ViewportTracker`.
- Optional API key authentication (`Authorization: Bearer`) and optional TLS for both REST and WebSocket.
- Rate limits: per-IP HTTP requests, per-session WebSocket messages, and failed authentication attempts per host.
- REST endpoints `GET /api/health`, `GET /api/info` and `GET /api/metrics`.

## Quick start

### Local development (no authentication, dynamic port)

```java
var server = new RenderingServer(RenderingServerConfig.testing());
server.start();
int port = server.port();   // actual listening port
```

### Production-style configuration (API key and TLS)

`RenderingServerConfig.secureDefaults(apiKey)` leaves the keystore fields null, and `RenderingServer.start()` then fails with an `IllegalStateException` ("TLS is enabled but keystorePath is not set"). Until that is fixed, build the security record with a keystore path:

```java
var security = new SecurityConfig(
    apiKey,                       // Bearer token that clients must send
    true,                         // redactSensitiveInfo
    true,                         // tlsEnabled
    "/etc/render/keystore.jks",   // JKS keystore; must exist before start()
    keystorePassword,
    keyManagerPassword,
    true,                         // rateLimitEnabled
    100);                         // HTTP requests per minute per client IP
var config = new RenderingServerConfig(
    7090, List.of(), 4, security,
    CacheConfig.defaults(), BuildConfig.defaults(), 10_000,
    StreamingConfig.defaults(), PerformanceConfig.defaults(),
    0.0f, 1024.0f);   // binds loopback; add .withBindHost("0.0.0.0") to accept other machines
new RenderingServer(config).start();
```

### Minimal client (no authentication)

```javascript
const ws = new WebSocket('ws://localhost:7090/ws/render');
ws.binaryType = 'arraybuffer';

ws.onopen = () => {
  ws.send(JSON.stringify({
    type: 'REGISTER_CLIENT',
    clientId: 'browser-12345',
    viewport: {
      eye: { x: 10.0, y: 5.0, z: 20.0 },
      lookAt: { x: 0.0, y: 0.0, z: 0.0 },
      up: { x: 0.0, y: 1.0, z: 0.0 },
      fovY: Math.PI / 3,          // radians, must be in (0, pi)
      aspectRatio: 16 / 9,
      nearPlane: 0.1,
      farPlane: 1000.0
    }
  }));
};

ws.onmessage = (event) => {
  if (typeof event.data === 'string') {
    const msg = JSON.parse(event.data);   // ERROR messages
    console.error('Server message:', msg);
  } else {
    // ArrayBuffer: one region frame (24-byte header, then payload)
  }
};
```

See [API.md](API.md) for the frame layout and the full message set.

## Architecture at a glance

```mermaid
graph TB
    RS[RenderingServer]
    RS --> RST[RegionStreamer]
    RS --> ARM[AdaptiveRegionManager]
    RS --> ESC[EntityStreamConsumer]

    RST --> VT[ViewportTracker]
    RST --> RC[RegionCache]
    RST --> BBP[ByteBufferPool]

    VT --> ARM
    ESC --> ARM
    ARM --> RB[RegionBuilder]
    ARM --> RC
    ARM -.->|build completion| RST
```

Data flow for one client:

1. The client opens a WebSocket to `/ws/render`. If an API key is set, the server checks the credential during connect: the `Authorization` header for non-browser clients, or a single-use ticket from `POST /api/ws-ticket`, offered in the `Sec-WebSocket-Protocol` header, for browsers.
2. `RegionStreamer` admits the session if fewer than `maxClientsPerServer` sessions are open. Otherwise it closes the socket with 4001.
3. The client sends `REGISTER_CLIENT` with a viewport. The session moves to STREAMING.
4. `ViewportTracker` computes the visible regions with a frustum test.
5. Every `streamingIntervalMs` the streaming cycle diffs the viewport. Cached regions are encoded and buffered. Uncached regions are queued for a build in `RegionBuilder`.
6. When a build finishes, `RegionStreamer.onRegionBuilt` buffers the frame for each STREAMING client that views the region.
7. Buffered frames go out when 10 are queued, or in a streaming cycle where at least 50 ms have passed since the last flush.

## Configuration

The full field list and defaults are in [CONFIGURATION.md](CONFIGURATION.md). The values most often changed:

| Parameter | `secureDefaults()` | `testing()` | Record |
|-----------|--------------------|-------------|--------|
| `port` | 7090 | 0 (dynamic) | `RenderingServerConfig` |
| `regionLevel` | 4 (16 regions per axis) | 2 (4 per axis) | `RenderingServerConfig` |
| `maxClientsPerServer` | 50 | 10 | `StreamingConfig` |
| `maxMessageSizeBytes` | 65536 | 65536 | `StreamingConfig` |
| `streamingIntervalMs` | 100 | 50 | `StreamingConfig` |
| `regionCacheTtlMs` | 30000 | 5000 | `PerformanceConfig` |

## Monitoring

REST endpoints, all under `/api/`:

- `GET /api/health`: status, uptime in milliseconds, region count, entity count
- `GET /api/info`: version, port, grid and build settings, world bounds
- `GET /api/metrics`: build counters, cache statistics, and the rate limiter rejection count

When an API key is set, every `/api/` request needs the Bearer header. A Prometheus job that scrapes `/api/metrics` must send that header:

```yaml
scrape_configs:
  - job_name: 'rendering-server'
    scheme: https
    metrics_path: '/api/metrics'
    authorization:
      type: Bearer
      credentials: '<api-key>'
    static_configs:
      - targets: ['localhost:7090']
```

Metric meanings are in [PERFORMANCE.md](PERFORMANCE.md#key-metrics).

## Security

- Bearer API key, compared in constant time.
- TLS through a JKS keystore. The code does not require TLS when an API key is set unless the caller runs `RenderingServerConfig.validate()`.
- Three rate limits: per-IP HTTP, per-session WebSocket messages, and failed authentication attempts per host.
- Size and count limits: 64 KB default message size, client session cap, build queue cap, and a per-region entity cap.

Details, including what is not enforced, are in [SECURITY.md](SECURITY.md).

## Testing

Tests are in `simulation/src/test/java/com/hellblazer/luciferase/simulation/viz/render/`. The tree holds `*Test` classes, `*Benchmark` classes, and shared fixtures and helpers, and a `protocol/` subpackage. Counts go stale with every change, so none are kept here: count the files with `ls simulation/src/test/java/com/hellblazer/luciferase/simulation/viz/render | wc -l` and the tests with `grep -rhE '^\s*@(Test|ParameterizedTest|RepeatedTest)' simulation/src/test/java/com/hellblazer/luciferase/simulation/viz/render | wc -l`, or read the executed count per module from `.github/test-floors.json`.

Notable classes:

- `RegionStreamerTest`, `ViewportTrackerTest`, `RegionCacheTest`: unit tests
- `RenderingServerIntegrationTest`, `RenderingServerStreamingTest`, `BuildIntegrationTest`: lifecycle, streaming and build wiring
- `RenderingServerAuthTest`, `RegionStreamerJsonInjectionTest`, `RegionStreamerValidationTest`: authentication and input handling
- `RegionStreamerConcurrencyTest`: concurrent session handling
- `RegionStreamerBatchingTest`, `RegionStreamerPoolingTest`: frame batching and buffer pool accounting
- `OctreeBuilderBenchmark`: a timing class tagged `performance`, run by `-Pperformance`. No benchmark results are recorded in these docs.

Testability: `RegionStreamer.WsContextWrapper` is a nested interface, so tests use small fakes instead of Mockito. Time comes from `com.hellblazer.luciferase.common.time.Clock`. Tests inject `TestClock` from `com.hellblazer.luciferase.common.time`.

## Known gaps

The full list is in [ARCHITECTURE.md](ARCHITECTURE.md#known-gaps). The short version: horizontal scaling is not implemented, and the Phase B push protocol types in `protocol/` are not served on `/ws/render`.

---

**Document Version:** 1.0.0
**Last Updated**: 2026-12-20
