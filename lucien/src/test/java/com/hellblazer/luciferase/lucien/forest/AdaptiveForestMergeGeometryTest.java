// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.BeySubdivision;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A merge leaves the leaves of the forest covering what they covered. A tree merged from tetrahedra has the box around
 * them, which holds space of other tetrahedra, so it is never split; two boxes are not merged when the box around them
 * holds space of a third tree.
 */
class AdaptiveForestMergeGeometryTest {

    private static final float  EDGE = 1024;
    private static final double CUBE = (double) EDGE * EDGE * EDGE;

    private final SequentialLongIDGenerator                                                   idGenerator =
    new SequentialLongIDGenerator();
    /** The volume of every tree that has been a leaf: a merged tree has the volume of the trees it replaced. */
    private final Map<String, Double>                                                         volumes     =
    new HashMap<>();
    private       AdaptiveForest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> forest;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void siblingTetsOfACubeMergedAreNeverSplit() {
        create(SubdivisionStrategy.TETRAHEDRAL, 5, 1);
        var rootId = cube("cell", 0, EDGE);
        var tets = splitCube(rootId, 2, 0, 1, 2, 3);

        forest.performDensityAnalysis();

        var merged = mergedTrees();
        assertEquals(1, merged.size(), "the two empty tets merged");
        assertCrowdedMergedTreeIsNotSplit(merged.get(0), tets.get(4), CUBE);
    }

    @Test
    void aTreeMergedFromMergedTetsIsNeverSplit() {
        create(SubdivisionStrategy.TETRAHEDRAL, 5, 1);
        var rootId = cube("cell", 0, EDGE);
        var tets = splitCube(rootId, 4, 0, 1);

        forest.performDensityAnalysis();
        recordVolumes();
        assertEquals(2, mergedTrees().size(), "the four empty tets merged in pairs");
        forest.performDensityAnalysis();

        var merged = mergedTrees();
        assertEquals(1, merged.size(), "the two merged trees merged");
        assertEquals(4, forest.getTreeCount());
        assertCrowdedMergedTreeIsNotSplit(merged.get(0), tets.get(2), CUBE);
    }

    /** Bey children 1 and 2 have one anchor, so the box around them is a grid cell partly outside their parent. */
    @Test
    void beyChildrenThatShareAnAnchorMergedAreNeverSplit() {
        create(SubdivisionStrategy.TETRAHEDRAL, 5, 1);
        var parent = new Tet(0, 0, 0, (byte) 11, (byte) 0);
        var children = BeySubdivision.subdivide(parent);
        assertArrayEquals(new int[] { children[1].x(), children[1].y(), children[1].z() },
                          new int[] { children[2].x(), children[2].y(), children[2].z() });
        var rootId = add("tet", new TetrahedralBounds(parent));
        for (int child = 0; child < 8; child++) {
            if (child != 1 && child != 2) {
                insert(rootId, inside(children[child], 0));
                insert(rootId, inside(children[child], 1));
            }
        }
        adapt(forest);
        recordVolumes();
        assertEquals(8, forest.getTree(rootId).getChildTreeIds().size());

        forest.performDensityAnalysis();

        var merged = mergedTrees();
        assertEquals(1, merged.size(), "the two empty children merged");
        assertCrowdedMergedTreeIsNotSplit(merged.get(0), children[1], volume(parent));
    }

    /** The same under a strategy that splits boxes: the box of two tets holds the other four. */
    @Test
    void aTreeMergedFromTetsIsNotSplitByAnOctantForestEither() {
        create(SubdivisionStrategy.OCTANT, 5, 1);
        var first = new Tet(0, 0, 0, (byte) 11, (byte) 0);
        var second = new Tet(0, 0, 0, (byte) 11, (byte) 1);
        add("first", new TetrahedralBounds(first));
        add("second", new TetrahedralBounds(second));
        recordVolumes();

        forest.performDensityAnalysis();

        var merged = mergedTrees();
        assertEquals(1, merged.size());
        assertCrowdedMergedTreeIsNotSplit(merged.get(0), first, volume(first) + volume(second));
    }

    /** Octants 0 and 7 touch at a corner, and the box around them is their whole parent, over the other six. */
    @Test
    void diagonalOctantsAreNotMerged() {
        create(SubdivisionStrategy.OCTANT, 5, 1);
        var rootId = cube("cell", 0, EDGE);
        splitOctants(rootId, 1, 2, 3, 4, 5, 6);

        forest.performDensityAnalysis();

        assertLeavesAreDisjoint(rootId);
        assertEquals(0, forest.getMergeCount());
        assertEquals(9, forest.getTreeCount());
    }

