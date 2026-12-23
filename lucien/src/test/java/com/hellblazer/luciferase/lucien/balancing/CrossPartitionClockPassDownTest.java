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
import com.hellblazer.luciferase.lucien.balancing.ParallelBalancer.PartitionRegistry;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The cross-partition phase the balancer builds on first use is handed the balancer's clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class CrossPartitionClockPassDownTest {

    /** Moves on by {@link #STEP} milliseconds after every read, so a duration counts the reads inside it. */
    private static final class SteppingClock extends TestClock {
        static final long STEP = 5_000;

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

    private static void set(Object balancer, String name, Object value) throws Exception {
        Field field = DefaultParallelBalancer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(balancer, value);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theCrossPartitionPhaseTimesItsRoundsOnTheBalancersClock() throws Exception {
        RefinementExchange<MortonKey, LongEntityID, String> exchange = mock(RefinementExchange.class);
        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(
        BalanceConfiguration.defaultConfig()) {
            @Override
            RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(PartitionRegistry registry) {
                return exchange;
            }
        };
        DistributedGhostManager<MortonKey, LongEntityID, String> ghosts = mock(DistributedGhostManager.class);
        when(ghosts.getGhostLayer()).thenReturn(new GhostLayer<>(GhostType.FACES));
        set(balancer, "currentForest", new Forest<MortonKey, LongEntityID, String>());
        set(balancer, "currentGhostManager", ghosts);
        var registry = mock(PartitionRegistry.class);
        when(registry.getPartitionCount()).thenReturn(1);
        when(registry.allReduceConverged(true)).thenReturn(true);
        balancer.setClock(new SteppingClock());

        var result = balancer.crossPartitionBalance(registry);

        // one round: a time read, a timestamp read and a second time read, so two steps inside it
        assertEquals(Duration.ofMillis(2 * SteppingClock.STEP), result.finalMetrics().totalTime());
    }
}
