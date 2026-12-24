// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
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

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The strategies that are not TETRAHEDRAL split a tree into trees of its own kind, and refuse, with a reason, a tree
 * of a kind the forest cannot build.
 */
class AdaptiveForestSplitKindTest {

    private final SequentialLongIDGenerator                   idGenerator = new SequentialLongIDGenerator();
    private       AdaptiveForest<?, LongEntityID, String>     forest;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void anSfcArrayTreeIsSplit() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create();
        assertSplits(forest, new SFCArrayIndex<>(idGenerator, 7, (byte) 15));
    }

    @Test
    void aPyramidTreeIsSplit() {
        AdaptiveForest<PyramidKey, LongEntityID, String> forest = create();
        assertSplits(forest, new PyramidIndex<>(idGenerator, 7, (byte) 15));
    }

    @Test
    void aPrismTreeIsSplit() {
        AdaptiveForest<PrismKey, LongEntityID, String> forest = create();
        assertSplits(forest, new Prism<>(idGenerator, 4096f, 15));
    }

    @Test
    void aTreeOfAnUnknownKindIsRefusedAndTheReasonLoggedOnce() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create();
        var treeId = addCrowded(forest, new Octree<>(idGenerator) {
        });

        try (var errors = new LoggedErrors()) {
            var refusal = assertThrows(IllegalStateException.class, forest::checkAndAdapt);
            awaitAdaptation(forest);
            assertTrue(refusal.getMessage().contains("cannot make child trees"), refusal.getMessage());

            forest.performDensityAnalysis();
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messages().get(0).contains("cannot make child trees"), errors.messages().get(0));
        }
        assertFalse(forest.getTree(treeId).isSubdivided());
        assertEquals(1, forest.getTreeCount());
    }

    /** A cube's tetrahedra would go into plain Tetrees, so a tree of a user's own kind is refused as elsewhere. */
    @Test
    void aTetrahedralForestRefusesASubclassOfOctree() {
        AdaptiveForest<MortonKey, LongEntityID, String> forest = create(SubdivisionStrategy.TETRAHEDRAL);
        assertRefusedKind(forest, new Octree<>(idGenerator) {
        });
    }

    @Test
    void aTetrahedralForestRefusesASubclassOfTetree() {
        AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest = create(
        SubdivisionStrategy.TETRAHEDRAL);
        assertRefusedKind(forest, new Tetree<>(idGenerator) {
        });
    }

    private <Key extends SpatialKey<Key>> void assertRefusedKind(AdaptiveForest<Key, LongEntityID, String> forest,
                                                                 AbstractSpatialIndex<Key, LongEntityID, String> index) {
        var treeId = addCrowded(forest, index);

        var refusal = assertThrows(IllegalStateException.class, forest::checkAndAdapt);
        awaitAdaptation(forest);

        assertTrue(refusal.getMessage().contains("cannot make child trees"), refusal.getMessage());
        assertFalse(forest.getTree(treeId).isSubdivided());
        assertEquals(1, forest.getTreeCount());
    }

    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create() {
        return create(SubdivisionStrategy.OCTANT);
    }

    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create(SubdivisionStrategy strategy) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(5)
                                                    .enableAutoSubdivision(true)
                                                    .enableAutoMerging(false)
                                                    .build();
        var created = new AdaptiveForest<Key, LongEntityID, String>(ForestConfig.defaultConfig(), config, idGenerator,
                                                                    "split-kind");
        forest = created;
        return created;
    }

    private <Key extends SpatialKey<Key>> String addCrowded(AdaptiveForest<Key, LongEntityID, String> forest,
                                                            AbstractSpatialIndex<Key, LongEntityID, String> index) {
        var bounds = new EntityBounds(new Point3f(0, 0, 0), new Point3f(1024, 1024, 1024));
        var treeId = forest.addTree(index, TreeMetadata.builder()
                                                       .name("root")
                                                       .treeType(TreeMetadata.TreeType.OCTREE)
                                                       .property("initialBounds", new CubicBounds(bounds))
                                                       .build());
        for (int i = 0; i < 10; i++) {
            var id = idGenerator.generateID();
            var at = new Point3f(50 + 90 * i, 60 + 80 * i, 70 + 70 * i);
            index.insert(id, at, (byte) 10, "entity");
            forest.trackEntityInsertion(treeId, id, at);
        }
        return treeId;
    }

    private <Key extends SpatialKey<Key>> void assertSplits(AdaptiveForest<Key, LongEntityID, String> forest,
                                                            AbstractSpatialIndex<Key, LongEntityID, String> index) {
        var treeId = addCrowded(forest, index);

        adapt(forest);

        var children = forest.getTree(treeId).getChildTreeIds();
        assertEquals(8, children.size(), "split into octants");
        var held = 0;
        for (var child : children) {
            var childIndex = forest.getTree(child).getSpatialIndex();
            assertEquals(index.getClass(), childIndex.getClass());
            assertEquals(index.getMaxEntitiesPerNode(), childIndex.getMaxEntitiesPerNode());
            assertEquals(index.getMaxDepth(), childIndex.getMaxDepth());
            held += childIndex.entityCount();
        }
        assertEquals(10, held);
        assertEquals(0, index.entityCount());
    }
}
