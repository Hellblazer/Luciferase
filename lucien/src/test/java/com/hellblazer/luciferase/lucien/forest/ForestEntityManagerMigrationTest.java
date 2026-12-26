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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A migration by {@link ForestEntityManager} takes the entity to the new tree as an update within a tree would leave it:
 * its collision shape with it, shape and bounds translated by the move, and the new tree's bounds reaching them.
 */
@Timeout(60)
class ForestEntityManagerMigrationTest {

    private static final Point3f AT  = new Point3f(100, 100, 100);
    private static final Point3f FAR = new Point3f(900, 900, 900);

    private final SequentialLongIDGenerator idGenerator = new SequentialLongIDGenerator();
    private final LongEntityID              id          = new LongEntityID(1);

    private Forest<MortonKey, LongEntityID, String>              forest;
    private ForestEntityManager<MortonKey, LongEntityID, String> manager;
    private String                                               first;
    private String                                               second;
    private String                                               migrateTo;

    @Test
    void aMigrationCarriesTheCollisionShapeToTheNewPosition() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, null);
        var shape = new SphereShape(new Point3f(AT), 3);
        forest.getTree(first).getSpatialIndex().setCollisionShape(id, shape);
        migrateTo = second;

        assertTrue(manager.updatePosition(id, FAR));

        var index = forest.getTree(second).getSpatialIndex();
        assertSame(shape, index.getCollisionShape(id));
        assertEquals(FAR, shape.getPosition());
        assertEquals(new Point3f(897, 897, 897), index.getEntityBounds(id).getMin());
        assertReaches(second, new Point3f(903, 903, 903));
    }

    /**
     * A box given after the shape is not the shape's own. A migration keeps it, translated, as the other movers between
     * trees do.
     */
    @Test
    void aMigrationKeepsABoxGivenAfterTheShape() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, null);
        var source = forest.getTree(first).getSpatialIndex();
        source.setCollisionShape(id, new SphereShape(new Point3f(AT), 5));
        source.getEntityManager()
              .setEntityBounds(id, new EntityBounds(new Point3f(98, 98, 98), new Point3f(110, 102, 102)));
        migrateTo = second;

        assertTrue(manager.updatePosition(id, FAR));

        var bounds = forest.getTree(second).getSpatialIndex().getEntityBounds(id);
        assertEquals(new Point3f(898, 898, 898), bounds.getMin());
        assertEquals(new Point3f(910, 902, 902), bounds.getMax());
        assertReaches(second, new Point3f(910, 902, 902));
    }

    /** An update within a tree keeps such a box as a migration does. */
    @Test
    void anUpdateWithinATreeKeepsABoxGivenAfterTheShape() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, null);
        var source = forest.getTree(first).getSpatialIndex();
        source.setCollisionShape(id, new SphereShape(new Point3f(AT), 5));
        source.getEntityManager()
              .setEntityBounds(id, new EntityBounds(new Point3f(98, 98, 98), new Point3f(110, 102, 102)));

        assertTrue(manager.updatePosition(id, FAR));

        var bounds = source.getEntityBounds(id);
        assertEquals(new Point3f(898, 898, 898), bounds.getMin());
        assertEquals(new Point3f(910, 902, 902), bounds.getMax());
    }

    /** A collision shape on an entity of the first tree, and its box then taken away. */
    private AbstractSpatialIndex<MortonKey, LongEntityID, String> shapedWithNoBox() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, null);
        var source = forest.getTree(first).getSpatialIndex();
        source.setCollisionShape(id, new SphereShape(new Point3f(AT), 5));
        source.getEntityManager().setEntityBounds(id, null);
        return source;
    }

    /** A box taken away after the shape stays away: a move moves what box the entity has, and it has none. */
    @Test
    void anUpdateWithinATreeLeavesABoxTakenAwayAfterTheShapeAway() {
        var source = shapedWithNoBox();

        assertTrue(manager.updatePosition(id, new Point3f(101, 100, 100)));

        assertNull(source.getEntityBounds(id));
        assertNotNull(source.getCollisionShape(id));
    }

    @Test
    void aMigrationLeavesABoxTakenAwayAfterTheShapeAway() {
        shapedWithNoBox();
        migrateTo = second;

        assertTrue(manager.updatePosition(id, FAR));

        var target = forest.getTree(second).getSpatialIndex();
        assertNull(target.getEntityBounds(id));
        assertNotNull(target.getCollisionShape(id));
    }

    @Test
    void aCopyLeavesABoxTakenAwayAfterTheShapeAway() {
        shapedWithNoBox();
        var target = forest.getTree(second);

        forest.copyEntity(forest.getTree(first).getSpatialIndex(), id, AT, target);

        assertNull(target.getSpatialIndex().getEntityBounds(id));
        assertNotNull(target.getSpatialIndex().getCollisionShape(id));
    }

    /** A copy between trees keeps a box given after the shape. */
    @Test
    void aCopyKeepsABoxGivenAfterTheShape() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, null);
        var source = forest.getTree(first).getSpatialIndex();
        source.setCollisionShape(id, new SphereShape(new Point3f(AT), 5));
        var given = new EntityBounds(new Point3f(98, 98, 98), new Point3f(110, 102, 102));
        source.getEntityManager().setEntityBounds(id, given);
        var target = forest.getTree(second);

        forest.copyEntity(source, id, AT, target);

        assertEquals(given, target.getSpatialIndex().getEntityBounds(id));
    }

    /** The box a shape gave is still the shape's own in the new tree: removing the shape removes it. */
    @Test
    void aMigratedShapesBoxGoesWithTheShape() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, null);
        forest.getTree(first).getSpatialIndex().setCollisionShape(id, new SphereShape(new Point3f(AT), 5));
        migrateTo = second;
        assertTrue(manager.updatePosition(id, FAR));
        var index = forest.getTree(second).getSpatialIndex();
        assertNotNull(index.getEntityBounds(id));

        index.setCollisionShape(id, null);

        assertNull(index.getEntityBounds(id));
    }

    @Test
    void aMigrationTranslatesTheBounds() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, new EntityBounds(new Point3f(97, 97, 97), new Point3f(103, 103, 103)));
        migrateTo = second;

        assertTrue(manager.updatePosition(id, FAR));

        var bounds = forest.getTree(second).getSpatialIndex().getEntityBounds(id);
        assertEquals(new Point3f(897, 897, 897), bounds.getMin());
        assertEquals(new Point3f(903, 903, 903), bounds.getMax());
        assertReaches(second, new Point3f(903, 903, 903));
    }

    @Test
    void aMigrationOfAnEntityWithoutBoundsGrowsTheNewTreesBounds() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        manager.insertInto(first, id, "a", AT, null);
        migrateTo = second;

        assertTrue(manager.updatePosition(id, FAR));

        assertReaches(second, FAR);
    }

    @Test
    void aMigrationByTheEntityManagerCountsTheEntityAgainstItsNewTree() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                           idGenerator, "migration");
        try {
            setUp(adaptive);
            manager.insertInto(first, id, "a", AT, null);
            adaptive.trackEntityInsertion(first, id, AT);
            migrateTo = second;

            assertTrue(manager.updatePosition(id, FAR));

            assertEquals(0, adaptive.trackedEntityCount(first));
            assertEquals(1, adaptive.trackedEntityCount(second));
        } finally {
            adaptive.shutdown();
        }
    }

    @Test
    void anInsertIntoASplitTreeByNameGoesToTheLeafBelowIt() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(4)
                                                    .enableAutoMerging(false)
                                                    .build();
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                           idGenerator, "split-insert");
        try {
            forest = adaptive;
            manager = new ForestEntityManager<>(forest, idGenerator);
            var box = new EntityBounds(new Point3f(0, 0, 0), new Point3f(1024, 1024, 1024));
            var root = forest.addTree(new Octree<>(idGenerator), TreeMetadata.builder()
                                                                             .name("root")
                                                                             .treeType(TreeMetadata.TreeType.OCTREE)
                                                                             .property("initialBounds",
                                                                                       new CubicBounds(box))
                                                                             .build());
            for (var i = 0; i < 8; i++) {
                var at = new Point3f((i & 1) * 512 + 100, ((i >> 1) & 1) * 512 + 100, ((i >> 2) & 1) * 512 + 100);
                var held = idGenerator.generateID();
                assertEquals(root, manager.insertInto(root, held, "a", at, null));
                adaptive.trackEntityInsertion(root, held, at);
            }
            adaptive.performDensityAnalysis();
            ForestTestUtil.awaitAdaptation(adaptive);
            assertTrue(forest.getTree(root).isSubdivided(), "the root splits");
            var late = idGenerator.generateID();

            var took = manager.insertInto(root, late, "late", new Point3f(50, 50, 50), null);

            assertNotEquals(root, took);
            assertEquals(root, forest.getTree(took).getParentTreeId());
            assertEquals(took, manager.getEntityLocation(late).getTreeId());
            assertTrue(forest.getTree(took).getSpatialIndex().containsEntity(late));
            assertFalse(forest.getTree(root).getSpatialIndex().containsEntity(late));
        } finally {
            adaptive.shutdown();
        }
    }

    /**
     * A move within a tree keeps the tracked position of a counted entity up to date, and leaves out one the caller has
     * taken out of the count.
     */
    @Test
    void aMoveWithinATreeRefreshesTheTrackedPosition() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                           idGenerator, "tracked");
        try {
            setUp(adaptive);
            manager.insertInto(first, id, "a", AT, null);
            var uncounted = new LongEntityID(2);
            manager.insertInto(second, uncounted, "b", AT, null);
            adaptive.trackEntityRemoval(second, uncounted);
            migrateTo = second;
            assertTrue(manager.updatePosition(id, FAR));
            var moved = new Point3f(500, 500, 500);
            migrateTo = null;

            assertTrue(manager.updatePosition(id, moved));
            assertTrue(manager.updatePosition(uncounted, moved));

            assertEquals(moved, adaptive.trackedPosition(second, id));
            assertNull(adaptive.trackedPosition(second, uncounted), "a move does not count an entity");
            assertEquals(1, adaptive.trackedEntityCount(second));
        } finally {
            adaptive.shutdown();
        }
    }

    /** "All entities from all trees": the ones written straight into an index too. */
    @Test
    void clearEmptiesEveryTreeAndUncountsWhatItHeld() {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                           idGenerator, "clear");
        try {
            setUp(adaptive);
            manager.insertInto(first, id, "a", AT, null);
            adaptive.trackEntityInsertion(first, id, AT);
            var direct = new LongEntityID(2);
            forest.getTree(second).getSpatialIndex().insert(direct, FAR, (byte) 10, "direct");

            manager.clear();

            assertEquals(0, forest.getTree(first).getSpatialIndex().entityCount());
            assertEquals(0, forest.getTree(second).getSpatialIndex().entityCount());
            assertEquals(0, manager.getEntityCount());
            assertEquals(0, adaptive.trackedEntityCount(first));
        } finally {
            adaptive.shutdown();
        }
    }

    @Test
    void clearMakesEveryManagerOfTheForestForget() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        var other = new ForestEntityManager<>(forest, idGenerator);
        var theirs = new LongEntityID(2);
        other.insertInto(second, theirs, "b", FAR, null);

        manager.clear();

        assertFalse(other.containsEntity(theirs));
        assertEquals(0, other.getEntityCount());
        assertEquals(second, other.insertInto(second, theirs, "again", FAR, null), "its ID is free");
    }

    /** A tree that did not clear still holds its entities: they are tracked and counted as before. */
    @Test
    void aTreeThatCouldNotBeClearedKeepsItsRecords() {
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(
            ForestConfig.defaultConfig(),
            AdaptiveForest.AdaptationConfig.builder().minTreeVolume(1.0f).maxEntitiesPerTree(5).build(),
            idGenerator, "clear");
        try {
            forest = adaptive;
            create(forest, new Octree<>(idGenerator), new Octree<>(idGenerator) {
                @Override
                public void clear() {
                    throw new IllegalStateException("forced");
                }
            });
            var other = new ForestEntityManager<>(forest, idGenerator);
            var theirs = new LongEntityID(2);
            manager.insertInto(first, id, "a", AT, null);
            other.insertInto(second, theirs, "b", FAR, null);
            adaptive.trackEntityInsertion(second, theirs, FAR);

            assertThrows(IllegalStateException.class, () -> manager.clear());

            assertFalse(manager.containsEntity(id), "that tree was cleared");
            assertTrue(other.containsEntity(theirs));
            assertEquals(1, adaptive.trackedEntityCount(second));
        } finally {
            adaptive.shutdown();
        }
    }

    @Test
    void aListenerThatFailsDoesNotStopClear() {
        setUp(new Forest<>(ForestConfig.defaultConfig()));
        var other = new ForestEntityManager<>(forest, idGenerator);
        other.insertInto(second, new LongEntityID(3), "c", FAR, null);
        manager.insertInto(first, id, "a", AT, null);
        manager.insertInto(second, new LongEntityID(2), "b", FAR, null);
        var failure = new AssertionError("listener");
        for (var tree : forest.getAllTrees()) {
            tree.getSpatialIndex().getEntityManager().addChangeListener(changed -> {
                throw failure;
            });
        }

        assertSame(failure, assertThrows(AssertionError.class, () -> manager.clear()));

        assertEquals(0, forest.getTree(first).getSpatialIndex().entityCount());
        assertEquals(0, forest.getTree(second).getSpatialIndex().entityCount());
        assertEquals(0, manager.getEntityCount());
        assertEquals(0, other.getEntityCount());
    }

    /** The box of an entity moved next to the origin reaches below zero, and the new tree spans. */
    @Test
    void aMigrationNextToTheOriginIsMadeAndTheEntityIsFoundThere() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        setUpSpanning(new Octree<>(idGenerator, 10, (byte) 21, EntitySpanningPolicy.withSpanning()));
        manager.insertInto(first, id, "a", AT, new EntityBounds(new Point3f(60, 60, 60), new Point3f(140, 140, 140)));
        var near = new Point3f(5, 5, 5);
        migrateTo = second;

        assertTrue(manager.updatePosition(id, near));

        var index = forest.getTree(second).getSpatialIndex();
        assertFalse(index.getEntityLocations(id).isEmpty(), "in a node");
        assertTrue(index.lookup(near, (byte) 0).contains(id));
        assertFalse(forest.getTree(first).getSpatialIndex().containsEntity(id));
        assertEquals(new Point3f(-35, -35, -35), index.getEntityBounds(id).getMin());
    }

    /**
     * An Octree whose spanning insert fails after the entity's record has been written: before the entity is filed in
     * any node, or {@code partway}, once it is in some.
     */
    private final class UnfilingOctree extends Octree<LongEntityID, String> {
        private final boolean partway;

        private UnfilingOctree() {
            this(false);
        }

        private UnfilingOctree(boolean partway) {
            super(idGenerator, 10, (byte) 21, EntitySpanningPolicy.withSpanning());
            this.partway = partway;
        }

        @Override
        protected void insertWithSpanning(LongEntityID entityId, EntityBounds bounds, byte level) {
            if (partway) {
                super.insertWithSpanning(entityId, bounds, level);
            }
            throw new IllegalStateException("forced " + entityId);
        }
    }

    @Test
    void aMigrationWhoseSpanningInsertFailsPartwayKeepsTheSource() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        setUpSpanning(new UnfilingOctree(true));
        manager.insertInto(first, id, "a", AT, new EntityBounds(new Point3f(60, 60, 60), new Point3f(140, 140, 140)));
        migrateTo = second;

        assertThrows(IllegalStateException.class, () -> manager.updatePosition(id, FAR));

        assertEquals("a", forest.getTree(first).getSpatialIndex().getEntity(id));
        assertFalse(forest.getTree(second).getSpatialIndex().containsEntity(id), "nothing left of it");
        assertEquals(first, manager.getEntityLocation(id).getTreeId());
    }

    @Test
    void anInsertWhoseSpanningWriteFailsPartwayIsNotKept() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        setUpSpanning(new UnfilingOctree(true));

        assertThrows(IllegalStateException.class,
                     () -> manager.insertInto(second, id, "a", AT, new EntityBounds(AT, 40)));

        assertFalse(forest.getTree(second).getSpatialIndex().containsEntity(id), "nothing left of it");
        assertFalse(manager.containsEntity(id));
    }

    @Test
    void aMigrationWhoseInsertFilesTheEntityInNoNodeKeepsTheSource() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        setUpSpanning(new UnfilingOctree());
        manager.insertInto(first, id, "a", AT, new EntityBounds(new Point3f(60, 60, 60), new Point3f(140, 140, 140)));
        var shape = new SphereShape(new Point3f(AT), 40);
        forest.getTree(first).getSpatialIndex().setCollisionShape(id, shape);
        migrateTo = second;

        assertThrows(IllegalStateException.class, () -> manager.updatePosition(id, FAR));

        assertEquals("a", forest.getTree(first).getSpatialIndex().getEntity(id));
        assertFalse(forest.getTree(first).getSpatialIndex().getEntityLocations(id).isEmpty());
        assertFalse(forest.getTree(second).getSpatialIndex().containsEntity(id), "no record left");
        assertEquals(first, manager.getEntityLocation(id).getTreeId());
        assertEquals(AT, shape.getPosition(), "the shape has not moved");
    }

    @Test
    void anInsertThatFilesTheEntityInNoNodeIsNotKept() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        setUpSpanning(new UnfilingOctree());

        assertThrows(IllegalStateException.class,
                     () -> manager.insertInto(second, id, "a", AT, new EntityBounds(AT, 40)));

        assertFalse(forest.getTree(second).getSpatialIndex().containsEntity(id), "no record left");
        assertFalse(manager.containsEntity(id));
    }

    private void setUpSpanning(Octree<LongEntityID, String> target) {
        create(forest, new Octree<>(idGenerator, 10, (byte) 21, EntitySpanningPolicy.withSpanning()), target);
    }

    private void setUp(Forest<MortonKey, LongEntityID, String> created) {
        create(created, new Octree<>(idGenerator), new Octree<>(idGenerator));
    }

    private void create(Forest<MortonKey, LongEntityID, String> created, Octree<LongEntityID, String> source,
                        Octree<LongEntityID, String> target) {
        forest = created;
        manager = new ForestEntityManager<>(forest, idGenerator, new ForestEntityManager.RoundRobinStrategy<>() {
            @Override
            public String shouldMigrate(LongEntityID entityId, String currentTree, Point3f newPosition,
                                        Forest<MortonKey, LongEntityID, String> in) {
                return migrateTo;
            }
        });
        first = forest.addTree(source, metadata("a"));
        second = forest.addTree(target, metadata("b"));
    }

    private void assertReaches(String treeId, Point3f point) {
        var bounds = forest.getTree(treeId).getGlobalBounds();
        assertNotNull(bounds, "bounds of the new tree");
        assertTrue(bounds.getMaxX() >= point.x && bounds.getMaxY() >= point.y && bounds.getMaxZ() >= point.z,
                   "queries reach " + point + ": " + bounds.getMax());
    }

    private static TreeMetadata metadata(String name) {
        return TreeMetadata.builder().name(name).treeType(TreeMetadata.TreeType.OCTREE).build();
    }
}
