// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityDynamics;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The other ways an entity goes from one tree of a forest to another: a forest manager's removal of a tree, an entity
 * manager's migration, a load balancer's migration and a hierarchical forest's change of level. A query made while the
 * entity is in neither tree finds it once, and what the entity carries goes with it.
 *
 * @author hal.hildebrand
 */
@Timeout(90)
class ForestMoversTest {

    private static final LongEntityID ID   = new LongEntityID(7);
    private static final Point3f      FROM = new Point3f(100, 100, 100);
    /** Far from the bounds the target tree is given, so that the move has to grow them. */
    private static final Point3f      TO   = new Point3f(300, 300, 300);

    /** One way of moving an entity: a forest of two trees, the entity in the first, and the call that moves it. */
    private record Mover(Forest<MortonKey, LongEntityID, String> forest, MidMove.Hooked source,
                         MidMove.Hooked target, Point3f arrivesAt, Runnable move) {
    }

    private enum Way {
        REMOVE_TREE, ENTITY_MANAGER, LOAD_BALANCER, LEVEL_CHANGE;

        Mover set() {
            var source = new MidMove.Hooked();
            var target = new MidMove.Hooked();
            return switch (this) {
                case REMOVE_TREE -> removeTree(source, target);
                case ENTITY_MANAGER -> entityManager(source, target);
                case LOAD_BALANCER -> loadBalancer(source, target);
                case LEVEL_CHANGE -> levelChange(source, target);
            };
        }

        private static Mover removeTree(MidMove.Hooked source, MidMove.Hooked target) {
            var forest = new Forest<MortonKey, LongEntityID, String>();
            var sourceId = forest.addTree(source);
            var targetId = elsewhere(forest, forest.addTree(target));
            var manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator());
            manager.insertInto(sourceId, ID, "content", FROM, null);
            var dynamic = new DynamicForestManager<>(forest, manager, MidMove.Hooked::new);
            return new Mover(forest, source, target, FROM, () -> dynamic.removeTree(sourceId, targetId));
        }

