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
package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Ghost synchronization and halo timestamps are read from the injected clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class GhostClockInjectionTest {

    private static final class NoTransport implements GhostChannel<MortonKey, LongEntityID, String> {
        @Override
        public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> element) {
        }

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            return CompletableFuture.completedFuture(null);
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
            return 0L;
        }

        @Override
        public GhostType getGhostType() {
            return GhostType.FACES;
        }
    }

    @Test
    void distributedGhostSyncIsStampedByTheIndexClock() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setGhostType(GhostType.FACES);
        octree.setupDistributedGhosts(new NoTransport(), null, null, 0, 0L);
        var clock = new TestClock(5_000);
        octree.setClock(clock); // after setup: the manager must follow it
        octree.addDistributedProcess(1);

        clock.advance(17);
        octree.synchronizeDistributedGhosts();

        assertEquals(5_017L, octree.getDistributedGhostStatistics().get("lastSyncTime"));
    }

    @Test
    void haloIsStampedByItsClock() {
        var halo = new GhostEntityHalo<>(new LongEntityID(1), "content", new Point3f(1, 2, 3), null, "tree",
                                         new TestClock(42_000));

        assertEquals(42_000L, halo.getTimestamp());
    }
}
