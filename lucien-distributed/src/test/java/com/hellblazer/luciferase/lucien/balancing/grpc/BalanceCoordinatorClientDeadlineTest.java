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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every call of the coordinator client has a deadline: against a process that never answers, each ends and the server
 * sees it cancelled.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BalanceCoordinatorClientDeadlineTest {

    private final Semaphore cancelled = new Semaphore(0);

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
    void aRefinementRequestEndsAtItsDeadline() throws Exception {
        assertNull(client.requestRefinement(0, 0L, 1, 3, List.of()));

        assertServerSawCancel();
    }

    @Test
    void aViolationExchangeEndsAtItsDeadline() throws Exception {
        var thrown = assertThrows(StatusRuntimeException.class, () -> client.exchangeViolations(
        ViolationBatch.newBuilder().setRequesterRank(1).setResponderRank(0).build()));

        assertEquals(Status.Code.DEADLINE_EXCEEDED, thrown.getStatus().getCode());
        assertServerSawCancel();
    }

    @Test
    void aCoordinationEndsAtItsDeadline() throws Exception {
        assertNull(client.coordinateBalance(0, 0L, 2, 3, 0.2f));

        assertServerSawCancel();
    }

    @Test
    void aStatisticsRequestEndsAtItsDeadline() throws Exception {
        assertNull(client.getRemoteStatistics(0));

        assertServerSawCancel();
    }

    @Test
    void aBatchedRequestEndsAtItsDeadline() throws Exception {
        var response = client.requestRefinementBatched(0, 0L, 1, 3, List.of());

        var thrown = assertThrows(ExecutionException.class, () -> response.get(30, TimeUnit.SECONDS));

        assertInstanceOf(StatusRuntimeException.class, thrown.getCause());
        assertServerSawCancel();
    }

    private <T> void silence(StreamObserver<T> observer) {
        ((ServerCallStreamObserver<T>) observer).setOnCancelHandler(cancelled::release);
    }

    private void assertServerSawCancel() throws InterruptedException {
        assertTrue(cancelled.tryAcquire(30, TimeUnit.SECONDS), "the server sees the call cancelled");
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
