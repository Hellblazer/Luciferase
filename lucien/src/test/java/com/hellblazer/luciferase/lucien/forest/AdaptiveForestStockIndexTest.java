// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The trees a forest with no index factory of the caller's own makes from a seeded scene of the stock indexes: the
 * expected text was recorded before the factory existed.
 */
class AdaptiveForestStockIndexTest {

    private final List<AdaptiveForest<?, LongEntityID, String>> forests = new ArrayList<>();

    @AfterEach
    void shutdown() {
        forests.forEach(AdaptiveForest::shutdown);
    }

    @Test
    void stockTreesSplitIntoTheSameTrees() {
        assertEquals(SPLIT, scene(this::split));
    }

    @Test
    void stockTreesMergeIntoTheSameTree() {
        assertEquals(MERGE, scene(this::merge));
    }

    @Test
    void aStockCubeSplitsIntoTheSameTetrahedra() {
        var ids = new SequentialLongIDGenerator();
        var forest = this.<com.hellblazer.luciferase.lucien.octree.MortonKey>create(SubdivisionStrategy.TETRAHEDRAL,
                                                                                    ids, 5, 0);
        var index = new Octree<LongEntityID, String>(ids, 7, (byte) 15, EntitySpanningPolicy.withSpanning());
        var root = add(forest, index, 0, 1024);
        fill(forest, root, ids, new Random(11), 1, 1000);
        adapt(forest);

        assertEquals(TETRAHEDRA, snapshot(forest));
    }

    /** One scene per stock kind of index, each with its own forest, generator and seed. */
    private String scene(Function<Kind, String> run) {
        var all = new StringBuilder();
        for (var kind : Kind.values()) {
            all.append(kind).append('\n').append(run.apply(kind));
        }
        return all.toString();
    }

    private enum Kind {
        OCTREE, TETREE, SFC, PYRAMID, PRISM
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private <Key extends SpatialKey<Key>> AbstractSpatialIndex<Key, LongEntityID, String> stock(Kind kind,
                                                                                              SequentialLongIDGenerator ids) {
        AbstractSpatialIndex index = switch (kind) {
            case OCTREE -> new Octree<LongEntityID, String>(ids, 7, (byte) 15);
            case TETREE -> new Tetree<LongEntityID, String>(ids, 7, (byte) 15, EntitySpanningPolicy.withSpanning());
            case SFC -> new SFCArrayIndex<LongEntityID, String>(ids, 7, (byte) 15);
            case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 7, (byte) 15);
            case PRISM -> new Prism<LongEntityID, String>(ids, 4096f, 15);
        };
        return index;
    }

    private <Key extends SpatialKey<Key>> String split(Kind kind) {
        var ids = new SequentialLongIDGenerator();
        var forest = this.<Key>create(SubdivisionStrategy.OCTANT, ids, 5, 0);
        var root = add(forest, this.<Key>stock(kind, ids), 0, 1024);
        fill(forest, root, ids, new Random(7), 1, 1000);
        adapt(forest);
        return snapshot(forest);
    }

    private <Key extends SpatialKey<Key>> String merge(Kind kind) {
        var ids = new SequentialLongIDGenerator();
        var forest = this.<Key>create(SubdivisionStrategy.OCTANT, ids, 10_000, 100);
        var random = new Random(9);
        var left = add(forest, this.<Key>stock(kind, ids), 0, 512);
        var right = add(forest, this.<Key>stock(kind, ids), 512, 1024);
        fill(forest, left, ids, random, 1, 500);
        fill(forest, right, ids, random, 513, 500);
        forest.performDensityAnalysis();
        return snapshot(forest);
    }

