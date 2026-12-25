/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A round ends with a barrier and an all-reduce, which wait for every other partition. The balance does not wait for
 * them for ever.
 * <p>
 * The {@code @Timeout} is a hang guard, not a speed bound.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CrossPartitionRoundEndTest {

    private static final Duration SHORT = Duration.ofMillis(100);
    /** For the tests whose subject is not the timeout: no scheduling stall on a loaded host reaches it. */
    private static final Duration LONG  = Duration.ofSeconds(30);
    /**
     * For a wait that is meant to run out while a call the test does not mean to block is inside it: the round timeout
     * whose end of round, three of them, outlasts a stall of 5 seconds on a loaded host.
     */
    private static final Duration EXPIRES = Duration.ofSeconds(2);

    /** Counted down when the registry's waiting call is interrupted. */
    private final CountDownLatch released = new CountDownLatch(1);

    @Test
    void aBarrierThatIsNeverReachedEndsTheBalance() throws Exception {
        var phase = phase(new Registry() {
            @Override
            public void barrier(int round) throws InterruptedException {
                waitForEver();
            }
        });

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("did not end round 1"), result.message());
        assertTrue(released.await(10, TimeUnit.SECONDS), "the waiting call is interrupted");
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void anAllReduceThatNeverReturnsEndsTheBalance() throws Exception {
        var phase = phase(new Registry() {
            @Override
            public boolean allReduceConverged(boolean locallyConverged) throws InterruptedException {
                waitForEver();
                return true;
            }
        }, EXPIRES);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("did not end round 1"), result.message());
        assertTrue(released.await(10, TimeUnit.SECONDS), "the waiting call is interrupted");
    }

    @Test
    void aBrokenBarrierIsNotReportedAsBalanced() {
        var phase = phase(new Registry() {
            @Override
            public void barrier(int round) throws InterruptedException {
                throw new InterruptedException("barrier broken");
            }
        }, LONG);

        var result = phase.execute(forest(), 0, 2);

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertFalse(result.successful(), result.message());
        assertTrue(result.message().contains("Interrupted"), result.message());
    }

    @Test
    void anInterruptAtTheEndOfARoundReleasesTheWaitingCall() throws Exception {
        var caller = Thread.currentThread();
        var phase = phase(new Registry() {
            @Override
            public void barrier(int round) throws InterruptedException {
                caller.interrupt();
                waitForEver();
            }
        }, LONG);

        var result = phase.execute(forest(), 0, 2);

        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertFalse(result.successful(), result.message());
        assertTrue(released.await(10, TimeUnit.SECONDS), "the waiting call is interrupted");
    }

    @Test
    void aFailureOfTheRegistryIsReported() {
        var phase = phase(new Registry() {
            @Override
            public void barrier(int round) {
                throw new IllegalStateException("no such group");
            }
        }, LONG);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertEquals("no such group", result.message());
    }

    /** Another partition may spend its ghost exchange and then its whole round before it arrives. */
    @Test
    void theEndOfARoundIsWaitedForLongerThanARoundTakes() {
        assertEquals(SHORT.multipliedBy(3), phase(new Registry()).roundEndWait());
    }

    @Test
    void theEndOfRoundFactorIsConfiguredAndDoesNotOverflow() {
        var config = BalanceConfiguration.defaultConfig();
        assertEquals(3, config.endOfRoundFactor());
        assertEquals(SHORT.multipliedBy(5), phase(new Registry(),
                                                  config.withTimeoutPerRound(SHORT).withEndOfRoundFactor(5))
        .roundEndWait());

        var forEver = phase(new Registry(), config.withTimeoutPerRound(Duration.ofSeconds(Long.MAX_VALUE / 2)));

        assertEquals(Duration.ofNanos(Long.MAX_VALUE), forEver.roundEndWait());
        var result = forEver.execute(forest(), 0, 2);
        assertTrue(result.successful(), result.message());
    }

    @Test
    void aThreadNobodyWaitsForCastsNoVote() throws Exception {
        var abandoned = new AtomicReference<Thread>();
        var votes = new AtomicInteger();
        var phase = phase(new Registry() {
            @Override
            public void barrier(int round) {
                abandoned.set(Thread.currentThread());
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    // as a registry that returns on an interrupt, with the thread's status kept
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public boolean allReduceConverged(boolean locallyConverged) {
                votes.incrementAndGet();
                return locallyConverged;
            }
        }, EXPIRES);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(abandoned.get().join(Duration.ofSeconds(30)), "the abandoned thread ends");
        assertEquals(0, votes.get());
    }

    /** The interrupt is all a registry is owed, and it may drop it. */
    @Test
    void aRegistryThatSwallowsTheInterruptCastsNoVote() throws Exception {
        var abandoned = new AtomicReference<Thread>();
        var votes = new AtomicInteger();
        var phase = phase(new Registry() {
            @Override
            public void barrier(int round) {
                abandoned.set(Thread.currentThread());
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    // returns, and the thread's status is gone
                }
            }

            @Override
            public boolean allReduceConverged(boolean locallyConverged) {
                votes.incrementAndGet();
                return locallyConverged;
            }
        }, EXPIRES);

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertTrue(abandoned.get().join(Duration.ofSeconds(30)), "the abandoned thread ends");
        assertEquals(0, votes.get());
    }

    @Test
    void theNumberGivenToTheBarrierCountsOnFromOneBalanceToTheNext() {
        var numbers = new ArrayList<Integer>();
        var converges = new AtomicInteger();
        var phase = phase(new Registry() {
            @Override
            public void barrier(int round) {
                numbers.add(round);
            }

            @Override
            public boolean allReduceConverged(boolean locallyConverged) {
                return converges.incrementAndGet() % 2 == 0;
            }
        }, LONG);

        assertTrue(phase.execute(forest(), 0, 2).successful());
        assertTrue(phase.execute(forest(), 0, 2).successful());

        // two rounds a balance, two the most a balance may have
        assertEquals(List.of(1, 2, 3, 4), numbers);
    }

    @Test
    void aCoordinatorsBarrierThatIsNeverReachedIsNotWaitedForEver() throws Exception {
        var coordinator = coordinator();

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> coordinator.coordinateRefinement(2, 3, 0, new Registry() {
                                      @Override
                                      public void barrier(int round) throws InterruptedException {
                                          waitForEver();
                                      }
                                  }));

        assertTrue(thrown.getMessage().contains("did not end round 1"), thrown.getMessage());
        assertTrue(released.await(10, TimeUnit.SECONDS), "the waiting call is interrupted");
    }

    @Test
    void aCoordinatorsAllReduceThatNeverReturnsIsNotWaitedForEver() throws Exception {
        var coordinator = coordinator();

        var thrown = assertThrows(IllegalStateException.class,
                                  () -> coordinator.coordinateRefinement(2, 3, 0, new Registry() {
                                      @Override
                                      public boolean allReduceConverged(boolean locallyConverged)
                                      throws InterruptedException {
                                          waitForEver();
                                          return true;
                                      }
                                  }));

        assertTrue(thrown.getMessage().contains("did not end round 1"), thrown.getMessage());
        assertTrue(released.await(10, TimeUnit.SECONDS), "the waiting call is interrupted");
    }

    private static RefinementCoordinator<MortonKey, LongEntityID, String> coordinator() {
        var coordinator = new RefinementCoordinator<MortonKey, LongEntityID, String>(
        (rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(RefinementResponse.empty()),
        new RefinementRequestManager(), 0, 2);
        coordinator.setRoundEndWait(EXPIRES.multipliedBy(3));
        return coordinator;
    }

    private void waitForEver() throws InterruptedException {
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            released.countDown();
            throw e;
        }
    }

    private static Forest<MortonKey, LongEntityID, String> forest() {
        return new Forest<>(ForestConfig.defaultConfig());
    }

    private static CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(Registry registry) {
        return phase(registry, SHORT);
    }

    private static CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(Registry registry,
                                                                                     Duration timeout) {
        return phase(registry, BalanceConfiguration.defaultConfig().withTimeoutPerRound(timeout));
    }

    private static CrossPartitionBalancePhase<MortonKey, LongEntityID, String> phase(Registry registry,
                                                                                     BalanceConfiguration config) {
        return new CrossPartitionBalancePhase<>(
        (rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(RefinementResponse.empty()), registry,
        config.withMaxRounds(2));
    }

    private static class Registry implements ParallelBalancer.PartitionRegistry {
        @Override
        public int getCurrentPartitionId() {
            return 0;
        }

        @Override
        public int getPartitionCount() {
            return 2;
        }

        @Override
        public void barrier(int round) throws InterruptedException {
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
