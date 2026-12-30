// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.AdaptiveForest;
import com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import com.hellblazer.luciferase.lucien.forest.CubicBounds;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.TreeMetadata;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A move that DSOC has put off is not lost when a forest splits the tree that holds the entity.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class DsocForestPendingMoveTest {

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.OCTREE, DsocOcclusionScene.TETREE);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void aSplitAppliesAPendingMove(DsocOcclusionScene.Kind kind) throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(kind, false);
        setup.hideWithTbv();
        setup.defer(setup.hiddenSpot2);
        var destination = setup.at(setup.hiddenSpot2);

        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(10)
                                                    .minEntitiesPerTree(1000)
                                                    .densityThreshold(Float.MAX_VALUE)
                                                    .minTreeVolume(Float.MIN_VALUE)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        var forest = new AdaptiveForest(ForestConfig.defaultConfig(), config, new SequentialLongIDGenerator(), "dsoc");
        try {
            var field = AdaptiveForest.class.getDeclaredField("adaptationExecutor");
            field.setAccessible(true);
            ((ScheduledExecutorService) field.get(forest)).shutdownNow();
            field.set(forest, new ScheduledThreadPoolExecutor(1) {
                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            });
            var side = kind.scale();
            var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f(side, side, side));
            var metadata = TreeMetadata.builder()
                                       .name("root")
                                       .treeType(kind == DsocOcclusionScene.OCTREE ? TreeMetadata.TreeType.OCTREE
                                                                                  : TreeMetadata.TreeType.TETREE)
                                       .property("initialBounds", new CubicBounds(box))
                                       .build();
            AbstractSpatialIndex index = setup.index;
            var rootId = forest.addTree(index, metadata);
            index.getEntitiesWithPositions()
                 .forEach((id, position) -> forest.trackEntityInsertion(rootId, (LongEntityID) id, (Point3f) position));

            forest.checkAndAdapt();

            assertTrue(forest.getTreeCount() > 1, kind + ": the tree must split");
            var holders = ((java.util.List<com.hellblazer.luciferase.lucien.forest.TreeNode>) forest.getAllTrees())
            .stream().map(com.hellblazer.luciferase.lucien.forest.TreeNode::getSpatialIndex)
            .filter(tree -> tree.containsEntity(setup.e)).toList();
            assertEquals(1, holders.size(), kind + ": one tree holds the entity");
            assertEquals(destination, holders.getFirst().getEntityPosition(setup.e),
                         kind + ": where it was last moved to");
        } finally {
            forest.shutdown();
        }
    }
}
