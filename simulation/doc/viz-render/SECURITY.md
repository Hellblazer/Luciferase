# Security Architecture

**Version:** 1.0.0
**Last Updated**: 2026-12-16
**Status:** Controls described below are implemented in code. Two startup checks are not enforced by default. Browser clients authenticate with the `Sec-WebSocket-Protocol` header. See [Gaps](#gaps).

## Overview

The rendering server has five groups of controls: TLS, API key authentication, three rate limits, size and count limits, and input checks. Each group works on its own. A failure in one does not disable the others, except where a control is off by configuration.

The defaults that matter most are set by `RenderingServerConfig.secureDefaults(apiKey)`. The `defaults()` and `testing()` factories have no authentication, no TLS, and no rate limits.

## Network exposure

The listener binds loopback (`127.0.0.1`) unless `RenderingServerConfig.bindHost` is set, so a server started with the default configuration cannot be reached from another machine. Exposing it is a deliberate step: set `bindHost` to an interface address, or to `0.0.0.0` for every interface, and turn on TLS and an API key. `start()` logs a warning when the listener is not loopback and an API key is set without TLS, because the key then travels in clear text. See `CONFIGURATION.md`, "Bind address".

## Layer 1: TLS

### What the code does

When `SecurityConfig.tlsEnabled()` is true, `RenderingServer.start()`:

1. Checks that the file at `keystorePath` exists. If it does not, `start()` throws `IllegalStateException` before the port is opened.
2. Builds a Jetty `SslContextFactory.Server` from the keystore path, keystore password and key manager password.
3. Replaces the HTTP connector with an HTTPS connector. Plain `http://` and `ws://` connections are not served on that port.

The keystore must be a JKS file made outside the server. The code does not create certificates. `changeit` below is a placeholder: replace both passwords with your own.

```bash
keytool -genkeypair -alias rendering-server \
    -keyalg RSA -keysize 2048 \
    -validity 365 -keystore keystore.jks \
    -storepass changeit -keypass changeit \
    -dname "CN=render.example.com"
```

### Startup checks and their limits

- `RenderingServerConfig.validate()` throws `IllegalArgumentException` when an API key is set and TLS is off. `secureDefaults()` calls it. `RenderingServer` does not, so a record built with `new RenderingServerConfig(...)` and an API key starts without TLS unless the caller calls `validate()` itself.
- `SecurityConfig.secure(apiKey, tlsEnabled)` accepts `tlsEnabled = false`. With the key check in `validate()` that combination is refused only when `validate()` is called.
- `SecurityConfig.secure(...)` and `secureDefaults(...)` leave `keystorePath` null. `start()` with TLS on then throws `IllegalStateException` ("TLS is enabled but keystorePath is not set"). A keystore path must be set through the canonical `SecurityConfig` constructor.
- The keystore check tests file existence only. It does not test that the file is readable.

### WebSocket TLS

Clients connect with `wss://`:

```javascript
const ws = new WebSocket('wss://server:7090/ws/render');
```

## Layer 2: API key authentication

### What the code does

When `SecurityConfig.apiKey()` is not null, the key is required on REST and on the WebSocket upgrade. Non-browser clients send it as a Bearer token in the upgrade request header.

- Every `/api/` request must carry `Authorization: Bearer <key>`. Otherwise the response is 401 with `{"error":"Unauthorized"}`.
- Every WebSocket upgrade to `/ws/render` must carry the same header. Otherwise the session closes with 4003 and reason `Unauthorized`.
- The comparison is `MessageDigest.isEqual` between the full header value and `"Bearer " + key`. For equal-length values the comparison does not stop at the first differing byte. For different lengths, `MessageDigest.isEqual` returns false immediately, so the key length is not hidden.
- A missing header, a malformed header and a wrong key all count as failed attempts for the auth limiter (Layer 3c).

A browser WebSocket cannot set that header, so browsers use a ticket. The client calls `POST /api/ws-ticket` with
`Authorization: Bearer <key>` (an ordinary authenticated request), receives a random single-use ticket, and offers
it in the `Sec-WebSocket-Protocol` header as two protocols, the marker first and the ticket second:

```http
Sec-WebSocket-Protocol: luciferase.ticket, dK3...
```

A ticket is 256 random bits, works for one upgrade, expires 30 seconds after issue, and the server holds at most
10,000 unspent ones. A spent, expired or unknown ticket closes the session with 4003 and counts once toward the
per-IP lockout (Layer 3c), on the same limiter as wrong keys and the REST path. The marker must be first: the
server echoes the first offered protocol before authentication runs, and a handshake that offers anything else
first is refused with 400, so neither key nor ticket is echoed. Neither is read from the URL query.

**Legacy browser form.** `Sec-WebSocket-Protocol: luciferase.bearer, <base64url(key)>` is still accepted so existing
clients keep working. It carries the long-lived key in a request header, visible to TLS-terminating proxies, to any
logging that records request headers and in browser developer tools, and in plaintext over `ws://`. The bundled
`render-client.js` no longer uses it. The server does not refuse it when TLS is off: gating it needs a new
`SecurityConfig` field (the record has 14 positional call sites), which this change did not add. Use `wss://`.

**Residual exposure of tickets.** The ticket request carries the key in an `Authorization` header over HTTP(S), as any
REST call does; over plain `http://` it is visible on the wire. A ticket seen in a log can be used once, within 30
seconds, and only if it has not already been spent by the real client.

When the key is null, authentication is skipped. `SecurityConfig.permissive()` sets the key to null. That mode is for local development.

### Limits

- Browser WebSocket clients cannot send this header. They fetch a ticket from `POST /api/ws-ticket` and offer it in the `Sec-WebSocket-Protocol` header as `luciferase.ticket` followed by the ticket, with the marker first. The legacy `luciferase.bearer` form is still accepted. The server does not read a query parameter.
- The Origin header of the upgrade request is not checked.
- There is one shared key. The code has no per-client identity, no key rotation mechanism, and no key hashing. The key sits in the `SecurityConfig` record as plain text.
- The code does not enforce a minimum key length.

## Layer 3: Rate limits

There are three independent limiters.

### 3a. Global HTTP rate limit

- Scope: HTTP requests, per client IP address.
- Mechanism: `RateLimiter` keeps a sliding one-minute window of timestamps per IP. It counts requests and rejects when the count is at the limit.
- Settings: `SecurityConfig.rateLimitEnabled()` and `rateLimitRequestsPerMinute()`. `secureDefaults()` uses 100. `permissive()` disables it.
- Response: `429` with `{"error":"Too Many Requests"}`. The rejection count is reported at `/api/metrics` as `rateLimiter.rejectionCount`.

### 3b. Per-session WebSocket message rate limit

- Scope: JSON messages from one WebSocket session.
- Mechanism: `ClientRateLimiter` counts messages in a one-second window.
- Settings: `StreamingConfig.rateLimitEnabled()` and `maxMessagesPerSecond()`. The default is 100 messages per second. `testing()` disables it.
- Response: the message is not processed. The server sends `{"type":"ERROR","message":"Rate limit exceeded"}`. The connection stays open.

### 3c. Failed authentication attempts per host

- Scope: failed authentication attempts, per remote host. REST uses the client IP. WebSocket uses the remote socket address.
- Mechanism: `AuthAttemptRateLimiter` counts failures in a 60-second window. The 11th failure in a window, and every attempt after it until the window resets, is blocked.
- Responses: on REST, 429 with `{"error":"Too many failed authentication attempts"}`. On WebSocket, close 4003 with reason `Too many failed authentication attempts`.
- A successful authentication clears the host's counter.
- Storage: a Caffeine cache with one-hour idle expiry and a 10,000-entry bound, so a flood of hosts cannot grow it without limit.

## Layer 4: Size and count limits

### Message size

- `StreamingConfig.maxMessageSizeBytes()`: 65,536 bytes by default.
- Counted as UTF-8 bytes, not Java characters.
- A larger message closes the session with 4002 and reason `Message size limit exceeded`.
- The check runs before the rate limit and before JSON parsing.

### Session count

- `StreamingConfig.maxClientsPerServer()`: 50 by default, 10 in `testing()`.
- The count check and the insert are done under one lock, so concurrent connects cannot exceed the limit.
- A connect over the limit is closed with 4001 and reason `Server full`.

### Build queue

- `BuildConfig.maxQueueDepth()`: 100 by default. Admission is serialized.
- A full queue rejects an invisible build. A visible build evicts the lowest-priority invisible build when one is queued. If none is queued, the visible build is rejected.
- `AdaptiveRegionManager.backfillDirtyRegions` stops retrying when the queue is above 80% of `maxQueueDepth`. A rejected region stays dirty and is retried by the backfill task, which runs every 10 seconds.
- Per-region circuit breaker: after `circuitBreakerFailureThreshold` consecutive failures, builds for that region are refused for `circuitBreakerTimeoutMs`.

### Entities per region

- `RenderingServerConfig.maxEntitiesPerRegion()`: 10,000 by default, 1,000 in `testing()`.
- A new entity that would exceed the limit causes `IllegalStateException` in `AdaptiveRegionManager.updateEntity`. `EntityStreamConsumer` logs and skips that entity.

### Upstream message size

- `PerformanceConfig.maxUpstreamMessageBytes()`: 1 MiB by default.
- When buffered text from one upstream would exceed the cap, the consumer logs a warning, clears the buffer, closes that upstream connection, and reconnects with backoff.

### Per-client backpressure

- `StreamingConfig.maxPendingSendsPerClient()`: 50 by default, 20 in `testing()`.
- The streaming path reads a per-session counter and defers a region to a later cycle when the counter is at or above the threshold. The region is not dropped.
- The counter covers frames that are buffered or in flight. A frame's slot is released when its send completes, whether the send succeeds or fails, so a slow client's backlog is bounded by the threshold.

## Layer 5: Input handling

### JSON and viewport validation

- Messages are parsed with Jackson. A parse failure or a failure while handling a message produces `{"type":"ERROR","message":"Invalid JSON: ..."}`.
- A message without `type` produces `Missing 'type' field`. An unknown type produces `Unknown message type: <type>`.
- `clientId` and `viewport` must be present. Within the viewport, `eye`, `lookAt` and `up` must have `x`, `y` and `z`, and `fovY`, `aspectRatio`, `nearPlane` and `farPlane` must be present.
- Numeric checks in `ClientViewport`: `fovY` in (0, pi), `aspectRatio` positive, `nearPlane` positive, `farPlane` greater than `nearPlane`.
- Failures are reported as ERROR messages. The session state does not change.

### Safe JSON output

ERROR messages and REST bodies are built from Java maps and serialized with Jackson, so strings are escaped. The code does not build JSON by concatenating client input.

### Information redaction

When `SecurityConfig.redactSensitiveInfo()` is true (true in `secureDefaults()`), `/api/info` reports `upstreamCount` and omits upstream URIs and labels.

## Security configuration reference

### SecurityConfig record

| Field | Type | Meaning |
|-------|------|---------|
| `apiKey` | `String` | Bearer key. Null disables authentication. |
| `redactSensitiveInfo` | `boolean` | Hide upstream details in `/api/info`. |
| `tlsEnabled` | `boolean` | Serve HTTPS and WSS from a JKS keystore. |
| `keystorePath` | `String` | Path to the keystore file. Required when TLS is on. |
| `keystorePassword` | `String` | Keystore password. |
| `keyManagerPassword` | `String` | Key manager password. |
| `rateLimitEnabled` | `boolean` | Enable the global HTTP rate limit (3a). |
| `rateLimitRequestsPerMinute` | `int` | Limit for 3a. |

The per-session message limit (3b) is in `StreamingConfig`. The auth attempt limit (3c) is fixed in code: 10 failures per 60 seconds. It has no configuration setting.

### Factory methods

```java
// Key required, TLS flag as given (keystore fields still need to be set)
SecurityConfig.secure("your-api-key", true)

// No authentication, no TLS, no rate limit (development only)
SecurityConfig.permissive()
```

## Threat model

| Threat | Control |
|--------|---------|
| Eavesdropping | TLS (Layer 1), when enabled and the keystore is set |
| Brute force of the API key | Failed-attempt limiter (3c); constant-time comparison (Layer 2) |
| HTTP request flood | Global HTTP rate limit (3a) |
| WebSocket message flood | Per-session message rate limit (3b) |
| Large message | Size limit, 4002 (Layer 4) |
| Connection flood | Session limit, 4001 (Layer 4) |
| Build memory growth | Build queue depth limit and per-region circuit breaker (Layer 4) |
| Entity memory growth | `maxEntitiesPerRegion` (Layer 4) |
| Oversized upstream message | Upstream size cap and reconnect (Layer 4) |
| Slow client memory growth | Per-client backpressure (Layer 4) |
| JSON injection in responses | Jackson serialization of maps (Layer 5) |
| Upstream topology exposure through `/api/info` | Redaction (Layer 5) |
| Auth limiter map growth | Caffeine bound: one-hour idle expiry, 10,000 entries |

## Gaps

1. Browser clients fetch a ticket from `POST /api/ws-ticket` and offer it in the `Sec-WebSocket-Protocol` header (`luciferase.ticket`, then the ticket); the legacy `luciferase.bearer` form with the base64url key is still accepted. A client that puts the key in a URL is not authenticated.
2. `RenderingServer` does not call `RenderingServerConfig.validate()`. An API key with TLS off starts without TLS unless the caller validates.
3. `secureDefaults()` leaves the keystore path null, and `start()` with TLS then fails with `IllegalStateException`.
4. The keystore check tests existence only.
5. The Origin header is not checked.
6. No key rotation, no per-client identity, and no minimum key length.
7. Secrets (API key, keystore password) are held as plain strings in the configuration record.

## Best practices

1. Run with TLS. The server cannot serve `wss://` without a keystore, so set `keystorePath` through the canonical `SecurityConfig` constructor.
2. Call `RenderingServerConfig.validate()` on any record you build by hand.
3. Generate the API key from a cryptographic random source. The code does not check its length or entropy.
4. Keep `redactSensitiveInfo` true for any server reachable by clients you do not run.
5. Watch `rateLimiter.rejectionCount` in `/api/metrics`. A steady rise suggests a misbehaving or hostile client.
6. Set `maxMessageSizeBytes` and `maxClientsPerServer` for the memory your host can spare.

## References

- [ARCHITECTURE.md](ARCHITECTURE.md): components and known gaps
- [CONFIGURATION.md](CONFIGURATION.md): record fields and defaults
- [API.md](API.md): close codes, error messages, and REST responses

---

**Document Version:** 1.0.0
**Last Updated**: 2026-12-16
