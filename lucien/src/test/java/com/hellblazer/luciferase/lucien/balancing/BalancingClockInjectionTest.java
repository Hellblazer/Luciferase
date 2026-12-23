/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.balancing.fault.FaultConfiguration;
import com.hellblazer.luciferase.lucien.balancing.fault.NoOpRecoveryImpl;
import com.hellblazer.luciferase.lucien.balancing.fault.SimpleFaultHandler;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Balancing durations, latencies and timestamps are read from the injected clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class BalancingClockInjectionTest {

    /** Moves on by {@link #STEP} milliseconds after every read, so a duration counts the reads inside it. */
    private static final class SteppingClock extends TestClock {
        static final long STEP = 13;

        SteppingClock() {
            super(1_000);
        }

        @Override
        public long currentTimeMillis() {
            var now = super.currentTimeMillis();
            advance(STEP);
            return now;
        }

        @Override
        public long nanoTime() {
            var now = super.nanoTime();
            advance(STEP);
            return now;
        }
    }

    private static Forest<MortonKey, LongEntityID, String> oneTreeForest() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.addTree(new Octree<>(new SequentialLongIDGenerator()));
        return forest;
    }

    @Test
    void localBalancePhaseTimesItsRoundOnItsClock() {
        var metrics = new BalanceMetrics();
        var phase = new LocalBalancePhase<MortonKey, LongEntityID, String>(BalanceConfiguration.defaultConfig(),
                                                                           metrics, new SteppingClock());

        var result = phase.execute(oneTreeForest());

        // reads: phase start, round end, phase end
        assertEquals(Duration.ofMillis(SteppingClock.STEP), metrics.averageRoundTime());
        assertEquals(Duration.ofMillis(2 * SteppingClock.STEP), result.duration());
    }

    @Test
    void balancerClockReachesItsLocalPhase() {
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(
        BalanceConfiguration.defaultConfig());
        balancer.setClock(new SteppingClock());

        var result = balancer.localBalance(oneTreeForest());

        assertEquals(Duration.ofMillis(SteppingClock.STEP), result.finalMetrics().averageRoundTime());
    }

    @Test
    void butterflyBatchesAreStampedByTheDistributedAggregatorsClock() {
        var clock = new TestClock(9_000);
        var sent = new ArrayList<ViolationBatch<MortonKey>>();
        var aggregator = new DistributedViolationAggregator<MortonKey>(0, 2, batch -> {
            sent.add(batch);
            clock.advance(12);
            return new ViolationBatch<>(1, 0, batch.roundNumber(), List.of(), clock.currentTimeMillis());
        }, 1_000, clock);

        aggregator.aggregateDistributed(List.of());

        assertEquals(1, sent.size());
        assertEquals(9_000, sent.getFirst().timestamp());
        assertEquals(12.0, (double) aggregator.getMetrics().get("avgLatencyMs"), 0.0);
    }

    @Test
    void noOpRecoveryReportsADurationFromItsClock() {
        var recovery = new NoOpRecoveryImpl().setClock(new SteppingClock());

        var result = recovery.recover(UUID.randomUUID(),
                                      new SimpleFaultHandler(FaultConfiguration.defaultConfig())).join();

        assertEquals(SteppingClock.STEP, result.durationMs());
    }
}
