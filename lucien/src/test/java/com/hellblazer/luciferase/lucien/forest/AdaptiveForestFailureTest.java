// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * An {@link Error} thrown in the middle of a split or a merge, by a listener or by an index, loses no entity and
 * leaves none held twice, and it is logged.
 */
class AdaptiveForestFailureTest {

    private final SequentialLongIDGenerator                       idGenerator = new SequentialLongIDGenerator();
    private final List<LongEntityID>                              ids         = new ArrayList<>();
    private       AdaptiveForest<MortonKey, LongEntityID, String> forest;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    /** The children hold the only copies by the time the split is announced, so it must not be undone then. */
    @Test
    void anErrorFromAListenerToTheSplitLosesNothing() {
        create(0);
        var rootId = root("root", new Octree<>(idGenerator), 0, 1024);
        fill(rootId, 0, 10);
        forest.addEventListener(event -> {
            if (event instanceof ForestEvent.TreeSubdivided) {
                throw new AssertionError("listener failed");
            }
        });

        try (var errors = new LoggedErrors()) {
            adapt(forest);

            assertHeldOnce(children(rootId));
            assertEquals(0, forest.getTree(rootId).getSpatialIndex().entityCount());
            assertEquals(1, forest.getSubdivisionCount());
            assertFalse(errors.messages().isEmpty(), "the failure is logged");
        }
    }

    /** An entity that a child cannot take: the split is undone. */
    @Test
    void anErrorWhileCopyingIntoAChildLeavesTheTreeAsItWas() {
        create(0);
        var rootId = root("root", new Octree<>(idGenerator), 0, 1024);
        fill(rootId, 0, 10);
        forest.addEventListener(event -> {
            if (event instanceof ForestEvent.TreeAdded added) {
                forest.getTree(added.treeId()).getSpatialIndex().getEntityManager().addChangeListener(id -> {
                    throw new AssertionError("copy failed");
                });
            }
        });

        try (var errors = new LoggedErrors()) {
            adapt(forest);

            assertEquals(1, forest.getTreeCount(), "no child is left");
            assertFalse(forest.getTree(rootId).isSubdivided());
            assertHeldOnce(List.of(rootId));
            assertFalse(errors.messages().isEmpty(), "the failure is logged");
        }
    }

    @Test
    void anErrorWhileTheParentGivesUpItsEntitiesLeavesEachHeldOnce() {
        create(0);
        var rootId = root("root", new Octree<>(idGenerator), 0, 1024);
        fill(rootId, 0, 10);
        forest.getTree(rootId).getSpatialIndex().getEntityManager().addChangeListener(id -> {
            throw new AssertionError("listener failed");
        });

        try (var errors = new LoggedErrors()) {
            adapt(forest);

            assertHeldOnce(children(rootId));
            assertEquals(0, forest.getTree(rootId).getSpatialIndex().entityCount());
            assertFalse(errors.messages().isEmpty(), "the failure is logged");
        }
    }

    @Test
    void anErrorFromAListenerToTheMergeLeavesEachHeldOnce() {
        create(100);
        var left = root("left", new Octree<>(idGenerator), 0, 512);
        var right = root("right", new Octree<>(idGenerator), 512, 1024);
        fill(left, 0, 4);
        fill(right, 512, 4);
        forest.addEventListener(event -> {
            if (event instanceof ForestEvent.TreesMerged) {
                throw new AssertionError("listener failed");
            }
        });

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();

            assertEquals(1, forest.getTreeCount(), "the sources are gone");
            assertHeldOnce(List.of(forest.getAllTrees().get(0).getTreeId()));
            assertEquals(1, forest.getMergeCount());
            assertFalse(errors.messages().isEmpty(), "the failure is logged");
        }
    }

    /** An index that fails while the merge reads it: the merged tree goes and both sources stay. */
    @Test
    void anErrorWhileCopyingIntoTheMergedTreeKeepsBothTrees() throws Exception {
        create(100);
        var failing = new FailingOctree(idGenerator);
        var left = root("left", new Octree<>(idGenerator), 0, 512);
        var right = root("right", failing, 512, 1024);
        fill(left, 0, 4);
        fill(right, 512, 4);
        failing.armed = true;
        var merge = AdaptiveForest.class.getDeclaredMethod("mergeTrees", TreeNode.class, TreeNode.class);
        merge.setAccessible(true);

        var failure = assertThrows(InvocationTargetException.class,
                                   () -> merge.invoke(forest, forest.getTree(left), forest.getTree(right)));

        assertInstanceOf(AssertionError.class, failure.getCause());
        assertEquals(2, forest.getTreeCount(), "nothing left of the merged tree");
        assertEquals(4, forest.getTree(left).getSpatialIndex().entityCount());
        assertEquals(4, forest.getTree(right).getSpatialIndex().entityCount());
    }

    @Test
    void anErrorWhileTheSourcesGiveUpTheirEntitiesLeavesEachHeldOnce() {
        create(100);
        var left = root("left", new Octree<>(idGenerator), 0, 512);
        var right = root("right", new Octree<>(idGenerator), 512, 1024);
        fill(left, 0, 4);
        fill(right, 512, 4);
        forest.getTree(left).getSpatialIndex().getEntityManager().addChangeListener(id -> {
            throw new AssertionError("listener failed");
        });

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();

            assertEquals(1, forest.getTreeCount());
            assertHeldOnce(List.of(forest.getAllTrees().get(0).getTreeId()));
            assertFalse(errors.messages().isEmpty(), "the failure is logged");
        }
    }

    private void create(int min) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(min > 0 ? 10_000 : 5)
                                                    .minEntitiesPerTree(min)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(min > 0)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "failure");
    }

    private String root(String name, Octree<LongEntityID, String> index, float min, float max) {
        var bounds = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name(name)
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(bounds))
                                                 .build());
    }

    private void fill(String treeId, float origin, int count) {
        for (int i = 0; i < count; i++) {
            var id = idGenerator.generateID();
            var at = new Point3f(origin + 20 + 45 * i, origin + 30 + 40 * i, origin + 40 + 35 * i);
            forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 10, "entity");
            forest.trackEntityInsertion(treeId, id, at);
            ids.add(id);
        }
    }

    private List<String> children(String treeId) {
        var children = forest.getTree(treeId).getChildTreeIds();
        assertEquals(8, children.size(), "split");
        return children;
    }

    private void assertHeldOnce(List<String> trees) {
        for (var id : ids) {
            assertEquals(1, trees.stream()
                                 .filter(tree -> forest.getTree(tree).getSpatialIndex().containsEntity(id))
                                 .count(), "trees holding " + id);
        }
    }

    private static class FailingOctree extends Octree<LongEntityID, String> {
        private boolean armed;

        FailingOctree(SequentialLongIDGenerator idGenerator) {
            super(idGenerator);
        }

        @Override
        public String getEntity(LongEntityID id) {
            if (armed) {
                throw new AssertionError("read failed");
            }
            return super.getEntity(id);
        }
    }
}
