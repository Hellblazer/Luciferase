/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorClient;
import com.hellblazer.luciferase.lucien.balancing.grpc.GrpcBalanceExchange;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.Context;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The refinement phase over the gRPC exchange: a request that gets no response is one that failed or went unanswered,
 * never an empty answer, and the calls' deadline is the round's.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GrpcRefinementPhaseTest {

    private final List<Runnable> cleanUp = new ArrayList<>();

    @AfterEach
    void tearDown() {
        cleanUp.reversed().forEach(Runnable::run);
    }

    @Test
    void aRequestToARankWithNothingListeningFails() throws Exception {
        var exchange = exchange(unusedPort());

        var response = exchange.requestRefinementAsync(0, 0L, 1, 3, List.of());

        var thrown = assertThrows(ExecutionException.class, () -> response.get(30, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
    }

    @Test
    void aRankWithNothingListeningIsNamedAsFailedAndCounted() throws Exception {
        var result = balance(exchange(unusedPort()), Duration.ofSeconds(30));

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("request(s) to rank(s) [0] failed"), result.message());
        assertEquals(1, result.finalMetrics().requestsUnanswered());
    }

    /**
     * The phase stops waiting at three quarters of the round and the call's deadline is the whole of it. On a stalled
     * host the deadline can be seen first, and the rank is then reported as failed; it is counted either way.
     */
    @Test
    void aSilentRankIsCountedAsUnanswered() throws Exception {
        var result = balance(exchange(server(observer -> {
        })), Duration.ofSeconds(8));

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("rank(s) [0] did not answer within PT6S")
                   || result.message().contains("request(s) to rank(s) [0] failed"), result.message());
        assertEquals(1, result.finalMetrics().requestsUnanswered());
    }

    @Test
    void theCallsDeadlineIsTheRoundTimeout() throws Exception {
        var secondsLeft = new AtomicLong(-1);
        var exchange = exchange(server(observer -> {
            var deadline = Context.current().getDeadline();
            secondsLeft.set(deadline == null ? -1 : deadline.timeRemaining(TimeUnit.SECONDS));
            observer.onNext(com.hellblazer.luciferase.lucien.balancing.proto.RefinementResponse.getDefaultInstance());
            observer.onCompleted();
        }));

        balance(exchange, Duration.ofSeconds(900));

        assertTrue(secondsLeft.get() > 600, "seconds left of the call's deadline: " + secondsLeft);
    }

    /** One round of a balance of rank 1 with one violation that only rank 0 can resolve. */
    private static BalanceResult balance(GrpcBalanceExchange<MortonKey, LongEntityID, String> exchange,
                                         Duration timeout) {
        var config = BalanceConfiguration.defaultConfig().withTimeoutPerRound(timeout).withMaxRounds(1);
        var phase = new CrossPartitionBalancePhase<>(exchange, new ParallelBalancer.PartitionRegistry() {
            @Override
            public int getCurrentPartitionId() {
                return 1;
            }

            @Override
            public int getPartitionCount() {
                return 2;
            }

            @Override
            public void barrier(int round) {
            }

            @Override
            public void requestRefinement(Object elementKey) {
            }

            @Override
            public int getPendingRefinements() {
                return 0;
            }
        }, config);
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        phase.setForestContext(forest, new GhostLayer<>(GhostType.FACES));
        phase.setBalanceChecker(new TwoOneBalanceChecker<MortonKey, LongEntityID, String>() {
            @Override
            public List<BalanceViolation<MortonKey>> findViolations(
            GhostLayer<MortonKey, LongEntityID, String> ghostLayer, Forest<MortonKey, LongEntityID, String> local) {
                return List.of(new BalanceViolation<>(new MortonKey(0L, (byte) 6), new MortonKey(0L, (byte) 4), 6, 4, 2,
                                                      0));
            }
        });
        return phase.execute(forest, 1, 2);
    }

    private GrpcBalanceExchange<MortonKey, LongEntityID, String> exchange(int port) {
        var client = new BalanceCoordinatorClient(1, new BalanceCoordinatorClient.ServiceDiscovery() {
            @Override
            public String getEndpoint(int rank) {
                return "localhost:" + port;
            }

            @Override
            public void registerEndpoint(int rank, String endpoint) {
            }

            @Override
            public Map<Integer, String> getAllEndpoints() {
                return Map.of();
            }
        }, 10, 100L, GrpcCredentialFactory.insecureChannel());
        cleanUp.add(client::shutdown);
        return new GrpcBalanceExchange<>(client, new ContentSerializer<String>() {
            @Override
            public byte[] serialize(String content) {
                return content.getBytes(StandardCharsets.UTF_8);
            }

            @Override
            public String deserialize(byte[] bytes) {
                return new String(bytes, StandardCharsets.UTF_8);
            }

            @Override
            public String getContentType() {
                return "string";
            }
        }, LongEntityID.class, MortonKey.class);
    }

    private int server(Consumer<StreamObserver<com.hellblazer.luciferase.lucien.balancing.proto.RefinementResponse>> answer)
    throws IOException {
        Server server = ServerBuilder.forPort(0).addService(new BalanceCoordinatorGrpc.BalanceCoordinatorImplBase() {
            @Override
            public void requestRefinement(RefinementRequest request,
                                          StreamObserver<com.hellblazer.luciferase.lucien.balancing.proto.RefinementResponse> observer) {
                answer.accept(observer);
            }
        }).build().start();
        cleanUp.add(server::shutdownNow);
        return server.getPort();
    }

    private static int unusedPort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
