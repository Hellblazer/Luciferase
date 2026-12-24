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

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One adaptation check adapts the trees that were over the threshold when it ran, never the children its own
 * subdivisions create, whatever the timing of the adaptation thread.
 *
 * @author hal.hildebrand
 */
class AdaptiveForestCheckOrderTest {

    /** Runs a submitted adaptation at once, so a subdivision finishes while the check that asked for it runs. */
    private static class InlineExecutor extends ScheduledThreadPoolExecutor {
        InlineExecutor() {
            super(1);
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }

    /**
     * A check that walks the live region map while the split it asked for runs can reach a new child. A map iterator
     * finds its next entry before it hands out the current one, so this takes a second tree to hold the iteration
     * open, and a child whose id hashes into a later bin than that tree's. The second tree is empty, and both names
     * are varied over many forests so that some of them give that order; the ids, and so the bins, are the same on
     * every run.
     */
    @Test
    void aCheckDoesNotAdaptTheChildrenItsOwnSubdivisionsCreate() {
        for (int name = 0; name < 128; name++) {
            var idGenerator = new SequentialLongIDGenerator();
            var config = AdaptiveForest.AdaptationConfig.builder()
                                                        .subdivisionStrategy(
                                                        AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                        .maxEntitiesPerTree(5)
                                                        .enableAutoSubdivision(false)
                                                        .enableAutoMerging(false)
                                                        .build();
            var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                             idGenerator, "check-order",
                                                                             new InlineExecutor());
            try {
                var index = new Octree<LongEntityID, String>(idGenerator);
                var rootId = forest.addTree(index, TreeMetadata.builder()
                                                               .name("root-" + name)
                                                               .treeType(TreeMetadata.TreeType.OCTREE)
                                                               .build());
                forest.addTree(new Octree<>(idGenerator), TreeMetadata.builder()
                                                                      .name("bystander-" + name)
                                                                      .treeType(TreeMetadata.TreeType.OCTREE)
                                                                      .build());
                // All ten lie in the first octant of the default 100 cube, and in the first octant of that one
                for (int i = 0; i < 10; i++) {
                    var id = idGenerator.generateID();
                    var position = new Point3f(1.0f + i, 1.0f + i, 1.0f + i);
                    index.insert(id, position, (byte) 0, "e" + i);
                    forest.trackEntityInsertion(rootId, id, position);
                }

                forest.checkAndAdapt();

                assertEquals(10, forest.getTreeCount(),
                             "root-" + name + ": the root, its eight octants and the empty tree");
                assertEquals(1, forest.getSubdivisionCount(), "root-" + name);

                // The child that holds all ten is over the threshold now, so the next check splits it, and only it
                forest.checkAndAdapt();

                assertEquals(18, forest.getTreeCount(), "root-" + name + ": eight more octants");
                assertEquals(2, forest.getSubdivisionCount(), "root-" + name + ": the root is not split twice");
            } finally {
                forest.shutdown();
            }
        }
    }
}
