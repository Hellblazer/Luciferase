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
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A forest's trees, tree metadata and operation statistics read time through the forest's clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class ForestClockInjectionTest {

    private static Octree<LongEntityID, String> octree() {
        return new Octree<>(new SequentialLongIDGenerator());
    }

    /** Move an entity 10 units after 2 seconds of {@code clock}; the velocity is 5 only if the index read that clock. */
    private static Vector3f velocityOn(Octree<LongEntityID, String> index, TestClock clock) {
        var manager = index.getEntityManager();
        manager.setAutoDynamicsEnabled(true);
        var id = index.insert(new Point3f(100, 100, 100), (byte) 10, "mover");
        manager.getOrCreateDynamics(id).updatePosition(new Point3f(100, 100, 100), clock.currentTimeMillis());
        clock.advance(2_000);
        index.updateEntity(id, new Point3f(110, 100, 100), (byte) 10);
        return manager.getDynamics(id).getVelocity();
    }

    @Test
    void forestClockReachesTreesAddedBeforeAndAfterIt() {
        var clock = new TestClock(10_000);
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var early = octree();
        var late = octree();
        var earlyId = forest.addTree(early);
        forest.setClock(clock);
        var lateId = forest.addTree(late);

        clock.advance(500);
        var bounds = new EntityBounds(new Point3f(1, 1, 1), new Point3f(2, 2, 2));
        forest.getTree(earlyId).expandGlobalBounds(bounds);
        forest.getTree(lateId).expandGlobalBounds(bounds);

        assertEquals(10_500, forest.getTree(earlyId).getLastUpdateTime());
        assertEquals(10_500, forest.getTree(lateId).getLastUpdateTime());
        assertEquals(new Vector3f(5, 0, 0), velocityOn(early, clock));
        assertEquals(new Vector3f(5, 0, 0), velocityOn(late, clock));
    }

    @Test
    void forestWithoutAClockLeavesAnIndexOnItsOwn() {
        var clock = new TestClock(10_000);
        var index = octree();
        index.setClock(clock);
        new Forest<MortonKey, LongEntityID, String>().addTree(index);

        assertEquals(new Vector3f(5, 0, 0), velocityOn(index, clock));
    }

    @Test
    void gridForestIsBuiltOnTheInjectedClock() {
        var clock = new TestClock(77_000);
        var forest = GridForest.<LongEntityID, String>createOctreeGrid(new SequentialLongIDGenerator(),
                                                                       new Point3f(0, 0, 0),
                                                                       new Vector3f(1000, 1000, 1000), 2, 1, 1,
                                                                       clock);

        for (var tree : forest.getAllTrees()) {
            var metadata = (TreeMetadata) tree.getMetadata("metadata");
            assertEquals(Instant.ofEpochMilli(77_000), metadata.getCreationTimestamp());
            assertEquals(77_000, tree.getLastUpdateTime());
        }
        assertEquals(2, forest.getTreeCount());
    }

    @Test
    void dynamicForestManagerStampsItsTreesOnTheForestClock() {
        var clock = new TestClock(31_000);
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.setClock(clock);
        var manager = new DynamicForestManager<MortonKey, LongEntityID, String>(
        forest, new ForestEntityManager<>(forest, new SequentialLongIDGenerator()), ForestClockInjectionTest::octree);

        clock.advance(9);
        var id = manager.addTree(TreeMetadata.TreeType.OCTREE, "added", null);

        var metadata = (TreeMetadata) forest.getTree(id).getMetadata("metadata");
        assertEquals(Instant.ofEpochMilli(31_009), metadata.getCreationTimestamp());
    }

    @Test
    void operationStatsRecordTheirClocksTime() {
        var clock = new TestClock(4_000);
        var stats = new DynamicForestManager.TreeOperationStats(clock);

        stats.recordSplit(3);
        clock.advance(11);
        stats.recordMerge(2);

        assertEquals(4_000L, stats.toMap().get("lastSplitTime"));
        assertEquals(4_011L, stats.toMap().get("lastMergeTime"));
    }

    @Test
    void treeLocationAgesAgainstItsClock() {
        var clock = new TestClock(2_000);
        var location = new TreeLocation<>("tree", new MortonKey(1), new Point3f(1, 2, 3), clock);
        clock.advance(250);

        assertEquals(2_000, location.getTimestamp());
        assertEquals(250, location.getAge());
        var moved = location.withPosition(new Point3f(4, 5, 6));
        assertEquals(2_250, moved.getTimestamp());
        clock.advance(40);
        assertEquals(40, moved.getAge());
    }
}
