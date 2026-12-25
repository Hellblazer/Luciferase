// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * What a split, a merge and a failed split leave behind: the trees' bounds, the counts density tracking holds, and
 * where the entities are.
 */
class AdaptiveForestSplitStateTest {

    private AdaptiveForest<MortonKey, LongEntityID, String> forest;
    private SequentialLongIDGenerator                       idGenerator;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void aSplitParentCountsOnlyWhatItStillHolds() {
        create(octant().maxEntitiesPerTree(5));
        var rootId = addRoot("root", 0, 100);
        insertDiagonal(rootId, 0, 10);

        adapt(forest);

        assertEquals(0, forest.trackedEntityCount(rootId), "the parent handed all ten down");
        var tracked = forest.getTree(rootId)
                            .getChildTreeIds()
                            .stream()
                            .mapToInt(forest::trackedEntityCount)
                            .sum();
        assertEquals(10, tracked, "the children count them now");
    }

    /** An emptied parent is a node of the hierarchy, not an underused tree. */
    @Test
    void aSplitParentIsNotMergedAway() {
        create(AdaptiveForest.AdaptationConfig.builder()
                                              .subdivisionStrategy(
                                              AdaptiveForest.AdaptationConfig.SubdivisionStrategy.BINARY_X)
                                              .maxEntitiesPerTree(15)
                                              .minEntitiesPerTree(5)
                                              .enableAutoSubdivision(false)
                                              .enableAutoMerging(true));
        var rootId = addRoot("root", 0, 1000);
        for (int i = 0; i < 24; i++) {
            insert(rootId, new Point3f((i % 2 == 0 ? 100 : 600) + i, 100, 100));
        }
        adapt(forest);
        assertEquals(2, forest.getTree(rootId).getChildTreeIds().size());
        var neighbour = addRoot("neighbour", 1000, 2000);
        insert(neighbour, new Point3f(1500, 1500, 1500));

        forest.performDensityAnalysis();

        assertNotNull(forest.getTree(rootId), "the parent is still there");
        assertEquals(0, forest.getMergeCount());
    }

    @Test
    void aMergedTreeHasTheBoundsOfTheTreesItReplaces() {
        // The two hold eight between them, half the maximum, which is as much as a merge takes
        create(octant().maxEntitiesPerTree(16).minEntitiesPerTree(100).enableAutoMerging(true));
        var left = addRoot("left", 1000, 1400);
        var right = addRoot("right", 1400, 1800);
        for (int i = 0; i < 4; i++) {
            insert(left, new Point3f(1100 + i, 1100, 1100));
            insert(right, new Point3f(1700 + i, 1700, 1700));
        }

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        var merged = forest.getAllTrees().get(0);
        var expected = new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(1800, 1800, 1800));
        var bounds = assertInstanceOf(CubicBounds.class, merged.getTreeBounds()).bounds();
        assertEquals(expected.getMin(), bounds.getMin());
        assertEquals(expected.getMax(), bounds.getMax());
        assertEquals(expected.getMin(), merged.getGlobalBounds().getMin(), "not widened to the default cube");

