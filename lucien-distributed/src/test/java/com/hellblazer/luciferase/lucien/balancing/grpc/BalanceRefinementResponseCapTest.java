/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.grpc;

import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The response cap of {@code requestRefinement} (Luciferase-06ujn): a provider that returns more ghost elements than
 * the element cap does not have them sent. The cap is lowered for the test so it can be reached with a handful of
 * elements; the production value is pinned separately.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class BalanceRefinementResponseCapTest {

    private static final int CAP = 3;

    private final AtomicInteger applied = new AtomicInteger();
    private final List<GhostElement> served = new ArrayList<>();

    private Server                 server;
    private ManagedChannel         channel;
    private BalanceCoordinatorServer service;

    @AfterEach
    void tearDown() throws Exception {
        if (channel != null) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void aServerBuiltThroughTheProductionConstructorAppliesAMillionElementCap() throws Exception {
        // the public constructor, the one production code calls, with no cap argument
        var asked = new AtomicInteger(-1);
        var provider = new BaseProvider() {
            @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request, int maxElements) {
                asked.set(maxElements);
                // a million and one references to one shared instance: over the cap, and cheap to build
                return Collections.nCopies(1_000_001, GhostElement.getDefaultInstance());
            }
        };
        service = new BalanceCoordinatorServer(provider);
        var name = "balance-production-cap-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var request = RefinementRequest.newBuilder().setRequesterRank(1).setRequesterTreeId(1L).setRoundNumber(1).build();

        var ex = assertThrows(StatusRuntimeException.class,
                              () -> BalanceCoordinatorGrpc.newBlockingStub(channel).requestRefinement(request));

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus().getCode(),
                     "a million and one elements are refused by a server built the way production builds it");
        assertEquals(1_000_000, asked.get(), "and the provider was told the cap");
    }

    @Test
    void aProviderThatHonorsTheCapIsNotAskedForTheWholeList() throws Exception {
        var wholeListCalls = new AtomicInteger();
        var asked = new AtomicInteger(-1);
        var provider = new BaseProvider() {
            @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) {
                wholeListCalls.incrementAndGet();
                return List.of();
            }
            @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request, int maxElements) {
                asked.set(maxElements);
                // stops at the cap plus one, however many it has
                return Collections.nCopies(maxElements + 1, GhostElement.getDefaultInstance());
            }
        };
        service = new BalanceCoordinatorServer(provider, 10, CAP);
        var name = "balance-honored-cap-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var request = RefinementRequest.newBuilder().setRequesterRank(1).setRequesterTreeId(1L).setRoundNumber(1).build();

        var ex = assertThrows(StatusRuntimeException.class,
                              () -> BalanceCoordinatorGrpc.newBlockingStub(channel).requestRefinement(request));

        assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus().getCode());
        assertEquals(CAP, asked.get());
        assertEquals(0, wholeListCalls.get(), "the server never asks for the unbounded list");
    }

    @Test
    void theDefaultOverloadCutsTheListToTheCapPlusOne() {
        var whole = Collections.nCopies(10, GhostElement.getDefaultInstance());
        var provider = new BaseProvider() {
            @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) { return whole; }
        };
        var request = RefinementRequest.getDefaultInstance();

        assertEquals(4, provider.getGhostElementsForRefinement(request, 3).size(), "over the cap: cap plus one");
        assertEquals(10, provider.getGhostElementsForRefinement(request, 10).size(), "at the cap: untouched");
        assertEquals(10, provider.getGhostElementsForRefinement(request, 20).size(), "under the cap: untouched");
    }

    @Test
    void aRefinementResponseOverTheElementCapIsRefused() throws Exception {
        var provider = new BalanceCoordinatorServer.BalanceProvider() {
            @Override public int getCurrentRank() { return 0; }
            @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) { return served; }
            @Override public boolean acceptCoordination(BalanceCoordinationRequest request) { return true; }
            @Override public int assignRound(BalanceCoordinationRequest request) { return 1; }
            @Override public BalanceStatistics getStatistics() { return BalanceStatistics.getDefaultInstance(); }
            @Override public void recordRefinementRequest(RefinementRequest request) { }
            @Override public void recordRefinementApplied(int rank, int count) { applied.addAndGet(count); }
            @Override public ViolationBatch processViolations(ViolationBatch batch) { return ViolationBatch.getDefaultInstance(); }
        };
        service = new BalanceCoordinatorServer(provider, 10, CAP);
        var name = "balance-response-cap-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var stub = BalanceCoordinatorGrpc.newBlockingStub(channel);
        var request = RefinementRequest.newBuilder().setRequesterRank(1).setRequesterTreeId(1L).setRoundNumber(1).build();

        for (int i = 0; i < CAP; i++) {
            served.add(GhostElement.newBuilder().setEntityId("e" + i).build());
        }
        assertEquals(CAP, stub.requestRefinement(request).getGhostElementsCount(),
                     "a response at the cap is served in full");
        // the server records the applied refinements after it has completed the call, so wait for it (long deadline)
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (applied.get() < CAP && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(CAP, applied.get());

        served.add(GhostElement.newBuilder().setEntityId("one-too-many").build());
        var ex = assertThrows(StatusRuntimeException.class, () -> stub.requestRefinement(request));
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus().getCode(),
                     "a response past the cap is refused, not sent");
        assertEquals(CAP, applied.get(), "refinements are not recorded as applied for a refused response");
    }

    /** Accepts every coordination and serves nothing; a test overrides what it examines. */
    static class BaseProvider implements BalanceCoordinatorServer.BalanceProvider {
        @Override public int getCurrentRank() { return 0; }
        @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) { return List.of(); }
        @Override public boolean acceptCoordination(BalanceCoordinationRequest request) { return true; }
        @Override public int assignRound(BalanceCoordinationRequest request) { return 1; }
        @Override public BalanceStatistics getStatistics() { return BalanceStatistics.getDefaultInstance(); }
        @Override public void recordRefinementRequest(RefinementRequest request) { }
        @Override public void recordRefinementApplied(int rank, int count) { }
        @Override public ViolationBatch processViolations(ViolationBatch batch) { return ViolationBatch.getDefaultInstance(); }
    }
}
