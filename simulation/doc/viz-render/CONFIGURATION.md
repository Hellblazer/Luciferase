# Configuration Guide

**Version:** 1.0.0
**Last Updated**: 2026-12-20

## Overview

`RenderingServerConfig` is an immutable record. It holds the listen port, the upstream list, the region level, and five sub-records: `SecurityConfig`, `CacheConfig`, `BuildConfig`, `StreamingConfig` and `PerformanceConfig`. The record also has `maxEntitiesPerRegion`, `worldMin`, `worldMax`, `bindHost`, `allowedOrigins` and `trustedProxies`. Sub-records have no `with*` methods. To change one value, construct a new record.

## Factory methods

| Method | Port | Security | Notes |
|--------|------|----------|-------|
| `RenderingServerConfig.secureDefaults(apiKey)` | 7090 | `SecurityConfig.secure(apiKey, true)` | Keystore fields are null. `start()` throws `IllegalStateException` until a keystore is supplied. Calls `validate()`. |
| `RenderingServerConfig.defaults()` | 7090 | `SecurityConfig.permissive()` | `@Deprecated(since = "2026-02-14")`. No authentication, no TLS. |
| `RenderingServerConfig.testing()` | 0 (dynamic) | `SecurityConfig.permissive()` | Small grid, short TTLs, rate limiting disabled. |

Each factory sets `regionLevel`, `maxEntitiesPerRegion` and the sub-records as shown below. `worldMin` is 0.0 and `worldMax` is 1024.0 in all three.

## Top-level record

```java
public record RenderingServerConfig(
    int port,                        // listen port; 0 = dynamic
    List<UpstreamConfig> upstreams,  // simulation servers to read entities from
    int regionLevel,                 // region grid is 2^regionLevel per axis
    SecurityConfig security,
    CacheConfig cache,
    BuildConfig build,
    int maxEntitiesPerRegion,        // new entities beyond this per region are rejected
    StreamingConfig streaming,
    PerformanceConfig performance,
    float worldMin,                  // world bounds, applied to all axes
    float worldMax,
    String bindHost,                 // listen address; null or blank = loopback (127.0.0.1)
    List<String> allowedOrigins,     // browser origins that may call POST /api/ws-ticket and open /ws/render (empty: no CORS; the upgrade then admits loopback origins on a keyless server and any origin on a keyed one)
    List<String> trustedProxies      // proxy IP addresses whose X-Forwarded-For is believed; empty = ignore the header
)
```

The constructors of the first eleven, twelve and thirteen components are available: `bindHost` null (loopback), no `allowedOrigins` and no `trustedProxies`. **An existing 11-argument construction that was reachable from other machines now binds loopback only.** Add `.withBindHost("0.0.0.0")` (or an interface address) to keep exposing it, with an API key and TLS.

| Field | `secureDefaults` | `testing` | Enforced |
|-------|------------------|-----------|----------|
| `port` | 7090 | 0 | Yes |
| `regionLevel` | 4 (16 per axis) | 2 (4 per axis) | Yes. No range check in code. |
| `maxEntitiesPerRegion` | 10,000 | 1,000 | Yes. Enforced by `AdaptiveRegionManager.updateEntity`. |
| `worldMin` / `worldMax` | 0.0 / 1024.0 | 0.0 / 1024.0 | Yes |
| `bindHost` | null (loopback) | null (loopback) | Yes. See Bind address. |
| `allowedOrigins` | empty | empty | Yes. See Cross-origin ticket requests. |
| `trustedProxies` | empty | empty | Yes. See Behind a reverse proxy. |

### Bind address

The HTTP and WebSocket listener binds `bindHost`. When it is null or blank the server binds loopback (`127.0.0.1`), so only processes on the same machine can connect. That is the same default the VON socket transport uses. The factory methods do not set it.

To accept connections from other machines, set it: `config.withBindHost("0.0.0.0")` listens on every interface, and an interface address such as `10.0.0.5` listens on that one. Set an API key and TLS at the same time (see [SECURITY.md](SECURITY.md)). `start()` logs a separate warning for each of the two that is missing when the listener is not loopback (no API key; no TLS), and still starts. `validate()` refuses both, so call it where the configuration is built. A TLS listener binds the same host and port as a plain one. `RenderingServerConfig.effectiveBindHost()` returns the address that will be used and `exposedBeyondLoopback()` says whether it accepts other machines.

