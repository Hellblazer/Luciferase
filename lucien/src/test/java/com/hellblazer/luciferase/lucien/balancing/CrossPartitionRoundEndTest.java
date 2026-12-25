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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        });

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
        });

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
        }, Duration.ofSeconds(30));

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
        });

        var result = phase.execute(forest(), 0, 2);

        assertFalse(result.successful(), result.message());
        assertEquals("no such group", result.message());
    }

    /** Another partition may spend its ghost exchange and then its whole round before it arrives. */
    @Test
    void theEndOfARoundIsWaitedForLongerThanARoundTakes() {
        assertEquals(SHORT.multipliedBy(3), phase(new Registry()).roundEndWait());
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
        return new CrossPartitionBalancePhase<>(
        (rank, treeId, round, level, keys) -> CompletableFuture.completedFuture(RefinementResponse.empty()), registry,
        BalanceConfiguration.defaultConfig().withTimeoutPerRound(timeout).withMaxRounds(2));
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
