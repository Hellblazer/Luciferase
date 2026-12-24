// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.OctreeSubdivisionStrategy;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismKey;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.pyramid.PyramidKey;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.List;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * What a merge builds, and what it leaves of the hierarchy the merged trees were part of.
 */
class AdaptiveForestMergeTest {

    private final SequentialLongIDGenerator idGenerator = new SequentialLongIDGenerator();
    private       AdaptiveForest<?, LongEntityID, String> forest;
    private       LoggedErrors                            errors;

    @AfterEach
    void shutdown() {
        if (errors != null) {
            errors.close();
        }
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void mergedSfcArrayTreesMakeAnSfcArrayTree() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();
        var merged = merge(forest, new SFCArrayIndex<>(idGenerator), new SFCArrayIndex<>(idGenerator));

        assertEquals(SFCArrayIndex.class, merged.getSpatialIndex().getClass());
    }

    @Test
    void mergedTetreesMakeATetree() {
        AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest = merging();
        var merged = merge(forest, new Tetree<>(idGenerator), new Tetree<>(idGenerator));

        assertEquals(Tetree.class, merged.getSpatialIndex().getClass());
    }

    @Test
    void mergedPyramidTreesMakeAPyramidTree() {
        AdaptiveForest<PyramidKey, LongEntityID, String> forest = merging();
        var merged = merge(forest, new PyramidIndex<>(idGenerator), new PyramidIndex<>(idGenerator));

        assertEquals(PyramidIndex.class, merged.getSpatialIndex().getClass());
    }

    @Test
    void mergedPrismTreesMakeAPrismTreeOfTheSameWorldSize() {
        AdaptiveForest<PrismKey, LongEntityID, String> forest = merging();
        var merged = merge(forest, new Prism<>(idGenerator, 4096f, 21), new Prism<>(idGenerator, 4096f, 21));

        assertEquals(Prism.class, merged.getSpatialIndex().getClass());
        assertDoesNotThrow(() -> merged.getSpatialIndex()
                                       .insert(idGenerator.generateID(), new Point3f(3000, 100, 100), (byte) 10, "far"),
                           "the merged tree covers what the two did");
    }

    @Test
    void prismTreesOfDifferentWorldSizesAreNotMerged() {
        AdaptiveForest<PrismKey, LongEntityID, String> forest = merging();

        assertNotMerged(forest, new Prism<>(idGenerator, 4096f, 21), new Prism<>(idGenerator, 8192f, 21),
                        "world size");
    }

    @Test
    void treesOfDifferentKindsAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();

