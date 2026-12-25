/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.balancing.fault.GhostSyncCallback;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void theCallsThatReturnNothingThrowWhatAFailedFlushFailedWith() {
        var calls = new ArrayList<Consumer<DistributedGhostManager<MortonKey, LongEntityID, String>>>();
        calls.add(manager -> manager.initialize(discovery()));
        calls.add(DistributedGhostManager::createDistributedGhostLayer);
        calls.add(DistributedGhostManager::updateDistributedGhostLayer);
        calls.add(DistributedGhostManager::synchronizeIfDue);
        calls.add(DistributedGhostManager::synchronizeOrThrow);
        for (var call : calls) {
            var manager = manager(rank -> CompletableFuture.failedFuture(new IllegalStateException("boom")), 1);
            manager.setClock(new TestClock(100_000));

            var thrown = assertThrows(CompletionException.class, () -> call.accept(manager));

            assertEquals("boom", thrown.getCause().getMessage());
        }
    }

    @Test
    void theCallsThatReturnNothingThrowWhenARankDoesNotAnswer() {
        var manager = manager(rank -> silence(), 1);
        manager.setSyncTimeout(SHORT);

        var thrown = assertThrows(CompletionException.class, manager::createDistributedGhostLayer);

        assertInstanceOf(TimeoutException.class, thrown.getCause());
    }

    @Test
    void theIndexsSynchronizeThrowsWhenTheSyncIsIncomplete() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setGhostType(GhostType.FACES);
        octree.setupDistributedGhosts(channel(rank -> CompletableFuture.failedFuture(new IllegalStateException("boom"))),
                                      new ContentSerializer<String>() {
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
                                      }, LongEntityID.class, 0, 0L);
        octree.addDistributedProcess(1);

        assertThrows(CompletionException.class, octree::synchronizeDistributedGhosts);
    }

    @Test
    void aFailureAfterARecentCompleteSyncIsRunAgainWhenNextAsked() {
        var fail = new AtomicBoolean();
        var manager = manager(rank -> fail.get() ? failed() : answer(), 1);
        manager.setClock(new TestClock(100_000));
        manager.synchronizeWithAllProcesses();
        fail.set(true);
        assertFalse(manager.updateDistributedGhostLayer(SHORT).complete());
        fail.set(false);
        assertTrue(manager.isSyncOwed());

        manager.synchronizeIfDue();
        manager.synchronizeIfDue();

        assertEquals(3, flushes.size(), "the complete one, the failed one, and one more for what was owed");
        assertFalse(manager.isSyncOwed());
    }

    @Test
    void aSyncNamesTheTimeoutItWaitedThoughAnotherIsSetMeanwhile() {
        var held = new AtomicReference<DistributedGhostManager<MortonKey, LongEntityID, String>>();
        var manager = manager(rank -> {
            held.get().setSyncTimeout(LONG);        // set while the synchronization is under way
            return silence();
        }, 1);
        held.set(manager);
        manager.setSyncTimeout(SHORT);

        var thrown = assertThrows(CompletionException.class, manager::synchronizeOrThrow);

        assertTrue(thrown.getCause().getMessage().endsWith("did not complete in " + SHORT),
                   thrown.getCause().getMessage());
    }

    @Test
    void aSyncTimeoutSetBeforeTheSetupIsTheOneTheManagerUses() {
        var octree = faceGhostIndex();
        octree.setDistributedGhostSyncTimeout(SHORT);

        setUpWithASilentPeer(octree);

        assertTheSyncGivesUpAfter(octree, SHORT);
    }

    @Test
    void theSyncTimeoutIsKeptForTheManagerOfASecondSetup() {
        var octree = faceGhostIndex();
        setUpWithASilentPeer(octree);
        octree.setDistributedGhostSyncTimeout(SHORT);

        setUpWithASilentPeer(octree);

        assertTheSyncGivesUpAfter(octree, SHORT);
    }

    @Test
    void aSyncTimeoutThatIsNotPositiveIsRefusedBeforeTheSetup() {
        var octree = faceGhostIndex();

        assertThrows(IllegalArgumentException.class, () -> octree.setDistributedGhostSyncTimeout(Duration.ZERO));
        assertThrows(NullPointerException.class, () -> octree.setDistributedGhostSyncTimeout(null));
    }

    /** The refusal says which entry the list stopped at, so it is what comes out, with the ghost failure under it. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anInsertAllThatRefusesAnEntryWhileARankIsSilentThrowsTheRefusal(boolean deferred) {
        var octree = faceGhostIndex();
        octree.configureBulkOperations(new BulkOperationConfig().withBatchSize(4)
                                                                .withDeferredSubdivision(deferred));
        setUpWithASilentPeer(octree);
        octree.setDistributedGhostSyncTimeout(SHORT);
        var entries = new ArrayList<EntityData<LongEntityID, String>>();
        for (var i = 0; i < 8; i++) {
            // the seventh is outside the domain
            var position = i == 6 ? new Point3f(-1, 1, 1) : new Point3f(100 + 10 * i, 100, 100);
            entries.add(new EntityData<>(new LongEntityID(i), position, (byte) 10, "c", null));
        }

        var thrown = assertThrows(IllegalArgumentException.class, () -> octree.insertAll(entries));

        assertEquals(1, thrown.getSuppressed().length, "the ghost failure");
        var ghost = assertInstanceOf(CompletionException.class, thrown.getSuppressed()[0]);
        assertTrue(ghost.getCause().getMessage().endsWith("did not complete in " + SHORT),
                   ghost.getCause().getMessage());
        assertEquals(6, octree.entityCount(), "the entries before the refused one");
    }

    @Test
    void anAutoSyncSettingMadeBeforeTheSetupIsTheOneTheManagerUses() {
        var octree = faceGhostIndex();
        octree.setDistributedGhostAutoSync(false);

        setUpWithASilentPeer(octree);

        assertEquals(false, octree.getDistributedGhostStatistics().get("autoSyncEnabled"));
    }

    @Test
    void theAutoSyncSettingIsKeptForTheManagerOfASecondSetup() {
        var octree = faceGhostIndex();
        setUpWithASilentPeer(octree);
        octree.setDistributedGhostAutoSync(false);

        setUpWithASilentPeer(octree);

        assertEquals(false, octree.getDistributedGhostStatistics().get("autoSyncEnabled"));
    }

    private static Octree<LongEntityID, String> faceGhostIndex() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setGhostType(GhostType.FACES);
        return octree;
    }

    private void setUpWithASilentPeer(Octree<LongEntityID, String> octree) {
        octree.setupDistributedGhosts(channel(rank -> silence()), null, null, 0, 0L);
        octree.addDistributedProcess(1);
    }

    private static void assertTheSyncGivesUpAfter(Octree<LongEntityID, String> octree, Duration timeout) {
        var thrown = assertThrows(CompletionException.class, octree::synchronizeDistributedGhosts);
        assertTrue(thrown.getCause().getMessage().endsWith("did not complete in " + timeout),
                   thrown.getCause().getMessage());
    }

    private CompletableFuture<Void> failed() {
        var flush = CompletableFuture.<Void>failedFuture(new IllegalStateException("boom"));
        flushes.add(flush);
        return flush;
    }

    private static ServiceDiscovery discovery() {
        return new ServiceDiscovery() {
            @Override
            public String getEndpoint(int rank) {
                return "localhost:1";
            }

            @Override
            public void registerEndpoint(int rank, String endpoint) {
            }

            @Override
            public Map<Integer, String> getAllEndpoints() {
                return Map.of(1, "localhost:1");
            }
        };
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
        var manager = new DistributedGhostManager<>(octree, channel(flush), detector);
        for (var peer : peers) {
            manager.addKnownProcess(peer);
        }
        return manager;
    }

    private static GhostChannel<MortonKey, LongEntityID, String> channel(IntFunction<CompletableFuture<Void>> flush) {
        return new GhostChannel<MortonKey, LongEntityID, String>() {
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
        };
    }
}
