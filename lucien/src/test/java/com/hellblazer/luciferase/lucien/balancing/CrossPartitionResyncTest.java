/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager.SyncOutcome;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ghost re-synchronization that follows a round's local subdivisions is part of the round: it shares the round's
 * deadline, and a balance is not reported while one is incomplete.
 * <p>
 * The {@code @Timeout} is a hang guard, not a speed bound.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CrossPartitionResyncTest {

    private static final Duration SHORT = Duration.ofMillis(100);
    private static final byte     LEVEL = 10;

    private final Forest<MortonKey, LongEntityID, String>     forest = new Forest<>(ForestConfig.defaultConfig());
    private final Octree<LongEntityID, String>                octree = new Octree<>(new SequentialLongIDGenerator());
    private final GhostLayer<MortonKey, LongEntityID, String> ghosts = new GhostLayer<>(GhostType.FACES);

    private MortonKey coarse;

    @BeforeEach
    void plantACoarseCell() {
        forest.addTree(octree);
        int cell = Constants.lengthAtLevel(LEVEL);
        int split = Constants.lengthAtLevel((byte) (LEVEL + 1));
        octree.insert(new Point3f(cell + 100, cell + 100, cell + 100), LEVEL, "a");
        octree.insert(new Point3f(cell + split + 100, cell + 100, cell + 100), LEVEL, "b");
        coarse = octree.getSpatialKeys().iterator().next();
    }

    @Test
    void aResyncThatNeverCompletesLeavesTheBalanceUnconverged() {
        var flushes = new ArrayList<CompletableFuture<Void>>();
        var manager = manager(rank -> {
            var flush = new CompletableFuture<Void>();
            flushes.add(flush);
            return flush;
        });
        var phase = phase(SHORT, 2);
        phase.setGhostResync(manager::updateDistributedGhostLayer);

        var result = phase.execute(forest, 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("ghost resync to rank(s) [1]"), result.message());
        assertEquals(1, result.refinementsApplied());
        assertEquals(2, result.finalMetrics().resyncsUnanswered(), "the second round asks again");
        assertEquals(2, flushes.size());
        assertTrue(flushes.stream().allMatch(CompletableFuture::isCancelled), "every unanswered flush is cancelled");
    }

    @Test
    void aResyncThatIsOwedIsRetriedBeforeTheBalanceConverges() {
        var calls = new AtomicInteger();
        var phase = phase(SHORT, 5);
        phase.setGhostResync(remaining -> calls.incrementAndGet() == 1 ? new SyncOutcome(List.of(1), List.of(), false,
                                                                                         null) : SyncOutcome.COMPLETE);

        var result = phase.execute(forest, 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(2, calls.get());
        assertEquals(3, result.finalMetrics().roundCount(), "the round that resyncs is not the one that converges");
        assertEquals(1, result.finalMetrics().resyncsUnanswered());
    }

    @Test
    void aFailedResyncIsNamedAndCounted() {
        var phase = phase(SHORT, 1);
        phase.setGhostResync(remaining -> new SyncOutcome(List.of(), List.of(3), false, null));

        var result = phase.execute(forest, 0, 4);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("ghost resync to rank(s) [3] failed"), result.message());
        assertEquals(1, result.finalMetrics().resyncsUnanswered());
    }

    @Test
    void aResyncThatThrowsIsNamed() {
        var phase = phase(SHORT, 2);
        phase.setGhostResync(remaining -> {
            throw new IllegalStateException("no boundary");
        });

        var result = phase.execute(forest, 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("no boundary"), result.message());
    }

    @Test
    void anInterruptedResyncEndsTheBalance() {
        var calls = new AtomicInteger();
        var phase = phase(SHORT, 3);
        phase.setGhostResync(remaining -> {
            calls.incrementAndGet();
            Thread.currentThread().interrupt();
            return new SyncOutcome(List.of(), List.of(), true, null);
        });

        var result = phase.execute(forest, 0, 2);

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertFalse(result.successful(), result.message());
        assertEquals(1, calls.get());
        assertEquals(1, result.finalMetrics().roundCount());
    }

    @Test
    void theResyncGetsWhatTheRequestsLeftOfTheRound() {
        assertEquals(List.of(Duration.ofSeconds(7)), remainingAfterRequestsTaking(3_000));
    }

    @Test
    void aResyncAfterTheDeadlineGetsNoTimeRatherThanNegativeTime() {
        assertEquals(List.of(Duration.ZERO), remainingAfterRequestsTaking(30_000));
    }

    private List<Duration> remainingAfterRequestsTaking(long millis) {
        var clock = new TestClock(1_000);
        var seen = new ArrayList<Duration>();
        var phase = phase((rank, treeId, round, level, keys) -> {
            clock.advance(millis);
            return CompletableFuture.completedFuture(RefinementResponse.empty());
        }, Duration.ofSeconds(10), 1, true);
        phase.setClock(clock);
        phase.setGhostResync(remaining -> {
            seen.add(remaining);
            return SyncOutcome.COMPLETE;
        });
        phase.execute(forest, 0, 2);
        return seen;
    }

    private CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(Duration timeout, int maxRounds) {
        return phase((rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(RefinementResponse.empty()),
                     timeout, maxRounds, false);
    }

    /**
     * A phase whose checker reports, in the first round only, a violation this partition resolves by subdividing and,
     * with {@code remoteToo}, one that rank 2 has to resolve.
     */
    private CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(
    RefinementExchange<MortonKey, LongEntityID, String> exchange, Duration timeout, int maxRounds, boolean remoteToo) {
        var config = BalanceConfiguration.defaultConfig().withTimeoutPerRound(timeout).withMaxRounds(maxRounds);
        var phase = new CrossPartitionBalancePhase<>(exchange, new Registry(), config);
        phase.setForestContext(forest, ghosts);
        phase.setBalanceChecker(new TwoOneBalanceChecker<MortonKey, LongEntityID, String>() {
            private boolean reported;

            @Override
            public List<BalanceViolation<MortonKey>> findViolations(
            GhostLayer<MortonKey, LongEntityID, String> ghostLayer, Forest<MortonKey, LongEntityID, String> local) {
                if (reported) {
                    return List.of();
                }
                reported = true;
                var finer = new MortonKey(coarse.getMortonCode(), (byte) (LEVEL + 2));
                var violations = new ArrayList<BalanceViolation<MortonKey>>();
                violations.add(new BalanceViolation<>(coarse, finer, LEVEL, LEVEL + 2, 2, 1));
                if (remoteToo) {
                    violations.add(new BalanceViolation<>(new MortonKey(0L, (byte) 6), new MortonKey(0L, (byte) 4), 6,
                                                          4, 2, 2));
                }
                return violations;
            }
        });
        return phase;
    }

    private DistributedGhostManager<MortonKey, LongEntityID, String> manager(IntFunction<CompletableFuture<Void>> flush) {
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
        manager.addKnownProcess(1);
        return manager;
    }

    private static final class Registry implements ParallelBalancer.PartitionRegistry {
        @Override
        public int getCurrentPartitionId() {
            return 0;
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
    }
}
