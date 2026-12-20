/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.prism.Prism;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The bulk insert asks {@link LevelSelector} for a level with the root cell edge of the index it inserts into. A Prism
 * takes its edge from its world size, which is not the Octree's 2^21, so the same batch gets different levels in
 * different Prisms. That is the call-site argument; {@code LevelSelectorTest} covers the selector itself.
 */
@Timeout(60)
class LevelSelectorCallSiteTest {

    private static final double OCTREE_ROOT_EDGE = Constants.lengthAtLevel((byte) 0);

    private static ArrayList<Point3f> cluster(float extent, int count) {
        var cluster = new ArrayList<Point3f>();
        var random = new Random(5);
        for (var i = 0; i < count; i++) {
            cluster.add(new Point3f(random.nextFloat() * extent, random.nextFloat() * extent,
                                    random.nextFloat() * extent));
        }
        return cluster;
    }

    private static HashSet<Byte> levelsAfterBatch(float worldSize, ArrayList<Point3f> positions) {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), worldSize, 21);
        prism.configureBulkOperations(new BulkOperationConfig().withDynamicLevelSelection(true));
        var contents = new ArrayList<String>();
        for (var i = 0; i < positions.size(); i++) {
            contents.add("e" + i);
        }
        prism.insertBatch(positions, contents, (byte) 3);
        var levels = new HashSet<Byte>();
        for (var key : prism.getSpatialKeys()) {
            levels.add(key.getLevel());
        }
        return levels;
    }

    @Test
    void batchLevelFollowsTheWorldSizeOfThePrism() {
        var positions = cluster(1e-3f, 2000);

        // Same extent, two domains. The selector's answers are the ones LevelSelectorTest pins: 5 with a root edge of
        // 2^21 and 15 with a root edge 2^15 times larger.
        assertEquals(5, LevelSelector.selectOptimalLevel(positions, 100, OCTREE_ROOT_EDGE));
        assertEquals(15, LevelSelector.selectOptimalLevel(positions, 100, OCTREE_ROOT_EDGE * 32768.0));

        var small = levelsAfterBatch((float) OCTREE_ROOT_EDGE, positions);
        var large = levelsAfterBatch((float) (OCTREE_ROOT_EDGE * 32768.0), positions);

        assertTrue(small.stream().allMatch(l -> l <= 5), "a Prism of the Octree's size inserts the batch at level 5: " + small);
        assertTrue(large.contains((byte) 15), "a Prism 2^15 times larger inserts it at level 15: " + large);
    }
}
