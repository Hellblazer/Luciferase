# Recommendation Decisioning Records (RDRs)

**Last Updated**: 2026-12-16
**Status**: Current

RDRs are specification prompts built through iterative research and refinement.

See the [RDR process documentation](https://github.com/cwensel/rdr) for the full workflow.

## Index

Status, created, accepted and closed dates are copied from each RDR file's front matter (`status`, `created` or `date`, `accepted_date`, `closed_date`). A dash means the header does not state that field.

| ID | Title | Status | Created | Accepted | Closed |
|----|-------|--------|---------|----------|--------|
| [RDR-001](RDR-001-axis-aligned-bounding-tetrahedra.md) | Axis-Aligned Bounding Tetrahedra (AABT) for Tetree Spatial Index | closed | 2026-03-21 | 2026-03-21 | 2026-03-22 |
| [RDR-002](RDR-002-12dop-exact-containment.md) | 12-DOP Exact Containment for Kuhn Tetrahedra — Replace containsUltraFast | closed | 2026-03-22 | 2026-03-22 | 2026-03-22 |
| [RDR-003](RDR-003-fcc-aligned-spatial-indexing.md) | FCC-Aligned Spatial Indexing for Luciferase — VoN Spatialization, RD Overlay, and Optional TetOctree | closed | 2026-05-23 | 2026-05-23 | 2026-05-23 |
| [RDR-004](RDR-004-von-socketserver-deserialization-hardening.md) | Harden Network Deserialization on the VoN SocketServer | accepted | 2026-05-24 | 2026-05-25 | - |
| [RDR-005](RDR-005-grpc-tls-auth-model.md) | gRPC TLS + Authentication Model for Ghost and Balancing Services | accepted | 2026-05-24 | 2026-05-25 | - |
| [RDR-006](RDR-006-break-simulation-portal-coupling.md) | Break the simulation→portal Coupling (BubbleBounds JavaFX Pull-In) | closed | 2026-05-24 | 2026-05-25 | 2026-05-28 |
| [RDR-007](RDR-007-extract-lucien-distributed-module.md) | Extract a lucien-distributed Module (gRPC Clients out of lucien) | closed | 2026-05-24 | 2026-05-25 | 2026-05-26 |
| [RDR-008](RDR-008-decompose-abstractspatialindex.md) | Decompose the AbstractSpatialIndex God-Class | closed | 2026-05-24 | 2026-05-25 | 2026-05-28 |
| [RDR-009](RDR-009-prism-full-cube-coverage.md) | Prism Full-Cube Coverage via Two-Prism Cover | closed | 2026-05-26 | 2026-05-26 | 2026-05-28 |
| [RDR-010](RDR-010-pyramid-spatial-index.md) | Pyramid Spatial Index — Close the Hybrid Hex↔Tet Partition Gap | implemented | 2026-05-28 | 2026-05-28 | 2026-05-31 |
| [RDR-011](RDR-011-pyramid-sfc-linear-id.md) | PyramidIndex SFC Linear-ID Primitive — Port t8code dpyramid linear_id, or Accept the Morton-Key Divergence | draft | 2026-05-31 | - | - |
| [RDR-012](RDR-012-pyramid-deep-cross-shape-productionization.md) | PyramidIndex Domain Contract & Deep Cross-Shape — Define the Reachable-SFC Set, Productionize the Deep-Tet Path or Fence It | closed | 2026-05-31 | 2026-05-31 | 2026-05-31 |
| [RDR-013](RDR-013-grpc-server-dos-hardening.md) | gRPC Server DoS Hardening — Explicit Inbound Message-Size Bounds for Ghost/Balance | accepted | 2026-06-03 | 2026-06-03 | - |
| [RDR-014](RDR-014-cross-level-tet-edge-vertex-neighbors.md) | Cross-Level Tetrahedral Edge/Vertex Neighbor Traversal for TetreeNeighborFinder | closed | 2026-06-05 | 2026-06-05 | 2026-06-06 |
| [RDR-015](RDR-015-simulation-bubble-grid-coordinate-space.md) | Reconcile Simulation Bubble-Grid Coordinate Space — Revive the Dead Migration Path | closed | 2026-06-06 | 2026-06-06 | 2026-06-06 |
| [RDR-016](RDR-016-persistence-productionization.md) | Productionize WAL Persistence and Recovery in the Simulation Node Lifecycle | closed | 2026-06-06 | 2026-06-06 | 2026-06-06 |
| [RDR-017](RDR-017-production-node-bootstrap.md) | Production Node Bootstrap — Compose the Distributed Simulation Node (Lifecycle, WAL, Recovery, Migration) | implemented | 2026-06-06 | 2026-06-07 | 2026-06-07 |
| [RDR-018](RDR-018-dynamic-topology-vs-single-level-partition.md) | Dynamic Topology (Split/Merge) vs the RDR-015 Single-Level Migration Partition | implemented | 2026-06-06 | 2026-06-06 | 2026-06-07 |
| [RDR-019](RDR-019-wal-checkpoint-recovery-durability.md) | WAL Checkpoint/Recovery Durability — Bound Replay Safely (Snapshot or Compaction) | closed | 2026-06-07 | 2026-06-07 | 2026-06-08 |
| [RDR-020](RDR-020-bubble-to-fireflies-member-digest-resolution.md) | Bubble→Fireflies Member Digest Resolution for Migration Consensus | implemented | 2026-06-08 | 2026-06-08 | 2026-06-09 |
| [RDR-021](RDR-021-wire-partition-fault-tolerance-node-bootstrap.md) | Wire Partition Fault Tolerance into the Production Node Bootstrap | implemented | 2026-06-09 | 2026-06-09 | 2026-06-09 |
| [RDR-022](RDR-022-wire-bubble-ownership-resolver-node-bootstrap.md) | Wire Bubble Ownership Resolution into the Production Node Bootstrap | implemented | 2026-06-10 | 2026-06-10 | 2026-06-10 |
| [RDR-023](RDR-023-grpc-mtls-handshake-shaded-netty.md) | Real gRPC mTLS Handshake over Shaded-Only Netty — Verify and Fix the Unproven TLS Transport | implemented | 2026-06-13 | 2026-06-13 | 2026-06-13 |
| [RDR-024](RDR-024-entity-ghost-layer-and-live-bubble-extent.md) | Entity Ghost Layer and Live Bubble Extent for the Bubble Grid | Closed | 2026-12-19 | | |
| [RDR-025](RDR-025-one-migration-path-on-fireflies.md) | One Migration Path: Entity Ownership Transfer on the Fireflies Layer | Accepted | 2026-12-23 | - | - |
| [RDR-026](RDR-026-event-driven-simulation-on-a-live-spatial-index.md) | Event-Driven Simulation: Entities as Prime-Mover Events on a Live Spatial Index | Accepted | 2026-12-29 | - | - |
| [RDR-027](RDR-027-workers-outside-the-delos-group.md) | Workers Outside the Delos Group | Accepted | 2026-12-30 | - | - |

## Post-Mortems

A post-mortem under [`post-mortem/`](post-mortem/) records realized-vs-predicted outcomes. Seventeen RDRs have one, listed below. RDR-014 and RDR-016 are closed and have none. RDR-004, RDR-005, RDR-011 and RDR-013 are not closed and have none.

| RDR | Post-Mortem |
|-----|-------------|
| RDR-001 | [post-mortem/001-axis-aligned-bounding-tetrahedra.md](post-mortem/001-axis-aligned-bounding-tetrahedra.md) |
| RDR-002 | [post-mortem/002-12dop-exact-containment.md](post-mortem/002-12dop-exact-containment.md) |
| RDR-003 | [post-mortem/003-fcc-aligned-spatial-indexing.md](post-mortem/003-fcc-aligned-spatial-indexing.md) |
| RDR-006 | [post-mortem/006-break-simulation-portal-coupling.md](post-mortem/006-break-simulation-portal-coupling.md) |
| RDR-007 | [post-mortem/007-extract-lucien-distributed-module.md](post-mortem/007-extract-lucien-distributed-module.md) |
| RDR-008 | [post-mortem/008-decompose-abstractspatialindex.md](post-mortem/008-decompose-abstractspatialindex.md) |
| RDR-009 | [post-mortem/009-prism-full-cube-coverage.md](post-mortem/009-prism-full-cube-coverage.md) |
| RDR-010 | [post-mortem/010-pyramid-spatial-index.md](post-mortem/010-pyramid-spatial-index.md) |
| RDR-012 | [post-mortem/012-pyramid-deep-cross-shape-productionization.md](post-mortem/012-pyramid-deep-cross-shape-productionization.md) |
| RDR-015 | [post-mortem/015-revive-dead-migration-path.md](post-mortem/015-revive-dead-migration-path.md) |
| RDR-017 | [post-mortem/017-production-node-bootstrap.md](post-mortem/017-production-node-bootstrap.md) |
| RDR-018 | [post-mortem/018-dynamic-topology-vs-single-level-partition.md](post-mortem/018-dynamic-topology-vs-single-level-partition.md) |
| RDR-019 | [post-mortem/019-wal-checkpoint-recovery-durability.md](post-mortem/019-wal-checkpoint-recovery-durability.md) |
| RDR-020 | [post-mortem/020-bubble-to-fireflies-member-digest-resolution.md](post-mortem/020-bubble-to-fireflies-member-digest-resolution.md) |
| RDR-021 | [post-mortem/021-wire-partition-fault-tolerance-node-bootstrap.md](post-mortem/021-wire-partition-fault-tolerance-node-bootstrap.md) |
| RDR-022 | [post-mortem/022-wire-bubble-ownership-resolver-node-bootstrap.md](post-mortem/022-wire-bubble-ownership-resolver-node-bootstrap.md) |
| RDR-023 | [post-mortem/023-grpc-mtls-handshake-shaded-netty.md](post-mortem/023-grpc-mtls-handshake-shaded-netty.md) |
