// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link DynamicForestManager} and the forest's own removal leave the sets a split made as they are: the manager merges
 * neither a split tree nor a child of one, a split tree cannot be removed while it has children, and no tree goes while
 * it holds an entity the manager has not moved.
 */
@Timeout(60)
class DynamicForestManagerSplitSetTest {

    private final SequentialLongIDGenerator                             idGenerator = new SequentialLongIDGenerator();
    private       Forest<MortonKey, LongEntityID, String>               forest;
    private       ForestEntityManager<MortonKey, LongEntityID, String>  entities;
    private       DynamicForestManager<MortonKey, LongEntityID, String> manager;

    @AfterEach
    void shutdown() {
        if (manager != null) {
            manager.shutdown();
        }
        if (forest instanceof AdaptiveForest<?, ?, ?> adaptive) {
            adaptive.shutdown();
        }
    }

    // ===== The manager's merge and a split cube =====

    @Test
    void aMergePassLeavesASplitCubeAndTheEntitiesInItsIndexes() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());

        assertEquals(0, manager.checkAndMergeTrees());

        assertSetIntact(rootId, childIds, 16);
    }

    /** All 16 in one octant: the split parent and the seven empty children are what a merge by count picks. */
    @Test
    void aMergePassLeavesASplitCubeAndTheEntitiesItsManagerHolds() {
        var rootId = splitCube(true);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());

        assertEquals(0, manager.checkAndMergeTrees());

        assertSetIntact(rootId, childIds, 16);
        assertEquals(16, entities.getEntityCount());
        entities.getAllEntityIds()
                .forEach(id -> assertNotNull(forest.getTree(entities.getEntityLocation(id).getTreeId()), "its tree"));
    }

    @Test
    void anExplicitMergeOfASplitTreeOrAChildIsRefused() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var loose = tree("loose", 1024, 1536);

        for (var group : List.of(List.of(childIds.get(0), childIds.get(1)), List.of(rootId, loose),
                                 List.of(loose, childIds.get(0)))) {
            assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(group, group.get(0))),
                        group.toString());
        }

        assertNotNull(forest.getTree(loose));
        assertSetIntact(rootId, childIds, 16);
    }

    @Test
    void aMergeThatNamesASplitTreeAsAnUnlistedTargetIsRefused() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var loose = tree("loose", 1024, 1536);
        var held = direct(loose, new Point3f(1100, 1100, 1100));

        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(loose), rootId)));

        assertEquals(List.of(loose), holders(held));
        assertSetIntact(rootId, childIds, 17);
    }

    @Test
    void aMergeThatNamesAChildAsAnUnlistedTargetIsRefused() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var loose = tree("loose", 1024, 1536);
        var held = direct(loose, new Point3f(1100, 1100, 1100));

        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(loose), childIds.get(0))));

        assertEquals(List.of(loose), holders(held));
        assertSetIntact(rootId, childIds, 17);
    }

    // ===== Removal =====

    @Test
    void aSplitTreeIsNotRemovedWhileItHasChildren() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());

        assertFalse(forest.removeTree(rootId));
        assertFalse(manager.removeTree(rootId, null));
        assertFalse(manager.removeTree(rootId, childIds.get(0)));

        assertSetIntact(rootId, childIds, 16);
    }

    /** The parent that refused removal is still tracked: the set merges back into it. */
    @Test
    void aSetWhoseParentRefusedRemovalStillMergesBack() {
        var rootId = splitCube(false, 100);
        assertFalse(forest.removeTree(rootId));

        ((AdaptiveForest<MortonKey, LongEntityID, String>) forest).performDensityAnalysis();

        assertFalse(forest.getTree(rootId).isSubdivided(), "merged back");
        assertEquals(1, forest.getTreeCount());
        assertEquals(16, forest.getTree(rootId).getSpatialIndex().entityCount());
    }

    @Test
    void removingEmptyTreesKeepsASplitSetWhole() {
        var rootId = splitCube(true);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());

        assertEquals(0, manager.removeEmptyTrees(), "the empty trees are the parent and its children");

        assertSetIntact(rootId, childIds, 16);
    }

    /** A removal the caller asks for by name is still made. */
    @Test
    void aChildCanStillBeRemovedByName() {
        var rootId = splitCube(true);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var empty = childIds.stream()
                            .filter(id -> forest.getTree(id).getSpatialIndex().entityCount() == 0)
                            .findFirst()
                            .orElseThrow();

        assertTrue(manager.removeTree(empty, null));

        assertEquals(7, forest.getTree(rootId).getChildTreeIds().size());
    }

    /** A split tree has the fewest entities of all, and must not be chosen to take another tree's. */
    @Test
    void theEntitiesOfARemovedTreeDoNotGoToASplitTree() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var loose = tree("loose", 1024, 1536);
        var held = direct(loose, new Point3f(1100, 1100, 1100));
        // Fuller than the split parent and every child, so a choice by count alone would not take it
        var other = tree("other", 1536, 2048);
        for (var i = 0; i < 5; i++) {
            direct(other, new Point3f(1600 + i, 1600, 1600));
        }
        forest.refreshAllStatistics();

        assertTrue(manager.removeTree(loose, null));

        assertEquals(List.of(other), holders(held));
        assertSetIntact(rootId, childIds, 22);
    }

    @Test
    void aTreeWithOnlyASplitSetToTakeItsEntitiesIsKept() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var loose = tree("loose", 1024, 1536);
        var held = direct(loose, new Point3f(1100, 1100, 1100));

        assertFalse(manager.removeTree(loose, null));

        assertEquals(List.of(loose), holders(held));
        assertSetIntact(rootId, childIds, 17);
    }

    @Test
    void aSplitTreeNamedAsTheReceiverIsRefused() {
        var rootId = splitCube(false);
        var full = tree("full", 1024, 1536);
        var held = direct(full, new Point3f(1100, 1100, 1100));
        var empty = tree("empty", 1536, 2048);

        assertFalse(manager.removeTree(full, rootId));
        assertFalse(manager.removeTree(empty, rootId), "also with nothing to move");

        assertEquals(List.of(full), holders(held));
        assertNotNull(forest.getTree(empty));
    }

    @Test
    void aChildNamedAsTheReceiverIsRefused() {
        var rootId = splitCube(false);
        var childId = forest.getTree(rootId).getChildTreeIds().get(0);
        var full = tree("full", 1024, 1536);
        var held = direct(full, new Point3f(1100, 1100, 1100));
        var empty = tree("empty", 1536, 2048);

        assertFalse(manager.removeTree(full, childId));
        assertFalse(manager.removeTree(empty, childId), "also with nothing to move");

        assertEquals(List.of(full), holders(held));
        assertNotNull(forest.getTree(empty));
    }

    /** How a split tree is removed: its children first, which leaves it a leaf again. */
    @Test
    void aSplitTreeCanBeRemovedAfterItsChildren() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());
        var loose = tree("loose", 1024, 1536);

        childIds.forEach(id -> assertTrue(manager.removeTree(id, null), id));

        assertFalse(forest.getTree(rootId).isSubdivided());
        assertEquals(16, forest.getTree(loose).getSpatialIndex().entityCount());
        assertTrue(manager.removeTree(rootId, null));
        assertEquals(1, forest.getTreeCount());
    }

    @Test
    void aChildIsNotSplitByTheManager() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());

        childIds.forEach(id -> assertFalse(manager.splitTree(forest.getTree(id)), id));

        assertSetIntact(rootId, childIds, 16);
        assertEquals(9, forest.getTreeCount());
    }

    @Test
    void theSplitStrategyIsNotOfferedTheTreesOfASplitSet() {
        splitCube(false);
        var loose = tree("loose", 1024, 1536);
        var offered = new ArrayList<String>();
        manager.setSplitStrategy(new DynamicForestManager.SplitStrategy<>() {
            @Override
            public boolean shouldSplit(TreeNode<MortonKey, LongEntityID, String> tree) {
                offered.add(tree.getTreeId());
                return false;
            }

            @Override
            public List<DynamicForestManager.SplitSpecification> createSplits(
            TreeNode<MortonKey, LongEntityID, String> tree) {
                return List.of();
            }
        });

        manager.checkAndSplitTrees();

        assertEquals(List.of(loose), offered);
    }

    @Test
    void aSplitTreeIsNotSplitByTheManager() {
        var rootId = splitCube(false);
        var childIds = List.copyOf(forest.getTree(rootId).getChildTreeIds());

        assertFalse(manager.splitTree(forest.getTree(rootId)));

        assertSetIntact(rootId, childIds, 16);
    }

    // ===== A tree goes only when every entity it holds has moved =====

    @Test
    void aMergeMovesEveryEntityTheSourceIndexHoldsAsItIsHeld() {
        plain();
        var target = spanningTree("target", 0, 512);
        var source = spanningTree("source", 512, 1024);
        direct(target, new Point3f(10, 10, 10));
        var index = forest.getTree(source).getSpatialIndex();

        var point = idGenerator.generateID();
        var pointBounds = new EntityBounds(new Point3f(599, 599, 599), new Point3f(601, 601, 601));
        index.insert(point, new Point3f(600, 600, 600), (byte) 12, "point");
        index.getEntityManager().setEntityBounds(point, pointBounds);

        var spanning = idGenerator.generateID();
        var wide = new EntityBounds(new Point3f(640, 640, 640), new Point3f(900, 900, 900));
        index.insert(spanning, new Point3f(770, 770, 770), (byte) 14, "spanning", wide);

        var shaped = idGenerator.generateID();
        index.insert(shaped, new Point3f(950, 950, 950), (byte) 11, "shaped");
        var shape = new SphereShape(new Point3f(950, 950, 950), 3);
        index.setCollisionShape(shaped, shape);

        var managed = idGenerator.generateID();
        entities.insertInto(source, managed, "managed", new Point3f(700, 520, 520), null);

        var spanCount = index.getEntitySpanCount(spanning);
        assertTrue(spanCount > 1, "the fixture spans");
        var levels = List.of(levelOf(source, point), levelOf(source, spanning), levelOf(source, shaped));

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertNull(forest.getTree(source));
        var into = forest.getTree(target).getSpatialIndex();
        assertEquals(5, into.entityCount());
        assertEquals("point", into.getEntity(point));
        assertEquals(new Point3f(600, 600, 600), into.getEntityPosition(point));
        assertEquals(pointBounds.getMin(), into.getEntityBounds(point).getMin());
        assertEquals(pointBounds.getMax(), into.getEntityBounds(point).getMax());
        assertEquals("spanning", into.getEntity(spanning));
        assertEquals(spanCount, into.getEntitySpanCount(spanning));
        assertEquals(wide.getMax(), into.getEntityBounds(spanning).getMax());
        assertSame(shape, into.getCollisionShape(shaped));
        assertEquals(levels, List.of(levelOf(target, point), levelOf(target, spanning), levelOf(target, shaped)));
        assertEquals("managed", into.getEntity(managed));
        assertEquals(target, entities.getEntityLocation(managed).getTreeId());
        assertEquals(new Point3f(700, 520, 520), entities.getEntityPosition(managed));
        assertTrue(forest.getTree(target).getGlobalBounds().getMaxX() >= 950, "queries still reach them");
    }

    @Test
    void removingATreeMovesTheEntitiesOnlyItsIndexHolds() {
        plain();
        var kept = tree("kept", 0, 512);
        var gone = tree("gone", 512, 1024);
        var held = direct(gone, new Point3f(600, 600, 600));

        assertTrue(manager.removeTree(gone, null));

        assertEquals(List.of(kept), holders(held));
    }

    @Test
    void removingEmptyTreesKeepsATreeWhoseIndexHoldsAnEntity() {
        plain();
        // Trees are taken in id order, and the last one left is always kept: the occupied one comes first
        var occupied = tree("a-occupied", 512, 1024);
        tree("b-empty", 0, 512);
        var held = direct(occupied, new Point3f(600, 600, 600));

        assertEquals(1, manager.removeEmptyTrees());

        assertEquals(List.of(occupied), holders(held));
    }

    @Test
    void aSplitMovesTheEntitiesOnlyTheTreesIndexHolds() {
        plain();
        var whole = tree("whole", 0, 1024);
        var held = new ArrayList<LongEntityID>();
        for (var i = 0; i < 16; i++) {
            held.add(direct(whole, new Point3f(30 + 60 * i, 40 + 55 * i, 50 + 50 * i)));
        }

        assertTrue(manager.splitTree(forest.getTree(whole)));

        assertNull(forest.getTree(whole));
        held.forEach(id -> assertEquals(1, holders(id).size(), "trees holding " + id));
    }

    @Test
    void aManagerMoveIsCountedAgainstTheTreeThatReceivesIt() {
        var adaptive = adaptive();
        var target = tree("target", 0, 512);
        var source = tree("source", 512, 1024);
        var held = direct(source, new Point3f(600, 600, 600));
        adaptive.trackEntityInsertion(source, held, new Point3f(600, 600, 600));

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertEquals(1, adaptive.trackedEntityCount(target));
    }

    @Test
    void removingThroughTheEntityManagerUntracksWhatAManagerMoveCounted() {
        var adaptive = adaptive();
        var target = tree("target", 0, 512);
        var source = tree("source", 512, 1024);
        var id = idGenerator.generateID();
        entities.insertInto(source, id, "managed", new Point3f(600, 600, 600), null);
        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));
        assertEquals(1, adaptive.trackedEntityCount(target), "counted by the move");

        assertTrue(entities.remove(id));

        assertEquals(0, adaptive.trackedEntityCount(target));
    }

    /** Copying over an entity of the same id would leave one of the two nowhere. */
    @Test
    void anEntityWhoseIdTheTargetHoldsStaysWhereItIs() {
        plain();
        var target = tree("target", 0, 512);
        var source = tree("source", 512, 1024);
        var shared = idGenerator.generateID();
        forest.getTree(target).getSpatialIndex().insert(shared, new Point3f(10, 10, 10), (byte) 10, "one");
        forest.getTree(source).getSpatialIndex().insert(shared, new Point3f(600, 600, 600), (byte) 10, "two");

        assertFalse(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(target, source), target)));

        assertEquals("one", forest.getTree(target).getSpatialIndex().getEntity(shared));
        assertEquals("two", forest.getTree(source).getSpatialIndex().getEntity(shared));
    }

    // ===== Fixtures =====

    private void plain() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        entities = new ForestEntityManager<>(forest, idGenerator);
        manager = new DynamicForestManager<>(forest, entities, () -> new Octree<>(idGenerator));
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> adaptive() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                           idGenerator, "tracking");
        forest = adaptive;
        entities = new ForestEntityManager<>(forest, idGenerator);
        manager = new DynamicForestManager<>(forest, entities, () -> new Octree<>(idGenerator));
        return adaptive;
    }

    private String splitCube(boolean managedInOneOctant) {
        return splitCube(managedInOneOctant, 0);
    }

    /**
     * A cube of [0, 1024] split into octants, holding 16 entities: written straight into the indexes and spread over the
     * octants, or held through the {@link ForestEntityManager} and all in the first one.
     */
    private String splitCube(boolean managedInOneOctant, int minEntities) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(minEntities > 0 ? 40 : 5)
                                                    .minEntitiesPerTree(minEntities)
                                                    .densityThreshold(1000)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(minEntities > 0)
                                                    .build();
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                           idGenerator, "split-sets");
        forest = adaptive;
        entities = new ForestEntityManager<>(forest, idGenerator);
        manager = new DynamicForestManager<>(forest, entities, () -> new Octree<>(idGenerator));
        var rootId = tree("cube", 0, 1024);
        // checkAndAdapt takes a tree over one and a half times the maximum
        var fill = minEntities > 0 ? 64 : 16;
        var extra = new ArrayList<LongEntityID>();
        for (var i = 0; i < fill; i++) {
            var id = idGenerator.generateID();
            var at = managedInOneOctant ? new Point3f(20 + 29 * (i % 16), 30 + 23 * (i % 16), 40 + 19 * (i % 16))
                                        : new Point3f((i & 1) * 512 + 100 + i, ((i >> 1) & 1) * 512 + 100,
                                                      ((i >> 2) & 1) * 512 + 100);
            if (managedInOneOctant) {
                entities.insertInto(rootId, id, "e" + i, at, null);
            } else {
                forest.getTree(rootId).getSpatialIndex().insert(id, at, (byte) 10, "e" + i);
            }
            adaptive.trackEntityInsertion(rootId, id, at);
            if (i >= 16) {
                extra.add(id);
            }
        }
        adapt(adaptive);
        assertEquals(8, forest.getTree(rootId).getChildTreeIds().size(), "split");
        extra.forEach(id -> {
            var holder = holders(id).get(0);
            forest.getTree(holder).getSpatialIndex().removeEntity(id);
            adaptive.trackEntityRemoval(holder, id);
        });
        return rootId;
    }

    private void assertSetIntact(String rootId, List<String> childIds, int held) {
        assertNotNull(forest.getTree(rootId), "the split tree");
        assertEquals(childIds, forest.getTree(rootId).getChildTreeIds());
        childIds.forEach(id -> assertNotNull(forest.getTree(id), "child " + id));
        var ids = new HashSet<LongEntityID>();
        var total = 0;
        for (var tree : forest.getAllTrees()) {
            var positions = tree.getSpatialIndex().getEntitiesWithPositions();
            total += positions.size();
            ids.addAll(positions.keySet());
        }
        assertEquals(held, ids.size(), "entities in the forest");
        assertEquals(held, total, "each held once");
    }

    private String tree(String name, float min, float max) {
        return add(new Octree<>(idGenerator), name, min, max);
    }

    private String spanningTree(String name, float min, float max) {
        return add(new Octree<>(idGenerator, 10, (byte) 21, EntitySpanningPolicy.withSpanning()), name, min, max);
    }

    private String add(Octree<LongEntityID, String> index, String name, float min, float max) {
        var box = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        var id = forest.addTree(index, TreeMetadata.builder()
                                                   .name(name)
                                                   .treeType(TreeMetadata.TreeType.OCTREE)
                                                   .property("initialBounds", new CubicBounds(box))
                                                   .build());
        forest.getTree(id).expandGlobalBounds(box);
        return id;
    }

    private LongEntityID direct(String treeId, Point3f at) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 10, "direct");
        return id;
    }

    private List<String> holders(LongEntityID id) {
        return forest.getAllTrees()
                     .stream()
                     .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                     .map(TreeNode::getTreeId)
                     .toList();
    }

    private Set<Byte> levelOf(String treeId, LongEntityID id) {
        var levels = new HashSet<Byte>();
        forest.getTree(treeId).getSpatialIndex().getEntityLocations(id).forEach(key -> levels.add(key.getLevel()));
        return levels;
    }
}
