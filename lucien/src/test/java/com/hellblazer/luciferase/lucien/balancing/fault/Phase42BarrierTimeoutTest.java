/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.lucien.balancing.InMemoryPartitionRegistry;
import com.hellblazer.luciferase.lucien.balancing.fault.test.MockFaultHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 4.2 tests for direct barrier timeout handling (Issue #4): {@link FaultAwarePartitionRegistry#barrier()} over a
 * registry that waits on a {@link CyclicBarrier} ({@link InMemoryPartitionRegistry}).
 *
 * Tests verify:
 * - Timeout detection via direct barrier.await(timeout, unit)
 * - No thread left waiting on timeout
 * - Barrier remains usable after timeout
 */
class Phase42BarrierTimeoutTest {

    private final int numPartitions = 3;

    private InMemoryPartitionRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new InMemoryPartitionRegistry(numPartitions);
    }

    private FaultAwarePartitionRegistry faultAware(long timeoutMs) {
        return new FaultAwarePartitionRegistry(registry, new MockFaultHandler(), timeoutMs);
    }

    /**
     * Test 1: Barrier timeout detected.
     *
     * One of three parties arrives, so barrier() throws. The time it takes is
     * {@link #timeoutOccursWithinTheExpectedWindow()}.
     */
    @Test
    void testTimeoutDetection() {
        var barrier = faultAware(100);

        assertThatThrownBy(barrier::barrier)
            .as("Barrier should timeout when not all partitions arrive")
            .isInstanceOf(TimeoutException.class);
    }

    /**
     * Wall-clock window of the timeout in {@link #testTimeoutDetection()}.
     */
    @Test
    @Tag("performance")
    void timeoutOccursWithinTheExpectedWindow() {
        long timeoutMs = 100;
        var barrier = faultAware(timeoutMs);
        long start = System.nanoTime();

        assertThatThrownBy(barrier::barrier).isInstanceOf(TimeoutException.class);

        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertThat(elapsedMs)
            .as("Timeout should occur within expected time window")
            .isBetween(timeoutMs - 50, timeoutMs + 50);
    }

    /**
     * Test 2: No thread left waiting after timeout.
     *
     * Critical requirement from Issue #4: CompletableFuture.get(timeout)
     * can leave threads blocked on barrier.await(). Direct barrier.await(timeout)
     * does not have this problem.
     */
    @Test
    void testNoThreadLeak() {
        var barrier = faultAware(50);

        assertThatThrownBy(barrier::barrier).isInstanceOf(TimeoutException.class);

        assertThat(registry.waiting())
            .as("No thread should be left waiting on the barrier after its timeout")
            .isZero();
    }

    /**
     * The same requirement seen from the JVM's thread count, which other work in the fork also moves.
     */
    @Test
    @Tag("performance")
    void threadCountDoesNotGrowAcrossATimeout() {
        var barrier = faultAware(50);
        int initialThreadCount = Thread.activeCount();

        assertThatThrownBy(barrier::barrier).isInstanceOf(TimeoutException.class);

        assertThat(Thread.activeCount())
            .as("No threads should leak after barrier timeout")
            .isLessThanOrEqualTo(initialThreadCount + 1); // Allow +1 for test overhead
    }

    /**
     * Test 3: Barrier state consistent after timeout.
     *
     * After a timeout the barrier is reset, and a round with all three parties then succeeds.
     */
    @Test
    void testStateConsistencyAfterTimeout() throws Exception {
        var expiring = faultAware(50);
        assertThatThrownBy(expiring::barrier).as("First call should timeout").isInstanceOf(TimeoutException.class);

        // The timeout broke the barrier: reset it for the next round
        registry.resetBarrier();

        // Second round: all partitions arrive this time
        var barrier = faultAware(TimeUnit.SECONDS.toMillis(60));
        var parties = Executors.newFixedThreadPool(numPartitions);
        try {
            var round = new ArrayList<Callable<Void>>();
            for (int i = 0; i < numPartitions; i++) {
                round.add(() -> {
                    barrier.barrier();
                    return null;
                });
            }
            for (var party : parties.invokeAll(round, 60, TimeUnit.SECONDS)) {
                party.get(); // throws what the party's barrier() threw
            }
        } finally {
            parties.shutdownNow();
        }
        assertThat(registry.getCurrentRound()).as("the round the three parties completed").isEqualTo(1);
    }
}
