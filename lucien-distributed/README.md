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

- `com.hellblazer.luciferase.lucien.distributed` (3 main classes): `TlsTransport` (server and channel builders on the
  JDK TLS provider), `TransportSecurity` (secure-by-default checks), `RankBounds`.
- `com.hellblazer.luciferase.lucien.balancing.grpc` (3 main classes): `BalanceCoordinatorClient`,
  `BalanceCoordinatorServer`, `GrpcBalanceExchange`.
- `com.hellblazer.luciferase.lucien.forest.ghost.grpc` (9 main classes): ghost transport, including
  `GrpcGhostChannel`, `GhostExchangeServiceImpl`, `GhostServiceClient`, `GhostCommunicationManager`,
  `SimpleServiceDiscovery`, `ProtobufConverters`, and the key serializers `MortonKeySerde`, `PrismKeySerde`,
  `TetreeKeySerde`.
- Tests: 28 `.java` files under `src/test/java`.

## Dependencies

From `lucien-distributed/pom.xml`:

- `lucien` (the spatial index module)
- `common`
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
  its `validFor` ends for as long as its member is active.
  - A server rejects a departed member's next call at once, because the interceptor runs on every call.
  - A client refuses a server that left the view on its next call, whether or not that server closes the connection:
    a channel built by `TlsTransport` re-runs the verifier over the certificate of the server that last answered
    before it sends each call, refuses with `UNAVAILABLE`, sends nothing, and drops the connection. Every call is then
    refused for two seconds, longer than the client's TLS session timeout, so the redial is a full handshake that
    verifies whatever answers and cannot resume a session that skips the verifier. An open stream is rechecked on its messages once a
    second. The first call on a new connection has no remembered certificate; that connection was verified at its
    handshake.
  - A server built by `TlsTransport` also closes each connection after five minutes (gRPC adds about 10% jitter) and
    allows 30 seconds for calls in flight. A stream therefore ends with `UNAVAILABLE` after about 5.5 minutes, and the
    caller must restart it; nothing in this module reconnects a stream.
  - The client keeps TLS sessions for one second only, because JDK session resumption skips the trust manager. Each
    reconnect after that pays a full Ed25519 handshake and one verifier call.
- Plaintext is an explicit opt-out for tests and loopback development: `ServerAuth.insecure()` and
  `GrpcCredentialFactory.insecureChannel()`. Each component built with it logs a `SECURITY WARNING` at WARN.
- Every rank a request carries is checked against `[0, maxRank]` (default 1048576) and rejected `INVALID_ARGUMENT`
  otherwise, before any state is touched: the `requester_rank` or `initiator_rank` of each unary request, the
  `responder_rank` of a violation batch and the `source_rank` of each violation in it, the `owner_rank` of each
  streamed ghost insert and update, and the `refinements_per_rank` keys of each streamed balance update (the last two
  end the stream). A sender that is not an active member cannot inject a rank; a claimed rank must be in range; a rank
  is not bound to the authenticated member, so any active member may claim any rank in range. Binding a rank to an
  identity is part of the identity and certificate work in `Luciferase-ah3`. Boundary-key lists and violation lists are
  capped at 65536 and sync tree-id lists at 4096; a response, ghost or refinement, is capped at a million ghost
  elements. Inbound messages are bounded (`GrpcServerHardening`, 4 MiB by default).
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
