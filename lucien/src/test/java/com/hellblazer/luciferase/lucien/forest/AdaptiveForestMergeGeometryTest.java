// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.List;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The pairwise merge, of two trees that are not children of a split, leaves the leaves of the forest covering what they
 * covered: two boxes are not merged when the box around them holds space of a third tree, and a tetrahedron, whose box
 * holds space of others, is not merged pairwise at all. The merge of a split's children back into their parent is in
 * {@link AdaptiveForestSiblingMergeTest}.
 */
class AdaptiveForestMergeGeometryTest {

    private static final float EDGE = 1024;

    private final SequentialLongIDGenerator                                                   idGenerator =
    new SequentialLongIDGenerator();
    private       AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(value = SubdivisionStrategy.class, names = { "TETRAHEDRAL", "OCTANT" })
    void tetrahedraAreNotMerged(SubdivisionStrategy strategy) {
        create(strategy, 5, 1);
        add("first", ForestTestUtil.boundsOf(new Tet(0, 0, 0, (byte) 11, (byte) 0)));
        add("second", ForestTestUtil.boundsOf(new Tet(0, 0, 0, (byte) 11, (byte) 1)));

        forest.performDensityAnalysis();

        assertEquals(0, forest.getMergeCount());
        assertEquals(2, forest.getTreeCount());
    }

    /** The first and last cube of eight touch at a corner, and the box around them is all eight. */
    @Test
    void diagonalCubesAreNotMerged() {
        create(SubdivisionStrategy.OCTANT, 5, 1);
        for (int octant = 0; octant < 8; octant++) {
            var treeId = octant(octant);
            if (octant != 0 && octant != 7) {
                insert(treeId, new Point3f((octant & 1) * EDGE / 2 + 100, ((octant >> 1) & 1) * EDGE / 2 + 100,
                                           ((octant >> 2) & 1) * EDGE / 2 + 100));
            }
        }

        forest.performDensityAnalysis();

        assertEquals(0, forest.getMergeCount());
        assertEquals(8, forest.getTreeCount());
    }

    @Test
    void cubesThatShareAFaceAreMerged() {
        create(SubdivisionStrategy.OCTANT, 5, 1);
        octant(0);
        octant(1);

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        var bounds = assertInstanceOf(CubicBounds.class, forest.getAllTrees().get(0).getTreeBounds()).bounds();
        assertEquals(new Point3f(0, 0, 0), bounds.getMin());
        assertEquals(new Point3f(EDGE, EDGE / 2, EDGE / 2), bounds.getMax());
    }

    /** A child of a split merges with its siblings or not at all, however near a root is. */
    @Test
    void aChildOfASplitIsNotMergedWithARoot() {
        create(SubdivisionStrategy.OCTANT, 5, 1);
        var split = cube("cell", 0, EDGE);
        for (int i = 0; i < 16; i++) {
            insert(split, new Point3f((i & 1) * EDGE / 2 + 100 + i, ((i >> 1) & 1) * EDGE / 2 + 100,
                                      ((i >> 2) & 1) * EDGE / 2 + 100));
        }
        adapt(forest);
        assertEquals(8, forest.getTree(split).getChildTreeIds().size());
        var emptied = forest.getTree(forest.getTree(split).getChildTreeIds().get(1));
        for (var id : java.util.List.copyOf(emptied.getSpatialIndex().getEntitiesWithPositions().keySet())) {
            emptied.getSpatialIndex().removeEntity(id);
            forest.trackEntityRemoval(emptied.getTreeId(), id);
        }
        add("neighbour", new CubicBounds(new EntityBounds(new Point3f(EDGE, 0, 0),
                                                          new Point3f(EDGE + EDGE / 2, EDGE / 2, EDGE / 2))));

        forest.performDensityAnalysis();

        assertEquals(0, forest.getMergeCount());
        assertEquals(10, forest.getTreeCount());
    }

    /** A tree without cube bounds gives the merged tree none, even when the box around the two is a grid cell. */
    @Test
    void aMergeWithATreeThatHasNoBoundsGivesNoTreeBounds() {
        create(SubdivisionStrategy.TETRAHEDRAL, 10_000, 5);
        cube("cell", 0, EDGE);
        forest.addTree(new Tetree<>(idGenerator));

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        assertNull(forest.getAllTrees().get(0).getTreeBounds());
    }

    private void create(SubdivisionStrategy strategy, int max, int min) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(true)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "merge-geometry");
    }

    private String octant(int octant) {
        var min = new Point3f((octant & 1) * EDGE / 2, ((octant >> 1) & 1) * EDGE / 2, ((octant >> 2) & 1) * EDGE / 2);
        var max = new Point3f(min.x + EDGE / 2, min.y + EDGE / 2, min.z + EDGE / 2);
        return add("octant" + octant, new CubicBounds(new EntityBounds(min, max)));
    }

    private String cube(String name, float min, float max) {
        return add(name, new CubicBounds(
        new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max))));
    }

    private String add(String name, TreeBounds bounds) {
        return forest.addTree(new Tetree<>(idGenerator), TreeMetadata.builder()
                                                                     .name(name)
                                                                     .treeType(TreeMetadata.TreeType.TETREE)
                                                                     .property("initialBounds", bounds)
                                                                     .build());
    }

    private void insert(String treeId, Point3f point) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, point, (byte) 10, "at " + point);
        forest.trackEntityInsertion(treeId, id, point);
    }
}
