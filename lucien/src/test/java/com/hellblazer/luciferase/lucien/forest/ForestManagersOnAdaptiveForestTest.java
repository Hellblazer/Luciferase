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

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ForestEntityManager} and {@link DynamicForestManager} working on an {@link AdaptiveForest}, which splits,
 * merges and removes trees under them.
 */
class ForestManagersOnAdaptiveForestTest {

    private final SequentialLongIDGenerator                            idGenerator = new SequentialLongIDGenerator();
    private       AdaptiveForest<MortonKey, LongEntityID, String>      forest;
    private       ForestEntityManager<MortonKey, LongEntityID, String> manager;

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    /** Round robin takes the trees in id order, and the split parent comes first: the entity goes below it. */
    @Test
    void aNewEntityTheStrategyPutsInASplitTreeGoesToALeaf() {
        create(SubdivisionStrategy.BINARY_X, new ForestEntityManager.RoundRobinStrategy<>());
        var rootId = splitRoot("AAA", 0, 1024);
        var at = new Point3f(900, 100, 100);

        var id = idGenerator.generateID();
        var chosen = manager.insert(id, "new", at, null);

        assertLeafHolding(rootId, chosen, id, at);
    }

    /** The tets of a cube all have the cube's box, so the parent scores as well as any of them. */
    @Test
    void aSpatialStrategysChoiceOfASplitTreeGoesToTheTetThatContainsTheEntity() {
        create(SubdivisionStrategy.TETRAHEDRAL, new ForestEntityManager.SpatialBoundsStrategy<>());
        var rootId = splitRoot("AAA", 0, 1024);
        var at = new Point3f(100, 900, 500); // y >= z >= x: type 3

        var id = idGenerator.generateID();
        var chosen = manager.insert(id, "new", at, null);

        assertLeafHolding(rootId, chosen, id, at);
        assertTrue(forest.getTree(chosen).getTreeBounds().containsPoint(at.x, at.y, at.z), "its tet");
    }

    @Test
    void anEntityMigratedToASplitTreeGoesToALeaf() {
        var toRoot = new String[1];
        create(SubdivisionStrategy.BINARY_X, new ForestEntityManager.RoundRobinStrategy<>() {
            @Override
            public String shouldMigrate(LongEntityID entityId, String currentTree, Point3f newPosition,
                                        Forest<MortonKey, LongEntityID, String> in) {
                return toRoot[0];
            }
        });
        var rootId = splitRoot("AAA", 0, 1024);
        toRoot[0] = rootId;
        var id = idGenerator.generateID();
        manager.insert(id, "new", new Point3f(100, 100, 100), null);
        var at = new Point3f(900, 100, 100);

        assertTrue(manager.updatePosition(id, at));

        assertLeafHolding(rootId, manager.getEntityLocation(id).getTreeId(), id, at);
    }

    @Test
    void theEntitiesOfARemovedTreeCanBeInsertedAgain() {
        create(SubdivisionStrategy.OCTANT, new ForestEntityManager.RoundRobinStrategy<>());
        var first = root("first", 0, 512);
        var second = root("second", 512, 1024);
        var id = idGenerator.generateID();
        manager.insertInto(first, id, "once", new Point3f(10, 10, 10), null);

        forest.removeTree(first);

        assertFalse(manager.containsEntity(id), "gone with its tree");
        assertEquals(0, manager.getEntityCount());
        assertEquals(second, manager.insertInto(second, id, "again", new Point3f(600, 600, 600), null));
    }

    /** A tree the dynamic manager adds has the bounds it was added with, which the tetrahedral forest reads. */
    @Test
    void theDynamicManagersTreesHaveBoundsTheForestReads() {
        create(SubdivisionStrategy.TETRAHEDRAL, new ForestEntityManager.RoundRobinStrategy<>());
        var dynamic = new DynamicForestManager<MortonKey, LongEntityID, String>(forest, manager,
                                                                                () -> new Octree<>(idGenerator));

        var treeId = dynamic.addTree(TreeMetadata.TreeType.OCTREE, "cell", box(0, 1024));
        fill(treeId, 0);
        adapt(forest);

        assertEquals(6, forest.getTree(treeId).getChildTreeIds().size());
    }