        assertNotMerged(forest, new Octree<>(idGenerator), new SFCArrayIndex<>(idGenerator), "SFCArrayIndex");
    }

    /** The merge could not build an index of a kind it does not know, so it does not merge such trees. */
    @Test
    void treesOfAnUnknownKindAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();

        assertNotMerged(forest, new OwnOctree(idGenerator), new OwnOctree(idGenerator), "OwnOctree");
    }

    @Test
    void aMergedTreeIsConfiguredLikeItsSources() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();
        var merged = merge(forest, configured(7, 15, 9), configured(7, 15, 9));

        var index = (AbstractSpatialIndex<MortonKey, LongEntityID, String>) merged.getSpatialIndex();
        assertEquals(7, index.getMaxEntitiesPerNode());
        assertEquals(15, index.getMaxDepth());
        assertEquals(9, index.getSubdivisionStrategy().getMinEntitiesForSplit());
    }

    @Test
    void treesOfDifferentNodeCapacityAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();

        assertNotMerged(forest, configured(7, 15, 9), configured(8, 15, 9), "node capacity");
    }

    @Test
    void treesOfDifferentDepthAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();

        assertNotMerged(forest, configured(7, 15, 9), configured(7, 16, 9), "depth");
    }

    @Test
    void treesWithDifferentSubdivisionStrategiesAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();

        assertNotMerged(forest, configured(7, 15, 9), configured(7, 15, 10), "subdivision strategy");
    }

    @Test
    void treesWithDifferentSpanningPoliciesAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();

        assertNotMerged(forest, new Octree<>(idGenerator, 7, (byte) 15),
                        new Octree<>(idGenerator, 7, (byte) 15, EntitySpanningPolicy.withSpanning()),
                        "spanning policy");
    }

    private Octree<LongEntityID, String> configured(int capacity, int depth, int minEntitiesForSplit) {
        var octree = new Octree<LongEntityID, String>(idGenerator, capacity, (byte) depth);
        var strategy = OctreeSubdivisionStrategy.<LongEntityID, String>balanced();
        strategy.withMinEntitiesForSplit(minEntitiesForSplit);
        octree.configureSubdivisionStrategy(strategy);
        return octree;
    }

    @Test
    void aRefusedPartnerDoesNotStopAMergeWithAnother() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging();
        fill(forest, root(forest, new Octree<>(idGenerator), "a", 0), 0);
        var other = root(forest, new SFCArrayIndex<>(idGenerator), "b", 0);
        fill(forest, other, 0);
        fill(forest, root(forest, new Octree<>(idGenerator), "c", 0), 0);

        forest.performDensityAnalysis();

        assertEquals(2, forest.getTreeCount(), "the two octrees merged");
        assertNotNull(forest.getTree(other));
    }

    /**
     * Two split roots side by side, each with a crowded child and a quiet one, the quiet ones touching. The quiet ones
     * have different parents, so they are not merged; when the first root's set is underused it merges back into it.
     */
    @Test
    void childrenOfDifferentParentsAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging(10, 5);
        var first = root(forest, new Octree<>(idGenerator), "first", 0, 1000);
        var second = root(forest, new Octree<>(idGenerator), "second", 1000, 2000);
        for (int i = 0; i < 14; i++) {
            insert(forest, first, new Point3f(100 + i, 100, 100));
            insert(forest, second, new Point3f(1600 + i, 1100, 1100));
        }
        for (int i = 0; i < 2; i++) {
            insert(forest, first, new Point3f(600 + i, 100, 100));
            insert(forest, second, new Point3f(1100 + i, 1100, 1100));
        }
        adapt(forest);
        var firstChildren = List.copyOf(forest.getTree(first).getChildTreeIds());
        var secondChildren = List.copyOf(forest.getTree(second).getChildTreeIds());

        forest.performDensityAnalysis();

        assertEquals(0, forest.getMergeCount());
        assertEquals(6, forest.getTreeCount());

        var crowded = childWith(forest, first, 14);
        var tree = forest.getTree(crowded);
        tree.getSpatialIndex().getEntitiesWithPositions().keySet().stream().limit(12).toList().forEach(id -> {
            tree.getSpatialIndex().removeEntity(id);
            forest.trackEntityRemoval(crowded, id);
        });
        forest.performDensityAnalysis();

        assertEquals(1, forest.getMergeCount());
        firstChildren.forEach(id -> assertNull(forest.getTree(id), "merged"));
        assertFalse(forest.getTree(first).isSubdivided());
        assertEquals(4, forest.getTree(first).getSpatialIndex().entityCount());
        assertEquals(secondChildren, forest.getTree(second).getChildTreeIds());
    }

    /**
     * Two trees that are each under the merge threshold can hold more than half the split threshold between them. As for
     * a set of children, they are then left alone: the next few insertions would split the merged tree again.
     */
    @Test
    void twoTreesThatHoldMoreThanHalfTheMaximumAreNotMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging(10, 100);
        var left = root(forest, new Octree<>(idGenerator), "left", 0);
        var right = root(forest, new Octree<>(idGenerator), "right", 400);
        for (int i = 0; i < 3; i++) {
            insert(forest, left, new Point3f(100 + i, 100, 100));
            insert(forest, right, new Point3f(500 + i, 500, 500));
        }

        forest.performDensityAnalysis();

        assertEquals(0, forest.getMergeCount());
        assertNotNull(forest.getTree(left));
        assertNotNull(forest.getTree(right));
    }

    @Test
    void twoTreesThatHoldHalfTheMaximumAreMerged() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging(10, 100);
        var left = root(forest, new Octree<>(idGenerator), "left", 0);
        var right = root(forest, new Octree<>(idGenerator), "right", 400);
        for (int i = 0; i < 3; i++) {
            insert(forest, left, new Point3f(100 + i, 100, 100));
        }
        for (int i = 0; i < 2; i++) {
            insert(forest, right, new Point3f(500 + i, 500, 500));
        }

        forest.performDensityAnalysis();

        assertEquals(1, forest.getMergeCount());
        assertEquals(1, forest.getTreeCount());
    }

    /** A split tree holds no entities and has no parent, but its space is its children's: it merges with no other tree. */
    @Test
    void aSplitTreeIsNotMergedWithAnotherRoot() throws Exception {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging(10, 100);
        var parent = root(forest, new Octree<>(idGenerator), "parent", 0);
        for (int i = 0; i < 16; i++) {
            insert(forest, parent, new Point3f((i % 2 == 0 ? 50 : 300) + i, 100, 100));
        }
        adapt(forest);
        assertTrue(forest.getTree(parent).isSubdivided(), "split");
        var loose = root(forest, new Octree<>(idGenerator), "loose", 400);
        insert(forest, loose, new Point3f(500, 500, 500));
        var merge = AdaptiveForest.class.getDeclaredMethod("mergeTrees", TreeNode.class, TreeNode.class);
        merge.setAccessible(true);

        assertEquals(false, merge.invoke(forest, forest.getTree(parent), forest.getTree(loose)));
        assertEquals(false, merge.invoke(forest, forest.getTree(loose), forest.getTree(parent)));

        assertEquals(0, forest.getMergeCount());
        assertEquals(4, forest.getTreeCount());
    }

    @Test
    void aRemovedChildTreeLeavesItsParent() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = merging(10, 100);
        var parent = root(forest, new Octree<>(idGenerator), "parent", 0, 1000);
        for (int i = 0; i < 16; i++) {
            insert(forest, parent, new Point3f((i % 2 == 0 ? 100 : 600) + i, 100, 100));
        }
        adapt(forest);
        var children = List.copyOf(forest.getTree(parent).getChildTreeIds());

        forest.removeTree(children.get(0));
        assertEquals(List.of(children.get(1)), forest.getTree(parent).getChildTreeIds());
        forest.removeTree(children.get(1));

        assertTrue(forest.getTree(parent).getChildTreeIds().isEmpty());
        assertFalse(forest.getTree(parent).isSubdivided());
    }

    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> merging() {
        return merging(10_000, 100);
    }

    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> merging(int max, int min) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.BINARY_X)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(true)
                                                    .build();
        var created = new AdaptiveForest<Key, LongEntityID, String>(ForestConfig.defaultConfig(), config, idGenerator,
                                                                    "merge");
        forest = created;
        return created;
    }

    private <Key extends SpatialKey<Key>> String root(AdaptiveForest<Key, LongEntityID, String> forest,
                                                      AbstractSpatialIndex<Key, LongEntityID, String> index,
                                                      String name, float min) {
        return root(forest, index, name, min, min + 400);
    }

    private <Key extends SpatialKey<Key>> String root(AdaptiveForest<Key, LongEntityID, String> forest,
                                                      AbstractSpatialIndex<Key, LongEntityID, String> index,
                                                      String name, float min, float max) {
        var bounds = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name(name)
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(bounds))
                                                 .build());
    }

    private <Key extends SpatialKey<Key>> LongEntityID insert(AdaptiveForest<Key, LongEntityID, String> forest,
                                                              String treeId, Point3f position) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, position, (byte) 10, "entity");
        forest.trackEntityInsertion(treeId, id, position);
        return id;
    }

    private <Key extends SpatialKey<Key>> List<LongEntityID> fill(AdaptiveForest<Key, LongEntityID, String> forest,
                                                                  String treeId, float origin) {
        return java.util.stream.IntStream.range(0, 4)
                                         .mapToObj(i -> insert(forest, treeId,
                                                               new Point3f(origin + 100 + i, origin + 100,
                                                                           origin + 100)))
                                         .toList();
    }

    /** Merge two adjacent trees of four entities each, and check that all eight are in the result. */
    private <Key extends SpatialKey<Key>> TreeNode<Key, LongEntityID, String> merge(
    AdaptiveForest<Key, LongEntityID, String> forest, AbstractSpatialIndex<Key, LongEntityID, String> left,
    AbstractSpatialIndex<Key, LongEntityID, String> right) {
        var ids = new java.util.ArrayList<>(fill(forest, root(forest, left, "left", 0), 0));
        ids.addAll(fill(forest, root(forest, right, "right", 400), 400));

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        var merged = forest.getAllTrees().get(0);
        ids.forEach(id -> assertTrue(merged.getSpatialIndex().containsEntity(id), "holds " + id));
        return merged;
    }

    /** Both trees stay, with their entities, and the reason is logged once however often the merge is looked at. */
    private <Key extends SpatialKey<Key>> void assertNotMerged(
    AdaptiveForest<Key, LongEntityID, String> forest, AbstractSpatialIndex<Key, LongEntityID, String> left,
    AbstractSpatialIndex<Key, LongEntityID, String> right, String reason) {
        var leftId = root(forest, left, "left", 0);
        var rightId = root(forest, right, "right", 400);
        fill(forest, leftId, 0);
        fill(forest, rightId, 400);
        errors = new LoggedErrors();

        forest.performDensityAnalysis();
        forest.performDensityAnalysis();
        forest.performDensityAnalysis();

        assertEquals(2, forest.getTreeCount());
        assertEquals(0, forest.getMergeCount());
        assertEquals(4, forest.getTree(leftId).getSpatialIndex().entityCount());
        assertEquals(4, forest.getTree(rightId).getSpatialIndex().entityCount());
        var messages = errors.messages();
        assertEquals(1, messages.size(), messages.toString());
        assertTrue(messages.get(0).contains(reason), messages.get(0));
    }

    private static <Key extends SpatialKey<Key>> String childWith(AdaptiveForest<Key, LongEntityID, String> forest,
                                                                  String parent, int entities) {
        return forest.getTree(parent)
                     .getChildTreeIds()
                     .stream()
                     .filter(id -> forest.getTree(id).getSpatialIndex().entityCount() == entities)
                     .findFirst()
                     .orElseThrow();
    }

    private static class OwnOctree extends Octree<LongEntityID, String> {
        OwnOctree(SequentialLongIDGenerator idGenerator) {
            super(idGenerator);
        }
    }
}
