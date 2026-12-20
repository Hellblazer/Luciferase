# Lucien Distributed

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

## Purpose

`lucien-distributed` holds the gRPC transport for the `lucien` spatial indexes: the client and server
classes that exchange ghost entities and tree-balancing violations between processes. The core index code
(Octree, Tetree, Prism, SFCArrayIndex, PyramidIndex, forest, balancing logic) stays in `lucien`, which has
no gRPC client classes.

## Contents

Counts are from the tree on 2026-12-16.

- `com.hellblazer.luciferase.lucien.distributed` (3 main classes): `TlsTransport` (server and channel builders on the
  JDK TLS provider), `TransportSecurity` (secure-by-default checks), `RankBounds`.
- `com.hellblazer.luciferase.lucien.balancing.grpc` (3 main classes): `BalanceCoordinatorClient`,
  `BalanceCoordinatorServer`, `GrpcBalanceExchange`.
- `com.hellblazer.luciferase.lucien.forest.ghost.grpc` (9 main classes): ghost transport, including
  `GrpcGhostChannel`, `GhostExchangeServiceImpl`, `GhostServiceClient`, `GhostCommunicationManager`,
  `SimpleServiceDiscovery`, `ProtobufConverters`, and the key serializers `MortonKeySerde`, `PrismKeySerde`,
  `TetreeKeySerde`.
- Tests: 26 `.java` files under `src/test/java`.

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
  has not been measured. A server closes each connection after five minutes so a client verifies it again.
- Plaintext is an explicit opt-out for tests and loopback development: `ServerAuth.insecure()` and
  `GrpcCredentialFactory.insecureChannel()`. Each component built with it logs a `SECURITY WARNING` at WARN.
- Every request that carries a rank has it checked against `[0, maxRank]` (default 1048576) and rejected
  `INVALID_ARGUMENT` otherwise. A sender that is not an active member cannot inject a rank; a claimed rank must be in
  range; a rank is not bound to the authenticated member, so any active member may claim any rank in range. Binding a
  rank to an identity is part of the identity and certificate work in `Luciferase-ah3`. The two streaming RPCs carry
  no rank. Boundary-key lists and violation lists are capped at 65536 and sync tree-id lists at 4096; a response is
  capped at a million ghost elements. Inbound messages are bounded (`GrpcServerHardening`, 4 MiB by default).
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
