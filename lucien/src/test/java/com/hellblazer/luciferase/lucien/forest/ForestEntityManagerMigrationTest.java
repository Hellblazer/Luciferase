// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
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

    private void setUp(Forest<MortonKey, LongEntityID, String> created) {
        forest = created;
        manager = new ForestEntityManager<>(forest, idGenerator, new ForestEntityManager.RoundRobinStrategy<>() {
            @Override
            public String shouldMigrate(LongEntityID entityId, String currentTree, Point3f newPosition,
                                        Forest<MortonKey, LongEntityID, String> in) {
                return migrateTo;
            }
        });
        first = forest.addTree(new Octree<>(idGenerator), metadata("a"));
        second = forest.addTree(new Octree<>(idGenerator), metadata("b"));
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
