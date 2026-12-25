/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.balancing.fault.GhostSyncCallback;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A ghost synchronization waits no longer than it is given, cancels the flushes that were not answered and reports
 * which ranks did not get the ghosts.
 * <p>
 * The {@code @Timeout} is a hang guard, not a speed bound.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DistributedGhostManagerTimeoutTest {

    private static final Duration SHORT = Duration.ofMillis(100);
    private static final Duration LONG  = Duration.ofSeconds(50);

    private final List<CompletableFuture<Void>> flushes = new ArrayList<>();

    @Test
    void aRankThatNeverAnswersIsReportedAndItsFlushCancelled() {
        var manager = manager(rank -> rank == 1 ? silence() : CompletableFuture.completedFuture(null), 1, 2);
        var succeeded = new ArrayList<Integer>();
        var failed = new ArrayList<Integer>();
        manager.registerSyncCallback(new GhostSyncCallback() {
            @Override
            public void onSyncSuccess(int targetRank) {
                succeeded.add(targetRank);
            }

            @Override
            public void onSyncFailure(int targetRank, Exception cause) {
                failed.add(targetRank);
            }
        });

        var outcome = manager.synchronizeWithAllProcesses(SHORT);

        assertFalse(outcome.complete());
        assertEquals(List.of(1), outcome.timedOut());
        assertEquals(List.of(), outcome.failed());
        assertTrue(flushes.getFirst().isCancelled());
        assertEquals(List.of(2), succeeded);
        assertEquals(List.of(1), failed, "the fault-detection callback hears of the rank that did not answer");
    }

    @Test
    void aFailedFlushIsReportedNotThrown() {
        var manager = manager(rank -> CompletableFuture.failedFuture(new IllegalStateException("boom")), 1);

        var outcome = manager.synchronizeWithAllProcesses(SHORT);

        assertFalse(outcome.complete());
        assertEquals(List.of(), outcome.timedOut());
        assertEquals(List.of(1), outcome.failed());
    }

    @Test
    void aSyncWithOneRankIsBoundedToo() {
        var manager = manager(rank -> silence(), 1);

        var outcome = manager.synchronizeWithProcess(1, SHORT);

        assertEquals(List.of(1), outcome.timedOut());
        assertTrue(flushes.getFirst().isCancelled());
    }

    @Test
    void theSignaturesWithoutATimeoutUseTheConfiguredOne() {
        var manager = manager(rank -> silence(), 1);
        manager.setSyncTimeout(SHORT);

        assertEquals(List.of(1), manager.synchronizeWithAllProcesses().timedOut());
        assertEquals(List.of(1), manager.synchronizeWithProcess(1).timedOut());
    }

    @Test
    void anIncompleteSyncDoesNotCountAsTheLastOne() {
        var manager = manager(rank -> flushes.isEmpty() ? silence() : answer(), 1);
        manager.setClock(new TestClock(100_000));
        manager.setSyncTimeout(SHORT);

        manager.synchronizeWithAllProcesses();
        manager.synchronizeIfDue();
        manager.synchronizeIfDue();

        assertEquals(2, flushes.size(), "due again after the unanswered sync, not after the answered one");
    }

    @Test
    void theResyncAfterAnAdaptationIsSentWhateverTheAutoSyncSettings() {
        var manager = manager(rank -> answer(), 1);
        manager.setClock(new TestClock(100_000));
        manager.synchronizeWithAllProcesses();
        manager.setAutoSyncEnabled(false);

        var outcome = manager.updateDistributedGhostLayer(SHORT);

        assertTrue(outcome.complete());
        assertEquals(2, flushes.size());
    }

    @Test
    void anInterruptedWaitCancelsTheFlushAndKeepsTheInterrupt() {
        var manager = manager(rank -> {
            Thread.currentThread().interrupt();
            return silence();
        }, 1);

        var outcome = manager.synchronizeWithAllProcesses(LONG);

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertTrue(outcome.interrupted());
        assertFalse(outcome.complete());
        assertTrue(flushes.getFirst().isCancelled());
    }

    @Test
    void aCallbackThatIsSlowOnAnotherThreadDoesNotHoldTheSyncPastItsDeadline() {
        var release = new CountDownLatch(1);
        var manager = manager(rank -> {
            var flush = silence();
            // answered on another thread once the callback is waiting on the flush, so the callback runs there
            Thread.ofPlatform().daemon().start(() -> {
                while (!flush.isDone() && flush.getNumberOfDependents() == 0) {
                    Thread.onSpinWait();
                }
                flush.complete(null);
            });
            return flush;
        }, 1);
        manager.registerSyncCallback(new GhostSyncCallback() {
            @Override
            public void onSyncSuccess(int targetRank) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void onSyncFailure(int targetRank, Exception cause) {
            }
        });

        try {
            var outcome = manager.synchronizeWithAllProcesses(Duration.ofSeconds(2));

            assertTrue(outcome.complete(), "the ghosts were delivered: " + outcome);
        } finally {
            release.countDown();
        }
    }

    private CompletableFuture<Void> silence() {
        var flush = new CompletableFuture<Void>();
        flushes.add(flush);
        return flush;
    }

    private CompletableFuture<Void> answer() {
        var flush = CompletableFuture.<Void>completedFuture(null);
        flushes.add(flush);
        return flush;
    }

    private static DistributedGhostManager<MortonKey, LongEntityID, String> manager(
    IntFunction<CompletableFuture<Void>> flush, int... peers) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        var manager = new DistributedGhostManager<>(octree, new GhostChannel<MortonKey, LongEntityID, String>() {
            @Override
            public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> element) {
            }

            @Override
            public CompletableFuture<Void> flushToTarget(int targetRank) {
                return flush.apply(targetRank);
            }

            @Override
            public int getTotalPendingCount() {
                return 0;
            }

            @Override
            public void clear() {
            }

            @Override
            public int getCurrentRank() {
                return 0;
            }

            @Override
            public long getTreeId() {
                return 0;
            }

            @Override
            public GhostType getGhostType() {
                return GhostType.FACES;
            }
        }, detector);
        for (var peer : peers) {
            manager.addKnownProcess(peer);
        }
        return manager;
    }
}