A loopback bind also keeps another local process from answering in the server's place: on macOS a process holding `127.0.0.1:P` shadows a wildcard listener on `P`, but cannot hold a port the server has already bound on `127.0.0.1`.

### Cross-origin ticket requests

The rendering server serves no pages. `voxel-viewer.html` comes from the visualization servers (or any static host), so its ticket request to `POST /api/ws-ticket` is cross-origin; it is same-origin only behind a reverse proxy that puts both under one origin. List the page's origins in `allowedOrigins`: `config.withAllowedOrigins(List.of("http://localhost:8080"))`. Entries are exact origins (scheme, host, port; no path, no trailing slash, no `*`) and the constructor refuses anything else. The server answers CORS on that one path only. With the list empty, a browser page on another origin cannot read a ticket (its `fetch` fails as a network error) and only non-browser clients, or a page behind a same-origin proxy, can obtain one. See [API.md](API.md#authentication).

The same list gates the WebSocket upgrade. A server with no API key admits a browser page only from a loopback origin or a listed one (403 otherwise); a page opened from `file://` has the origin `null` and needs to be served from `http://localhost` or listed. A server with a key and a non-empty list refuses unlisted origins unless they match the request's `Host`. A client that sends no `Origin` header is never refused. Independently, a server bound to loopback refuses with 403 any request, REST or upgrade, whose `Host` is not `localhost`, a loopback literal or the host of a listed origin (DNS rebinding); a server bound beyond loopback does not check `Host`. Behind a proxy that passes the public name in `Host`, list the public origin. See [SECURITY.md](SECURITY.md#layer-2-api-key-authentication).

### Behind a reverse proxy

