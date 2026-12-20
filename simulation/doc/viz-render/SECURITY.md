# Security Architecture

**Version:** 1.0.0
**Last Updated**: 2026-12-20
**Status:** Controls described below are implemented in code. Two startup checks are not enforced by default. Browser clients authenticate with a short-lived ticket in the `Sec-WebSocket-Protocol` header; the key itself is never accepted there. See [Gaps](#gaps).

## Overview

The rendering server has five groups of controls: TLS, API key authentication, three rate limits, size and count limits, and input checks. Each group works on its own. A failure in one does not disable the others, except where a control is off by configuration.

The defaults that matter most are set by `RenderingServerConfig.secureDefaults(apiKey)`. The `defaults()` and `testing()` factories have no authentication, no TLS, and no rate limits.

## Network exposure

The listener binds loopback (`127.0.0.1`) unless `RenderingServerConfig.bindHost` is set, so a server started with the default configuration cannot be reached from another machine. It can still be reached from a web page open in a browser on this machine, because a browser will connect to `ws://127.0.0.1`. Two checks cover that, both described under Layer 2: every request names this machine in `Host` (a page that rebinds its own DNS name to 127.0.0.1 is refused), and the WebSocket upgrade checks `Origin`, so a keyless server admits a browser page only from a loopback origin or one listed in `allowedOrigins`. A page served from another loopback port, such as `http://localhost:3000`, is a loopback origin and is admitted. Exposing it is a deliberate step: set `bindHost` to an interface address, or to `0.0.0.0` for every interface, and turn on TLS and an API key. `start()` logs a warning for each of two cases when the listener is not loopback: no API key (anyone who can connect reads the entity stream and metrics) and no TLS (traffic, and the key if there is one, crosses the network in clear text). `start()` still starts; `RenderingServerConfig.validate()` refuses both, so call it where the configuration is built. The loopback default was chosen in Luciferase-8znoq.67 because the server has no per-client identity: an unconfigured server is for this machine only. It applies to every `RenderingServerConfig` factory, `secureDefaults()` included, and was confirmed by the owner on 2026-12-20. See `CONFIGURATION.md`, "Bind address".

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
- Every WebSocket upgrade to `/ws/render` must carry the same header, or, for a browser, a valid ticket (below). Otherwise the session closes with 4003 and reason `Unauthorized`.
- The comparison is `MessageDigest.isEqual` between the full header value and `"Bearer " + key`. For equal-length values the comparison does not stop at the first differing byte. For different lengths, `MessageDigest.isEqual` returns false immediately, so the key length is not hidden.
- A missing header, a malformed header and a wrong key all count as failed attempts for the auth limiter (Layer 3c).

A browser WebSocket cannot set that header, so browsers use a ticket. The client calls `POST /api/ws-ticket` with
`Authorization: Bearer <key>` (an ordinary authenticated request), receives a random single-use ticket, and offers
it in the `Sec-WebSocket-Protocol` header as two protocols, the marker first and the ticket second:

```http
Sec-WebSocket-Protocol: luciferase.ticket, dK3...
```

A ticket is 256 random bits, works for one upgrade, expires 30 seconds after issue, and the server holds at most
10,000 unspent ones in insertion order (past that, issuing one drops the oldest, so the newest always redeems). A spent, expired or unknown ticket closes the session with 4003 and counts once toward the
per-IP lockout (Layer 3c), on the same limiter as wrong keys and the REST path. The marker must be first: the
server echoes the first offered protocol before authentication runs, and a handshake that offers anything else
first is refused with 400, so neither key nor ticket is echoed. Neither is read from the URL query.

The earlier form, `Sec-WebSocket-Protocol: luciferase.bearer, <base64url(key)>`, put the long-lived key in a request header. It is no longer accepted on a server that has a key: the handshake is refused with 400 before a session exists, and nothing is echoed. A server with no key does not make that check, because it has no key to leak; it accepts any sub-protocol offer. A request that carries both a ticket and an `Authorization` header is judged on the ticket.

**The ticket request and CORS.** The page that holds the key is usually served by another server (the visualization servers serve `voxel-viewer.html`), so `POST /api/ws-ticket` is a cross-origin request that the browser preflights. The server answers CORS on that one path only, ahead of the key check, and only for origins in `RenderingServerConfig.allowedOrigins`. The list is empty by default and takes exact origins; `*` is refused. An origin not on the list gets no CORS header, so a page there cannot read a ticket. This is a browser-side protection: a non-browser client is not subject to it.

**What the ticket does and does not protect.**

- The bundled client sends no key on the upgrade request, the one place a proxy or an access log was most likely to record it. The server still accepts `Authorization` there from non-browser clients. It does not hide the key from the ticket request, which carries `Authorization: Bearer <key>` like any REST call.
- A TLS-terminating proxy, any logging that records request headers, and browser developer tools see the key on that request. Over plain `http://` the key is on the wire; a ticket does not help without TLS.
- When the key reaches the page as `?apiKey=` in its URL, as `voxel-viewer.html` allows, it is also in browser history, `Referer` headers and the logs of the server that serves the page. A ticket does not change that. Serve the page with the key in a place the URL does not carry, or accept that exposure.
- A ticket is not bound to a client address or to an `Origin`. A ticket read from a log or from the page can be used once, within 30 seconds, by anyone who has not been beaten to it by the real client.
- A page the operator did not list in `allowedOrigins` cannot read a ticket in a browser; nothing stops a non-browser client that holds the key.
- **What a listed origin can do.** `allowedOrigins` decides which pages a browser lets read the ticket response. It is not authentication. A listed page that holds the key, or any script running in it, can mint tickets freely; list only origins you trust with the key.
- **Unlisted origins and the lockout.** A preflight or a cross-origin request from an unlisted origin carries no credentials, reaches the `/api/*` key check, and counts as a failed attempt on the per-IP limiter (Layer 3c). A misconfigured page, or any site that makes the browser send such requests to a server on the visitor's own machine, can trip the lockout for that address. A simple GET did the same before CORS existed, so this is not new, but it is now documented.

**Origin check on the upgrade.** A browser sends an `Origin` header on a WebSocket upgrade and a page cannot change it, so the server checks it before it accepts the handshake. A request with no `Origin` header is not a browser and connects as before. Otherwise:

- an origin in `allowedOrigins` is admitted, on any server;
- on a server with no API key, any other origin is refused with 403 unless it is loopback (`localhost`, `127.0.0.0/8`, `[::1]`, any port, `http` or `https`). A page opened from `file://` sends the origin `null` and is refused: serve the page from a loopback `http` origin or list its origin. A page on another local service, such as `http://localhost:3000`, is admitted, because it is a loopback origin;
- on a server with a key and an empty `allowedOrigins`, the origin is not checked: the page cannot read a ticket, and the ticket is the credential;
- on a server with a key and a non-empty list, an unlisted origin is refused with 403 unless it matches the `Host` header of the request, which is the same-origin case behind a reverse proxy. A keyless server does not use the `Host` match, because a page that rebinds its own name to 127.0.0.1 would match it.

A 403 here is not a failed authentication and does not count toward the lockout. The Origin check covers the `/ws/render` upgrade only. It stops a web page on a non-loopback origin from opening the socket; a page served from another loopback port is admitted. It does not stop a program that sets its own `Origin`, because the header is under a non-browser client's control; for that the API key is the control. An origin with user info, a path, a query or a fragment is not one a browser sends and is never loopback; `::ffff:127.0.0.1` is the loopback address and is admitted; an upper-case scheme or a trailing dot on the host is refused. The refusal is written to the log for the first case and every 100th, with the client's value cut to 80 characters and control characters replaced.

**Host check (loopback bind).** A page that points its own DNS name at 127.0.0.1 ("DNS rebinding") is same-origin with the REST endpoints, so `Origin` does not protect them, but its name is in `Host`. When the server is bound to a loopback address, every request, REST and WebSocket upgrade alike, must carry a `Host` whose host is `localhost`, a loopback address literal (`127.0.0.1`, `[::1]`, any port), or the host of an origin in `allowedOrigins`; any other request is refused with 403 before any endpoint, rate limiter or failed-attempt limiter, on a server with a key as well as one without. The header is parsed as an authority: user info, a path, a query or a fragment, `localhost.evil.example` and `127.0.0.1.evil.example` do not match, and nothing is resolved. A request with no `Host` header (HTTP/1.0) cannot come from a browser and is admitted. A server bound to a non-loopback address is not checked, because its own name is not known to it. Behind a reverse proxy on the same machine, the name the proxy sends in `Host` is the public one: list the public origin in `allowedOrigins`, or have the proxy send `Host: localhost`. The portal's `SpatialInspectorServer` makes the same check on its loopback default, for `localhost` and loopback literals only, with no list.

**Behind a reverse proxy.** The limiters in Layer 3 count requests by the peer address, which behind a proxy is the proxy's, so more than ten failed attempts in a minute from any one client block every client. `RenderingServerConfig.trustedProxies` names the proxy addresses (IP literals, not names or ranges; empty by default, which ignores `X-Forwarded-For`). When the direct peer is one of them, the address a request counts against is the right-most `X-Forwarded-For` entry that is not itself a trusted proxy; a header that does not parse is ignored, and so is the header from a peer that is not listed or is not an address literal (a scoped link-local address, for example). Every `X-Forwarded-For` line is read and joined in order, so a proxy that adds its own line (HAProxy `option forwardfor`) is read like one that appends to the client's. List only addresses that you control and that no other program can connect from, and make sure the proxy appends to `X-Forwarded-For` or adds its own line: a listed address is believed about every client it names. A proxy on the same machine listed as `127.0.0.1` makes every local process a trusted proxy, and any of them can name any address. A client that connects from an unlisted address has its header ignored. The general rate limiter tracks at most 10,000 addresses and drops any that is idle for a window; at the cap it drops one to admit the next (possibly the newcomer), which restarts that address's window, so 10,000 distinct addresses are needed to gain anything. The setting applies to the REST limiters and to the WebSocket failed-attempt limiter, not to the `Origin` check.

When the key is null, authentication is skipped. `SecurityConfig.permissive()` sets the key to null. That mode is for local development.

### Limits

- Browser WebSocket clients cannot send this header. They fetch a ticket from `POST /api/ws-ticket` and offer it in the `Sec-WebSocket-Protocol` header as `luciferase.ticket` followed by the ticket, with the marker first. The legacy `luciferase.bearer` form is refused. The server does not read a query parameter.
- The Origin header of the upgrade request is checked as described above; that is a browser-side protection, not authentication.
- There is one shared key. The code has no per-client identity, no key rotation mechanism, and no key hashing. The key sits in the `SecurityConfig` record as plain text.
- The code does not enforce a minimum key length.

## Layer 3: Rate limits

There are three independent limiters.

### 3a. Global HTTP rate limit

- Scope: HTTP requests, per client IP address (the forwarded client when the peer is a trusted proxy; see "Behind a reverse proxy" under Layer 2). It runs before the CORS and key handlers, so a listed-origin preflight counts against it.
- Mechanism: `RateLimiter` keeps a sliding one-minute window of timestamps per IP. It counts requests and rejects when the count is at the limit.
- Settings: `SecurityConfig.rateLimitEnabled()` and `rateLimitRequestsPerMinute()`. `secureDefaults()` uses 100. `permissive()` disables it.
- Response: `429` with `{"error":"Too Many Requests"}`. The rejection count is reported at `/api/metrics` as `rateLimiter.rejectionCount`.

### 3b. Per-session WebSocket message rate limit

- Scope: JSON messages from one WebSocket session.
- Mechanism: `ClientRateLimiter` counts messages in a one-second window.
- Settings: `StreamingConfig.rateLimitEnabled()` and `maxMessagesPerSecond()`. The default is 100 messages per second. `testing()` disables it.
- Response: the message is not processed. The server sends `{"type":"ERROR","message":"Rate limit exceeded"}`. The connection stays open.

### 3c. Failed authentication attempts per host

- Scope: failed authentication attempts, per remote host. REST uses the client IP. WebSocket uses the remote socket address. Both use the forwarded client when the peer is a trusted proxy. A preflight answered for a listed origin is not an attempt.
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

1. Browser clients fetch a ticket from `POST /api/ws-ticket` and offer it in the `Sec-WebSocket-Protocol` header (`luciferase.ticket`, then the ticket); the legacy `luciferase.bearer` form is refused. A client that puts the key in a URL is not authenticated.
2. `RenderingServer` does not call `RenderingServerConfig.validate()`. An API key with TLS off starts without TLS unless the caller validates.
3. `secureDefaults()` leaves the keystore path null, and `start()` with TLS then fails with `IllegalStateException`.
4. The keystore check tests existence only.
5. The Origin check protects against web pages, not against programs: a non-browser client sets any `Origin` it likes. A keyless loopback server still admits any page on a loopback origin, including another local service's page.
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
**Last Updated**: 2026-12-20
