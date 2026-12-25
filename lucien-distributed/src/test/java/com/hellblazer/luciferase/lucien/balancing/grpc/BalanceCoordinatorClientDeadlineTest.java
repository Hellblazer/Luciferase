/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.grpc;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationResponse;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementResponse;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every call of the coordinator client has a deadline: against a process that never answers, each ends. Whether a
 * request reached the server before a short deadline depends on the host, so that is not asserted; a cancel is, once the
 * server has the request, under a deadline it will not reach.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BalanceCoordinatorClientDeadlineTest {

    private final Semaphore     received  = new Semaphore(0);
    private final Semaphore     cancelled = new Semaphore(0);
    private final AtomicInteger requests  = new AtomicInteger();

    private Server                   server;
    private BalanceCoordinatorClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = ServerBuilder.forPort(0).addService(new BalanceCoordinatorGrpc.BalanceCoordinatorImplBase() {
            @Override
            public void requestRefinement(RefinementRequest request, StreamObserver<RefinementResponse> observer) {
                silence(observer);
            }

            @Override
            public void exchangeViolations(ViolationBatch request, StreamObserver<ViolationBatch> observer) {
                silence(observer);
            }

            @Override
            public void coordinateBalance(BalanceCoordinationRequest request,
                                          StreamObserver<BalanceCoordinationResponse> observer) {
                silence(observer);
            }

            @Override
            public void getBalanceStatistics(BalanceCoordinationRequest request,
                                             StreamObserver<BalanceStatistics> observer) {
                silence(observer);
            }
        }).build().start();
        client = new BalanceCoordinatorClient(1, discovery(server.getPort()), 1, 100L,
                                              GrpcCredentialFactory.insecureChannel());
        client.setCallTimeout(Duration.ofMillis(300));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdownNow();
        client.shutdown();
        server.awaitTermination(10, TimeUnit.SECONDS);
    }

    @Test
    void aRefinementRequestEndsAtItsDeadline() {
        assertNull(client.requestRefinement(0, 0L, 1, 3, List.of()));

        assertEquals(1L, client.getClientStats().get("failureCount"));
    }

    @Test
    void aViolationExchangeEndsAtItsDeadline() {
        var thrown = assertThrows(StatusRuntimeException.class, () -> client.exchangeViolations(
        ViolationBatch.newBuilder().setRequesterRank(1).setResponderRank(0).build()));

        assertEquals(Status.Code.DEADLINE_EXCEEDED, thrown.getStatus().getCode());
    }

    @Test
    void aCoordinationEndsAtItsDeadline() {
        assertNull(client.coordinateBalance(0, 0L, 2, 3, 0.2f));
    }

    @Test
    void aStatisticsRequestEndsAtItsDeadline() {
        assertNull(client.getRemoteStatistics(0));
    }

    @Test
    void aBatchedRequestEndsAtItsDeadline() {
        var response = client.requestRefinementBatched(0, 0L, 1, 3, List.of());

        assertDeadlineExceeded(response);
    }

    /** The first request of a batch uses up the deadline they share, so the others are not made. */
    @Test
    void aBatchHasOneDeadline() throws Exception {
        var batching = new BalanceCoordinatorClient(1, discovery(server.getPort()), 3, 60_000L,
                                                    GrpcCredentialFactory.insecureChannel());
        try {
            batching.setCallTimeout(Duration.ofMillis(500));

            var responses = List.of(batching.requestRefinementBatched(0, 0L, 1, 3, List.of()),
                                    batching.requestRefinementBatched(0, 1L, 1, 3, List.of()),
                                    batching.requestRefinementBatched(0, 2L, 1, 3, List.of()));

            responses.forEach(this::assertDeadlineExceeded);
            assertTrue(requests.get() <= 1, "requests made: " + requests.get());
        } finally {
            batching.shutdown();
        }
    }

    @Test
    void cancellingABatchedRequestCancelsItsCall() throws Exception {
        client.setCallTimeout(Duration.ofDays(1));
        var response = client.requestRefinementBatched(0, 0L, 1, 3, List.of());
        assertTrue(received.tryAcquire(30, TimeUnit.SECONDS), "the request reached the server");

        response.cancel(true);

        assertTrue(cancelled.tryAcquire(30, TimeUnit.SECONDS), "the server sees the call cancelled");
    }

    private void assertDeadlineExceeded(CompletableFuture<RefinementResponse> response) {
        var thrown = assertThrows(ExecutionException.class, () -> response.get(30, TimeUnit.SECONDS));

        var cause = assertInstanceOf(StatusRuntimeException.class, thrown.getCause());
        assertEquals(Status.Code.DEADLINE_EXCEEDED, cause.getStatus().getCode());
    }

    private <T> void silence(StreamObserver<T> observer) {
        ((ServerCallStreamObserver<T>) observer).setOnCancelHandler(cancelled::release);
        requests.incrementAndGet();
        received.release();
    }

    private static BalanceCoordinatorClient.ServiceDiscovery discovery(int port) {
        return new BalanceCoordinatorClient.ServiceDiscovery() {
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
        };
    }
}