`config.withTrustedProxies(List.of("10.0.0.5"))` makes the server read `X-Forwarded-For` when the direct peer is that address, and count the rate limit and the failed-attempt lockout against the client it names instead of against the proxy. Entries are IP address literals (no names, no ranges); the constructor refuses anything else. With the list empty (the default) the header is ignored. List only addresses that no other program can connect from, and make sure the proxy appends to `X-Forwarded-For` or adds its own line (every line is read, joined in order). A peer that is not listed is never believed. See [SECURITY.md](SECURITY.md#layer-2-api-key-authentication).

### Region grid

`regionsPerAxis = 2^regionLevel`, so the total region count is that value cubed. For the 1024-unit world:

| `regionLevel` | Regions per axis | Total regions | Region size (units) |
|---------------|------------------|---------------|---------------------|
| 2 | 4 | 64 | 256 |
| 3 | 8 | 512 | 128 |
| 4 | 16 | 4,096 | 64 |
| 5 | 32 | 32,768 | 32 |
| 6 | 64 | 262,144 | 16 |

Higher levels give finer regions with more builds and more memory. The code does not restrict the level.

### Validation

`RenderingServerConfig.validate()` throws `IllegalArgumentException` when an API key is set and TLS is off. The sub-record compact constructors check their own ranges (listed below). `secureDefaults()` calls `validate()`. `RenderingServer` does not call it, so a caller that builds the record directly must call `validate()` to get the TLS check.

## SecurityConfig

```java
public record SecurityConfig(
    String apiKey,              // null = no authentication
    boolean redactSensitiveInfo,// hide upstream URIs in /api/info
    boolean tlsEnabled,
    String keystorePath,       // JKS keystore; required when tlsEnabled
    String keystorePassword,
    String keyManagerPassword,
    boolean rateLimitEnabled,  // global HTTP rate limit
    int rateLimitRequestsPerMinute
)
```

Factory methods:

- `SecurityConfig.secure(apiKey, tlsEnabled)`: rejects a null or blank key. Sets `redactSensitiveInfo` to true, leaves the three keystore fields null, enables the rate limit at 100 requests per minute.
- `SecurityConfig.permissive()`: no key, no TLS, no redaction, rate limit off.

| Field | `secureDefaults` | `testing` (`permissive`) |
|-------|------------------|--------------------------|
| `apiKey` | caller's key | null |
| `redactSensitiveInfo` | true | false |
| `tlsEnabled` | true | false |
| `keystorePath`, `keystorePassword`, `keyManagerPassword` | null | null |
| `rateLimitEnabled` | true | false |
| `rateLimitRequestsPerMinute` | 100 | 0 |

`start()` with `tlsEnabled` true checks that `keystorePath` names an existing file, then builds the HTTPS connector. A null path throws `IllegalStateException` before the port opens. Otherwise only file existence is checked, not readability.

To run TLS, build the record with the keystore fields set:

```java
var security = new SecurityConfig(apiKey, true, true,
    "/etc/render/keystore.jks", "keystore-password", "key-password",
    true, 100);
```

## CacheConfig

```java
public record CacheConfig(long maxCacheMemoryBytes, long maxPinnedBytes)
```

`new CacheConfig(maxCacheMemoryBytes)` leaves `maxPinnedBytes` at 0, which means the default: the 10% of `maxCacheMemoryBytes` that the unpinned tier leaves free. A positive value sets the pinned cap in bytes. A region that would take pinned memory past the cap stays in the unpinned tier, evictable, and is counted in `pinsRefused`.

| Factory | Value |
|---------|-------|
| `defaults()` | 256 MiB (268,435,456 bytes) |
| `testing()` | 16 MiB |

`RegionCache` uses this value as the total memory limit. Its Caffeine tier is weighted to 90% of the limit, and pinned regions (those a client views) are capped separately at `maxPinnedBytes`, by default the remaining 10%. Above 90% of the limit the cache evicts down to 75% (emergency eviction). The region cache TTL is `PerformanceConfig.regionCacheTtlMs`.

## BuildConfig

```java
public record BuildConfig(
    int buildPoolSize,                   // threads in RegionBuilder's pool
    int maxBuildDepth,                   // octree or tetree depth within a region
    int gridResolution,                  // voxels per axis within a region
    int maxQueueDepth,                   // pending builds before admission is refused
    long circuitBreakerTimeoutMs,        // how long a failing region stays blocked
    int circuitBreakerFailureThreshold   // consecutive failures that open the circuit
)
```

| Field | `defaults()` | `testing()` |
|-------|--------------|-------------|
| `buildPoolSize` | 1 | 1 |
| `maxBuildDepth` | 8 | 4 |
| `gridResolution` | 64 | 16 |
| `maxQueueDepth` | 100 | 50 |
| `circuitBreakerTimeoutMs` | 60,000 | 10,000 |
| `circuitBreakerFailureThreshold` | 3 | 3 |

Used by `RegionBuilder`. **If you raise `circuitBreakerTimeoutMs` above about 62 s**, note that `RegionStreamer` asks again for a region whose build was refused only twelve times, over 62.7 s (100 ms doubling to a 10 s cap, not derived from this setting); it then leaves the region to the 10-second backfill, which builds it once the breaker allows. The region is late, not lost, but clients wait for the backfill. A full queue rejects an invisible build. A visible build evicts the lowest-priority invisible build if one is queued. A region whose failure count is at or above the threshold is blocked for `circuitBreakerTimeoutMs` after its last failure.

`secureDefaults()` uses `BuildConfig.defaults()`, so the build pool has one thread unless the caller sets a larger value.

## StreamingConfig

```java
public record StreamingConfig(
    long streamingIntervalMs,        // streaming cycle period; minimum 16
    int maxClientsPerServer,         // session limit; minimum 1
    int maxPendingSendsPerClient,    // backpressure threshold; minimum 1
    float[] lodThresholds,           // strictly ascending distances, world units
    int maxLodLevel,                 // must equal lodThresholds.length
    long clientTimeoutMs,            // minimum 1000; see note
    int maxViewportUpdatesPerSecond, // minimum 1; see note
    boolean rateLimitEnabled,        // per-session message rate limit
    int maxMessagesPerSecond,        // minimum 1
    int maxMessageSizeBytes          // minimum 1024
)
```

| Field | `defaults()` | `testing()` |
|-------|--------------|-------------|
| `streamingIntervalMs` | 100 | 50 |
| `maxClientsPerServer` | 50 | 10 |
| `maxPendingSendsPerClient` | 50 | 20 |
| `lodThresholds` | [100, 300, 700] | [50, 150, 350] |
| `maxLodLevel` | 3 | 3 |
| `clientTimeoutMs` | 30,000 | 5,000 |
| `maxViewportUpdatesPerSecond` | 30 | 60 |
| `rateLimitEnabled` | true | false |
| `maxMessagesPerSecond` | 100 | 100 |
| `maxMessageSizeBytes` | 65,536 | 65,536 |

Which fields take effect:

- `streamingIntervalMs`: the sleep between streaming cycles.
- `maxClientsPerServer`: the session limit (4001 when exceeded).
- `maxPendingSendsPerClient`: the backpressure threshold. The counter covers frames that are buffered or in flight. A region at the limit is deferred to a later cycle, not dropped.
- `lodThresholds` and `maxLodLevel`: distance to LOD mapping in `ViewportTracker`.
- `rateLimitEnabled` and `maxMessagesPerSecond`: per-session message limit.
- `maxMessageSizeBytes`: message size limit (4002 when exceeded).
- `clientTimeoutMs` and `maxViewportUpdatesPerSecond`: validated but not read. No idle timeout or viewport throttle runs.

`lodThresholds` are in world units. The defaults assume a 1024-unit world. Scale them when the world size changes.

## PerformanceConfig

```java
public record PerformanceConfig(
    long regionCacheTtlMs,         // minimum 1000
    long endpointCacheExpireSec,   // minimum 1
    int endpointCacheMaxSize,      // minimum 1
    long httpConnectTimeoutSec,    // minimum 1
    int decompressionBufferSize,   // minimum 1024; not read by any code
    int maxUpstreamMessageBytes    // minimum 1024
)
```

| Field | `defaults()` | `testing()` |
|-------|--------------|-------------|
| `regionCacheTtlMs` | 30,000 | 5,000 |
| `endpointCacheExpireSec` | 1 | 1 |
| `endpointCacheMaxSize` | 10 | 5 |
| `httpConnectTimeoutSec` | 10 | 5 |
| `decompressionBufferSize` | 8,192 | 4,096 |
| `maxUpstreamMessageBytes` | 1,048,576 | 65,536 |

- `regionCacheTtlMs`: expiry of unpinned regions in `RegionCache`.
- `endpointCacheExpireSec` and `endpointCacheMaxSize`: the health and metrics response cache.
- `httpConnectTimeoutSec`: connect timeout for upstream WebSocket connections in `EntityStreamConsumer`.
- `maxUpstreamMessageBytes`: the cap on buffered text from one upstream connection.
- `decompressionBufferSize`: validated and not read.

## UpstreamConfig

```java
public record UpstreamConfig(URI uri, String label)
```

`uri` is the upstream WebSocket endpoint, for example `ws://simulation:8080/entities`. `label` prefixes the entity ids from that upstream, so `bubble-1` produces ids like `bubble-1:<entityId>`.

## Complete production example

```java
var upstreams = List.of(
    new UpstreamConfig(URI.create("wss://sim1.internal:8080/entities"), "bubble-1"),
    new UpstreamConfig(URI.create("wss://sim2.internal:8080/entities"), "bubble-2"));

var security = new SecurityConfig("secret-api-key", true, true,
    "/etc/rendering/keystore.jks", "keystore-password", "key-password",
    true, 100);

var config = new RenderingServerConfig(
    7090,
    upstreams,
    4,                                           // 16 x 16 x 16 regions
    security,
    new CacheConfig(512L * 1024 * 1024),         // 512 MiB
    new BuildConfig(4, 8, 64, 100, 60_000L, 3),  // 4 build threads
    10_000,                                      // entities per region
    new StreamingConfig(100, 50, 50,
        new float[]{100f, 300f, 700f}, 3,
        30_000L, 30, true, 100, 65_536),
    PerformanceConfig.defaults(),
    0.0f, 1024.0f)
    .withBindHost("0.0.0.0")                     // reachable from other machines; the default is loopback
    .withAllowedOrigins(List.of("https://viz.internal:8443"));  // pages that fetch tickets cross-origin
config.validate();                               // refuses 0.0.0.0 without an API key and TLS

new RenderingServer(config).start();
```

## Profiles

Local development:

```java
var config = RenderingServerConfig.testing();   // no authentication, port 0
```

Staging or production: build the record as in the example above. An API key requires `tlsEnabled` to be true. `validate()` rejects the combination of a key and TLS off, but only when the caller calls it.

---

**Document Version:** 1.0.0
**Last Updated**: 2026-12-20