    private <Key extends SpatialKey<Key>> AdaptiveForest<Key, LongEntityID, String> create(SubdivisionStrategy strategy,
                                                                                         SequentialLongIDGenerator ids,
                                                                                         int max, int min) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .densityCheckInterval(1_000_000)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(min > 0)
                                                    .build();
        var forest = new AdaptiveForest<Key, LongEntityID, String>(ForestConfig.defaultConfig(), config, ids, "stock");
        forests.add(forest);
        return forest;
    }

    private <Key extends SpatialKey<Key>> String add(AdaptiveForest<Key, LongEntityID, String> forest,
                                                     AbstractSpatialIndex<Key, LongEntityID, String> index, float min,
                                                     float max) {
        var box = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name("root")
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(box))
                                                 .build());
    }

    /** Twelve entities at whole coordinates of [from, from + span). */
    private <Key extends SpatialKey<Key>> void fill(AdaptiveForest<Key, LongEntityID, String> forest, String treeId,
                                                    SequentialLongIDGenerator ids, Random random, int from,
                                                    int span) {
        var index = forest.getTree(treeId).getSpatialIndex();
        for (int i = 0; i < 12; i++) {
            var id = ids.generateID();
            var at = new Point3f(from + random.nextInt(span), from + random.nextInt(span), from + random.nextInt(span));
            index.insert(id, at, (byte) 10, "entity");
            forest.trackEntityInsertion(treeId, id, at);
        }
    }

    /** One line for each tree: its level, index and settings, bounds and entities. */
    private <Key extends SpatialKey<Key>> String snapshot(AdaptiveForest<Key, LongEntityID, String> forest) {
        return forest.getAllTrees().stream().map(tree -> {
            var index = tree.getSpatialIndex();
            var box = tree.getTreeBounds() == null ? tree.getGlobalBounds() : tree.getTreeBounds().toAABB();
            var entities = index.getEntitiesWithPositions()
                                .keySet()
                                .stream()
                                .map(LongEntityID::getValue)
                                .sorted()
                                .map(String::valueOf)
                                .collect(Collectors.joining(","));
            return "  L%d %s cap=%d depth=%d spanning=%s %s [%.0f,%.0f,%.0f %.0f,%.0f,%.0f] {%s}".formatted(
            tree.getHierarchyLevel(), index.getClass().getSimpleName(), index.getMaxEntitiesPerNode(),
            index.getMaxDepth(), index.getSpanningPolicy().isSpanningEnabled(),
            shape(tree.getTreeBounds()),
            box.getMinX(), box.getMinY(), box.getMinZ(), box.getMaxX(), box.getMaxY(), box.getMaxZ(), entities);
        }).sorted().collect(Collectors.joining("\n", "", "\n"));
    }

    private static String shape(TreeBounds bounds) {
        return switch (bounds) {
            case null -> "no-bounds";
            case CubicBounds cube -> "cube";
            case TetrahedralBounds tetrahedron -> "tetrahedron-" + ForestTestUtil.typeOf(tetrahedron);
        };
    }

    private static final String SPLIT = """
    OCTREE
      L0 Octree cap=7 depth=15 spanning=false cube [0,0,0 1024,1024,1024] {}
      L1 Octree cap=7 depth=15 spanning=false cube [0,0,0 512,512,512] {0,1}
      L1 Octree cap=7 depth=15 spanning=false cube [0,0,512 512,512,1024] {6,10}
      L1 Octree cap=7 depth=15 spanning=false cube [0,512,0 512,1024,512] {}
      L1 Octree cap=7 depth=15 spanning=false cube [0,512,512 512,1024,1024] {9}
      L1 Octree cap=7 depth=15 spanning=false cube [512,0,0 1024,512,512] {8}
      L1 Octree cap=7 depth=15 spanning=false cube [512,0,512 1024,512,1024] {3}
      L1 Octree cap=7 depth=15 spanning=false cube [512,512,0 1024,1024,512] {4,7,11}
      L1 Octree cap=7 depth=15 spanning=false cube [512,512,512 1024,1024,1024] {2,5}
    TETREE
      L0 Tetree cap=7 depth=15 spanning=true cube [0,0,0 1024,1024,1024] {}
      L1 Tetree cap=7 depth=15 spanning=true cube [0,0,0 512,512,512] {0,1}
      L1 Tetree cap=7 depth=15 spanning=true cube [0,0,512 512,512,1024] {6,10}
      L1 Tetree cap=7 depth=15 spanning=true cube [0,512,0 512,1024,512] {}
      L1 Tetree cap=7 depth=15 spanning=true cube [0,512,512 512,1024,1024] {9}
      L1 Tetree cap=7 depth=15 spanning=true cube [512,0,0 1024,512,512] {8}
      L1 Tetree cap=7 depth=15 spanning=true cube [512,0,512 1024,512,1024] {3}
      L1 Tetree cap=7 depth=15 spanning=true cube [512,512,0 1024,1024,512] {4,7,11}
      L1 Tetree cap=7 depth=15 spanning=true cube [512,512,512 1024,1024,1024] {2,5}
    SFC
      L0 SFCArrayIndex cap=7 depth=15 spanning=false cube [0,0,0 1024,1024,1024] {}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [0,0,0 512,512,512] {0,1}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [0,0,512 512,512,1024] {6,10}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [0,512,0 512,1024,512] {}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [0,512,512 512,1024,1024] {9}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [512,0,0 1024,512,512] {8}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [512,0,512 1024,512,1024] {3}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [512,512,0 1024,1024,512] {4,7,11}
      L1 SFCArrayIndex cap=7 depth=15 spanning=false cube [512,512,512 1024,1024,1024] {2,5}
    PYRAMID
      L0 PyramidIndex cap=7 depth=15 spanning=false cube [0,0,0 1024,1024,1024] {}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [0,0,0 512,512,512] {0,1}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [0,0,512 512,512,1024] {6,10}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [0,512,0 512,1024,512] {}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [0,512,512 512,1024,1024] {9}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [512,0,0 1024,512,512] {8}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [512,0,512 1024,512,1024] {3}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [512,512,0 1024,1024,512] {4,7,11}
      L1 PyramidIndex cap=7 depth=15 spanning=false cube [512,512,512 1024,1024,1024] {2,5}
    PRISM
      L0 Prism cap=100 depth=15 spanning=true cube [0,0,0 1024,1024,1024] {}
      L1 Prism cap=100 depth=15 spanning=true cube [0,0,0 512,512,512] {0,1}
      L1 Prism cap=100 depth=15 spanning=true cube [0,0,512 512,512,1024] {6,10}
      L1 Prism cap=100 depth=15 spanning=true cube [0,512,0 512,1024,512] {}
      L1 Prism cap=100 depth=15 spanning=true cube [0,512,512 512,1024,1024] {9}
      L1 Prism cap=100 depth=15 spanning=true cube [512,0,0 1024,512,512] {8}
      L1 Prism cap=100 depth=15 spanning=true cube [512,0,512 1024,512,1024] {3}
      L1 Prism cap=100 depth=15 spanning=true cube [512,512,0 1024,1024,512] {4,7,11}
      L1 Prism cap=100 depth=15 spanning=true cube [512,512,512 1024,1024,1024] {2,5}
    """;

    private static final String MERGE = """
    OCTREE
      L0 Octree cap=7 depth=15 spanning=false cube [0,0,0 1024,1024,1024] {0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23}
    TETREE
      L0 Tetree cap=7 depth=15 spanning=true cube [0,0,0 1024,1024,1024] {0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23}
    SFC
      L0 SFCArrayIndex cap=7 depth=15 spanning=false cube [0,0,0 1024,1024,1024] {0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23}
    PYRAMID
      L0 PyramidIndex cap=7 depth=15 spanning=false cube [0,0,0 1024,1024,1024] {0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23}
    PRISM
      L0 Prism cap=100 depth=15 spanning=true cube [0,0,0 1024,1024,1024] {0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23}
    """;

    private static final String TETRAHEDRA = """
      L0 Octree cap=7 depth=15 spanning=true cube [0,0,0 1024,1024,1024] {}
      L1 Tetree cap=7 depth=15 spanning=true tetrahedron-0 [0,0,0 1024,1024,1024] {4,6}
      L1 Tetree cap=7 depth=15 spanning=true tetrahedron-1 [0,0,0 1024,1024,1024] {0,2,7,9,10}
      L1 Tetree cap=7 depth=15 spanning=true tetrahedron-2 [0,0,0 1024,1024,1024] {8}
      L1 Tetree cap=7 depth=15 spanning=true tetrahedron-3 [0,0,0 1024,1024,1024] {1,5,11}
      L1 Tetree cap=7 depth=15 spanning=true tetrahedron-4 [0,0,0 1024,1024,1024] {3}
      L1 Tetree cap=7 depth=15 spanning=true tetrahedron-5 [0,0,0 1024,1024,1024] {}
    """;
}
