// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig.SubdivisionStrategy;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A merge and a split move every entity the source index holds, however it got there, with its content, position,
 * bounds, level and collision shape, and leave it held once.
 */
class AdaptiveForestTransferTest {

    private final SequentialLongIDGenerator                       idGenerator = new SequentialLongIDGenerator();
    private final Map<LongEntityID, Held>                         expected    = new LinkedHashMap<>();
    private       AdaptiveForest<MortonKey, LongEntityID, String> forest;
    private       ForestEntityManager<MortonKey, LongEntityID, String> manager;
    private       final List<LongEntityID>                        managed     = new ArrayList<>();

    @AfterEach
    void shutdown() {
        if (forest != null) {
            forest.shutdown();
        }
    }

    @Test
    void aMergeKeepsEveryEntity() {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = root("left", 0, 512);
        var right = root("right", 512, 1024);
        populate(left, 0);
        populate(right, 512);

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        assertHeldOnce(forest.getAllTrees());
    }

    @Test
    void anOctantSplitHandsOverEveryEntity() {
        assertSplitHandsOver(SubdivisionStrategy.OCTANT);
    }

    @Test
    void aBinarySplitHandsOverEveryEntity() {
        assertSplitHandsOver(SubdivisionStrategy.BINARY_X);
    }

    @Test
    void aKMeansSplitHandsOverEveryEntity() {
        assertSplitHandsOver(SubdivisionStrategy.K_MEANS);
    }

    @Test
    void aTetrahedralSplitHandsOverEveryEntity() {
        assertSplitHandsOver(SubdivisionStrategy.TETRAHEDRAL);
    }

    /** An entity the tree's bounds do not reach is still the tree's, and goes to the nearest child. */
    @Test
    void anEntityOutsideTheBoundsOfASplitTreeGoesToAChild() {
        create(SubdivisionStrategy.OCTANT, 5, 0);
        var rootId = root("root", 0, 512);
        for (int i = 0; i < 10; i++) {
            direct(rootId, new Point3f(10 + i, 10, 10), null, true);
        }
        var far = direct(rootId, new Point3f(900, 900, 900), null, false);

        adapt(forest);

        var children = children(rootId);
        assertHeldOnce(children);
        var holder = children.stream()
                             .filter(tree -> tree.getSpatialIndex().containsEntity(far))
                             .findFirst()
                             .orElseThrow();
        assertEquals(new Point3f(256, 256, 256), holder.getGlobalBounds().getMin(), "the octant nearest to it");
        assertEquals(900, holder.getGlobalBounds().getMaxX(), "which now reaches it");
    }

    /**
     * A change listener on the parent's index throws as the split takes an entity out of it. The children hold every
     * entity by then, so the split stands: undoing it would remove the only copy of what has left the parent.
     */
    @Test
    void aFailureWhileTheParentGivesUpItsEntitiesLosesNone() {
        create(SubdivisionStrategy.OCTANT, 5, 0);
        var rootId = root("root", 0, 1024);
        for (int i = 0; i < 10; i++) {
            direct(rootId, new Point3f(10 + 100 * i, 10, 10), null, true);
        }
        forest.getTree(rootId).getSpatialIndex().getEntityManager().addChangeListener(id -> {
            throw new IllegalStateException("listener failed");
        });

        adapt(forest);

        var children = children(rootId);
        assertEquals(8, children.size(), "split");
        expected.keySet()
                .forEach(id -> assertEquals(1,
                                            children.stream()
                                                    .filter(t -> t.getSpatialIndex().containsEntity(id))
                                                    .count(), "children holding " + id));
    }

    /** Merging two trees that both hold an ID would leave one of the two entities nowhere. */
    @Test
    void treesThatHoldTheSameEntityIdAreNotMerged() {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = root("left", 0, 512);
        var right = root("right", 512, 1024);
        var shared = idGenerator.generateID();
        forest.getTree(left).getSpatialIndex().insert(shared, new Point3f(100, 100, 100), (byte) 10, "one");
        forest.getTree(right).getSpatialIndex().insert(shared, new Point3f(600, 600, 600), (byte) 10, "two");

        try (var errors = new LoggedErrors()) {
            forest.performDensityAnalysis();
            forest.performDensityAnalysis();

            assertEquals(2, forest.getTreeCount());
            assertEquals("one", forest.getTree(left).getSpatialIndex().getEntity(shared));
            assertEquals("two", forest.getTree(right).getSpatialIndex().getEntity(shared));
            assertEquals(1, errors.messages().size(), errors.messages().toString());
            assertTrue(errors.messages().get(0).contains("both hold"), errors.messages().get(0));
        }
    }

