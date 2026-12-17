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

- `com.hellblazer.luciferase.lucien.balancing.grpc` (3 main classes): `BalanceCoordinatorClient`,
  `BalanceCoordinatorServer`, `GrpcBalanceExchange`.
- `com.hellblazer.luciferase.lucien.forest.ghost.grpc` (9 main classes): ghost transport, including
  `GrpcGhostChannel`, `GhostExchangeServiceImpl`, `GhostServiceClient`, `GhostCommunicationManager`,
  `SimpleServiceDiscovery`, `ProtobufConverters`, and the key serializers `MortonKeySerde`, `PrismKeySerde`,
  `TetreeKeySerde`.
- Tests: 22 `.java` files under `src/test/java`.

## Dependencies

From `lucien-distributed/pom.xml`:

- `lucien` (the spatial index module)
- `common`
- `grpc` (protocol buffer definitions)
- `grpc-netty-shaded` (runtime scope; the transport, loaded through gRPC's service providers)
- Test scope: `grpc-inprocess`, `junit-jupiter`, `mockito-core`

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