        // A later split divides those bounds, so each octant gets the half of the entities that lies in it
        for (int i = 4; i < 13; i++) {
            insert(merged.getTreeId(), new Point3f(1100 + i, 1100, 1100));
            insert(merged.getTreeId(), new Point3f(1700 + i, 1700, 1700));
        }
        adapt(forest);
        var held = merged.getChildTreeIds()
                         .stream()
                         .map(id -> forest.getTree(id).getSpatialIndex().entityCount())
                         .filter(count -> count > 0)
                         .toList();
        assertEquals(List.of(13, 13), held);
    }

    /**
     * Two heaps of points give eight k-means centres of which only two are used, and which two depends on the seed,
     * so this is repeated over seeds: the two used centres are the first two for few of them.
     */
    @Test
    void kMeansPutsEveryEntityInItsClustersChild() {
        for (int draw = 0; draw < 32; draw++) {
            var config = AdaptiveForest.AdaptationConfig.builder()
                                                        .subdivisionStrategy(
                                                        AdaptiveForest.AdaptationConfig.SubdivisionStrategy.K_MEANS)
                                                        .maxEntitiesPerTree(5)
                                                        .enableAutoSubdivision(false)
                                                        .enableAutoMerging(false)
                                                        .build();
            idGenerator = new SequentialLongIDGenerator();
            forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "split-state", draw);
            var rootId = addRoot("root", 0, 1000);
            for (int i = 0; i < 8; i++) {
                insert(rootId, new Point3f(100, 100, 100));
                insert(rootId, new Point3f(900, 900, 900));
            }

            adapt(forest);

            var children = forest.getTree(rootId).getChildTreeIds();
            assertEquals(0, forest.getTree(rootId).getSpatialIndex().entityCount(), "draw " + draw + ": left behind");
            assertEquals(List.of(8, 8),
                         children.stream().map(id -> forest.getTree(id).getSpatialIndex().entityCount()).toList(),
                         "draw " + draw);
            forest.shutdown();
        }
    }

    /** The clock is read while the first child is being described, so this split fails before it has made one. */
    @Test
    void aSplitThatFailsBeforeItMakesAChildLeavesTheTreeUnmarked() {
        create(octant().maxEntitiesPerTree(5));
        var rootId = addRoot("root", 0, 100);
        insertDiagonal(rootId, 0, 10);
        var failed = new AtomicBoolean();
        forest.setClock(failingOnce(failed, () -> true));

        adapt(forest);

        assertTrue(failed.get(), "the clock failed");
        assertEquals(1, forest.getTreeCount());
        assertFalse(forest.getTree(rootId).isSubdivided());
        assertEquals(10, forest.getTree(rootId).getSpatialIndex().entityCount());
        assertEquals(0, forest.getSubdivisionCount());
    }

    @Test
    void aSplitThatFailsAmongItsChildrenIsUndone() {
        aFailedSplitIsUndone((rootId, announced) -> announced == 2);
    }

    /** The last thing that can fail: the split's own event, with every child made, filled and linked. */
    @Test
    void aSplitThatFailsAfterItsChildrenAreLinkedIsUndone() {
        aFailedSplitIsUndone((rootId, announced) -> forest.getTree(rootId).getChildTreeIds().size() == 8);
    }

    /**
     * @param moment whether to fail now, given the root and how many children have been announced
     */
    private void aFailedSplitIsUndone(java.util.function.BiPredicate<String, Integer> moment) {
        create(octant().maxEntitiesPerTree(5));
        var rootId = addRoot("root", 0, 100);
        insertDiagonal(rootId, 0, 10);
        var added = new HashSet<String>();
        var removed = new HashSet<String>();
        forest.addEventListener(event -> {
            if (event instanceof ForestEvent.TreeAdded tree) {
                added.add(tree.treeId());
            } else if (event instanceof ForestEvent.TreeRemoved tree) {
                removed.add(tree.treeId());
            }
        });
        var failed = new AtomicBoolean();
        forest.setClock(failingOnce(failed, () -> moment.test(rootId, added.size())));

        adapt(forest);

        var root = forest.getTree(rootId);
        assertTrue(failed.get(), "the clock failed");
        assertEquals(1, forest.getTreeCount(), "the children are gone");
        assertTrue(removed.containsAll(added), "announced " + added + ", announced gone " + removed);
        assertFalse(added.isEmpty());
        assertFalse(root.isSubdivided());
        assertTrue(root.getChildTreeIds().isEmpty());
        assertEquals(10, root.getSpatialIndex().entityCount(), "the root has its entities back");
        assertEquals(10, forest.trackedEntityCount(rootId));
        assertEquals(0, forest.getSubdivisionCount());

        // So the next check splits it
        adapt(forest);
        assertEquals(9, forest.getTreeCount());
        assertEquals(10, root.getChildTreeIds()
                             .stream()
                             .mapToInt(id -> forest.getTree(id).getSpatialIndex().entityCount())
                             .sum());
    }

    /** A tetrahedron's density is over its own volume, a sixth of the box around it. */
    @Test
    void theDensityOfATetrahedronIsOverItsOwnVolume() {
        create(octant().maxEntitiesPerTree(5)
                       .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL));
        var rootId = addRoot("root", 0, 64);
        for (int i = 0; i < 8; i++) {
            insert(rootId, new Point3f(40 + i, 10, 20)); // x >= z >= y: type 0
        }

        adapt(forest);

        var first = forest.getTree(rootId).getChildTreeIds().get(0);
        assertEquals(8, forest.trackedEntityCount(first));
        assertEquals(8f / (64f * 64 * 64 / 6), forest.trackedDensity(first), 1e-9f);
    }

    @Test
    void aKMeansSplitWithTwoClustersReportsKMeans() {
        var reported = splitAndReport(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.K_MEANS, 16);
        assertEquals(List.of(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.K_MEANS), reported);
    }

    /** K-means of fewer than eight positions splits into octants. */
    @Test
    void aKMeansSplitOfTooFewEntitiesReportsTheOctantsItMade() {
        var reported = splitAndReport(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.K_MEANS, 6);
        assertEquals(List.of(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT), reported);
    }

    /** The adaptive strategy reports the split it chose: here along x, where the entities vary most. */
    @Test
    void anAdaptiveSplitReportsTheAxisItChose() {
        var reported = splitAndReport(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.ADAPTIVE, 16);
        assertEquals(List.of(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.BINARY_X), reported);
    }

    @Test
    void theBeyChildrenOfATetrahedronAreReportedAsTetrahedral() {
        create(octant().maxEntitiesPerTree(5)
                       .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL));
        var rootId = addRoot("root", 0, 64);
        for (int i = 0; i < 8; i++) {
            insert(rootId, new Point3f(40 + i, 10, 20));
        }
        adapt(forest);
        var reported = new ArrayList<AdaptiveForest.AdaptationConfig.SubdivisionStrategy>();
        forest.addEventListener(event -> {
            if (event instanceof ForestEvent.TreeSubdivided split) {
                reported.add(split.strategy());
            }
        });

        adapt(forest);

        assertEquals(List.of(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL), reported);
    }

    /** Split a tree of entities in two heaps far apart along x, and return the strategies the split events name. */
    private List<AdaptiveForest.AdaptationConfig.SubdivisionStrategy> splitAndReport(
    AdaptiveForest.AdaptationConfig.SubdivisionStrategy strategy, int entities) {
        create(octant().maxEntitiesPerTree(3).subdivisionStrategy(strategy));
        var rootId = addRoot("root", 0, 1000);
        for (int i = 0; i < entities; i++) {
            insert(rootId, new Point3f(i % 2 == 0 ? 100 : 900, 100, 100));
        }
        var reported = new ArrayList<AdaptiveForest.AdaptationConfig.SubdivisionStrategy>();
        forest.addEventListener(event -> {
            if (event instanceof ForestEvent.TreeSubdivided split) {
                reported.add(split.strategy());
            }
        });
        adapt(forest);
        return reported;
    }

    private static Clock failingOnce(AtomicBoolean failed, BooleanSupplier when) {
        return () -> {
            if (when.getAsBoolean() && failed.compareAndSet(false, true)) {
                throw new IllegalStateException("clock failed during a split");
            }
            return 1000L;
        };
    }

    private static AdaptiveForest.AdaptationConfig.Builder octant() {
        return AdaptiveForest.AdaptationConfig.builder()
                                              .subdivisionStrategy(
                                              AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                              .enableAutoSubdivision(false)
                                              .enableAutoMerging(false);
    }

    private void create(AdaptiveForest.AdaptationConfig.Builder config) {
        idGenerator = new SequentialLongIDGenerator();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config.build(), idGenerator, "split-state");
    }

    private String addRoot(String name, float min, float max) {
        var bounds = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(new Octree<>(idGenerator), TreeMetadata.builder()
                                                                     .name(name)
                                                                     .treeType(TreeMetadata.TreeType.OCTREE)
                                                                     .property("initialBounds", new CubicBounds(bounds))
                                                                     .build());
    }

    private void insert(String treeId, Point3f position) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, position, (byte) 10, "entity");
        forest.trackEntityInsertion(treeId, id, position);
    }

    private void insertDiagonal(String treeId, float origin, int count) {
        for (int i = 0; i < count; i++) {
            var v = origin + 1 + i * 9;
            insert(treeId, new Point3f(v, v, v));
        }
    }
}
