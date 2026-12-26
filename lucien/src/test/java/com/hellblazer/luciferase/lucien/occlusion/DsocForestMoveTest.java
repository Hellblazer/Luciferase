// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.AdaptiveForest;
import com.hellblazer.luciferase.lucien.forest.CubicBounds;
import com.hellblazer.luciferase.lucien.forest.DynamicForestManager;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestEntityManager;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ForestLoadBalancer;
import com.hellblazer.luciferase.lucien.forest.HierarchicalForest;
import com.hellblazer.luciferase.lucien.forest.ForestTestUtil;
import com.hellblazer.luciferase.lucien.forest.TreeMetadata;
import com.hellblazer.luciferase.lucien.forest.TreeNode;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A move DSOC has deferred is applied before a forest's movers read the entity from its index, so it is not lost with
 * that index.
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

    /** The same when the move is deferred in a child, and the child's set then merges back into its parent. */
    @Test
    void aSetMergeKeepsADeferredMove() throws Exception {
        var ids = new SequentialLongIDGenerator();
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(1000)
                                                    .minEntitiesPerTree(500)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(true)
                                                    .build();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config, ids,
                                                                        "dsoc-set");
        try {
            var rootId = forest.addTree(new Octree<>(ids), TreeMetadata.builder()
                                                                       .name("scene")
                                                                       .treeType(TreeMetadata.TreeType.OCTREE)
                                                                       .property("initialBounds", new CubicBounds(
                                                                       new EntityBounds(new Point3f(0, 0, 0),
                                                                                        new Point3f(1000, 1000,
                                                                                                    1000))))
                                                                       .build());
            // Counted but never inserted, to have the tree split
            var counted = java.util.stream.IntStream.range(0, 1501).mapToObj(i -> ids.generateID()).toList();
            counted.forEach(id -> forest.trackEntityInsertion(rootId, id, new Point3f(1, 1, 1)));
            ForestTestUtil.adapt(forest);
            counted.forEach(id -> forest.trackEntityRemoval(rootId, id));
            var child = forest.getTree(forest.getTree(rootId).getChildTreeIds().get(0)).getSpatialIndex();
            var setup = new DsocDeferredMoveTest.Setup(
            new DsocOcclusionScene.Kind("child", () -> child, 1000f, (byte) 14), true);
            var destination = deferAMove(setup);

            var analyse = AdaptiveForest.class.getDeclaredMethod("performDensityAnalysis");
            analyse.setAccessible(true);
            analyse.invoke(forest);

            assertEquals(1, forest.getTreeCount(), "merged");
            assertEquals(destination, forest.getTree(rootId).getSpatialIndex().getEntityPosition(setup.e));
        } finally {
            forest.shutdown();
        }
    }

    @Test
    void aMergeByTheManagerKeepsADeferredMove() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var manager = manager(forest);
        try {
            var source = forest.addTree(index(setup), metadata("source"));
            var target = forest.addTree(new Octree<>(new SequentialLongIDGenerator()), metadata("target"));
            var destination = deferAMove(setup);

            manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target));

            assertEquals(destination, forest.getTree(target).getSpatialIndex().getEntityPosition(setup.e));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void aSplitByTheManagerKeepsADeferredMove() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var manager = manager(forest);
        try {
            var treeId = forest.addTree(index(setup), metadata("whole"));
            var scale = setup.scene.kind.scale();
            forest.getTree(treeId)
                  .expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(scale, scale, scale)));
            var destination = deferAMove(setup);

            manager.splitTree(forest.getTree(treeId));

            var holder = forest.getAllTrees()
                               .stream()
                               .filter(tree -> tree.getSpatialIndex().containsEntity(setup.e))
                               .findFirst()
                               .orElseThrow();
            assertEquals(destination, holder.getSpatialIndex().getEntityPosition(setup.e));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void aBalancerMoveKeepsADeferredMove() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
        var source = index(setup);
        var target = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        forest.addTree(source, metadata("source"));
        forest.addTree(target, metadata("target"));
        var destination = deferAMove(setup);

        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.executeMigration(new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(setup.e), 0),
                                  Map.of(0, source, 1, target),
                                  (id, position) -> position.set(source.getEntityPosition(id)));

        assertEquals(destination, target.getEntityPosition(setup.e));
    }

    @Test
    void aChangeOfLevelKeepsADeferredMove() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        var source = index(setup);
        var target = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var sourceId = forest.addTree(source, level("source", 0));
        var targetId = forest.addTree(target, level("target", 1));
        var scale = setup.scene.kind.scale();
        var cube = new EntityBounds(new Point3f(0, 0, 0), new Point3f(scale, scale, scale));
        forest.getTree(sourceId).expandGlobalBounds(cube);
        forest.getTree(targetId).expandGlobalBounds(cube);
        // the levels track the entity, where it is
        var at = source.getEntityPosition(setup.e);
        forest.updateViewerPosition(at);
        forest.insertAtLevel(setup.e, source.getEntity(setup.e), at, 0, null);
        var destination = deferAMove(setup);

        // 300 from the stored position is in the second level's range of distances
        var stored = source.getEntityPosition(setup.e);
        forest.updateViewerPosition(new Point3f(stored.x + 300, stored.y, stored.z));

        assertEquals(destination, target.getEntityPosition(setup.e));
    }

    @Test
    void aForestMoveKeepsADeferredMove() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var target = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var from = forest.addTree(index(setup));
        var to = forest.addTree(target);
        var destination = deferAMove(setup);

        assertTrue(forest.moveEntity(setup.e, from, to));

        assertEquals(destination, target.getEntityPosition(setup.e));
    }

    /** A move that is refused applies no deferred move: it changes nothing. */
    @Test
    void aRefusedForestMoveLeavesADeferredMovePending() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var target = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var from = forest.addTree(index(setup));
        var to = forest.addTree(target);
        target.insert(setup.e, new Point3f(1, 1, 1), (byte) 10, "another");
        deferAMove(setup);
        var stored = setup.index.getEntityPosition(setup.e);

        assertFalse(forest.moveEntity(setup.e, from, to), "the destination holds the ID");

        assertEquals(1, setup.controller.deferredMoveCount(), "the move is still pending");
        assertEquals(stored, setup.index.getEntityPosition(setup.e));
    }

    /** The tree a change of level takes the entity to is chosen by where it is, a move DSOC deferred applied. */
    @Test
    void aChangeOfLevelChoosesTheTreeByWhereADeferredMoveTakesTheEntity() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(DsocOcclusionScene.OCTREE, true);
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        var source = index(setup);
        var stale = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var near = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var sourceId = forest.addTree(source, level("source", 0));
        var staleId = forest.addTree(stale, level("stale", 1));
        var nearId = forest.addTree(near, level("near", 1));
        var scale = setup.scene.kind.scale();
        forest.getTree(sourceId).expandGlobalBounds(
        new EntityBounds(new Point3f(0, 0, 0), new Point3f(scale, scale, scale)));
        var at = source.getEntityPosition(setup.e);
        forest.updateViewerPosition(at);
        forest.insertAtLevel(setup.e, source.getEntity(setup.e), at, 0, null);
        var destination = deferAMove(setup);
        var stored = source.getEntityPosition(setup.e);
        // the level's two trees: one holds where the index has the entity, the other where its deferred move puts it
        var reach = 0.05f * scale;
        forest.getTree(staleId).expandGlobalBounds(around(stored, reach));
        forest.getTree(nearId).expandGlobalBounds(around(destination, reach));

        forest.updateViewerPosition(new Point3f(stored.x + 300, stored.y, stored.z));

        assertEquals(destination, near.getEntityPosition(setup.e), "in the tree that holds where it is");
        assertFalse(stale.containsEntity(setup.e));
    }

    private static EntityBounds around(Point3f at, float reach) {
        return new EntityBounds(new Point3f(at.x - reach, at.y - reach, at.z - reach),
                                new Point3f(at.x + reach, at.y + reach, at.z + reach));
    }

    private static TreeMetadata level(String name, int level) {
        return TreeMetadata.builder()
                           .name(name)
                           .treeType(TreeMetadata.TreeType.OCTREE)
                           .property("hierarchyLevel", level)
                           .build();
    }

    private static DynamicForestManager<MortonKey, LongEntityID, String> manager(
    Forest<MortonKey, LongEntityID, String> forest) {
        var ids = new SequentialLongIDGenerator();
        return new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, ids), () -> new Octree<>(ids));
    }

    @SuppressWarnings("unchecked")
    private static AbstractSpatialIndex<MortonKey, LongEntityID, String> index(DsocDeferredMoveTest.Setup setup) {
        return (AbstractSpatialIndex<MortonKey, LongEntityID, String>) (AbstractSpatialIndex<?, LongEntityID, String>) setup.index;
    }

    private static TreeMetadata metadata(String name) {
        return TreeMetadata.builder().name(name).treeType(TreeMetadata.TreeType.OCTREE).build();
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
