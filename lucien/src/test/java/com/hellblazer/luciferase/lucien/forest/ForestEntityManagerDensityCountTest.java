// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.*;

/**
 * An {@link AdaptiveForest} counts the entities a {@link ForestEntityManager} puts into its trees: after every
 * operation of the manager each tree's density count is the number of entities it holds, and the density analysis
 * splits a tree the manager filled.
 */
@Timeout(60)
class ForestEntityManagerDensityCountTest {

    private static final int MAX_PER_TREE = 5;

    private final SequentialLongIDGenerator                            idGenerator = new SequentialLongIDGenerator();
    private       AdaptiveForest<MortonKey, LongEntityID, String>      forest;
    private       ForestEntityManager<MortonKey, LongEntityID, String> manager;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void aChildFilledThroughTheManagerIsSplitByTheNextAnalysis() {
        create(true);
        var rootId = root("root", 0, 1024);
        var ids = new ArrayList<LongEntityID>();
        // One in each octant, so that the root splits and no child is crowded
        for (var i = 0; i < 8; i++) {
            ids.add(insert(rootId, new Point3f((i & 1) * 512 + 100, ((i >> 1) & 1) * 512 + 100,
                                               ((i >> 2) & 1) * 512 + 100)));
        }
        analyse();
        assertEquals(8, forest.getTree(rootId).getChildTreeIds().size(), "the root splits");
        var child = manager.getEntityLocation(ids.get(0)).getTreeId();
        for (var i = 0; i < MAX_PER_TREE; i++) {
            ids.add(insert(child, new Point3f(20 + 90 * i, 30 + 80 * i, 40 + 70 * i)));
        }

        analyse();

        assertTrue(forest.getTree(child).isSubdivided(), "the crowded child splits");
        assertEquals(ids.size(), heldInForest(), "every entity kept, once");
        for (var id : ids) {
            var treeId = manager.getEntityLocation(id).getTreeId();
            assertTrue(forest.getTree(treeId).getSpatialIndex().containsEntity(id), "entity " + id);
        }
        assertCountsMatch();
    }

    @Test
    void nothingSplitsWithAutoSubdivisionOff() {
        create(false);
        var rootId = root("root", 0, 1024);
        for (var i = 0; i < 12; i++) {
            insert(rootId, new Point3f(30 + 80 * i, 40 + 70 * i, 50 + 60 * i));
        }

        analyse();

        assertEquals(1, forest.getTreeCount());
        assertEquals(12, heldInForest());
        assertCountsMatch();
    }

    @Test
    void anInsertByEitherRouteIsCounted() {
        create(false);
        var first = root("first", 0, 512);
        var second = root("second", 512, 1024);

        insert(first, new Point3f(10, 10, 10));
        insert(second, new Point3f(600, 600, 600));
        assertNotNull(manager.insert(idGenerator.generateID(), "assigned", new Point3f(20, 20, 20), null));

        assertEquals(3, forest.trackedEntityCount(first) + forest.trackedEntityCount(second));
        assertCountsMatch();
    }

    /** A caller that counts its own inserts, as it had to, counts no entity twice. */
    @Test
    void anInsertTheCallerAlsoTracksIsCountedOnce() {
        create(false);
        var rootId = root("root", 0, 512);
        var at = new Point3f(10, 10, 10);
        var id = insert(rootId, at);

        forest.trackEntityInsertion(rootId, id, at);

        assertEquals(1, forest.trackedEntityCount(rootId));
    }

    @Test
    void aRefusedInsertCountsNothing() {
        create(false);
        var rootId = root("root", 0, 512);
        var other = root("other", 512, 1024);
        var at = new Point3f(10, 10, 10);
        var id = insert(rootId, at);
        var direct = idGenerator.generateID();
        forest.getTree(other).getSpatialIndex().insert(direct, new Point3f(600, 600, 600), (byte) 10, "direct");

        assertNull(manager.insert(id, "again", at, null));
        assertNull(manager.insertInto(other, id, "again", new Point3f(600, 600, 600), null));
        assertNull(manager.insertInto("gone", idGenerator.generateID(), "nowhere", at, null));
        assertNull(manager.insertInto(other, direct, "taken", new Point3f(700, 700, 700), null));

        assertEquals(1, forest.trackedEntityCount(rootId));
        assertEquals(0, forest.trackedEntityCount(other), "only what the manager put there");
    }

    @Test
    void anInsertThatIsUndoneCountsNothing() {
        create(false);
        var rootId = add(new Octree<>(idGenerator) {
            @Override
            public void insert(LongEntityID entityId, Point3f position, byte level, String content,
                               EntityBounds bounds) {
                super.insert(entityId, position, level, content, bounds);
                if ("fails".equals(content)) {
                    throw new IllegalStateException("after the write");
                }
            }
        }, "failing", 0, 512);
        insert(rootId, new Point3f(10, 10, 10));
        var id = idGenerator.generateID();

        assertThrows(IllegalStateException.class,
                     () -> manager.insertInto(rootId, id, "fails", new Point3f(20, 20, 20), null));

        assertFalse(forest.getTree(rootId).getSpatialIndex().containsEntity(id), "undone");
        assertEquals(1, forest.trackedEntityCount(rootId));
        assertCountsMatch();
    }

    /** The index finishes such an insert, so the entity is held and has to be counted, though the call throws. */
    @Test
    void anInsertWhoseListenerFailsIsCounted() {
        create(false);
        var rootId = root("root", 0, 512);
        forest.getTree(rootId).getSpatialIndex().getEntityManager().addChangeListener(changed -> {
            throw new IllegalStateException("listener");
        });
        var id = idGenerator.generateID();

        assertThrows(IllegalStateException.class,
                     () -> manager.insertInto(rootId, id, "held", new Point3f(10, 10, 10), null));

        assertTrue(manager.containsEntity(id));
        assertEquals(1, forest.trackedEntityCount(rootId));
    }

