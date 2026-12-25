/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostBatch;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SyncRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SyncResponse;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import io.grpc.Context;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No call to a ghost service outlives its wait: against a process that never answers, each ends at its deadline or is
 * cancelled by the caller that stopped waiting.
 * <p>
 * A test of a short deadline asserts only that the call returned: whether the request reached the server before the
 * deadline depends on the host. A test of a cancel waits until the server has the request, under a deadline it will not
 * reach, and then asserts that the server sees it cancelled.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GhostCallDeadlineTest {

    private static final Duration SHORT = Duration.ofMillis(300);
    /** A deadline or wait past the hang guard: whatever ends the call in a test that sets it, it is not this. */
    private static final Duration NEVER_IN_THIS_TEST = Duration.ofDays(1);

    private final Semaphore received  = new Semaphore(0);
    private final Semaphore cancelled = new Semaphore(0);
    /** The seconds the deadline of each request had left when it reached the server. */
    private final Queue<Long> secondsLeft = new ConcurrentLinkedQueue<>();

    private Server                                               server;
    private SimpleServiceDiscovery                               discovery;
    private GhostServiceClient<MortonKey, LongEntityID, String>  client;
    private GhostCommunicationManager<MortonKey, LongEntityID, String> manager;

    @BeforeEach
    void setUp() throws Exception {
        server = ServerBuilder.forPort(0).addService(new GhostExchangeGrpc.GhostExchangeImplBase() {
            @Override
            public void requestGhosts(GhostRequest request, StreamObserver<GhostBatch> observer) {
                silence(observer);
            }

            @Override
            public void syncGhosts(SyncRequest request, StreamObserver<SyncResponse> observer) {
                silence(observer);
            }

            @Override
            public void getGhostStats(StatsRequest request, StreamObserver<StatsResponse> observer) {
                silence(observer);
            }
        }).build().start();
        discovery = new SimpleServiceDiscovery(Map.of(1, "localhost:" + server.getPort()));
        client = new GhostServiceClient<>(0, serializer(), LongEntityID.class, discovery,
                                          GrpcCredentialFactory.insecureChannel());
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdownNow();
        client.shutdown();
        if (manager != null) {
            manager.shutdown();
        }
        server.awaitTermination(10, TimeUnit.SECONDS);
    }

    @Test
    void aGhostRequestEndsAtItsDeadline() {
        client.setRequestTimeout(SHORT);

        assertNull(client.requestGhosts(1, 0L, GhostType.FACES, List.of()));

        assertEquals(1L, client.getClientStats().get("failureCount"));
    }

    @Test
    void aSyncEndsAtItsDeadline() {
        client.setRequestTimeout(SHORT);

        assertNull(client.syncGhosts(1, List.of(0L), GhostType.FACES));

        assertEquals(1L, client.getClientStats().get("failureCount"));
    }

    @Test
    void aStatsRequestEndsAtItsDeadline() {
        client.setStatsTimeout(SHORT);

        assertNull(client.getRemoteStats(1));
    }

    @Test
    void theTimeoutsSetAreTheDeadlinesOfTheCalls() throws Exception {
        client.setRequestTimeout(Duration.ofSeconds(900));
        client.setStatsTimeout(Duration.ofSeconds(900));
        manager = manager();
        manager.setRequestTimeout(Duration.ofSeconds(900));

        var calls = List.of(client.requestGhostsAsync(1, 0L, GhostType.FACES, List.of()),
                            client.syncGhostsAsync(1, List.of(0L), GhostType.FACES), client.getRemoteStatsAsync(1),
                            manager.requestGhostsAsync(1, 0L, GhostType.FACES, List.of()));
        assertTrue(received.tryAcquire(calls.size(), 30, TimeUnit.SECONDS), "the requests reached the server");
        calls.forEach(call -> call.cancel(true));

        assertEquals(calls.size(), secondsLeft.size());
        assertTrue(secondsLeft.stream().allMatch(left -> left > 600), "seconds left: " + secondsLeft);
    }

    @Test
    void cancellingAnUnansweredGhostRequestCancelsTheCall() throws Exception {
        client.setRequestTimeout(NEVER_IN_THIS_TEST);
        var request = client.requestGhostsAsync(1, 0L, GhostType.FACES, List.of());
        assertTrue(received.tryAcquire(30, TimeUnit.SECONDS), "the request reached the server");

        request.cancel(true);

        assertServerSawCancel(1);
    }

    @Test
    void aMultiRankSyncStopsWaitingAtItsWait() throws Exception {
        manager = manager();
        manager.setRequestTimeout(NEVER_IN_THIS_TEST);
        manager.setWaitTimeouts(SHORT, SHORT);

        assertEquals(Map.of(), manager.syncGhostsWithMultiple(Set.of(1), List.of(0L), GhostType.FACES));
    }

    @Test
    void aStatsSweepStopsWaitingAtItsWait() throws Exception {
        manager = manager();
        manager.setStatsTimeout(NEVER_IN_THIS_TEST);
        manager.setWaitTimeouts(SHORT, SHORT);

        assertEquals(Map.of(), manager.getAllRemoteStats());
    }

    @Test
    void aMultiRankSyncThatIsInterruptedCancelsItsCall() throws Exception {
        manager = manager();
        manager.setRequestTimeout(NEVER_IN_THIS_TEST);

        interruptOnceReceived(() -> manager.syncGhostsWithMultiple(Set.of(1), List.of(0L), GhostType.FACES));
    }

    @Test
    void aStatsSweepThatIsInterruptedCancelsItsCall() throws Exception {
        manager = manager();
        manager.setStatsTimeout(NEVER_IN_THIS_TEST);

        interruptOnceReceived(() -> manager.getAllRemoteStats());
    }

    @Test
    void aGhostManagerSyncReportsARankThatDoesNotAnswer() throws Exception {
        manager = manager();
        manager.setRequestTimeout(NEVER_IN_THIS_TEST);
        var ghosts = ghostManager(manager);

        var outcome = ghosts.synchronizeWithAllProcesses(Duration.ofSeconds(2));

        assertEquals(List.of(1), outcome.timedOut());
    }

    @Test
    void aGhostManagerSyncThatStopsWaitingCancelsTheCall() throws Exception {
        manager = manager();
        manager.setRequestTimeout(NEVER_IN_THIS_TEST);
        var ghosts = ghostManager(manager);

        interruptOnceReceived(() -> ghosts.synchronizeWithAllProcesses(NEVER_IN_THIS_TEST));
    }

    /** Run {@code waiting} on a thread, interrupt it once the server has a request, and see the request cancelled. */
    private void interruptOnceReceived(Runnable waiting) throws InterruptedException {
        var interrupted = new AtomicBoolean();
        var thread = Thread.ofPlatform().daemon().start(() -> {
            waiting.run();
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        assertTrue(received.tryAcquire(30, TimeUnit.SECONDS), "the request reached the server");

        thread.interrupt();

        assertServerSawCancel(1);
        assertTrue(thread.join(Duration.ofSeconds(30)), "the wait ended");
        assertTrue(interrupted.get(), "the interrupt is kept for the caller");
    }

    private static DistributedGhostManager<MortonKey, LongEntityID, String> ghostManager(
    GhostCommunicationManager<MortonKey, LongEntityID, String> manager) {
        var channel = new GrpcGhostChannel<>(manager, 0, 0L, GhostType.FACES);
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        var ghosts = new DistributedGhostManager<>(octree, channel, detector);
        ghosts.addKnownProcess(1);
        channel.queueGhost(1, new GhostElement<>(new MortonKey(1L, (byte) 5), new LongEntityID(1), "g",
                                                 new Point3f(1, 2, 3), 0, 0L));
        return ghosts;
    }

    private <T> void silence(StreamObserver<T> observer) {
        ((ServerCallStreamObserver<T>) observer).setOnCancelHandler(cancelled::release);
        var deadline = Context.current().getDeadline();
        secondsLeft.add(deadline == null ? -1L : deadline.timeRemaining(TimeUnit.SECONDS));
        received.release();
    }

    private void assertServerSawCancel(int calls) throws InterruptedException {
        assertTrue(cancelled.tryAcquire(calls, 30, TimeUnit.SECONDS), "the server sees the call cancelled");
    }

    private GhostCommunicationManager<MortonKey, LongEntityID, String> manager() {
        return new GhostCommunicationManager<>(0, "localhost", 0, serializer(), LongEntityID.class, discovery,
                                               GrpcCredentialFactory.ServerAuth.insecure(),
                                               GrpcCredentialFactory.insecureChannel());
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
}