    /** An entity whose record the merged index will not take: the trees stay as they were. */
    @Test
    void aMergeThatCannotCopyAnEntityKeepsBothTrees() {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = root("left", 0, 512);
        // A tree that holds what the merged index refuses
        var right = add("right", 512, 1024, new Octree<LongEntityID, String>(idGenerator) {
            @Override
            protected void validateEntityPosition(Point3f position) {
            }
        });
        for (int i = 0; i < 4; i++) {
            direct(left, new Point3f(100 + i, 100, 100), null, false);
            direct(right, new Point3f(600 + i, 600, 600), null, false);
        }
        var bad = idGenerator.generateID();
        forest.getTree(right)
              .getSpatialIndex()
              .getEntityManager()
              .createOrUpdateEntity(bad, "outside", new Point3f(-1, 0, 0), null);

        forest.performDensityAnalysis();

        assertEquals(2, forest.getTreeCount(), "nothing left of the merged tree");
        assertEquals(0, forest.getMergeCount());
        assertEquals(4, forest.getTree(left).getSpatialIndex().entityCount());
        assertEquals(5, forest.getTree(right).getSpatialIndex().entityCount());
    }

    @Test
    void aMergeKeepsBoundsLevelAndShape() {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = spanningRoot("left", 0, 512);
        var right = spanningRoot("right", 512, 1024);
        var before = shaped(left, 0);
        before.putAll(shaped(right, 512));

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        assertShapesKept(before, forest.getAllTrees());
    }

    @Test
    void aSplitKeepsBoundsLevelAndShape() {
        create(SubdivisionStrategy.OCTANT, 5, 0);
        var rootId = spanningRoot("root", 0, 1024);
        var before = shaped(rootId, 0);
        before.putAll(shaped(rootId, 512));
        for (int i = 0; i < 10; i++) {
            direct(rootId, new Point3f(10 + i, 10, 10), null, true);
        }

        adapt(forest);

        assertShapesKept(before, children(rootId));
    }

    /** Bounds given after a collision shape are the entity's bounds: setting the shape again must not undo them. */
    @Test
    void aSplitKeepsBoundsGivenAfterACollisionShape() {
        create(SubdivisionStrategy.OCTANT, 5, 0);
        var rootId = root("root", 0, 1024);
        var id = shapedThenBounded(rootId);
        for (int i = 0; i < 10; i++) {
            direct(rootId, new Point3f(10 + i, 10, 10), null, true);
        }

        adapt(forest);

        assertBoundsAndShape(id, children(rootId));
    }

    @Test
    void aMergeKeepsBoundsGivenAfterACollisionShape() {
        create(SubdivisionStrategy.OCTANT, 10_000, 100);
        var left = root("left", 0, 512);
        root("right", 512, 1024);
        var id = shapedThenBounded(left);

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        assertBoundsAndShape(id, forest.getAllTrees());
    }

    @Test
    void aSetMergeKeepsEveryEntity() {
        create(SubdivisionStrategy.OCTANT, 40, 30);
        var rootId = root("root", 0, 1024);
        populate(rootId, 0);
        var fillers = fillers(rootId);
        adapt(forest);
        assertEquals(8, children(rootId).size(), "split");
        take(fillers);

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        assertHeldOnce(List.of(forest.getTree(rootId)));
    }

    @Test
    void aSetMergeKeepsBoundsLevelAndShape() {
        create(SubdivisionStrategy.OCTANT, 40, 30);
        var rootId = spanningRoot("root", 0, 1024);
        var before = shaped(rootId, 0);
        before.putAll(shaped(rootId, 512));
        var fillers = fillers(rootId);
        adapt(forest);
        assertEquals(8, children(rootId).size(), "split");
        take(fillers);

        forest.performDensityAnalysis();

        assertEquals(1, forest.getTreeCount(), "merged");
        assertShapesKept(before, List.of(forest.getTree(rootId)));
    }