    @Test
    void octantsThatShareAFaceAreMerged() {
        create(SubdivisionStrategy.OCTANT, 5, 1);
        var rootId = cube("cell", 0, EDGE);
        splitOctants(rootId, 2, 3, 4, 5, 6, 7);

        forest.performDensityAnalysis();

        var merged = mergedTrees();
        assertEquals(1, merged.size(), "octants 0 and 1 merged");
        var bounds = assertInstanceOf(CubicBounds.class, merged.get(0).getTreeBounds()).bounds();
        assertEquals(new Point3f(0, 0, 0), bounds.getMin());
        assertEquals(new Point3f(EDGE, EDGE / 2, EDGE / 2), bounds.getMax());
        assertLeavesAreDisjoint(rootId);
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

    private void assertCrowdedMergedTreeIsNotSplit(TreeNode<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> merged,
                                                   Tet inOneSource, double expectedVolume) {
        recordVolumes();
        var id = merged.getTreeId();
        for (int i = 0; i < 10; i++) {
            insert(id, inside(inOneSource, i));
        }
        IllegalStateException refusal = null;
        try {
            forest.checkAndAdapt();
        } catch (IllegalStateException e) {
            refusal = e;
        }
        awaitAdaptation(forest);
        forest.performDensityAnalysis();

        assertEquals(expectedVolume, leafVolume(), expectedVolume * 1e-5, "what the leaves cover");
        assertFalse(forest.getTree(id).isSubdivided(), "never split");
        assertNull(merged.getTreeBounds());
        assertNotNull(refusal, "the crowded tree is reported");
        assertTrue(refusal.getMessage().contains(id), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("merged from tetrahedra"), refusal.getMessage());
    }

    private double leafVolume() {
        double total = 0;
        for (var tree : forest.getLeaves()) {
            var recorded = volumes.get(tree.getTreeId());
            total += recorded != null ? recorded : tree.getTreeBounds().volume();
        }
        return total;
    }

    /** Note the volume of every tree there is, so that a merge of them can be given the sum. */
    private void recordVolumes() {
        for (var tree : forest.getAllTrees()) {
            if (volumes.containsKey(tree.getTreeId())) {
                continue;
            }
            var from = sources(tree);
            if (from != null) {
                volumes.put(tree.getTreeId(), from.stream().mapToDouble(volumes::get).sum());
            } else if (tree.getTreeBounds() != null) {
                volumes.put(tree.getTreeId(), (double) tree.getTreeBounds().volume());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> sources(TreeNode<?, ?, ?> tree) {
        return tree.getMetadata("metadata") instanceof TreeMetadata metadata
        ? (List<String>) metadata.getProperty("mergedFrom", List.class) : null;
    }

    private List<TreeNode<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>> mergedTrees() {
        return forest.getAllTrees().stream().filter(tree -> sources(tree) != null).toList();
    }

    private static double volume(Tet tet) {
        return new TetrahedralBounds(tet).volume();
    }

    /** A point near the centroid of the tet. */
    private static Point3f inside(Tet tet, int i) {
        var centroid = new TetrahedralBounds(tet).centroid();
        return new Point3f(centroid.x + (i % 3), centroid.y + (i % 5), centroid.z + (i % 4));
    }

    /** Fill the named types of the cube's tets, split it, and return the six tets in type order. */
    private List<Tet> splitCube(String rootId, int perType, int... types) {
        var tets = java.util.stream.IntStream.range(0, 6)
                                             .mapToObj(type -> new Tet(0, 0, 0, (byte) 11, (byte) type))
                                             .toList();
        for (var type : types) {
            for (int i = 0; i < perType; i++) {
                insert(rootId, inside(tets.get(type), i));
            }
        }
        adapt(forest);
        recordVolumes();
        assertEquals(6, forest.getTree(rootId).getChildTreeIds().size());
        return tets;
    }

    private void splitOctants(String rootId, int... occupied) {
        for (var octant : occupied) {
            for (int i = 0; i < 2; i++) {
                insert(rootId, new Point3f((octant & 1) * EDGE / 2 + 100 + i, ((octant >> 1) & 1) * EDGE / 2 + 100,
                                           ((octant >> 2) & 1) * EDGE / 2 + 100));
            }
        }
        adapt(forest);
        assertEquals(8, forest.getTree(rootId).getChildTreeIds().size());
    }

    private void assertLeavesAreDisjoint(String rootId) {
        var leaves = forest.getLeaves().stream().filter(tree -> !tree.getTreeId().equals(rootId)).toList();
        for (int i = 0; i < leaves.size(); i++) {
            for (int j = 0; j < i; j++) {
                var a = ((CubicBounds) leaves.get(i).getTreeBounds()).bounds();
                var b = ((CubicBounds) leaves.get(j).getTreeBounds()).bounds();
                var overlaps = a.getMinX() < b.getMaxX() && b.getMinX() < a.getMaxX()
                && a.getMinY() < b.getMaxY() && b.getMinY() < a.getMaxY() && a.getMinZ() < b.getMaxZ()
                && b.getMinZ() < a.getMaxZ();
                assertFalse(overlaps, leaves.get(i).getTreeId() + " overlaps " + leaves.get(j).getTreeId());
            }
        }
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
