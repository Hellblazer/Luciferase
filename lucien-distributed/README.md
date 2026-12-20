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

- `com.hellblazer.luciferase.lucien.distributed` (2 main classes): `TransportSecurity` (secure-by-default checks), `RankBounds`.
- `com.hellblazer.luciferase.lucien.balancing.grpc` (3 main classes): `BalanceCoordinatorClient`,
  `BalanceCoordinatorServer`, `GrpcBalanceExchange`.
- `com.hellblazer.luciferase.lucien.forest.ghost.grpc` (9 main classes): ghost transport, including
  `GrpcGhostChannel`, `GhostExchangeServiceImpl`, `GhostServiceClient`, `GhostCommunicationManager`,
  `SimpleServiceDiscovery`, `ProtobufConverters`, and the key serializers `MortonKeySerde`, `PrismKeySerde`,
  `TetreeKeySerde`.
- Tests: 23 `.java` files under `src/test/java`.

## Dependencies

From `lucien-distributed/pom.xml`:

- `lucien` (the spatial index module)
- `common`
- `grpc` (protocol buffer definitions)
- `grpc-netty-shaded` (runtime scope; the transport, loaded through gRPC's service providers)
- Test scope: `grpc-inprocess`, `junit-jupiter`, `mockito-core`, `logback-classic`

## Security

The ghost and balance servers and clients are secure by default (RDR-005, RDR-013). There is no constructor
without credentials, and a `null` is refused.

- A server takes a `GrpcCredentialFactory.ServerAuth`: mTLS credentials plus the `PeerAuthInterceptor` that verifies
  each caller's certificate through a `PeerVerifier`. A client takes `ChannelCredentials`.
  `GhostCommunicationManager` hosts the ghost server; `BalanceCoordinatorServer.buildServer` hosts the balance server.
- In a Fireflies cluster, `simulation`'s `FirefliesGrpcSecurity.forMember(member, kerl, view, clock, validFor)` builds
  both from the member the `View` was constructed with. The verifier checks the certificate's signature against the key
  the KERL commits to for that member and that the member is in the active view; a distinguished-name match alone is
  not accepted. The client verifies the server the same way.
- Plaintext is an explicit opt-out for tests and loopback development: `ServerAuth.insecure()` and
  `GrpcCredentialFactory.insecureChannel()`. Each component built with it logs a `SECURITY WARNING` at WARN.
- Every request's claimed rank must lie in `[0, maxRank]` (default 1048576) and is rejected `INVALID_ARGUMENT`
  otherwise. Boundary-key lists are capped at 65536 and sync tree-id lists at 4096. Inbound messages are bounded
  (`GrpcServerHardening`, 4 MiB by default).
- Certificates last for the `validFor` given to `forMember`. There is no rotation hook in Delos, so a process must
  rebuild its servers and channels before the window ends (`Luciferase-ah3`).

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
