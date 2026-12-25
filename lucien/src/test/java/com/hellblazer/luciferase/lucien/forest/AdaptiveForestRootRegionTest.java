// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A root tree added without bounds has the region of what it holds, and splits by that region wherever it is.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class AdaptiveForestRootRegionTest {

    private final SequentialLongIDGenerator                             ids     = new SequentialLongIDGenerator();
    private final ArrayList<AdaptiveForest<MortonKey, LongEntityID, String>> forests = new ArrayList<>();

    @AfterEach
    void shutDown() {
        forests.forEach(AdaptiveForest::shutdown);
    }

    @ParameterizedTest
    @EnumSource(value = SubdivisionStrategy.class, names = { "OCTANT", "BINARY_X", "BINARY_Y", "BINARY_Z" })
    void aRootTreeFarFromTheOriginSplitsItsOwnRegion(SubdivisionStrategy strategy) {
        var forest = forest(strategy);
        var root = forest.addTree(new Octree<>(ids), metadata());
        var entities = fill(forest, root, new Random(5), 1_000_000, 1000, 40);

        forest.checkAndAdapt();

        var tree = forest.getTree(root);
        assertTrue(tree.isSubdivided(), "the root split");
        assertEquals(0, tree.getSpatialIndex().entityCount(), "the root handed on every entity");
        var holding = tree.getChildTreeIds()
                          .stream()
                          .filter(id -> forest.getTree(id).getSpatialIndex().entityCount() > 0)
                          .count();
        assertTrue(holding > 1, "children holding entities: " + holding);
        assertFindable(forest, entities);
    }

    @Test
    void aRootTreeSplitsTheBoundsItWasGivenAfterItWasAdded() {
        var forest = forest(SubdivisionStrategy.BINARY_X);
        var root = forest.addTree(new Octree<>(ids), metadata());
        var box = new EntityBounds(new Point3f(500_000, 500_000, 500_000), new Point3f(600_000, 600_000, 600_000));
        forest.getTree(root).setTreeBounds(new CubicBounds(box));
        var entities = fill(forest, root, new Random(6), 500_000, 100_000, 40);

        forest.checkAndAdapt();

        var children = forest.getTree(root).getChildTreeIds().stream().map(forest::getTree).toList();
        assertEquals(2, children.size(), "the root split");
        var halves = new HashSet<Float>();
        children.forEach(child -> halves.add(child.getTreeBounds().toAABB().getMaxX()));
        assertEquals(java.util.Set.of(550_000f, 600_000f), halves, "the halves of the box it was given");
        assertFindable(forest, entities);
    }

    /** Entities put into a root tree's index and tracked are in the tree's global bounds, so region queries meet it. */
    @Test
    void regionQueriesReachARootTreeFarFromTheOrigin() {
        var forest = forest(SubdivisionStrategy.OCTANT);
        var root = forest.addTree(new Octree<>(ids), metadata());
        var entities = fill(forest, root, new Random(7), 1_000_000, 1000, 5);

        assertFindable(forest, entities);
    }

    @Test
    void aTreeMergedFromTwoRootsFarFromTheOriginSplitsItsOwnRegion() throws ReflectiveOperationException {
        var forest = forest(SubdivisionStrategy.OCTANT);
        var first = forest.addTree(new Octree<>(ids), metadata());
        var second = forest.addTree(new Octree<>(ids), metadata());
        var random = new Random(8);
        // two roots merge only while they hold no more than half the split threshold together; the merged tree fills up
        var entities = fill(forest, first, random, 1_000_000, 1000, 2);
        entities.putAll(fill(forest, second, random, 1_002_000, 1000, 2));
        var merge = AdaptiveForest.class.getDeclaredMethod("mergeTrees", TreeNode.class, TreeNode.class);
        merge.setAccessible(true);
        merge.invoke(forest, forest.getTree(first), forest.getTree(second));
        assertEquals(1, forest.getTreeCount(), "one tree");
        var merged = forest.getAllTrees().getFirst();
        assertEquals(4, merged.getSpatialIndex().entityCount(), "the merged tree took every entity");
        entities.putAll(fill(forest, merged.getTreeId(), random, 1_000_000, 3000, 36));

        forest.checkAndAdapt();

        assertEquals(0, merged.getSpatialIndex().entityCount(), "the merged tree split and handed on every entity");
        assertFindable(forest, entities);
    }

    /** Metadata that names the tree and says nothing of where it is. */
    private static TreeMetadata metadata() {
        return TreeMetadata.builder().name("root").treeType(TreeMetadata.TreeType.OCTREE).build();
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> forest(SubdivisionStrategy strategy) {
        var adaptation = AdaptiveForest.AdaptationConfig.builder()
                                                        .subdivisionStrategy(strategy)
                                                        .maxEntitiesPerTree(10)
                                                        .minTreeVolume(1.0f)
                                                        .densityCheckInterval(Integer.MAX_VALUE)
                                                        .enableAutoSubdivision(true)
                                                        .enableAutoMerging(false)
                                                        .build();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), adaptation,
                                                                         ids, "roots");
        forests.add(forest);
        adaptOnTheCallingThread(forest);
        return forest;
    }

    private static void adaptOnTheCallingThread(AdaptiveForest<?, ?, ?> forest) {
        try {
            var field = AdaptiveForest.class.getDeclaredField("adaptationExecutor");
            field.setAccessible(true);
            ((ScheduledExecutorService) field.get(forest)).shutdownNow();
            field.set(forest, new ScheduledThreadPoolExecutor(1) {
                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            });
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private Map<LongEntityID, Point3f> fill(AdaptiveForest<MortonKey, LongEntityID, String> forest, String treeId,
                                            Random random, float origin, float side, int count) {
        var entities = new LinkedHashMap<LongEntityID, Point3f>();
        var index = forest.getTree(treeId).getSpatialIndex();
        for (int i = 0; i < count; i++) {
            var p = new Point3f(origin + random.nextFloat() * side, origin + random.nextFloat() * side,
                                origin + random.nextFloat() * side);
            var id = index.insert(p, (byte) 0, "e");
            forest.trackEntityInsertion(treeId, id, p);
            entities.put(id, p);
        }
        return entities;
    }

    private void assertFindable(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                Map<LongEntityID, Point3f> entities) {
        var lost = new ArrayList<Point3f>();
        entities.forEach((id, p) -> {
            if (!forest.findEntitiesInRegion(new Spatial.Cube(p.x - 1, p.y - 1, p.z - 1, 2)).contains(id)) {
                lost.add(p);
            }
        });
        assertTrue(lost.isEmpty(), () -> lost.size() + " entities not found, first " + lost.getFirst());
    }
}