    @Test
    void countsFollowRemovalMigrationAndClear() {
        var moveTo = new String[1];
        create(false, new ForestEntityManager.RoundRobinStrategy<>() {
            @Override
            public String shouldMigrate(LongEntityID entityId, String currentTree, Point3f newPosition,
                                        Forest<MortonKey, LongEntityID, String> in) {
                return moveTo[0];
            }
        });
        var first = root("first", 0, 512);
        var second = root("second", 512, 1024);
        var leaving = insert(first, new Point3f(10, 10, 10));
        var moving = insert(first, new Point3f(20, 20, 20));
        insert(second, new Point3f(600, 600, 600));
        assertCountsMatch();

        assertTrue(manager.remove(leaving));
        assertCountsMatch();

        moveTo[0] = second;
        assertTrue(manager.updatePosition(moving, new Point3f(700, 700, 700)));
        assertEquals(second, manager.getEntityLocation(moving).getTreeId());
        assertEquals(2, forest.trackedEntityCount(second));
        assertCountsMatch();

        manager.clear();
        assertEquals(0, forest.trackedEntityCount(second));
        assertCountsMatch();
    }

    /**
     * The pairwise merge takes a tree the analysis finds underused. A tree the manager filled used to count as empty.
     */
    @Test
    void aTreeTheManagerFilledIsNotTakenForUnderused() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .maxEntitiesPerTree(100)
                                                    .minEntitiesPerTree(3)
                                                    .densityThreshold(1000)
                                                    .enableAutoSubdivision(false)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "density-counts");
        manager = new ForestEntityManager<>(forest, idGenerator);
        var first = root("first", 0, 512);
        var second = root("second", 512, 1024);
        for (var i = 0; i < 4; i++) {
            insert(first, new Point3f(10 + i, 10, 10));
            insert(second, new Point3f(600 + i, 600, 600));
        }

        analyse();

        assertNotNull(forest.getTree(first));
        assertNotNull(forest.getTree(second));
    }

    @Test
    void anInsertIntoASplitTreeByNameGoesToTheLeafBelowIt() {
        create(true);
        var rootId = root("root", 0, 1024);
        for (var i = 0; i < 8; i++) {
            insert(rootId, new Point3f((i & 1) * 512 + 100, ((i >> 1) & 1) * 512 + 100, ((i >> 2) & 1) * 512 + 100));
        }
        analyse();
        assertTrue(forest.getTree(rootId).isSubdivided(), "the root splits");
        var id = idGenerator.generateID();

        var took = manager.insertInto(rootId, id, "late", new Point3f(50, 50, 50), null);

        assertNotEquals(rootId, took);
        assertEquals(rootId, forest.getTree(took).getParentTreeId());
        assertEquals(took, manager.getEntityLocation(id).getTreeId());
        assertTrue(forest.getTree(took).getSpatialIndex().containsEntity(id));
        assertFalse(forest.getTree(rootId).getSpatialIndex().containsEntity(id));
        assertCountsMatch();
    }

    @Test
    void aMoveWithinATreeRefreshesTheTrackedPosition() {
        create(false);
        var rootId = root("root", 0, 512);
        var id = insert(rootId, new Point3f(10, 10, 10));
        var moved = new Point3f(40, 40, 40);

        assertTrue(manager.updatePosition(id, moved));
        assertEquals(moved, forest.trackedPosition(rootId, id));

        // An entity the caller has taken out of the count stays out of it
        forest.trackEntityRemoval(rootId, id);
        assertTrue(manager.updatePosition(id, new Point3f(70, 70, 70)));
        assertNull(forest.trackedPosition(rootId, id));
        assertEquals(0, forest.trackedEntityCount(rootId));
    }

    // ===== Fixtures =====

    private void create(boolean subdivide) {
        create(subdivide, new ForestEntityManager.RoundRobinStrategy<>());
    }

    private void create(boolean subdivide,
                        ForestEntityManager.TreeAssignmentStrategy<MortonKey, LongEntityID, String> assignment) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(MAX_PER_TREE)
                                                    .enableAutoSubdivision(subdivide)
                                                    .enableAutoMerging(false)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "density-counts");
        manager = new ForestEntityManager<>(forest, idGenerator, assignment);
    }

    private void analyse() {
        forest.performDensityAnalysis();
        awaitAdaptation(forest);
    }

    private String root(String name, float min, float max) {
        return add(new Octree<>(idGenerator), name, min, max);
    }

    private String add(Octree<LongEntityID, String> index, String name, float min, float max) {
        var box = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name(name)
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(box))
                                                 .build());
    }

    private LongEntityID insert(String treeId, Point3f at) {
        var id = idGenerator.generateID();
        assertEquals(treeId, manager.insertInto(treeId, id, "managed", at, null));
        return id;
    }

    private int heldInForest() {
        List<TreeNode<MortonKey, LongEntityID, String>> trees = forest.getAllTrees();
        return trees.stream().mapToInt(tree -> tree.getSpatialIndex().entityCount()).sum();
    }

    private void assertCountsMatch() {
        for (var tree : forest.getAllTrees()) {
            assertEquals(tree.getSpatialIndex().entityCount(), forest.trackedEntityCount(tree.getTreeId()),
                         "tree " + tree.getTreeId());
        }
    }
}
