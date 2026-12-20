# Lucien Distributed

**Last Updated**: 2026-12-20
**Status**: Active
**Owner**: Project Maintainers

## Purpose

`lucien-distributed` holds the gRPC transport for the `lucien` spatial indexes: the client and server
classes that exchange ghost entities and tree-balancing violations between processes. The core index code
(Octree, Tetree, Prism, SFCArrayIndex, PyramidIndex, forest, balancing logic) stays in `lucien`, which has
no gRPC client classes.

## Contents

Counts are from the tree on 2026-12-20.

- `com.hellblazer.luciferase.lucien.distributed` (4 main classes): `TlsTransport` (server and channel builders on the
  JDK TLS provider), `TransportSecurity` (secure-by-default checks), `RankBounds`, `SerialMessages` (one stream message at
  a time, in order, with gRPC flow control).
- `com.hellblazer.luciferase.lucien.balancing.grpc` (3 main classes): `BalanceCoordinatorClient`,
  `BalanceCoordinatorServer`, `GrpcBalanceExchange`.
- `com.hellblazer.luciferase.lucien.forest.ghost.grpc` (9 main classes): ghost transport, including
  `GrpcGhostChannel`, `GhostExchangeServiceImpl`, `GhostServiceClient`, `GhostCommunicationManager`,
  `SimpleServiceDiscovery`, `ProtobufConverters`, and the key serializers `MortonKeySerde`, `PrismKeySerde`,
  `TetreeKeySerde`.
- Tests: 33 `.java` files under `src/test/java`.

## Dependencies

From `lucien-distributed/pom.xml`:

- `lucien` (the spatial index module)
- `common`, and the `common` test-jar at test scope (`TestClock`)
- `grpc` (protocol buffer definitions)
- `grpc-netty-shaded` (compile scope: `TlsTransport` builds the netty server and channel directly)
- Test scope: `grpc-inprocess`, `junit-jupiter`, `mockito-core`, `logback-classic`, `logback-core`

## Security

