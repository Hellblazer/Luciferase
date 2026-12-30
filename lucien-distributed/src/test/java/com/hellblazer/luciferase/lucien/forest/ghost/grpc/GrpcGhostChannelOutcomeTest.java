/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostBatch;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The future of a flush tells what became of the ghosts: it fails when a batch was not accepted, batches sent early
 * because a queue filled included, and cancelling it cancels the calls still out.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class GrpcGhostChannelOutcomeTest {

    private final List<CompletableFuture<GhostBatch>> calls = new ArrayList<>();

    @Test
    void aBatchWithNoResponseFailsTheFlush() {
        var channel = channel(100, CompletableFuture.completedFuture(null));
        channel.queueGhost(1, ghost(1));

        assertTrue(channel.flushToTarget(1).isCompletedExceptionally());
    }

    @Test
    void aBatchWhoseCallFailsFailsTheFlush() {
        var channel = channel(100, CompletableFuture.failedFuture(new IllegalStateException("unreachable")));
        channel.queueGhost(1, ghost(1));

        assertTrue(channel.flushToTarget(1).isCompletedExceptionally());
    }

    @Test
    void aFailedBatchSentWhenTheQueueFilledFailsTheNextFlush() {
        var channel = channel(2, CompletableFuture.failedFuture(new IllegalStateException("unreachable")),
                              CompletableFuture.completedFuture(GhostBatch.getDefaultInstance()));
        channel.queueGhost(1, ghost(1));
        channel.queueGhost(1, ghost(2));
        channel.queueGhost(1, ghost(3));

        assertTrue(channel.flushToTarget(1).isCompletedExceptionally());
    }

    @Test
    void theFlushWaitsForABatchSentWhenTheQueueFilled() {
        var channel = channel(2, new CompletableFuture<>());
        channel.queueGhost(1, ghost(1));
        channel.queueGhost(1, ghost(2));

        var flush = channel.flushToTarget(1);

        assertTrue(!flush.isDone(), "the early batch is still out");
    }

    @Test
    void cancellingAFlushCancelsItsCalls() {
        var channel = channel(2, new CompletableFuture<>(), new CompletableFuture<>());
        channel.queueGhost(1, ghost(1));
        channel.queueGhost(1, ghost(2));
        channel.queueGhost(1, ghost(3));

        channel.flushToTarget(1).cancel(true);

        assertTrue(calls.size() == 2 && calls.stream().allMatch(CompletableFuture::isCancelled), "calls: " + calls);
    }

    /** A flush that runs while a full queue is being sent does not report success without that batch. */
    @Test
    void aFlushDoesNotRunBetweenTheDrainOfAFullQueueAndItsRegistration() throws Exception {
        var sending = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        @SuppressWarnings("unchecked")
        var manager = (GhostCommunicationManager<MortonKey, LongEntityID, String>) mock(GhostCommunicationManager.class);
        when(manager.requestGhostsAsync(anyInt(), anyLong(), any(), any())).thenAnswer(invocation -> {
            sending.countDown();
            release.await();
            return new CompletableFuture<GhostBatch>(); // the batch stays unanswered
        });
        var channel = new GrpcGhostChannel<>(manager, 0, 7L, GhostType.FACES, 2);
        channel.queueGhost(1, ghost(1));
        var filling = Thread.ofPlatform().daemon().start(() -> channel.queueGhost(1, ghost(2)));
        assertTrue(sending.await(30, TimeUnit.SECONDS), "the full queue is being sent");

        var flushed = new AtomicReference<CompletableFuture<Void>>();
        var flushing = Thread.ofPlatform().daemon().start(() -> flushed.set(channel.flushToTarget(1)));
        // until the flush has returned or is held back
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (flushing.isAlive() && flushing.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        release.countDown();
        assertTrue(filling.join(Duration.ofSeconds(30)));
        assertTrue(flushing.join(Duration.ofSeconds(30)));

        assertTrue(!flushed.get().isDone(), "the batch is still out");
    }

    @Test
    void aFailedEarlyBatchIsNotKeptForARankThatIsNeverFlushed() {
        var channel = channel(2, CompletableFuture.failedFuture(new IllegalStateException("unreachable")),
                              new CompletableFuture<>());
        channel.queueGhost(1, ghost(1));
        channel.queueGhost(1, ghost(2));

        assertEquals(0, channel.earlyBatchCount(1));

        channel.queueGhost(2, ghost(3));
        channel.queueGhost(2, ghost(4));
        assertEquals(1, channel.earlyBatchCount(2), "one still out is kept");
    }

    /** A channel of rank 0 whose successive calls return {@code responses}. */
    @SafeVarargs
    @SuppressWarnings("unchecked")
    private GrpcGhostChannel<MortonKey, LongEntityID, String> channel(int batchSize,
                                                                      CompletableFuture<GhostBatch>... responses) {
        var manager = (GhostCommunicationManager<MortonKey, LongEntityID, String>) mock(GhostCommunicationManager.class);
        when(manager.requestGhostsAsync(anyInt(), anyLong(), any(), any())).thenAnswer(invocation -> {
            var response = responses[calls.size()];
            calls.add(response);
            return response;
        });
        return new GrpcGhostChannel<>(manager, 0, 7L, GhostType.FACES, batchSize);
    }

    private static GhostElement<MortonKey, LongEntityID, String> ghost(long id) {
        return new GhostElement<>(new MortonKey(id, (byte) 5), new LongEntityID(id), "g" + id, new Point3f(1, 2, 3), 1,
                                  7L);
    }
}
