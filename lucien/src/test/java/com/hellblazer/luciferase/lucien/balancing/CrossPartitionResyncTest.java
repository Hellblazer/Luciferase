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
    /** For the tests whose subject is not the timeout. */
    private static final Duration LONG  = Duration.ofSeconds(30);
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
        var phase = phase(LONG, 5);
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
        var phase = phase(LONG, 1);
        phase.setGhostResync(remaining -> new SyncOutcome(List.of(), List.of(3), false, null));

        var result = phase.execute(forest, 0, 4);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("ghost resync to rank(s) [3] failed"), result.message());
        assertEquals(1, result.finalMetrics().resyncsUnanswered());
    }

    @Test
    void aResyncThatThrowsIsNamed() {
        var phase = phase(LONG, 2);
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
        var phase = phase(LONG, 3);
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
        assertEquals(List.of(Duration.ofSeconds(37)), remainingAfterResponsesTaking(3_000));
    }

    @Test
    void aResyncAfterAWaitPastTheRoundStillGetsItsShare() {
        assertEquals(List.of(Duration.ofSeconds(10)), remainingAfterResponsesTaking(90_000));
    }

    /**
     * What the resync of a round of 40 s gets when the response of its one request comes {@code millis}, on the
     * injected clock, after the wait for it began.
     */
    private List<Duration> remainingAfterResponsesTaking(long millis) {
        var clock = new TestClock(1_000);
        var seen = new ArrayList<Duration>();
        var phase = phase((rank, treeId, round, level, keys) -> {
            var response = new CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>>();
            // answered once the round is waiting for it
            Thread.ofPlatform().daemon().start(() -> {
                while (!response.isDone() && response.getNumberOfDependents() == 0) {
                    Thread.onSpinWait();
                }
                clock.advance(millis);
                response.complete(RefinementResponse.empty());
            });
            return response;
        }, Duration.ofSeconds(40), 1, true);
        phase.setClock(clock);
        phase.setGhostResync(remaining -> {
            seen.add(remaining);
            return SyncOutcome.COMPLETE;
        });
        phase.execute(forest, 0, 2);
        return seen;
    }

    /** Finding the violations may take longer than a round: it uses up nobody's time. */
    @Test
    void localWorkBeforeTheRequestsTakesNoneOfTheirTime() {
        var clock = new TestClock(1_000);
        var seen = new ArrayList<Duration>();
        var phase = phase((rank, treeId, round, level, keys) -> {
            var response = new CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>>();
            CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)
                             .execute(() -> response.complete(RefinementResponse.empty()));
            return response;
        }, Duration.ofSeconds(40), 1, true, () -> clock.advance(120_000));
        phase.setClock(clock);
        phase.setGhostResync(remaining -> {
            seen.add(remaining);
            return SyncOutcome.COMPLETE;
        });

        var result = phase.execute(forest, 0, 2);

        assertEquals(0, result.finalMetrics().requestsUnanswered(), result.message());
        assertEquals(List.of(Duration.ofSeconds(40)), seen);
    }

    @Test
    void aSilentNeighbourLeavesTheResyncItsShareOfTheRound() {
        var round = Duration.ofMillis(400);
        var seen = new ArrayList<Duration>();
        var phase = phase((rank, treeId, r, level, keys) -> new CompletableFuture<>(), round, 1, true);
        phase.setGhostResync(remaining -> {
            seen.add(remaining);
            return SyncOutcome.COMPLETE;
        });

        var result = phase.execute(forest, 0, 2);

        assertEquals(1, result.finalMetrics().requestsUnanswered(), result.message());
        assertTrue(seen.size() == 1 && seen.getFirst().compareTo(round.dividedBy(4)) >= 0,
                   "the resync has at least a quarter of the round: " + seen);
    }

    @Test
    void anInterruptedRoundStillOwesTheResync() {
        var calls = new AtomicInteger();
        var phase = phase((rank, treeId, round, level, keys) -> {
            Thread.currentThread().interrupt();
            return new CompletableFuture<>();
        }, LONG, 3, true);
        phase.setGhostResync(remaining -> {
            calls.incrementAndGet();
            return SyncOutcome.COMPLETE;
        });

        var interrupted = phase.execute(forest, 0, 2);

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertFalse(interrupted.successful(), interrupted.message());
        assertEquals(1, interrupted.refinementsApplied(), "the round subdivided");
        assertEquals(0, calls.get());
        assertTrue(phase.resyncOwed());

        var next = phase.execute(forest, 0, 2);

        assertTrue(next.successful(), next.message());
        assertEquals(1, calls.get(), "the owed resync runs although nothing is left to subdivide");
        assertFalse(phase.resyncOwed());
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
        return phase(exchange, timeout, maxRounds, remoteToo, () -> {
        });
    }

    private CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(
    RefinementExchange<MortonKey, LongEntityID, String> exchange, Duration timeout, int maxRounds, boolean remoteToo,
    Runnable finding) {
        // The barrier's wait is not what these tests are about: it is long however short a round is
        var config = BalanceConfiguration.defaultConfig()
                                         .withTimeoutPerRound(timeout)
                                         .withMaxRounds(maxRounds)
                                         .withEndOfRoundFactor(10_000);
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
                finding.run();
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