        private static Mover entityManager(MidMove.Hooked source, MidMove.Hooked target) {
            var forest = new Forest<MortonKey, LongEntityID, String>();
            var sourceId = forest.addTree(source);
            var targetId = elsewhere(forest, forest.addTree(target));
            var manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator(), to(targetId));
            manager.insertInto(sourceId, ID, "content", FROM, null);
            return new Mover(forest, source, target, TO, () -> manager.updatePosition(ID, TO));
        }

        private static Mover loadBalancer(MidMove.Hooked source, MidMove.Hooked target) {
            var forest = new Forest<MortonKey, LongEntityID, String>();
            var sourceId = forest.addTree(source);
            elsewhere(forest, forest.addTree(target));
            source.insert(ID, FROM, (byte) 10, "content");
            forest.getTree(sourceId).expandGlobalBounds(new EntityBounds(FROM, FROM));
            var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
            var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(ID), 0);
            return new Mover(forest, source, target, FROM,
                             () -> balancer.executeMigration(plan, Map.of(0, source, 1, target),
                                                             (id, position) -> position.set(FROM)));
        }

        private static Mover levelChange(MidMove.Hooked source, MidMove.Hooked target) {
            var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
            var sourceId = forest.addTree(source, level(0));
            forest.getTree(sourceId).expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), FROM));
            elsewhere(forest, forest.addTree(target, level(1)));
            forest.insertAtLevel(ID, "content", FROM, 0, null);
            // 300 from the entity is in the second level's range of distances
            return new Mover(forest, source, target, FROM,
                             () -> forest.updateViewerPosition(new Point3f(400, 100, 100)));
        }

        static TreeMetadata level(int level) {
            return TreeMetadata.builder()
                               .name("level" + level)
                               .treeType(TreeMetadata.TreeType.OCTREE)
                               .property("hierarchyLevel", level)
                               .build();
        }

        /** Give the tree bounds that hold neither position. */
        private static String elsewhere(Forest<MortonKey, LongEntityID, String> forest, String treeId) {
            forest.getTree(treeId)
                  .expandGlobalBounds(new EntityBounds(new Point3f(900, 900, 900), new Point3f(901, 901, 901)));
            return treeId;
        }
    }

    private static ForestEntityManager.TreeAssignmentStrategy<MortonKey, LongEntityID, String> to(String treeId) {
        return new ForestEntityManager.TreeAssignmentStrategy<>() {
            @Override
            public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                     Forest<MortonKey, LongEntityID, String> forest) {
                return treeId;
            }

            @Override
            public String shouldMigrate(LongEntityID id, String current, Point3f position,
                                        Forest<MortonKey, LongEntityID, String> forest) {
                return treeId;
            }
        };
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void everyForestQueryMadeDuringTheMoveFindsTheEntityOnce(Way way) throws InterruptedException {
        for (var query : MidMove.Query.values()) {
            var mover = way.set();
            var queries = MidMove.oneThread(mover.forest());
            try {
                MidMove.foundOnce(mover.source(), mover.move(),
                                  id -> query.ask(mover.forest(), queries, mover.arrivesAt()));
            } catch (AssertionError e) {
                throw new AssertionError(query + ": " + e.getMessage(), e);
            } finally {
                queries.shutdown();
            }
        }
    }

    @Test
    void aHierarchicalQueryMadeDuringALevelChangeFindsTheEntityOnce() throws InterruptedException {
        List<Function<HierarchicalForest<MortonKey, LongEntityID, String>, List<LongEntityID>>> queries = List.of(
        forest -> forest.hierarchicalKNN(FROM, 1),
        forest -> forest.hierarchicalQuery(FROM, 1, HierarchicalForest.QueryMode.ALL_LEVELS));
        for (var query : queries) {
            var mover = Way.LEVEL_CHANGE.set();
            var forest = (HierarchicalForest<MortonKey, LongEntityID, String>) mover.forest();
            MidMove.foundOnce(mover.source(), mover.move(), id -> query.apply(forest));
        }
    }

    @ParameterizedTest
    @EnumSource(value = Way.class)
    void theMovedEntityIsFoundAfterwardsAndKeepsWhatItCarried(Way way) {
        var mover = way.set();
        var source = mover.source();
        CollisionShape shape = new SphereShape(FROM, 5);
        source.setCollisionShape(ID, shape);
        // a box of its own, given after the shape
        var box = new EntityBounds(new Point3f(98, 98, 98), new Point3f(110, 102, 102));
        source.getEntityManager().setEntityBounds(ID, box);
        EntityDynamics dynamics = source.getEntityManager().getOrCreateDynamics(ID);

        mover.move().run();

        var target = mover.target();
        assertTrue(target.containsEntity(ID), "the entity arrived");
        assertEquals("content", target.getEntity(ID));
        assertEquals(box.getMin(), target.getEntityBounds(ID).getMin(), "box");
        assertEquals(box.getMax(), target.getEntityBounds(ID).getMax(), "box");
        assertSame(shape, target.getCollisionShape(ID), "collision shape");
        assertSame(dynamics, target.getEntityManager().getDynamics(ID), "dynamics");
        var farEnd = new EntityBounds(new Point3f(109, 100, 100), new Point3f(109, 100, 100));
        assertTrue(mover.forest()
                        .routeQuery(farEnd)
                        .anyMatch(tree -> tree.getSpatialIndex() == target),
                   "the tree it went to grew to its box");
    }

    /** A forest query leaves out a tree whose bounds miss it, so the bounds have to hold what the tree holds. */
    @Test
    void anEntityInsertedIntoTheNearestTreeOfItsLevelIsFound() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        var treeId = forest.addTree(new MidMove.Hooked(), Way.level(0));
        forest.getTree(treeId).expandGlobalBounds(new EntityBounds(new Point3f(900, 900, 900), TO));

        forest.insertAtLevel(ID, "content", FROM, 0, null);

        assertEquals(List.of(ID), forest.findEntitiesInRegion(new Spatial.Cube(99, 99, 99, 2)));
    }

    @Test
    void anEntityMovedWithinItsTreeOutOfTheTreesBoundsIsFound() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var treeId = forest.addTree(new MidMove.Hooked());
        var manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator(), to(treeId));
        manager.insertInto(treeId, ID, "content", FROM, null);

        manager.updatePosition(ID, TO);

        assertEquals(List.of(ID), forest.findEntitiesInRegion(new Spatial.Cube(299, 299, 299, 2)));
    }

    /** A move the target tree refuses leaves the entity where it was. */
    @Test
    void anEntityTheTargetRefusesStaysWhereItWas() {
        for (var way : List.of("entity manager", "load balancer")) {
            var forest = new Forest<MortonKey, LongEntityID, String>();
            var source = new MidMove.Hooked();
            var refusing = new MidMove.Hooked() {
                @Override
                public void insert(LongEntityID id, Point3f position, byte level, String content) {
                    throw new IllegalStateException("refused");
                }

                @Override
                public void insert(LongEntityID id, Point3f position, byte level, String content,
                                   EntityBounds bounds) {
                    throw new IllegalStateException("refused");
                }
            };
            var sourceId = forest.addTree(source);
            var targetId = forest.addTree(refusing);
            var manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator(), to(targetId));
            manager.insertInto(sourceId, ID, "content", FROM, null);

            try {
                if (way.equals("entity manager")) {
                    manager.updatePosition(ID, TO);
                } else {
                    new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(
                    new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(ID), 0), Map.of(0, source, 1, refusing),
                    (id, position) -> position.set(FROM));
                }
            } catch (IllegalStateException e) {
                assertEquals("refused", e.getMessage());
            }

            assertTrue(source.containsEntity(ID), way + ": the entity is still in the tree it was in");
            assertEquals("content", source.getEntity(ID), way);
            assertEquals(sourceId, manager.getEntityLocation(ID).getTreeId(), way);
        }
    }
}
