/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A refinement round of {@link CrossPartitionBalancePhase} waits no longer than
 * {@link BalanceConfiguration#timeoutPerRound()} for its neighbours.
 * <p>
 * The {@code @Timeout} is a hang guard, not a speed bound. It runs the test on its own thread so that a round which
 * never returns fails the test.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CrossPartitionBalanceTimeoutTest {

    private static final Duration SHORT = Duration.ofMillis(100);
    private static final Duration LONG = Duration.ofSeconds(50);

    private final List<CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>>> silent = new ArrayList<>();
    private final GhostLayer<MortonKey, LongEntityID, String> ghosts = new GhostLayer<>(GhostType.FACES);

    @Test
    void aNeighbourThatNeverAnswersDoesNotHangTheBalance() {
        var phase = phase((rank, treeId, round, level, keys) -> silence(), SHORT, 2, round -> true, 1);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), "a neighbour never answered: " + result.message());
        assertEquals(2, result.finalMetrics().roundCount(), "the round proceeds, and the next one asks again");
        assertEquals(2, silent.size());
        assertEquals(2, result.finalMetrics().refinementsRequested());
        assertEquals(2, result.finalMetrics().requestsUnanswered());
        assertTrue(silent.stream().allMatch(CompletableFuture::isCancelled), "every unanswered request is cancelled");
    }

    @Test
    void everyRequestIsSentBeforeAnyIsAwaited() {
        var first = new CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>>();
        RefinementExchange<MortonKey, LongEntityID, String> exchange = (rank, treeId, round, level, keys) -> {
            if (rank == 1) {
                return first;
            }
            // rank 1 answers only once rank 2 has been asked
            first.complete(answer(1, round));
            return CompletableFuture.completedFuture(answer(2, round));
        };
        var phase = phase(exchange, LONG, 2, round -> round == 1, 1, 2);

        var result = phase.execute(forest(), 0, 4);

        assertTrue(result.successful(), result.message());
        assertFalse(first.isCancelled(), "rank 1 was given until the end of the round");
        assertEquals(2, ghosts.getNumGhostElements(), "both answers are applied");
    }

    @Test
    void aSilentNeighbourDoesNotLoseTheAnswersOfTheOthers() {
        var phase = phase((rank, treeId, round, level, keys) -> rank == 1 ? silence() : CompletableFuture.completedFuture(
        answer(rank, round)), SHORT, 1, round -> true, 1, 2);

        var result = phase.execute(forest(), 0, 4);

        assertFalse(result.successful(), result.message());
        assertEquals(1, ghosts.getNumGhostElements(), "rank 2's answer is applied");
        assertTrue(result.message().contains("[1]"), "the silent rank is named: " + result.message());
    }

    @Test
    void aNeighbourThatAnswersTheNextRoundLetsTheBalanceConverge() {
        var phase = phase((rank, treeId, round, level, keys) -> round == 1 ? silence() : CompletableFuture.completedFuture(
        answer(rank, round)), SHORT, 5, round -> round < 3, 1);

        var result = phase.execute(forest(), 0, 2);

        assertTrue(result.successful(), result.message());
        assertEquals(3, result.finalMetrics().roundCount());
        assertEquals(1, result.finalMetrics().requestsUnanswered());
    }

    @Test
    void aBalanceWhoseRequestsAllFailIsNotReportedAsBalanced() {
        var phase = phase((rank, treeId, round, level, keys) -> CompletableFuture.failedFuture(
        new IllegalStateException("unreachable")), LONG, 2, round -> true, 1);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("[1] failed"), "the failed rank is named: " + result.message());
        assertEquals(2, result.finalMetrics().requestsUnanswered(), "a failed request got no response");
    }

    @Test
    void aRequestThatCannotBeSentIsAFailedOne() {
        var phase = phase((rank, treeId, round, level, keys) -> {
            throw new IllegalStateException("no route");
        }, LONG, 1, round -> true, 3);

        var result = phase.execute(forest(), 0, 4);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("[3] failed"), "the failed rank is named: " + result.message());
        assertEquals(1, result.finalMetrics().requestsUnanswered(), "a request not sent got no response");
    }

    @Test
    void violationsLeftAfterTheLastRoundAreNotReportedAsBalanced() {
        var phase = phase((rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(answer(rank, round)),
                          LONG, 3, round -> true, 1);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertEquals(3, result.finalMetrics().roundCount());
        assertTrue(result.message().contains("2:1 violations remain"), result.message());
    }

    @Test
    void aBalanceThatOtherPartitionsNeverAgreeOnIsNotReportedAsBalanced() {
        var config = BalanceConfiguration.defaultConfig().withMaxRounds(2);
        RefinementExchange<MortonKey, LongEntityID, String> exchange = (rank, treeId, round, level, keys) -> silence();
        var phase = new CrossPartitionBalancePhase<>(exchange, new Registry() {
            @Override
            public boolean allReduceConverged(boolean locallyBalanced) {
                return false;
            }
        }, config);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("did not all report balanced"), result.message());
    }

    @Test
    void anInterruptedWaitEndsTheBalanceAndKeepsTheInterrupt() {
        var phase = phase((rank, treeId, round, level, keys) -> {
            Thread.currentThread().interrupt();
            return silence();
        }, LONG, 3, round -> true, 1);

        var result = phase.execute(forest(), 0, 2);

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertFalse(result.successful(), result.message());
        assertEquals(1, silent.size(), "no further round is started");
        assertTrue(silent.getFirst().isCancelled());
    }

    @Test
    void theExchangeIsToldHowLongARoundWaits() {
        var told = new ArrayList<Duration>();
        var exchange = new RefinementExchange<MortonKey, LongEntityID, String>() {
            @Override
            public CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>> requestRefinementAsync(
            int rank, long treeId, int round, int level, List<MortonKey> keys) {
                return CompletableFuture.completedFuture(answer(rank, round));
            }

            @Override
            public void setRequestTimeout(Duration timeout) {
                told.add(timeout);
            }
        };

        phase(exchange, LONG, 1, round -> true, 1).execute(forest(), 0, 2);

        assertEquals(List.of(LONG), told);
    }

    private CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>> silence() {
        var future = new CompletableFuture<RefinementResponse<MortonKey, LongEntityID, String>>();
        silent.add(future);
        return future;
    }

    private static RefinementResponse<MortonKey, LongEntityID, String> answer(int rank, int round) {
        var ghost = new GhostElement<MortonKey, LongEntityID, String>(new MortonKey(rank, (byte) 10),
                                                                      new LongEntityID(rank), "ghost",
                                                                      new Point3f(rank, 1, 1), rank, 0L);
        return new RefinementResponse<>(0, rank, 0L, round, List.of(ghost), false, 0L);
    }

    private static Forest<MortonKey, LongEntityID, String> forest() {
        return new Forest<>(ForestConfig.defaultConfig());
    }

    /**
     * A phase whose checker reports, in each round {@code violated} accepts, one violation against each of
     * {@code ranks} that only that rank can resolve.
     */
    private CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(
    RefinementExchange<MortonKey, LongEntityID, String> exchange, Duration timeout, int maxRounds,
    IntPredicate violated, Integer... ranks) {
        // The barrier's wait is not what these tests are about: it is long however short a round is
        var config = BalanceConfiguration.defaultConfig()
                                         .withTimeoutPerRound(timeout)
                                         .withMaxRounds(maxRounds)
                                         .withEndOfRoundFactor(10_000);
        var phase = new CrossPartitionBalancePhase<>(exchange, new Registry(), config);
        phase.setForestContext(forest(), ghosts);
        phase.setBalanceChecker(new TwoOneBalanceChecker<MortonKey, LongEntityID, String>() {
            private int round;

            @Override
            public List<BalanceViolation<MortonKey>> findViolations(
            GhostLayer<MortonKey, LongEntityID, String> ghostLayer, Forest<MortonKey, LongEntityID, String> forest) {
                if (!violated.test(++round)) {
                    return List.of();
                }
                return Arrays.stream(ranks)
                             .map(rank -> new BalanceViolation<>(new MortonKey(0L, (byte) 6), new MortonKey(0L, (byte) 4),
                                                                 6, 4, 2, rank))
                             .toList();
            }
        });
        return phase;
    }

    private static class Registry implements ParallelBalancer.PartitionRegistry {
        @Override
        public int getCurrentPartitionId() {
            return 0;
        }

        @Override
        public int getPartitionCount() {
            return 4;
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
