// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.AdaptiveForest;
import com.hellblazer.luciferase.lucien.forest.CubicBounds;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ForestTestUtil;
import com.hellblazer.luciferase.lucien.forest.TreeMetadata;
import com.hellblazer.luciferase.lucien.forest.TreeNode;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A move DSOC has deferred is applied before a split or a merge reads the index, so it is not lost with that index.
 */
class DsocForestMoveTest {

    @Test
    void aSplitKeepsADeferredMove() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        AdaptiveForest<MortonKey, LongEntityID, String> forest = forest(5);
        try {
            var treeId = add(forest, setup, setup.index);
            var destination = deferAMove(setup);

            ForestTestUtil.adapt(forest);

            var holder = forest.getTree(treeId)
                               .getChildTreeIds()
                               .stream()
                               .map(forest::getTree)
                               .filter(child -> child.getSpatialIndex().containsEntity(setup.e))
                               .findFirst()
                               .orElseThrow();
            assertEquals(destination, holder.getSpatialIndex().getEntityPosition(setup.e));
        } finally {
            forest.shutdown();
        }
    }

    @Test
    void aMergeKeepsADeferredMove() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        AdaptiveForest<MortonKey, LongEntityID, String> forest = forest(10_000);
        try {
            var treeId = add(forest, setup, setup.index);
            var other = add(forest, setup, new Octree<>(new SequentialLongIDGenerator()));
            var destination = deferAMove(setup);
            var merge = AdaptiveForest.class.getDeclaredMethod("mergeTrees", TreeNode.class, TreeNode.class);
            merge.setAccessible(true);

            merge.invoke(forest, forest.getTree(treeId), forest.getTree(other));

            var merged = forest.getAllTrees().get(0);
            assertEquals(destination, merged.getSpatialIndex().getEntityPosition(setup.e));
        } finally {
            forest.shutdown();
        }
    }

    private static Point3f deferAMove(DsocDeferredMoveTest.Setup setup) throws Exception {
        setup.hideWithTbv();
        setup.defer(setup.farSpot);
        return setup.at(setup.farSpot);
    }

    private static AdaptiveForest<MortonKey, LongEntityID, String> forest(int max) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(max)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        return new AdaptiveForest<>(ForestConfig.defaultConfig(), config, new SequentialLongIDGenerator(), "dsoc");
    }

    /** Add the index as a tree over the scene's cube, and count enough of its entities for it to be crowded. */
    @SuppressWarnings("unchecked")
    private static String add(AdaptiveForest<MortonKey, LongEntityID, String> forest, DsocDeferredMoveTest.Setup setup,
                              AbstractSpatialIndex<?, LongEntityID, String> index) {
        var scale = setup.scene.kind.scale();
        var bounds = new EntityBounds(new Point3f(0, 0, 0), new Point3f(scale, scale, scale));
        var treeId = forest.addTree((AbstractSpatialIndex<MortonKey, LongEntityID, String>) index,
                                    TreeMetadata.builder()
                                                .name("scene")
                                                .treeType(TreeMetadata.TreeType.OCTREE)
                                                .property("initialBounds", new CubicBounds(bounds))
                                                .build());
        index.getEntitiesWithPositions()
             .entrySet()
             .stream()
             .limit(20)
             .forEach(entry -> forest.trackEntityInsertion(treeId, entry.getKey(), entry.getValue()));
        return treeId;
    }
}
