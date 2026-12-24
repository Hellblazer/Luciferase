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

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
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

    /**
     * A split copies entities into its children. The copies are counted, but they are not insertions: with a check at
     * every insertion, a child that receives them is not split while its parent is being split.
     */
    @Test
    void theCopiesASplitMakesDoNotTriggerACheck() {
        var idGenerator = new SequentialLongIDGenerator();
        var forest = octantForest(idGenerator, 5, 1, new InlineExecutor());
        try {
            var index = new Octree<LongEntityID, String>(idGenerator);
            var rootId = addCube(forest, index, 1024);

            // The eighth insertion is over the threshold and splits the root, on this thread
            insertCluster(forest, idGenerator, index, rootId, 8);

            assertEquals(1, forest.getSubdivisionCount(), "the root only");
            assertEquals(9, forest.getTreeCount(), "the root and its octants");
        } finally {
            forest.shutdown();
        }
    }

    /** As above, with the adaptation thread and a check every fifty insertions, so no insertion here triggers one. */
    @Test
    void oneCheckSplitsOneCrowdedTreeOnce() {
        var idGenerator = new SequentialLongIDGenerator();
        var forest = octantForest(idGenerator, 100, 50, null);
        try {
            var index = new Octree<LongEntityID, String>(idGenerator);
            var rootId = addCube(forest, index, 1024);
            insertCluster(forest, idGenerator, index, rootId, 199);

            ForestTestUtil.adapt(forest);

            assertEquals(1, forest.getSubdivisionCount());
            assertEquals(8, forest.getDescendants(rootId).size());
        } finally {
            forest.shutdown();
        }
    }

    private static AdaptiveForest<MortonKey, LongEntityID, String> octantForest(SequentialLongIDGenerator idGenerator,
                                                                               int max, int interval,
                                                                               ScheduledThreadPoolExecutor executor) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(max)
                                                    .densityCheckInterval(interval)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        return executor == null
        ? new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "check-order")
        : new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "check-order", executor);
    }

    private static String addCube(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                  Octree<LongEntityID, String> index, float edge) {
        var bounds = new EntityBounds(new Point3f(0, 0, 0), new Point3f(edge, edge, edge));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name("root")
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(bounds))
                                                 .build());
    }

    /** Entities close together near the origin, all in the first octant of the first octant and so on. */
    private static void insertCluster(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                      SequentialLongIDGenerator idGenerator, Octree<LongEntityID, String> index,
                                      String treeId, int count) {
        for (int i = 0; i < count; i++) {
            var id = idGenerator.generateID();
            var position = new Point3f(1 + i % 20, 1 + (i / 20) % 10, 1);
            index.insert(id, position, (byte) 10, "e" + i);
            forest.trackEntityInsertion(treeId, id, position);
        }
    }
}