The ghost and balance servers and clients are secure by default (RDR-005, RDR-013). No host or client can be built
without credentials, and a `null` is refused. The service implementations themselves (`GhostExchangeServiceImpl`,
`BalanceCoordinatorServer`'s constructors) hold no credentials; the host that serves them does.

- A server takes a `GrpcCredentialFactory.ServerAuth`: mTLS credentials plus the `PeerAuthInterceptor` that verifies
  each caller's certificate through a `PeerVerifier`. A client takes `ChannelCredentials`.
  `GhostCommunicationManager` hosts the ghost server; `BalanceCoordinatorServer.buildServer` hosts the balance server.
- In a Fireflies cluster, `simulation`'s `FirefliesGrpcSecurity.forMember(member, kerl, view, clock, validFor)` builds
  both from the member the `View` was constructed with. The verifier checks the certificate's signature against the key
  the KERL commits to for that member and that the member is in the active view; a distinguished-name match alone is
  not accepted. The client verifies the server the same way, using
  `GrpcCredentialFactory.mtlsChannel(key, cert, PeerVerifier)`. The two-argument `mtlsChannel(key, cert)` encrypts and
  presents an identity but accepts any server, so a client built on it cannot tell a member from an impostor; it is
  deprecated, and only `forMember` or the three-argument overload authenticates the server.
- Delos member certificates are Ed25519, which grpc-netty-shaded's BoringSSL cannot present, so `TlsTransport` runs TLS
  (1.3 and 1.2) on the JDK provider. The throughput of the JDK provider against BoringSSL on the larger sync messages
  has not been measured.
- Revocation and its window. There is no revocation except leaving the active view, and a certificate stays valid until
  its `validFor` ends for as long as its member is active. Every figure below is counted from the moment the member
  leaves the active view, which Fireflies decides and this module does not bound.
  - A server rejects a departed member's next call at once, because the interceptor runs on every call.
  - A server closes a departed member's open stream, with or without traffic, `UNAUTHENTICATED`, within 1.25 seconds:
    `PeerAuthInterceptor` verifies each open call's peer again at most once a second, on the call's messages and on a
    timer. There is one timer task per server, which runs only while a call is open and ticks four times a second; a
    message that arrives inside that window can still be served. This holds on a server not built by `TlsTransport` too,
    because it is the interceptor that does it. A close that races a handler's own completion shows the handler an
    `IllegalStateException` on its response observer.
  - Separately, a server built by `TlsTransport` closes each connection after five minutes, so a stream ends
    `UNAVAILABLE` between 5 and 6 minutes after its connection opened (gRPC draws each connection's age between 90% and
    110% of five minutes, 4.5 to 5.5 minutes, read from `NettyServer` in grpc-netty-shaded 1.77.0, and allows 30 seconds
    for calls in flight). That is a connection limit, not part of the revocation window. Nothing in this module
    reconnects a stream.
  - A client refuses a server that left the view on its next call, whether or not that server closes the connection:
    a channel built by `TlsTransport` re-runs the verifier over the certificate of the server the channel's last call
    went to, before it sends each call, and refuses with `UNAVAILABLE`. A call that races a refusal can still send its
    stream-creation frame before it is cancelled; nothing else is sent. The channel is then dropped, every call is
    refused for two seconds (longer than the client's TLS session timeout), and the cached TLS sessions are invalidated
    at the refusal and again at the first call after the hold, so the redial is a full handshake that verifies whatever
    answers.
  - A client cancels a departed server's open calls and streams, `UNAVAILABLE`, within about a second: one timer task
    per channel rechecks every open call once a second, with or without traffic. The task runs only while a call is
    open.
  - Limits of the client check. Each call keeps its own certificate, taken from the transport attributes when gRPC
    creates its stream, before any header, so a server that answers Trailers-Only or never answers is covered once its
    stream exists. The pre-call check uses the certificate of the server the channel's last call went to, so use one channel per
    server (the ghost and balance clients and `GrpcBubbleNetworkChannel` do). A call still waiting for a connection,
    and a connection still in its handshake, are covered by the handshake's verification only. A call that finished
    before the member left is not undone, and a message already sent is not recalled. A stream whose certificate
    cannot be read is refused, not served.
  - The client keeps TLS sessions for one second only, because JDK session resumption skips the trust manager. Each
    reconnect after that pays a full Ed25519 handshake and one verifier call.
- Plaintext is an explicit opt-out for tests and loopback development: `ServerAuth.insecure()` and
  `GrpcCredentialFactory.insecureChannel()`. Each component built with it logs a `SECURITY WARNING` at WARN.
- Every rank a request carries is checked against `[0, maxRank]` (default 1048576) and rejected `INVALID_ARGUMENT`
  otherwise. A unary request is rejected before it is counted or handed to a provider or a task: the `requester_rank`
  or `initiator_rank` of each request, and the `responder_rank` of a violation batch and the `source_rank` of each
  violation in it. A streamed message is checked first thing in the stream's serial task, before it is converted or
  reaches the provider, and a bad rank ends the stream: the `owner_rank` of each ghost insert and update, and the
  `refinements_per_rank` keys of each balance update. Every rejection, unary or streamed, is counted once in
  `rejectedCount` and not in `requestCount`. The clients check the ranks in what a server answers and reject the whole
  response, before anything of it is stored or returned: the `owner_rank` of each ghost element and the `source_rank`
  of each ghost batch (ghost batch, sync response, refinement response), the `requester_rank` and `responder_rank` of a
  refinement response and of a violation batch, the `source_rank` of each violation, and the keys of `ghosts_per_rank`,
  `remotes_per_rank` and `refinements_per_rank`; this covers the blocking calls, the batched refinement and the stream.
  A client takes `maxRank` from its constructor (`GhostCommunicationManager` passes its own) and uses the default when
  built without one. A sender that is not an active member cannot inject a rank; a claimed rank must be in range; a rank
  is not bound to the authenticated member, so any active member may claim any rank in range. Binding a rank to an
  identity is part of the identity and certificate work in `Luciferase-ah3`.
- Sizes are bounded. Boundary-key lists and violation lists are capped at 65536 and sync tree-id lists at 4096, each
  rejected before the request is counted or reaches the provider. A ghost response is capped at a million ghost
  elements, checked up front or while the response is built. A balance refinement response is capped at a million
  elements as well, and the provider is told the cap (`BalanceProvider.getGhostElementsForRefinement(request,
  maxElements)`): a provider that overrides that method and stops at the cap plus one never holds more; the default
  builds the provider's whole list first, so for a provider that does not override it the server refuses an over-cap
  answer after the list exists. Inbound messages are bounded by default (`GrpcServerHardening`, 4 MiB), on the servers and on the ghost and balance
  clients. Each stream's messages run one at a time, in order, with gRPC flow control (`SerialMessages`); a handler that
  throws ends its stream with `INTERNAL`. A server holds at most 1024 streams per service.
- Certificates last for the `validFor` given to `forMember`, and an expired certificate makes every peer reject the
  process. There is no rotation (Delos has no hook for it, `Luciferase-ah3`): a process must rebuild its servers and
  channels before the window ends, and nothing does that automatically.
- A rejected peer sees only `UNAUTHENTICATED`. The reason (outside the validity window, not in the active view,
  signature does not verify) is logged at debug level on the rejecting side. A peer that is not yet in the local active
  view is also rejected, so two nodes can refuse each other for a short time while their views converge.

## Relation to lucien

`lucien` defines the interfaces these classes implement: `GhostChannel` and `GhostExchange`
(in `forest/ghost`), and `RefinementExchange` and `ViolationExchange` (in `balancing`). For example,
`GrpcGhostChannel` implements `GhostChannel`, and `GrpcBalanceExchange` implements both balance
exchange interfaces. A process that does not need network transport depends on `lucien` alone.

## Building and testing

```bash
mvn -pl lucien-distributed -am test
```

The ghost performance benchmark lives in `src/test/java/com/hellblazer/luciferase/lucien/ghost/`
(`GhostPerformanceBenchmark`).
