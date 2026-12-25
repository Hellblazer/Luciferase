/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not,
 * see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorClient;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceViolation;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementResponse;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostServiceClient;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostBatch;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SyncRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SyncResponse;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ranks a server puts in a response are checked by the client before anything is stored (Luciferase-06ujn): the
 * {@code owner_rank} of each ghost element and the {@code source_rank} of a batch, the ranks of a refinement response
 * and of a violation batch, and the keys of the per-rank maps. A response with one rank out of range is rejected
 * whole; the same response with the rank in range is accepted, so the rejection is the rank check's. The servers
 * here answer with a canned response; loopback, plaintext (the explicit opt-out), OS-assigned ports.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ClientResponseRankTest {

    private static final int MAX_RANK = 10;

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override public byte[] serialize(String content) { return content.getBytes(StandardCharsets.UTF_8); }
        @Override public String deserialize(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
        @Override public String getContentType() { return "string"; }
    };

    private final AtomicReference<GhostBatch>         ghostBatch   = new AtomicReference<>();
    private final AtomicReference<SyncResponse>       syncResponse = new AtomicReference<>();
    private final AtomicReference<StatsResponse>      stats        = new AtomicReference<>();
    private final AtomicReference<RefinementResponse> refinement   = new AtomicReference<>();
    private final AtomicReference<ViolationBatch>     violations   = new AtomicReference<>();
    private final AtomicReference<BalanceStatistics>  balanceStats = new AtomicReference<>();

    private Server                                            ghostServer;
    private Server                                            balanceServer;
    private GhostServiceClient<MortonKey, LongEntityID, String> ghostClient;
    private BalanceCoordinatorClient                          balanceClient;

    @AfterEach
    void tearDown() throws Exception {
        if (ghostClient != null) {
            ghostClient.shutdown();
        }
        if (balanceClient != null) {
            balanceClient.shutdown();
        }
        for (var server : new Server[] { ghostServer, balanceServer }) {
            if (server != null) {
                server.shutdownNow();
                server.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    // ---- ghost ------------------------------------------------------------------------------------------------

    @Test
    void aGhostBatchWithAnOwnerRankOutOfRangeIsRejectedWhole() throws Exception {
        startGhost();
        ghostBatch.set(batch(0, element(MAX_RANK), element(MAX_RANK + 1)));
        assertNull(ghostClient.requestGhosts(2, 1L, GhostType.FACES, List.of()));
        assertNull(ghostClient.requestGhostElements(2, 1L, GhostType.FACES, List.of()),
                   "the domain call returns none of the elements, not the one in range");

        ghostBatch.set(batch(0, element(MAX_RANK), element(-1)));
        assertNull(ghostClient.requestGhosts(2, 1L, GhostType.FACES, List.of()));

        ghostBatch.set(batch(0, element(MAX_RANK), element(0)));
        assertEquals(2, ghostClient.requestGhosts(2, 1L, GhostType.FACES, List.of()).getElementsCount(),
                     "the same batch with every rank in range is accepted");
    }

    @Test
    void aGhostBatchWithASourceRankOutOfRangeIsRejected() throws Exception {
        startGhost();
        ghostBatch.set(batch(MAX_RANK + 1, element(0)));
        assertNull(ghostClient.requestGhosts(2, 1L, GhostType.FACES, List.of()));
        ghostBatch.set(batch(MAX_RANK, element(0)));
        assertNotNull(ghostClient.requestGhosts(2, 1L, GhostType.FACES, List.of()));
    }

    @Test
    void aSyncResponseWithABadRankInAnyBatchIsRejectedWhole() throws Exception {
        startGhost();
        syncResponse.set(SyncResponse.newBuilder().addBatches(batch(0, element(0)))
                                     .addBatches(batch(0, element(MAX_RANK + 1))).build());
        assertNull(ghostClient.syncGhosts(2, List.of(1L), GhostType.FACES));
        syncResponse.set(SyncResponse.newBuilder().addBatches(batch(0, element(0)))
                                     .addBatches(batch(MAX_RANK + 1)).build());
        assertNull(ghostClient.syncGhosts(2, List.of(1L), GhostType.FACES), "a batch source_rank counts");
        syncResponse.set(SyncResponse.newBuilder().addBatches(batch(0, element(0)))
                                     .addBatches(batch(MAX_RANK, element(MAX_RANK))).build());
        assertEquals(2, ghostClient.syncGhosts(2, List.of(1L), GhostType.FACES).getBatchesCount());
    }

    @Test
    void aStatsResponseWithAMapKeyOutOfRangeIsRejected() throws Exception {
        startGhost();
        stats.set(StatsResponse.newBuilder().putGhostsPerRank(MAX_RANK + 1, 5).build());
        assertNull(ghostClient.getRemoteStats(2), "ghosts_per_rank");
        stats.set(StatsResponse.newBuilder().putRemotesPerRank(-1, 5).build());
        assertNull(ghostClient.getRemoteStats(2), "remotes_per_rank");
        stats.set(StatsResponse.newBuilder().putGhostsPerRank(MAX_RANK, 5).putRemotesPerRank(0, 1).build());
        assertNotNull(ghostClient.getRemoteStats(2));
    }

    // ---- balance ----------------------------------------------------------------------------------------------

    @Test
    void aRefinementResponseWithABadRankIsRejectedWhole() throws Exception {
        startBalance();
        refinement.set(RefinementResponse.newBuilder().setRequesterRank(1).setResponderRank(2)
                                         .addGhostElements(element(0)).addGhostElements(element(MAX_RANK + 1)).build());
        assertNull(balanceClient.requestRefinement(2, 1L, 1, 0, List.of()), "an element owner_rank");
        refinement.set(RefinementResponse.newBuilder().setRequesterRank(1).setResponderRank(MAX_RANK + 1).build());
        assertNull(balanceClient.requestRefinement(2, 1L, 1, 0, List.of()), "the responder_rank");
        refinement.set(RefinementResponse.newBuilder().setRequesterRank(-1).setResponderRank(2).build());
        assertNull(balanceClient.requestRefinement(2, 1L, 1, 0, List.of()), "the requester_rank");
        refinement.set(RefinementResponse.newBuilder().setRequesterRank(1).setResponderRank(2)
                                         .addGhostElements(element(MAX_RANK)).build());
        assertEquals(1, balanceClient.requestRefinement(2, 1L, 1, 0, List.of()).getGhostElementsCount());
    }

    @Test
    void aViolationBatchWithABadRankIsRejected() throws Exception {
        startBalance();
        var request = ViolationBatch.newBuilder().setRequesterRank(1).setResponderRank(2).build();

        violations.set(ViolationBatch.newBuilder().setRequesterRank(2).setResponderRank(1)
                                     .addViolations(BalanceViolation.newBuilder().setSourceRank(MAX_RANK + 1)).build());
        assertThrows(StatusRuntimeException.class, () -> balanceClient.exchangeViolations(request), "source_rank");
        violations.set(ViolationBatch.newBuilder().setRequesterRank(2).setResponderRank(MAX_RANK + 1).build());
        assertThrows(StatusRuntimeException.class, () -> balanceClient.exchangeViolations(request), "responder_rank");
        violations.set(ViolationBatch.newBuilder().setRequesterRank(-1).setResponderRank(1).build());
        assertThrows(StatusRuntimeException.class, () -> balanceClient.exchangeViolations(request), "requester_rank");
        violations.set(ViolationBatch.newBuilder().setRequesterRank(2).setResponderRank(1)
                                     .addMissingRanks(MAX_RANK + 1).build());
        assertThrows(StatusRuntimeException.class, () -> balanceClient.exchangeViolations(request), "missing_ranks");
        violations.set(ViolationBatch.newBuilder().setRequesterRank(2).setResponderRank(1)
                                     .addViolations(BalanceViolation.newBuilder().setSourceRank(MAX_RANK)).build());
        assertEquals(1, balanceClient.exchangeViolations(request).getViolationsCount());
    }

    @Test
    void balanceStatisticsWithAMapKeyOutOfRangeAreRejected() throws Exception {
        startBalance();
        balanceStats.set(BalanceStatistics.newBuilder().putRefinementsPerRank(MAX_RANK + 1, 1).build());
        assertNull(balanceClient.getRemoteStatistics(2));
        balanceStats.set(BalanceStatistics.newBuilder().putRefinementsPerRank(MAX_RANK, 1).build());
        assertNotNull(balanceClient.getRemoteStatistics(2));
    }

    @Test
    void aBatchedRefinementResponseWithABadRankCompletesTheFutureExceptionally() throws Exception {
        startBalance();
        refinement.set(RefinementResponse.newBuilder().setRequesterRank(1).setResponderRank(MAX_RANK + 1).build());
        var bad = balanceClient.requestRefinementBatched(2, 1L, 1, 0, List.of());
        var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                                   () -> bad.get(30, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof IllegalStateException, "the rank check rejected it: " + failure);

        refinement.set(RefinementResponse.newBuilder().setRequesterRank(1).setResponderRank(MAX_RANK).build());
        var good = balanceClient.requestRefinementBatched(2, 1L, 1, 0, List.of());
        assertEquals(MAX_RANK, good.get(30, java.util.concurrent.TimeUnit.SECONDS).getResponderRank(),
                     "the same request with the rank in range completes");
    }

    @Test
    void aStreamedStatisticsMessageWithAMapKeyOutOfRangeIsDroppedAndReportedToTheErrorHandler() throws Exception {
        startBalance();
        var delivered = new java.util.concurrent.LinkedBlockingQueue<BalanceStatistics>();
        var errors = new java.util.concurrent.LinkedBlockingQueue<Throwable>();

        balanceStats.set(BalanceStatistics.newBuilder().putRefinementsPerRank(MAX_RANK + 1, 1).build());
        balanceClient.startStreaming(2, delivered::add, errors::add);
        var error = errors.poll(30, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(error instanceof IllegalStateException, "the stream message was rejected: " + error);
        assertTrue(delivered.isEmpty(), "and not handed to the update handler");

        balanceStats.set(BalanceStatistics.newBuilder().putRefinementsPerRank(MAX_RANK, 1).build());
        balanceClient.startStreaming(2, delivered::add, errors::add);
        assertNotNull(delivered.poll(30, java.util.concurrent.TimeUnit.SECONDS),
                      "the same message with the key in range is delivered");
    }

    @Test
    void theBalanceClientRefusesAResponseOverTheInboundMessageBound() throws Exception {
        startBalance();
        var inBound = "x".repeat(1 << 20);
        var overBound = "x".repeat(
            com.hellblazer.luciferase.common.grpc.GrpcServerHardening.DEFAULT_MAX_INBOUND_MESSAGE_BYTES + 1);
        refinement.set(RefinementResponse.newBuilder().setRequesterRank(1).setResponderRank(2)
                                         .addGhostElements(GhostElement.newBuilder().setEntityId(inBound)
                                                                       .setOwnerRank(0)).build());
        assertNotNull(balanceClient.requestRefinement(2, 1L, 1, 0, List.of()), "a response inside the bound arrives");

        refinement.set(RefinementResponse.newBuilder().setRequesterRank(1).setResponderRank(2)
                                         .addGhostElements(GhostElement.newBuilder().setEntityId(overBound)
                                                                       .setOwnerRank(0)).build());
        assertNull(balanceClient.requestRefinement(2, 1L, 1, 0, List.of()),
                   "a response over the bound is refused by the client's channel");
    }

    @Test
    void aClientBuiltWithoutABoundUsesTheDefault() throws Exception {
        startGhost();
        var discovery = discovery(ghostServer.getPort());
        ghostClient.shutdown();
        ghostClient = new GhostServiceClient<>(1, SERIALIZER, LongEntityID.class, discovery,
                                               GrpcCredentialFactory.insecureChannel());
        ghostBatch.set(batch(0, element(RankBounds.DEFAULT_MAX_RANK)));
        assertNotNull(ghostClient.requestGhosts(2, 1L, GhostType.FACES, List.of()));
        ghostBatch.set(batch(0, element(RankBounds.DEFAULT_MAX_RANK + 1)));
        assertNull(ghostClient.requestGhosts(2, 1L, GhostType.FACES, List.of()));
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private void startGhost() throws Exception {
        ghostServer = TlsTransport.serverBuilder(0, InsecureServerCredentials.create())
            .addService(new GhostExchangeGrpc.GhostExchangeImplBase() {
                @Override public void requestGhosts(GhostRequest request, StreamObserver<GhostBatch> out) {
                    out.onNext(ghostBatch.get());
                    out.onCompleted();
                }
                @Override public void syncGhosts(SyncRequest request, StreamObserver<SyncResponse> out) {
                    out.onNext(syncResponse.get());
                    out.onCompleted();
                }
                @Override public void getGhostStats(StatsRequest request, StreamObserver<StatsResponse> out) {
                    out.onNext(stats.get());
                    out.onCompleted();
                }
            }).build().start();
        ghostClient = new GhostServiceClient<>(1, SERIALIZER, LongEntityID.class, discovery(ghostServer.getPort()),
                                               GrpcCredentialFactory.insecureChannel(), MAX_RANK);
    }

    private void startBalance() throws Exception {
        balanceServer = TlsTransport.serverBuilder(0, InsecureServerCredentials.create())
            .addService(new BalanceCoordinatorGrpc.BalanceCoordinatorImplBase() {
                @Override public void requestRefinement(RefinementRequest request, StreamObserver<RefinementResponse> out) {
                    out.onNext(refinement.get());
                    out.onCompleted();
                }
                @Override public void exchangeViolations(ViolationBatch request, StreamObserver<ViolationBatch> out) {
                    out.onNext(violations.get());
                    out.onCompleted();
                }
                @Override public void getBalanceStatistics(BalanceCoordinationRequest request,
                                                           StreamObserver<BalanceStatistics> out) {
                    out.onNext(balanceStats.get());
                    out.onCompleted();
                }
                @Override public StreamObserver<BalanceStatistics> streamBalanceUpdates(
                    StreamObserver<BalanceStatistics> out) {
                    out.onNext(balanceStats.get());
                    return new StreamObserver<>() {
                        @Override public void onNext(BalanceStatistics value) { }
                        @Override public void onError(Throwable t) { }
                        @Override public void onCompleted() { out.onCompleted(); }
                    };
                }
            }).build().start();
        var endpoints = Map.of(2, "localhost:" + balanceServer.getPort());
        balanceClient = new BalanceCoordinatorClient(1, new BalanceCoordinatorClient.ServiceDiscovery() {
            @Override public String getEndpoint(int rank) { return endpoints.get(rank); }
            @Override public void registerEndpoint(int rank, String endpoint) { }
            @Override public Map<Integer, String> getAllEndpoints() { return endpoints; }
        }, 10, 1_000L, GrpcCredentialFactory.insecureChannel(), MAX_RANK);
    }

    private static com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery discovery(int port) {
        var endpoints = Map.of(2, "localhost:" + port);
        return new com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery() {
            @Override public String getEndpoint(int rank) { return endpoints.get(rank); }
            @Override public void registerEndpoint(int rank, String endpoint) { }
            @Override public Map<Integer, String> getAllEndpoints() { return endpoints; }
        };
    }

    private static GhostBatch batch(int sourceRank, GhostElement... elements) {
        var builder = GhostBatch.newBuilder().setSourceRank(sourceRank);
        for (var element : elements) {
            builder.addElements(element);
        }
        return builder.build();
    }

    private static GhostElement element(int ownerRank) {
        return GhostElement.newBuilder().setEntityId("e").setOwnerRank(ownerRank).build();
    }
}
