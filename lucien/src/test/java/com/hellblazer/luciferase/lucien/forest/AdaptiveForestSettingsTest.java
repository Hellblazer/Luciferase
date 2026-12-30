// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.OctreeSubdivisionStrategy;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.List;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The indexes a split or a merge builds are set as the source index is, and share none of its mutable settings.
 */
class AdaptiveForestSettingsTest {

    private final SequentialLongIDGenerator                       idGenerator = new SequentialLongIDGenerator();
    private       AdaptiveForest<MortonKey, LongEntityID, String> forest;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(IndexSetting.class)
    void aSplitCarriesTheSettingToEveryChild(IndexSetting setting) {
        create(SubdivisionStrategy.OCTANT, 5, 0);
        var source = new Octree<LongEntityID, String>(idGenerator);
        setting.apply(source);
        var rootId = root("root", source, 0, 1024);

        fillAndSplit(rootId);

        for (var child : children(rootId)) {
            assertNull(source.differingSetting(index(child)), "child " + child);
        }
    }

    /** A cube's tetrahedra are in Tetrees, which take every setting of the cube's Octree but its strategy. */
    @ParameterizedTest
    @EnumSource(IndexSetting.class)
    void aTetrahedralSplitCarriesTheSettingToEveryChild(IndexSetting setting) {
        create(SubdivisionStrategy.TETRAHEDRAL, 5, 0);
        var source = new Octree<LongEntityID, String>(idGenerator);
        setting.apply(source);
        var rootId = root("root", source, 0, 1024);

        fillAndSplit(rootId);

        var children = children(rootId);
        assertEquals(6, children.size());
        for (var child : children) {
            assertEquals(Tetree.class, index(child).getClass());
            assertNull(source.differingSetting(index(child)), "child " + child);
        }
    }

    @ParameterizedTest
    @EnumSource(IndexSetting.class)
    void aMergeCarriesTheSettingToTheMergedTree(IndexSetting setting) {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = new Octree<LongEntityID, String>(idGenerator);
        var right = new Octree<LongEntityID, String>(idGenerator);
        setting.apply(left);
        setting.apply(right);
        root("left", left, 0, 512);
        root("right", right, 512, 1024);

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        assertNull(left.differingSetting(index(forest.getAllTrees().get(0).getTreeId())));
    }

    @ParameterizedTest
    @EnumSource(IndexSetting.class)
    void treesThatDifferInTheSettingAreNotMerged(IndexSetting setting) {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = new Octree<LongEntityID, String>(idGenerator);
        setting.apply(left);
        root("left", left, 0, 512);
        root("right", new Octree<>(idGenerator), 512, 1024);

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(2, forest.getTreeCount());
            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messages().get(0).contains("differ in " + setting.name), errors.messages().get(0));
        }
    }

    /** The ghost type set on the whole forest is on the trees a split makes. */
    @Test
    void theForestsGhostTypeSurvivesASplit() {
        create(SubdivisionStrategy.OCTANT, 5, 0);
        var rootId = root("root", new Octree<>(idGenerator), 0, 1024);
        forest.setForestGhostType(GhostType.FACES);

        fillAndSplit(rootId);

        children(rootId).forEach(child -> assertEquals(GhostType.FACES, index(child).getGhostType()));
    }

    @Test
    void childIndexesHaveASubdivisionStrategyOfTheirOwn() {
        create(SubdivisionStrategy.OCTANT, 5, 0);
        var source = new Octree<LongEntityID, String>(idGenerator);
        var strategy = OctreeSubdivisionStrategy.<LongEntityID, String>balanced();
        source.configureSubdivisionStrategy(strategy);
        var rootId = root("root", source, 0, 1024);

        fillAndSplit(rootId);

        var strategies = children(rootId).stream().map(child -> index(child).getSubdivisionStrategy()).toList();
        for (int i = 0; i < strategies.size(); i++) {
            assertNotSame(strategy, strategies.get(i));
            assertTrue(strategy.hasSameSettings(strategies.get(i)));
            for (int j = 0; j < i; j++) {
                assertNotSame(strategies.get(j), strategies.get(i));
            }
        }
    }

    @Test
    void aMergedTreeHasASubdivisionStrategyOfItsOwn() {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = new Octree<LongEntityID, String>(idGenerator);
        var right = new Octree<LongEntityID, String>(idGenerator);
        root("left", left, 0, 512);
        root("right", right, 512, 1024);

        forest.performDensityAnalysis();

        var merged = index(forest.getAllTrees().get(0).getTreeId()).getSubdivisionStrategy();
        assertNotSame(left.getSubdivisionStrategy(), merged);
        assertNotSame(right.getSubdivisionStrategy(), merged);
    }

    @Test
    void aClockSetOnTheSourceIndexIsOnTheChildAndMergedIndexes() {
        create(SubdivisionStrategy.OCTANT, 5, 100);
        var clock = new TestClock(5_000);
        var source = new Octree<LongEntityID, String>(idGenerator);
        source.setClock(clock);
        var rootId = root("root", source, 0, 1024);

        fillAndSplit(rootId);
        children(rootId).forEach(child -> assertSame(clock, index(child).getClock()));

        var left = new Octree<LongEntityID, String>(idGenerator);
        var right = new Octree<LongEntityID, String>(idGenerator);
        left.setClock(clock);
        right.setClock(clock);
        var sources = List.of(root("left", left, 1024, 1536), root("right", right, 1536, 2048));

        forest.performDensityAnalysis();

        var before = new HashSet<>(children(rootId));
        before.add(rootId);
        var merged = forest.getAllTrees().stream().filter(tree -> !before.contains(tree.getTreeId())).toList();
        assertEquals(1, merged.size(), "the two roots merged");
        sources.forEach(treeId -> assertNull(forest.getTree(treeId)));
        assertSame(clock, index(merged.get(0).getTreeId()).getClock());
    }

    private void create(SubdivisionStrategy strategy, int max, int min) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(min > 0)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "settings");
    }

    private String root(String name, AbstractSpatialIndex<MortonKey, LongEntityID, String> index, float min,
                        float max) {
        var bounds = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name(name)
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(bounds))
                                                 .build());
    }

    private void fillAndSplit(String treeId) {
        for (int i = 0; i < 10; i++) {
            var id = idGenerator.generateID();
            var at = new Point3f(50 + 90 * i, 60 + 80 * i, 70 + 70 * i);
            index(treeId).insert(id, at, (byte) 10, "entity");
            forest.trackEntityInsertion(treeId, id, at);
        }
        adapt(forest);
        assertFalse(children(treeId).isEmpty(), "split");
    }

    private List<String> children(String treeId) {
        return forest.getTree(treeId).getChildTreeIds();
    }

    private AbstractSpatialIndex<MortonKey, LongEntityID, String> index(String treeId) {
        return forest.getTree(treeId).getSpatialIndex();
    }
}