    /** Enough entities for a check to split the tree at a threshold of 40. */
    private List<LongEntityID> fillers(String treeId) {
        var fillers = new ArrayList<LongEntityID>();
        for (int i = 0; i < 61; i++) {
            var at = new Point3f(600 + i, 700, 800);
            var id = idGenerator.generateID();
            forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 10, "filler");
            forest.trackEntityInsertion(treeId, id, at);
            fillers.add(id);
        }
        return fillers;
    }

    private void take(List<LongEntityID> fillers) {
        for (var tree : forest.getAllTrees()) {
            if (tree.isSubdivided()) {
                continue; // holds nothing, and takes no writes
            }
            for (var id : fillers) {
                if (tree.getSpatialIndex().removeEntity(id)) {
                    forest.trackEntityRemoval(tree.getTreeId(), id);
                }
            }
        }
    }

    private LongEntityID shapedThenBounded(String treeId) {
        var at = new Point3f(100, 100, 100);
        var id = direct(treeId, at, null, true);
        var index = forest.getTree(treeId).getSpatialIndex();
        index.setCollisionShape(id, new SphereShape(at, 2));
        index.getEntityManager().setEntityBounds(id, box(at, 50));
        return id;
    }

    private void assertBoundsAndShape(LongEntityID id, List<TreeNode<MortonKey, LongEntityID, String>> trees) {
        var index = trees.stream()
                         .map(TreeNode::getSpatialIndex)
                         .filter(i -> i.containsEntity(id))
                         .findFirst()
                         .orElseThrow();
        assertEquals(String.valueOf(box(new Point3f(100, 100, 100), 50)),
                     String.valueOf(index.getEntityBounds(id)));
        assertEquals(SphereShape.class, index.getCollisionShape(id).getClass());
    }

    private void create(SubdivisionStrategy strategy, int max, int min) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(strategy)
                                                    .maxEntitiesPerTree(max)
                                                    .minEntitiesPerTree(min)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(min > 0)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator, "transfer");
        manager = new ForestEntityManager<>(forest, idGenerator);
    }

    private String root(String name, float min, float max) {
        return add(name, min, max, new Octree<>(idGenerator));
    }

    private String spanningRoot(String name, float min, float max) {
        return add(name, min, max,
                   new Octree<>(idGenerator, 100, (byte) 21, EntitySpanningPolicy.withSpanning()));
    }

    private String add(String name, float min, float max, AbstractSpatialIndex<MortonKey, LongEntityID, String> index) {
        var bounds = new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
        return forest.addTree(index, TreeMetadata.builder()
                                                 .name(name)
                                                 .treeType(TreeMetadata.TreeType.OCTREE)
                                                 .property("initialBounds", new CubicBounds(bounds))
                                                 .build());
    }

    /** Entities put into a tree every way there is: the manager, and the index with and without telling the forest. */
    private void populate(String treeId, float origin) {
        for (int i = 0; i < 4; i++) {
            var at = new Point3f(origin + 40 + 9 * i, origin + 200, origin + 300);
            var id = idGenerator.generateID();
            var bounds = i % 2 == 0 ? null : box(at, 3);
            manager.insertInto(treeId, id, "managed " + id, at, bounds);
            managed.add(id);
            expected.put(id, new Held("managed " + id, at, bounds));
        }
        for (int i = 0; i < 4; i++) {
            var at = new Point3f(origin + 300 + 9 * i, origin + 40, origin + 100);
            direct(treeId, at, i % 2 == 0 ? null : box(at, 3), i < 2);
        }
        direct(treeId, new Point3f(origin + 77, origin + 77, origin + 77), null, false, null);
    }

    private LongEntityID direct(String treeId, Point3f at, EntityBounds bounds, boolean tracked) {
        return direct(treeId, at, bounds, tracked, "direct");
    }

    private LongEntityID direct(String treeId, Point3f at, EntityBounds bounds, boolean tracked, String content) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 10, content, bounds);
        if (tracked) {
            forest.trackEntityInsertion(treeId, id, at);
        }
        expected.put(id, new Held(content, at, bounds));
        return id;
    }

    private void assertSplitHandsOver(SubdivisionStrategy strategy) {
        create(strategy, 5, 0);
        var rootId = root("root", 0, 1024);
        populate(rootId, 0);
        populate(rootId, 512);
        for (int i = 0; i < 8; i++) {
            direct(rootId, new Point3f(600 + i, 700, 800), null, true);
        }

        adapt(forest);

        assertFalse(children(rootId).isEmpty(), "split");
        assertEquals(0, forest.getTree(rootId).getSpatialIndex().entityCount(), "the parent holds none");
        assertEquals(0, forest.trackedEntityCount(rootId));
        assertHeldOnce(children(rootId));
    }

    private List<TreeNode<MortonKey, LongEntityID, String>> children(String treeId) {
        return forest.getTree(treeId).getChildTreeIds().stream().map(forest::getTree).toList();
    }

    /** Every expected entity is in exactly one of the trees, as it was, and the forest and manager know where. */
    private void assertHeldOnce(List<TreeNode<MortonKey, LongEntityID, String>> trees) {
        assertEquals(expected.size(), trees.stream().mapToInt(t -> t.getSpatialIndex().entityCount()).sum(),
                     "none lost, none held twice");
        expected.forEach((id, held) -> {
            var holders = trees.stream().filter(t -> t.getSpatialIndex().containsEntity(id)).toList();
            assertEquals(1, holders.size(), "holders of " + id);
            var index = holders.get(0).getSpatialIndex();
            assertEquals(held.content, index.getEntity(id), "content of " + id);
            assertEquals(held.position, index.getEntityPosition(id), "position of " + id);
            assertEquals(String.valueOf(held.bounds), String.valueOf(index.getEntityBounds(id)), "bounds of " + id);
            if (managed.contains(id)) {
                assertEquals(holders.get(0).getTreeId(), manager.getEntityLocation(id).getTreeId(), "manager " + id);
                assertEquals(held.content, manager.getEntityContent(id));
            }
        });
        assertEquals(expected.size(), trees.stream().mapToInt(t -> forest.trackedEntityCount(t.getTreeId())).sum(),
                     "density tracking counts what the trees hold");
    }

    /** A point, a box within one node, a box over several, and a sphere, all at level 16, whose cells are 32 wide. */
    private Map<LongEntityID, Shape> shaped(String treeId, float origin) {
        var index = forest.getTree(treeId).getSpatialIndex();
        var ids = new ArrayList<LongEntityID>();
        var point = new Point3f(origin + 100, origin + 100, origin + 100);
        ids.add(atShapeLevel(treeId, point, null));
        ids.add(atShapeLevel(treeId, point, box(point, 1)));
        var wide = new Point3f(origin + 200, origin + 200, origin + 200);
        ids.add(atShapeLevel(treeId, wide, box(wide, 40)));
        var round = atShapeLevel(treeId, new Point3f(origin + 300, origin + 300, origin + 300), null);
        index.setCollisionShape(round, new SphereShape(new Point3f(origin + 300, origin + 300, origin + 300), 2));
        ids.add(round);
        var shapes = new LinkedHashMap<LongEntityID, Shape>();
        ids.forEach(id -> shapes.put(id, shapeOf(index, id)));
        return shapes;
    }

    private LongEntityID atShapeLevel(String treeId, Point3f at, EntityBounds bounds) {
        var id = idGenerator.generateID();
        forest.getTree(treeId).getSpatialIndex().insert(id, at, (byte) 16, "shaped", bounds);
        forest.trackEntityInsertion(treeId, id, at);
        expected.put(id, new Held("shaped", at, bounds));
        return id;
    }

    private static Shape shapeOf(AbstractSpatialIndex<MortonKey, LongEntityID, String> index, LongEntityID id) {
        var shape = index.getCollisionShape(id);
        return new Shape(Set.copyOf(index.getEntityLocations(id)), String.valueOf(index.getEntityBounds(id)),
                         shape == null ? null : shape.getClass());
    }

    private void assertShapesKept(Map<LongEntityID, Shape> before,
                                  List<TreeNode<MortonKey, LongEntityID, String>> trees) {
        assertTrue(before.values().stream().anyMatch(s -> s.nodes.size() > 1), "one entity spans nodes");
        before.forEach((id, shape) -> {
            var index = trees.stream()
                             .map(TreeNode::getSpatialIndex)
                             .filter(i -> i.containsEntity(id))
                             .findFirst()
                             .orElseThrow();
            var after = shapeOf(index, id);
            assertEquals(shape.nodes, after.nodes, "nodes of entity " + id);
            assertEquals(shape.bounds, after.bounds, "bounds of entity " + id);
            assertEquals(shape.collisionShape, after.collisionShape, "collision shape of entity " + id);
        });
    }

    private static EntityBounds box(Point3f centre, float half) {
        return new EntityBounds(new Point3f(centre.x - half, centre.y - half, centre.z - half),
                                new Point3f(centre.x + half, centre.y + half, centre.z + half));
    }

    private record Held(String content, Point3f position, EntityBounds bounds) {
    }

    private record Shape(Set<MortonKey> nodes, String bounds, Class<?> collisionShape) {
    }
}
