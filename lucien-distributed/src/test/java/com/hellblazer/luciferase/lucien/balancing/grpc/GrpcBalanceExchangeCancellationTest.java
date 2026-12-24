/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.grpc;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementResponse;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cancelling a refinement request that a remote process has not answered cancels the call, so neither the thread
 * that makes it nor the call itself outlives the caller's wait.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class GrpcBalanceExchangeCancellationTest {

    private final CountDownLatch received  = new CountDownLatch(1);
    private final CountDownLatch cancelled = new CountDownLatch(1);

    private Server                  server;
    private BalanceCoordinatorClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = ServerBuilder.forPort(0).addService(new BalanceCoordinatorGrpc.BalanceCoordinatorImplBase() {
            @Override
            public void requestRefinement(RefinementRequest request, StreamObserver<RefinementResponse> observer) {
                ((ServerCallStreamObserver<RefinementResponse>) observer).setOnCancelHandler(cancelled::countDown);
                received.countDown();
            }
        }).build().start();
        client = new BalanceCoordinatorClient(1, discovery(server.getPort()), 10, 100L,
                                              GrpcCredentialFactory.insecureChannel());
        // Longer than the test waits for the server to see the cancel, so that the cancel it sees is not the deadline's
        client.setCallTimeout(java.time.Duration.ofSeconds(50));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdownNow();
        client.shutdown();
        server.awaitTermination(10, TimeUnit.SECONDS);
    }

    @Test
    void cancellingAnUnansweredRequestCancelsTheCall() throws Exception {
        var exchange = new GrpcBalanceExchange<MortonKey, LongEntityID, String>(client, serializer(),
                                                                                LongEntityID.class, MortonKey.class);
        var response = exchange.requestRefinementAsync(0, 0L, 1, 3, List.of());
        assertTrue(received.await(30, TimeUnit.SECONDS), "the request reached the server");

        response.cancel(true);

        assertTrue(cancelled.await(30, TimeUnit.SECONDS), "the server sees the call cancelled");
    }

    private static ContentSerializer<String> serializer() {
        return new ContentSerializer<>() {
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
        };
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
