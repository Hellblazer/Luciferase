# WebSocket Streaming API Documentation

**Version:** 1.1.0
**Last Updated**: 2026-12-20

## WebSocket endpoint

**Endpoint:** `ws://<host>:<port>/ws/render`, or `wss://` when TLS is enabled. The port is `RenderingServerConfig.port()` (7090 in `secureDefaults()`).

### Authentication

When `SecurityConfig.apiKey()` is set, the server reads the `Authorization` header of the upgrade request and compares it with `Bearer <apiKey>` in constant time. A missing header, a wrong value, or a host that is blocked by the auth attempt limiter closes the session with 4003.

Clients that can set headers (Java, Node.js, or a proxy) send `Authorization: Bearer <key>`.

Browser WebSocket clients cannot set headers. They exchange the key for a ticket and offer the ticket:

1. `POST /api/ws-ticket` with `Authorization: Bearer <key>` (see [POST /api/ws-ticket](#post-apiws-ticket)). The response carries a random `ticket`.
2. Open the WebSocket with `Sec-WebSocket-Protocol: luciferase.ticket, <ticket>`, the marker first.

A ticket works for one upgrade and expires 30 seconds after it was issued, so what a proxy or a log records on the WebSocket path is useless soon after. A spent, expired or unknown ticket closes the session with 4003 and counts as a failed attempt for the auth limiter. A handshake that offers any other protocol first is refused with 400, so neither key nor ticket is echoed. Neither is ever sent in a URL.

The older browser form, `Sec-WebSocket-Protocol: luciferase.bearer, <base64url(key)>`, is no longer accepted. It put the long-lived key in a header that proxies and logs record. A handshake that offers it is refused with 400 before a session exists, and the key is never echoed. This applies to a server that has an API key; a server with no key makes no such check, since it has no key to leak. If both a ticket and an `Authorization` header are offered, the ticket decides.

**Where the page and the rendering server differ in origin.** The rendering server serves no pages of its own: `voxel-viewer.html` comes from the visualization servers (or any static host), so the page's origin is not the rendering server's, and the ticket request is a cross-origin `fetch` with an `Authorization` header, which the browser preflights. The server answers CORS on `/api/ws-ticket` and nowhere else, and only for origins listed in `RenderingServerConfig.allowedOrigins` (exact origins such as `http://localhost:8080`; empty by default, `*` is refused). A preflight from a listed origin gets 204 with `Access-Control-Allow-Origin`, `-Methods: POST` and `-Headers: Authorization`, ahead of the key check, because a preflight carries no credentials. Any other origin gets no CORS header, so a browser page there cannot read a ticket; a non-browser client is not affected by CORS. The same list admits the page to the WebSocket: the upgrade carries the page's `Origin`, and a server with no key refuses (403) a browser origin that is neither loopback nor listed, while a server with a key and a non-empty list refuses an unlisted one unless it matches the request's `Host`. A client that sends no `Origin` is not checked. **Host.** A server bound to loopback also answers 403, before anything else, to any request (REST or upgrade) whose `Host` is not `localhost`, a loopback address literal or the host of a listed origin: a page that rebinds its own DNS name to 127.0.0.1 is refused. A request with no `Host` header (HTTP/1.0) passes; a server bound beyond loopback does not check `Host`. The same-origin case, where no setting is needed, exists only when a reverse proxy puts the page and the rendering server under one origin.

**A missing `allowedOrigins` entry looks like a network error.** A browser blocks a response without the CORS headers, so the page's `fetch` fails with a network error and not with a status; `render-client.js` treats that like a lost connection and reconnects with backoff. A viewer that never connects and a console CORS message mean the page's origin is not listed.

**What the client derives.** `render-client.js` turns `ws://host:port/...` into `http://host:port/api/ws-ticket` (`wss` into `https`) and drops any path and query. A rendering server behind a proxy that mounts it under a path prefix is not supported by the ticket request. A server with no API key has no ticket endpoint: its 404 tells the client to connect with no credential, and the client does not retry.

**What the client can and cannot tell.** The browser's `open` event fires when the upgrade completes. With a ticket the server accepts the upgrade and then closes the session with 4003 if the ticket was expired, spent or unknown, so `open` is not proof that the key was right. `render-client.js` reports `connected` at `open`, then on a 4003 close reports `statusChange` with `authFailed: true` and stops retrying, so a wrong key or a spent ticket shows as a brief connect followed by an auth failure, not as a refused upgrade. The same holds for a client that sends the `Authorization` header and a wrong key.

### Session states

The server tracks each session in one of three states (`RegionStreamer.ClientSessionState`):

- `CONNECTED`: connected, not yet registered
- `STREAMING`: registered with a viewport; region frames are sent
- `DISCONNECTING`: cleanup in progress

### Close codes

| Code | Meaning | Reason text |
|------|---------|-------------|
| 4001 | Session limit reached (`maxClientsPerServer`) | `Server full` |
| 4002 | Text message larger than `maxMessageSizeBytes` (UTF-8 bytes) | `Message size limit exceeded` |
| 4003 | Missing or wrong `Authorization` header, a missing, expired, spent or unknown ticket, or the host is blocked | `Unauthorized` or `Too many failed authentication attempts` |
| 1001 | Server stopping | `Server shutdown` |
| 1011 | An ERROR message could not be serialized | `Internal error` |

## Client to server messages

All client messages are JSON text frames with a `type` field. The server reads `type`, then the required fields for that type. The `clientId` field must be present, but the server does not use its value. Sessions are keyed by the WebSocket session.

### REGISTER_CLIENT

Sends the initial viewport. On success the session moves to STREAMING and region frames begin in the next streaming cycle.

```json
{
  "type": "REGISTER_CLIENT",
  "clientId": "browser-12345",
  "viewport": {
    "eye":    { "x": 10.0, "y": 5.0, "z": 20.0 },
    "lookAt": { "x": 0.0,  "y": 0.0, "z": 0.0 },
    "up":     { "x": 0.0,  "y": 1.0, "z": 0.0 },
    "fovY": 1.0472,
    "aspectRatio": 1.777777,
    "nearPlane": 0.1,
    "farPlane": 1000.0
  }
}
```

### UPDATE_VIEWPORT

Replaces the stored viewport. The field set is the same as for REGISTER_CLIENT. The session state does not change. An UPDATE_VIEWPORT sent before REGISTER_CLIENT stores the viewport but does not start streaming.

### Viewport fields

`eye` and `lookAt` must differ: a view with no direction has no frustum and would stream nothing, so the server answers REGISTER_CLIENT or UPDATE_VIEWPORT with an ERROR instead.

- `eye`, `lookAt`: point objects with `x`, `y`, `z` (world coordinates)
- `up`: vector object with `x`, `y`, `z`
- `fovY`: vertical field of view in radians. It must be greater than 0 and less than pi. A value of pi or more is rejected, so a field of view sent in degrees (for example 60) is rejected.
- `aspectRatio`: width divided by height. Must be positive.
- `nearPlane`: must be positive.
- `farPlane`: must be greater than `nearPlane`.

## Server to client messages

### ERROR

Sent for any rejected message. The connection stays open unless the close codes above apply.

```json
{ "type": "ERROR", "message": "Invalid viewport: fovY must be in (0, pi)" }
```

Message texts produced by the server:

- `Missing 'type' field`
- `Unknown message type: <type>`
- `Missing 'clientId' field`
- `Missing 'viewport' field`
- `Invalid viewport: fovY must be in (0, pi)`
- `Invalid viewport: nearPlane must be positive`
- `Invalid viewport: farPlane must be > nearPlane`
- `Invalid viewport: aspectRatio must be positive`
- `Invalid viewport: Missing eye, lookAt, or up field`
- `Invalid viewport: Missing eye.x, eye.y, or eye.z field` (and the matching `lookAt.` and `up.` texts)
- `Invalid viewport: Missing fovY, aspectRatio, nearPlane, or farPlane field`
- `Rate limit exceeded`
- `Invalid JSON: <parser message>` (also used for other exceptions while a message is handled)

### Binary region frames

Each region frame is one binary WebSocket message: a 24-byte header followed by the payload. All header and payload integers are little-endian.

```
Offset | Size | Field        | Type   | Description
-------|------|--------------|--------|------------------------------------------------
  0    |  4   | magic        | uint32 | 0x45535652. Bytes on the wire: 52 56 53 45.
  4    |  1   | format       | uint8  | 0x01 = ESVO, 0x02 = ESVT
  5    |  1   | keyType      | uint8  | 0x01 = Morton (every frame the streaming path sends)
  6    |  1   | level        | uint8  | Region key level (RegionId level)
  7    |  1   | reserved     | uint8  | 0x00
  8    |  8   | mortonCode   | uint64 | Morton code of the region grid cell
 16    |  4   | buildVersion | uint32 | Low 32 bits of the per-region build counter
 20    |  4   | dataSize     | uint32 | Payload length in bytes
 24    |  N   | payload      | bytes  | ESVO or ESVT data, possibly GZIP-compressed
```

Frame total size is `24 + dataSize` bytes. The value 0x02 for `keyType` is defined for tetree keys. The streaming path does not produce it.

`mortonCode` encodes the region's grid coordinates `(rx, ry, rz)`. Region size in world units is `(worldMax - worldMin) / 2^level`, and the region's minimum corner is `(rx, ry, rz) * regionSize`. The server reports `worldMin`, `worldMax` and `regionSize` as single values in `/api/info`, since the world is cubic.

`buildVersion` starts at 1 for a region's first build and increases by one for each rebuild after entity changes.

Frames are buffered per client and delivered as separate WebSocket messages. See [PERFORMANCE.md](PERFORMANCE.md#message-batching) for the flush rules.

### Payload

The payload may be GZIP-compressed. Data of 200 bytes or more is GZIP-compressed when the builder serializes it. Data below 200 bytes is sent raw. Detect compression by checking the first two bytes for `0x1F 0x8B`.

After decompression the payload is one of the two structures below. All fields are little-endian.

#### ESVO payload (format 0x01)

Header, 21 bytes:

```
Offset | Size | Field          | Type   | Description
-------|------|----------------|--------|-----------------------------------
  0    |  1   | version        | uint8  | 0x01
  1    |  4   | nodeCount      | uint32 | Number of 8-byte nodes
  5    |  4   | maxDepth       | uint32 | Maximum tree depth reached
  9    |  4   | leafCount      | uint32 | Number of leaf nodes
 13    |  4   | internalCount  | uint32 | Number of internal nodes
 17    |  4   | farPtrCount    | uint32 | Number of far pointers
```

Then `nodeCount` nodes of 8 bytes each (`childDescriptor` int32, `contourDescriptor` int32), then `farPtrCount` int32 far pointers. Total size: `21 + nodeCount*8 + farPtrCount*4`.

Node bit layout (from the `ESVONodeUnified` comment in the render module):

- `childDescriptor`: bits 0-7 leafmask, bits 8-15 childmask, bit 16 far flag, bits 17-30 child pointer, bit 31 valid
- `contourDescriptor`: bits 0-7 contour mask, bits 8-31 contour pointer

#### ESVT payload (format 0x02)

Header, 33 bytes:

```
Offset | Size | Field          | Type   | Description
-------|------|----------------|--------|-----------------------------------
  0    |  1   | version        | uint8  | 0x01
  1    |  4   | nodeCount      | uint32 | Number of 8-byte nodes
  5    |  4   | rootType       | uint32 | Type of node 0: 0-5 for a single root tetrahedron, 6 for a cube root
  9    |  4   | maxDepth       | uint32 | Maximum tree depth reached
 13    |  4   | leafCount      | uint32 | Number of leaf nodes
 17    |  4   | internalCount  | uint32 | Number of internal nodes
 21    |  4   | gridResolution | uint32 | Voxel grid resolution per axis
 25    |  4   | contourCount   | uint32 | Number of contour entries
 29    |  4   | farPtrCount    | uint32 | Number of far pointers
```

Then `nodeCount` nodes (8 bytes each), `contourCount` int32 contour entries, and `farPtrCount` int32 far pointers. Total size: `33 + nodeCount*8 + contourCount*4 + farPtrCount*4`.

`rootType` 6 is a cube root (`ESVTNodeUnified.CUBE_ROOT_TYPE`), which every tree built from voxels or from a Tetree now has. Node 0 is the cube root and its child slots 0-5 are the six root tetrahedra that tile the unit cube: slot `k` is the type-`k` root tetrahedron, over the whole cube, and slots 6 and 7 are empty. They are not octants and they are not a level of the tree: the nodes below slot `k` are Bey children of that tetrahedron. A node's type is in bits 1-3 of its second word (`contourDescriptor`). A tree with `rootType` 0-5 is the older single-root form: node 0 is one tetrahedron, one sixth of the cube. The file readers refuse a file that holds it, with a message that says to rebuild it with `esvt build`; there is no converter, and the build needs the source model. Bit 0 of the second word is the contour clip stamp: a leaf the current builder gave a contour has it set, and a reader clips the ray to that leaf's contour slab only when it is set; a file from an earlier builder has it clear, and its contours only refine the hit.

ESVT `childDescriptor`: bits 0-7 leafmask, bits 8-15 childmask, bit 16 far flag, bits 17-31 child pointer. There is no valid flag: bit 31 is the top bit of the child pointer. A node is valid when its childmask or its leafmask is non-zero. `web/frame-parser.js` reads all 15 bits of it for ESVT (14 for ESVO, where bit 31 is a valid flag).

#### Parsing an ESVO payload

```
1. Check frame length >= 24 and the magic at offset 0.
2. Read dataSize at offset 20. Take payload = frame[24 .. 24 + dataSize].
3. If payload[0] == 0x1F and payload[1] == 0x8B, decompress it (GZIP).
4. Read version at offset 0 (must be 0x01 for ESVO).
5. Read nodeCount at offset 1 and farPtrCount at offset 17.
6. Nodes start at offset 21. Far pointers start at offset 21 + nodeCount*8.
```

## REST endpoints

All REST responses are JSON. When an API key is set, every `/api/` request needs `Authorization: Bearer <key>`.

### GET /api/health

```json
{ "status": "healthy", "uptime": 123456, "regions": 42, "entities": 1567 }
```

- `uptime`: milliseconds since `start()`
- `regions`: regions known to `AdaptiveRegionManager`
- `entities`: entities across those regions

The response is cached for `PerformanceConfig.endpointCacheExpireSec` (1 second in both defaults).

### GET /api/info

```json
{
  "version": "1.0.0-SNAPSHOT",
  "port": 7090,
  "upstreamCount": 2,
  "regionLevel": 4,
  "gridResolution": 64,
  "maxBuildDepth": 8,
  "buildPoolSize": 1,
  "structureType": "ESVO",
  "worldMin": 0.0,
  "worldMax": 1024.0,
  "regionSize": 64.0,
  "regionsPerAxis": 16
}
```

- `upstreamCount` when `redactSensitiveInfo` is true. Otherwise `upstreams` is an array of `{ "uri", "label" }` objects.
- `structureType` is always `"ESVO"`. The server does not report ESVT here.
- `regionsPerAxis` is `2^regionLevel`. `regionSize` is `(worldMax - worldMin) / regionsPerAxis`.

### POST /api/ws-ticket

Present only when an API key is configured. Requires `Authorization: Bearer <key>` like every `/api/` request. No body.

```json
{ "ticket": "k3J...43 characters of base64url...", "expiresInMs": 30000 }
```

The response carries `Cache-Control: no-store`. The ticket is 256 random bits, single-use, valid for `expiresInMs`, and is accepted only in the `Sec-WebSocket-Protocol` offer described under Authentication. The server holds at most 10,000 unspent tickets in insertion order under one lock. Past that, issuing a ticket drops the oldest unspent one, so the newest ticket always redeems and a flood of requests can displace an honest client's ticket only by issuing 10,000 more first. Expiry uses the server's clock.

A request without a valid key gets 401 or 429 with no ticket in the body and none is issued. When `allowedOrigins` lists the request's `Origin`, the response also carries `Access-Control-Allow-Origin` and `Vary: Origin`.

### GET /api/metrics

```json
{
  "builder": { "totalBuilds": 12345, "failedBuilds": 3, "queueDepth": 5, "avgBuildTimeMs": 45.67 },
  "cache": {
    "pinnedCount": 0, "unpinnedCount": 158, "totalCount": 158,
    "totalMemoryBytes": 134217728, "caffeineHitRate": 0.856, "caffeineMissRate": 0.144,
    "caffeineEvictionCount": 23, "memoryPressure": 0.524, "pinsRefused": 0
  },
  "backfill": { "runs": 4, "buildsScheduled": 9, "lastRunBuildsScheduled": 2, "regionsSkipped": 1 },
  "streaming": { "buildRetriesExhausted": 0, "backpressureSkips": 12 },
  "rateLimiter": { "rejectionCount": 17 }
}
```

- `builder` and `cache` are present once the server has started.
- `rateLimiter` is present only when the global HTTP rate limiter is enabled.
- `pinsRefused` counts regions that stayed evictable because the pinned tier was at its cap (see [ARCHITECTURE.md](ARCHITECTURE.md#regioncache)).
- `backfill` counts the retry thread's runs that found dirty regions, the builds those runs scheduled, the builds the last such run scheduled, and the dirty regions skipped because the build queue was above 80% of its depth.
- `streaming.buildRetriesExhausted` counts regions a viewer waited on whose builds failed all 12 retries; `backpressureSkips` counts frames deferred because a client's send slots were full.
- `pinnedCount` is the number of regions pinned by at least one viewing session. `RegionStreamer` pins a region while a session views it (see [ARCHITECTURE.md](ARCHITECTURE.md#regioncache)).
- The response is cached for `endpointCacheExpireSec`.

## HTTP error responses

- `401 Unauthorized`: the `Authorization` header is missing, is not `Bearer`, or does not match the key.

  ```json
  { "error": "Unauthorized" }
  ```

- `429` with `Too many failed authentication attempts`: the client host has sent more than 10 failed attempts in the current 60-second window. The 11th failed attempt gets this response.

  ```json
  { "error": "Too many failed authentication attempts" }
  ```

- `429` with `Too Many Requests`: the global HTTP rate limiter rejected the request.

  ```json
  { "error": "Too Many Requests" }
  ```

## Rate limits and size limits

### Global HTTP

`SecurityConfig.rateLimitEnabled()` and `rateLimitRequestsPerMinute()`. The limit is per client IP over a sliding one-minute window. Rejected requests get `429 Too Many Requests`. `secureDefaults()` uses 100 requests per minute. `permissive()` and `testing()` disable it.

### Per WebSocket session

`StreamingConfig.rateLimitEnabled()` and `maxMessagesPerSecond()`. The default is 100 messages per second in `defaults()` and `secureDefaults()`, and disabled in `testing()`. The window is one second. A message over the limit is not processed. The server sends `{"type":"ERROR","message":"Rate limit exceeded"}`, and the connection stays open.

### Auth attempts per host

More than 10 failed attempts within a 60-second window blocks the host. On the WebSocket the session closes with 4003 and reason `Too many failed authentication attempts`. On REST the response is 429. A successful authentication clears the host's counter. Counters are kept per remote IP for up to one hour without use.

### Message size

`StreamingConfig.maxMessageSizeBytes()`, 65536 by default. The size is counted in UTF-8 bytes. A larger message closes the session with 4002. The size check runs before the rate limit check.

### Session limit

`StreamingConfig.maxClientsPerServer()`: 50 by default, 10 in `testing()`. The check and the insert are done under one lock, so concurrent connects cannot exceed the limit. A connect over the limit is closed with 4001.

### Backpressure

`StreamingConfig.maxPendingSendsPerClient()`: 50 by default, 20 in `testing()`. The session's pending-send counter counts frames that are buffered or in flight; a frame releases its slot when the send completes. A region whose send would exceed the limit is deferred and sent on a later streaming cycle, not dropped.

## Example JavaScript client

The client takes an optional API key. With no key it works against a server that has none. With a key, it first fetches a ticket and offers the ticket in `Sec-WebSocket-Protocol`, as described in the authentication section above.

```javascript
class StreamClient {
  constructor(url, apiKey = null) {
    this.url = url;
    this.apiKey = apiKey;
    this.clientId = 'browser-' + Date.now();
    this.ws = null;
  }

  async connect() {
    // A browser WebSocket cannot set an Authorization header. Exchange the key for a single-use ticket over an
    // ordinary HTTPS request, then offer ['luciferase.ticket', ticket]; the server echoes only the marker, so
    // the marker must be offered FIRST (any other first protocol is refused with 400). Non-browser clients
    // may send "Authorization: Bearer <key>" on the upgrade instead. Use wss:// and https://.
    let protocols;
    if (this.apiKey) {
      const ticketUrl = this.url.replace(/^ws/i, 'http').replace(/\/ws\/render.*$/, '/api/ws-ticket');
      const res = await fetch(ticketUrl, { method: 'POST', headers: { Authorization: `Bearer ${this.apiKey}` } });
      if (!res.ok) throw new Error(`ticket request refused: HTTP ${res.status}`);
      protocols = ['luciferase.ticket', (await res.json()).ticket];
    }
    this.ws = new WebSocket(this.url, protocols);

    this.ws.binaryType = 'arraybuffer';  // Required: receive binary as ArrayBuffer

    this.ws.onopen = () => {
      console.log('Connected to rendering server');
      this.register();
    };

    this.ws.onmessage = (event) => {
      if (typeof event.data === 'string') {
        const msg = JSON.parse(event.data);
        if (msg.type === 'ERROR') console.error('Server error:', msg.message);
      } else {
        this.handleFrame(event.data);
      }
    };
    this.ws.onclose = (event) => console.log(`Closed: ${event.code} ${event.reason}`);
  }

  register() {
    this.send({
      type: 'REGISTER_CLIENT',
      clientId: this.clientId,
      viewport: this.viewport({ x: 10, y: 5, z: 20 }, { x: 0, y: 0, z: 0 })
    });
  }

  updateViewport(eye, lookAt) {
    this.send({
      type: 'UPDATE_VIEWPORT',
      clientId: this.clientId,
      viewport: this.viewport(eye, lookAt)
    });
  }

  viewport(eye, lookAt) {
    return {
      eye,
      lookAt,
      up: { x: 0, y: 1, z: 0 },
      fovY: Math.PI / 3,                          // radians
      aspectRatio: window.innerWidth / window.innerHeight,
      nearPlane: 0.1,
      farPlane: 1000.0
    };
  }

  send(message) {
    this.ws.send(JSON.stringify(message));
  }

  handleFrame(buffer) {
    const view = new DataView(buffer);
    if (buffer.byteLength < 24 || view.getUint32(0, true) !== 0x45535652) {
      console.error('Invalid region frame');
      return;
    }
    const format = view.getUint8(4);             // 1 = ESVO, 2 = ESVT
    const level = view.getUint8(6);
    const mortonCode = view.getBigUint64(8, true);
    const buildVersion = view.getUint32(16, true);
    const dataSize = view.getUint32(20, true);
    if (buffer.byteLength < 24 + dataSize) {
      console.error('Truncated frame');
      return;
    }
    const payload = new Uint8Array(buffer, 24, dataSize);
    // If payload[0] === 0x1F && payload[1] === 0x8B, inflate it with
    // new DecompressionStream('gzip') before parsing the ESVO or ESVT structure.
    console.log(`region morton=${mortonCode} level=${level} format=${format} build=${buildVersion}`);
  }
}

const client = new StreamClient('ws://localhost:7090/ws/render');
client.connect();
```

## Protocol version

`ProtocolConstants.PROTOCOL_VERSION` is 1. The `/ws/render` wire format has no version field, and there is no version negotiation.

---

**Document Version:** 1.1.0
**Last Updated**: 2026-12-20