    @Test
    void theDynamicManagerAddsATetrahedralForestATreeThatIsNotAGridCell() {
        create(SubdivisionStrategy.TETRAHEDRAL, new ForestEntityManager.RoundRobinStrategy<>());
        var dynamic = new DynamicForestManager<MortonKey, LongEntityID, String>(forest, manager,
                                                                                () -> new Octree<>(idGenerator));

        var treeId = dynamic.addTree(TreeMetadata.TreeType.OCTREE, "box", box(0, 1000));
        fill(treeId, 0);
        adapt(forest);

        assertEquals(6, forest.getTree(treeId).getChildTreeIds().size());
    }

    /**
     * The manager splits the box a tree's entities reach, which here is no grid cell, nor are its halves: the pieces
     * have those boxes as their bounds, which the forest can split into tetrahedra.
     */
    @Test
    void theDynamicManagerStillSplitsATreeOfATetrahedralForest() {
        create(SubdivisionStrategy.TETRAHEDRAL, new ForestEntityManager.RoundRobinStrategy<>());
        var dynamic = new DynamicForestManager<MortonKey, LongEntityID, String>(forest, manager,
                                                                                () -> new Octree<>(idGenerator));
        var treeId = dynamic.addTree(TreeMetadata.TreeType.OCTREE, "cell", box(0, 1024));
        for (int i = 0; i < 10; i++) {
            manager.insertInto(treeId, idGenerator.generateID(), "e" + i,
                               new Point3f(30 + 90 * i, 40 + 80 * i, 50 + 70 * i), null);
        }
        manager.insertInto(treeId, idGenerator.generateID(), "reaches out", new Point3f(1000, 500, 500),
                           new EntityBounds(new Point3f(990, 490, 490), new Point3f(1100, 510, 510)));

        assertTrue(dynamic.splitTree(forest.getTree(treeId)));

        assertNull(forest.getTree(treeId), "replaced");
        assertTrue(forest.getTreeCount() > 1);
        assertEquals(11, forest.getAllTrees().stream().mapToInt(tree -> tree.getSpatialIndex().entityCount()).sum());
        assertTrue(forest.getAllTrees().stream().allMatch(tree -> tree.getTreeBounds() instanceof CubicBounds),
                   "each piece has its box as its bounds");
    }

    private void assertLeafHolding(String rootId, String chosen, LongEntityID id, Point3f at) {
        assertNotEquals(rootId, chosen, "not the split tree");
        assertTrue(forest.getTree(chosen).isLeaf());
        assertTrue(forest.getTree(chosen).getSpatialIndex().containsEntity(id));
        assertFalse(forest.getTree(rootId).getSpatialIndex().containsEntity(id));
        assertEquals(chosen, manager.getEntityLocation(id).getTreeId());
        assertEquals(at, manager.getEntityPosition(id));
    }

    private void create(SubdivisionStrategy strategy,
                        ForestEntityManager.TreeAssignmentStrategy<MortonKey, LongEntityID, String> assignment) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(5)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "managers");
        manager = new ForestEntityManager<>(forest, idGenerator, assignment);
    }

    private static EntityBounds box(float min, float max) {
        return new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
    }

    private String root(String name, float min, float max) {
        return forest.addTree(new Octree<>(idGenerator),
                              TreeMetadata.builder()
                                          .name(name)
                                          .treeType(TreeMetadata.TreeType.OCTREE)
                                          .property("initialBounds", new CubicBounds(box(min, max)))
                                          .build());
    }

    private void fill(String treeId, float origin) {
        for (int i = 0; i < 10; i++) {
            var id = idGenerator.generateID();
            var at = new Point3f(origin + 30 + 90 * i, origin + 40 + 80 * i, origin + 50 + 70 * i);
            forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 10, "entity");
            forest.trackEntityInsertion(treeId, id, at);
        }
    }

    private String splitRoot(String name, float min, float max) {
        var rootId = root(name, min, max);
        fill(rootId, min);
        adapt(forest);
        assertTrue(forest.getTree(rootId).isSubdivided());
        return rootId;
    }
}
