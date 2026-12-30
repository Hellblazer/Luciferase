package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.collision.CollisionShapePlacementTest;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityDynamics;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.KeptBox;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.stream.Stream;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static com.hellblazer.luciferase.lucien.forest.Movers.AT;
import static com.hellblazer.luciferase.lucien.forest.Movers.E;
import static com.hellblazer.luciferase.lucien.forest.Movers.TO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every mover copies an entity whole, under one hold of the destination's write lock: its box, level, movement history
 * and collision shape go with it, and a copy that fails is taken back before the lock is let go.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestWholeCopyTest {

    /** A box of E that reaches far out of the cell its position is in, and that it was not spanned over. */
    private static final EntityBounds BOX = new EntityBounds(new Point3f(98, 98, 98), new Point3f(400, 102, 102));

    private static boolean writeLocked(AbstractSpatialIndex<?, ?, ?> index) {
        return ((ReentrantReadWriteLock) TreeGates.lockOf(index)).isWriteLockedByCurrentThread();
    }

    /** Whether another thread can take the index's read lock now. */
    private static boolean readableElsewhere(AbstractSpatialIndex<?, ?, ?> index) {
        var task = new FutureTask<>(() -> {
            var read = TreeGates.lockOf(index).readLock();
            var got = read.tryLock();
            if (got) {
                read.unlock();
            }
            return got;
        });
        var thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** A cull that meets only the part of E's box near x, outside the cell E's position is filed in. */
    private static Frustum3D around(Point3f p) {
        var camera = new Point3f(p.x, p.y, p.z + 5000);
        return Frustum3D.createPerspective(camera, p, new Vector3f(0, 1, 0), (float) Math.toRadians(0.4), 1, 10,
                                           20_000);
    }

    private static Point3f moved(Point3f point, Point3f arrives) {
        return new Point3f(point.x + arrives.x - AT.x, point.y + arrives.y - AT.y, point.z + arrives.z - AT.z);
    }

    @ParameterizedTest
    @EnumSource(Movers.Way.class)
    void aCopyThatFailsIsTakenBackUnderTheDestinationsWriteLock(Movers.Way way) {
        var move = new Movers().set(way);
        var atFiled = new AtomicReference<Boolean>();
        var atTakenBack = new AtomicReference<String>();
        move.probe().accept(new MoveProbe() {
            @Override
            public void filed(AbstractSpatialIndex<?, ?, ?> destination, EntityID id) {
                if (E.equals(id)) {
                    atFiled.set(writeLocked(destination));
                    throw new IllegalStateException("stop");
                }
            }

            @Override
            @SuppressWarnings("unchecked")
            public void takenBack(AbstractSpatialIndex<?, ?, ?> destination, EntityID id) {
                if (E.equals(id)) {
                    var index = (AbstractSpatialIndex<MortonKey, LongEntityID, String>) destination;
                    atTakenBack.set("locked " + writeLocked(index) + ", held " + index.containsEntity(E)
                                    + ", readable elsewhere " + readableElsewhere(index));
                }
            }
        });

        try {
            move.move().run();
        } catch (IllegalStateException | AssertionError expected) {
            // what each mover's caller sees of a failed copy; a split or merge that did not happen among them
        }

        assertEquals(Boolean.TRUE, atFiled.get(), "the write lock is held over the copy");
        assertEquals("locked true, held false, readable elsewhere false", atTakenBack.get());
        assertTrue(move.source().containsEntity(E), "the entity stays in its source");
        for (var index : move.indexes()) {
            assertTrue(index == move.source() || !index.containsEntity(E), "no other tree holds it");
        }
    }

    @Test
    void aChangeOfLevelTakesTheBoxAndTheShape() {
        var move = new Movers().set(Movers.Way.LEVEL_CHANGE);
        CollisionShape shape = new SphereShape(AT, 5);
        move.source().setCollisionShape(E, shape);
        move.source().getEntityManager().setEntityBounds(E, BOX);

        move.move().run();

        var destination = move.destination();
        assertSame(shape, destination.getCollisionShape(E), "the shape");
        assertEquals(BOX, destination.getEntityBounds(E), "the box");
        assertTrue(move.forest().findEntitiesInRegion(new Spatial.Cube(385, 95, 95, 10)).contains(E),
                   "found by its box");
        var queries = new ForestSpatialQueries<>(move.forest());
        try {
            var hits = queries.rayIntersectAll(new Ray3D(new Point3f(100, 100, 0.25f), new Vector3f(0, 0, 1)));
            assertTrue(hits.stream().anyMatch(hit -> hit.entityId().equals(E)), "found where its shape is");
        } finally {
            queries.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({ "MANAGER_UPDATE,false", "BALANCER,false", "FOREST_MOVE,false", "LEVEL_CHANGE,false", "REMOVE_TREE,false",
                 "MANAGER_SPLIT,false", "MANAGER_MERGE,false", "ADAPTIVE_SPLIT,false", "ADAPTIVE_SIBLING_MERGE,false",
                 "ADAPTIVE_PAIR_MERGE,false", "MANAGER_UPDATE,true", "BALANCER,true", "FOREST_MOVE,true", "LEVEL_CHANGE,true",
                 "REMOVE_TREE,true", "MANAGER_SPLIT,true", "MANAGER_MERGE,true", "ADAPTIVE_SPLIT,true",
                 "ADAPTIVE_SIBLING_MERGE,true", "ADAPTIVE_PAIR_MERGE,true" })
    void theBoxGoesInWithTheCopyAndNoBoundsListenerIsTold(Movers.Way way, boolean culledInside) {
        var armed = new AtomicBoolean();
        var far = new AtomicReference<Frustum3D>();
        Set<Object> toldBounds = new CopyOnWriteArraySet<>();
        Set<Object> changed = new CopyOnWriteArraySet<>();
        Set<Object> changedUnlocked = new CopyOnWriteArraySet<>();
        // two to a node, so that the insert of E into its destination splits it
        var movers = new Movers(2, index -> {
            index.getEntityManager().addBoundsListener(id -> {
                if (armed.get() && E.equals(id)) {
                    toldBounds.add(index);
                }
            });
            index.getEntityManager().addChangeListener(id -> {
                if (armed.get() && E.equals(id)) {
                    changed.add(index);
                    if (!writeLocked(index)) {
                        changedUnlocked.add(index);
                    }
                    // a query between the writes of the insert, which works out what the nodes reach
                    if (culledInside && index.containsEntity(E)) {
                        index.frustumCullVisible(far.get());
                    }
                }
            });
        });
        var move = movers.set(way);
        var box = new EntityBounds(moved(BOX.getMin(), move.arrives()), moved(BOX.getMax(), move.arrives()));
        far.set(around(new Point3f(box.getMaxX() - 20, move.arrives().y, move.arrives().z)));
        move.source().getEntityManager().setEntityBounds(E, BOX);
        // what the nodes reach is worked out before the move, so that the move has to say what changes it
        List.copyOf(move.indexes()).forEach(index -> index.frustumCullVisible(far.get()));
        armed.set(true);

        move.move().run();

        armed.set(false);
        var destination = move.destination();
        assertFalse(toldBounds.contains(destination), "no bounds listener of the destination is told");
        assertTrue(changed.contains(destination), "its change listener is");
        assertFalse(changedUnlocked.contains(destination), "and only under the write lock");
        assertEquals(box, destination.getEntityBounds(E), "the box");
        for (var key : destination.getEntityManager().getEntityLocations(E)) {
            assertTrue(key.getLevel() >= 13, "filed in a cell the far end of its box is outside: " + key);
        }
        assertTrue(destination.frustumCullVisible(far.get()).contains(E), "found by the far end of its box");
    }

    /**
     * While the manager's update moves a shape, the tree the entity leaves holds a copy of it, exactly where the shape
     * was, with the box the entity had: a query that reads that tree before the move is noted settles the entity by it,
     * and does not look for it again.
     */
    @ParameterizedTest
    @MethodSource("shapesWithAndWithoutAWrittenBox")
    void whileAnUpdateMovesAShapeTheOldTreeHoldsACopyWithTheBoxItHad(CollisionShapePlacementTest.Kind kind,
                                                                     boolean boxWritten) {
        var move = new Movers().set(Movers.Way.MANAGER_UPDATE);
        var source = move.source();
        CollisionShape shape = kind.make(AT);
        source.setCollisionShape(E, shape);
        if (boxWritten) {
            source.getEntityManager().setEntityBounds(E, BOX);
        }
        var before = source.getEntityBounds(E);
        // a box written since the shape was set reaches far past it; the shape's own box is round where it stands
        var region = boxWritten ? new Spatial.Cube(385, 95, 95, 10) : new Spatial.Cube(99, 99, 99, 2);
        assertTrue(move.forest().findEntitiesInRegion(region).contains(E), "found before the move");
        var looked = new AtomicBoolean();
        var held = new AtomicReference<CollisionShape>();
        var box = new AtomicReference<EntityBounds>();
        var found = new AtomicBoolean();
        move.probe().accept(new MoveProbe() {
            @Override
            public void filed(AbstractSpatialIndex<?, ?, ?> destination, EntityID id) {
                if (E.equals(id) && looked.compareAndSet(false, true)) {
                    held.set(source.getCollisionShape(E));
                    box.set(source.getEntityBounds(E));
                    found.set(move.forest().findEntitiesInRegion(region).contains(E));
                }
            }
        });

        move.move().run();

        assertTrue(looked.get(), "the move was looked at");
        assertNotSame(shape, held.get(), "the old tree holds a copy, not the object that moves");
        assertEquals(before, box.get(), "with the box the entity had");
        assertTrue(found.get(), "found by that box while the entity moves");
        assertSame(shape, move.destination().getCollisionShape(E), "and the object ends in the new tree");
    }

    static Stream<Arguments> shapesWithAndWithoutAWrittenBox() {
        return Arrays.stream(CollisionShapePlacementTest.Kind.values())
                     .flatMap(kind -> Stream.of(Arguments.of(kind, false), Arguments.of(kind, true)));
    }

    /** What E carries besides its position, for {@link #theListenersOfAMoveAreToldThisOften}. */
    enum Carries {
        POINT, BOX, SHAPE, SHAPE_AND_BOX
    }

    /**
     * How often the bounds and change listeners of the two trees are told of E in one move. Only the manager's update
     * sets a shape in the source: a copy of it, so that nothing there reads the caller's object while it moves.
     */
    @ParameterizedTest
    @CsvSource({ "MANAGER_UPDATE,POINT,0,2,0,2", "MANAGER_UPDATE,BOX,0,2,0,2", "MANAGER_UPDATE,SHAPE,1,3,1,3",
                 "MANAGER_UPDATE,SHAPE_AND_BOX,2,4,2,4", "BALANCER,POINT,0,2,0,2", "BALANCER,BOX,0,2,0,2",
                 "BALANCER,SHAPE,1,3,0,2", "BALANCER,SHAPE_AND_BOX,2,4,0,2", "FOREST_MOVE,POINT,0,2,0,2",
                 "FOREST_MOVE,BOX,0,2,0,2", "FOREST_MOVE,SHAPE,1,3,0,2", "FOREST_MOVE,SHAPE_AND_BOX,2,4,0,2",
                 "LEVEL_CHANGE,POINT,0,2,0,2",
                 "LEVEL_CHANGE,BOX,0,2,0,2", "LEVEL_CHANGE,SHAPE,1,3,0,2", "LEVEL_CHANGE,SHAPE_AND_BOX,2,4,0,2",
                 "REMOVE_TREE,POINT,0,2,0,2", "REMOVE_TREE,BOX,0,2,0,2", "REMOVE_TREE,SHAPE,1,3,0,2",
                 "REMOVE_TREE,SHAPE_AND_BOX,2,4,0,2", "MANAGER_SPLIT,POINT,0,2,0,2", "MANAGER_SPLIT,BOX,0,2,0,2",
                 "MANAGER_SPLIT,SHAPE,1,3,0,2", "MANAGER_SPLIT,SHAPE_AND_BOX,2,4,0,2", "MANAGER_MERGE,POINT,0,2,0,2",
                 "MANAGER_MERGE,BOX,0,2,0,2", "MANAGER_MERGE,SHAPE,1,3,0,2", "MANAGER_MERGE,SHAPE_AND_BOX,2,4,0,2",
                 "ADAPTIVE_SPLIT,POINT,0,2,0,2", "ADAPTIVE_SPLIT,BOX,0,2,0,2", "ADAPTIVE_SPLIT,SHAPE,1,3,0,2",
                 "ADAPTIVE_SPLIT,SHAPE_AND_BOX,2,4,0,2", "ADAPTIVE_SIBLING_MERGE,POINT,0,2,0,2",
                 "ADAPTIVE_SIBLING_MERGE,BOX,0,2,0,2", "ADAPTIVE_SIBLING_MERGE,SHAPE,1,3,0,2",
                 "ADAPTIVE_SIBLING_MERGE,SHAPE_AND_BOX,2,4,0,2", "ADAPTIVE_PAIR_MERGE,POINT,0,2,0,2",
                 "ADAPTIVE_PAIR_MERGE,BOX,0,2,0,2", "ADAPTIVE_PAIR_MERGE,SHAPE,1,3,0,2",
                 "ADAPTIVE_PAIR_MERGE,SHAPE_AND_BOX,2,4,0,2" })
    void theListenersOfAMoveAreToldThisOften(Movers.Way way, Carries carries, int bounds, int changes,
                                             int sourceBounds, int sourceChanges) {
        countWhatTheListenersOfAMoveAreTold(false, way, carries, bounds, changes, sourceBounds, sourceChanges);
    }

    /**
     * The same for an entity a manager's insert filed, from the root, which the balancer's move files from the root of
     * the tree it goes to. How an entity was filed changed what a balancer move told before it wrote its copy in one
     * call: 1 / 3 with a box, 2 / 4 with a shape, 3 / 5 with both, against 0 / 2, 1 / 3 and 2 / 4 for one filed at a
     * level.
     */
    @ParameterizedTest
    @CsvSource({ "POINT,0,2", "BOX,0,2", "SHAPE,1,3", "SHAPE_AND_BOX,2,4" })
    void theListenersOfABalancerMoveOfAManagedEntityAreToldThisOften(Carries carries, int bounds, int changes) {
        countWhatTheListenersOfAMoveAreTold(true, Movers.Way.BALANCER, carries, bounds, changes, 0, 2);
    }

    private void countWhatTheListenersOfAMoveAreTold(boolean filedByAManager, Movers.Way way, Carries carries,
                                                     int bounds, int changes, int sourceBounds, int sourceChanges) {
        var armed = new AtomicBoolean();
        var toldBounds = new ConcurrentHashMap<Object, Integer>();
        var toldChanges = new ConcurrentHashMap<Object, Integer>();
        var movers = new Movers(10, index -> {
            index.getEntityManager().addBoundsListener(id -> {
                if (armed.get() && E.equals(id)) {
                    toldBounds.merge(index, 1, Integer::sum);
                }
            });
            index.getEntityManager().addChangeListener(id -> {
                if (armed.get() && E.equals(id)) {
                    toldChanges.merge(index, 1, Integer::sum);
                }
            });
        });
        var move = (filedByAManager ? movers.filedByAManager() : movers).set(way);
        var source = move.source();
        if (carries == Carries.SHAPE || carries == Carries.SHAPE_AND_BOX) {
            source.setCollisionShape(E, new SphereShape(AT, 5));
        }
        if (carries == Carries.BOX || carries == Carries.SHAPE_AND_BOX) {
            source.getEntityManager().setEntityBounds(E, BOX);
        }
        armed.set(true);

        move.move().run();

        armed.set(false);
        var destination = move.destination();
        assertEquals("destination " + bounds + "/" + changes + ", source " + sourceBounds + "/" + sourceChanges,
                     "destination " + toldBounds.getOrDefault(destination, 0) + "/"
                     + toldChanges.getOrDefault(destination, 0) + ", source " + toldBounds.getOrDefault(source, 0) + "/"
                     + toldChanges.getOrDefault(source, 0), "bounds/change calls");
    }

    @ParameterizedTest
    @EnumSource(Movers.Way.class)
    void movementHistoryGoesWithTheEntity(Movers.Way way) {
        var move = new Movers(10, index -> index.getEntityManager().setAutoDynamicsEnabled(true)).set(way);
        move.forest().setClock(new TestClock(5000));
        EntityDynamics dynamics = move.source().getEntityManager().getOrCreateDynamics(E);
        dynamics.updatePosition(new Point3f(90, 100, 100), 1000);
        dynamics.updatePosition(AT, 2000);
        var velocity = dynamics.getVelocity();
        var samples = dynamics.getHistoryCount();

        move.move().run();

        assertSame(dynamics, move.destination().getEntityManager().getDynamics(E), "the history");
        if (way == Movers.Way.MANAGER_UPDATE) {
            assertEquals(samples + 1, dynamics.getHistoryCount(), "one sample of the new position");
            assertEquals(TO, dynamics.getCurrentPosition());
            assertEquals(5000, dynamics.getCurrentTimestamp());
        } else {
            assertEquals(samples, dynamics.getHistoryCount());
            assertEquals(velocity, dynamics.getVelocity());
        }
    }

    @ParameterizedTest
    @EnumSource(value = Movers.Way.class, names = { "MANAGER_UPDATE", "BALANCER", "FOREST_MOVE",
                                                    "LEVEL_CHANGE" })
    void aMoveOfOneEntityPassesEachStepOnce(Movers.Way way) {
        var move = new Movers().set(way);
        var steps = new ArrayList<String>();
        move.probe().accept(new MoveProbe() {
            @Override
            public void copied() {
                steps.add("copied");
            }

            @Override
            public void noted() {
                steps.add("noted");
            }

            @Override
            public void removed() {
                steps.add("removed");
            }
        });

        move.move().run();

        assertEquals(List.of("copied", "noted", "removed"), steps);
    }

    /** A tree that does not take the shape of one entity. */
    private static final class Refusing extends Octree<LongEntityID, String> {
        private final LongEntityID refused;

        private Refusing(SequentialLongIDGenerator ids, LongEntityID refused) {
            super(ids);
            this.refused = refused;
        }

        @Override
        public void setCollisionShape(LongEntityID id, CollisionShape shape, KeptBox kept) {
            if (refused.equals(id)) {
                throw new IllegalStateException("shape refused");
            }
            super.setCollisionShape(id, shape, kept);
        }
    }

    @Test
    void anUpdateWhoseShapeTheNewTreeRefusesLeavesEverythingAsItWas() {
        var ids = new SequentialLongIDGenerator();
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = new Octree<LongEntityID, String>(ids);
        var target = new Refusing(ids, E);
        var sourceId = forest.addTree(source);
        var targetId = forest.addTree(target);
        var manager = new ForestEntityManager<>(forest, ids, Movers.to(targetId));
        manager.insertInto(sourceId, E, "content", AT, null);
        // a position that does not survive being moved and moved back in float arithmetic
        var at = new Point3f(100.1f, 100.3f, 100.7f);
        var shape = new SphereShape(at, 5);
        source.setCollisionShape(E, shape);
        var box = source.getEntityBounds(E);

        var thrown = assertThrows(IllegalStateException.class, () -> manager.updatePosition(E, TO));

        assertEquals("shape refused", thrown.getMessage());
        assertEquals(sourceId, manager.getEntityLocation(E).getTreeId(), "the record");
        assertEquals(AT, manager.getEntityPosition(E), "the position");
        assertEquals(AT, source.getEntityPosition(E), "the source");
        assertEquals(box, source.getEntityBounds(E), "the box in the source");
        assertSame(shape, source.getCollisionShape(E), "the shape in the source");
        assertEquals(at, shape.getPosition(), "the caller's shape has not moved");
        assertFalse(target.containsEntity(E), "the new tree does not hold it");
    }

    @Test
    void aBalancerBatchGoesOnPastAnEntityWhoseShapeTheTargetRefuses() {
        var ids = new SequentialLongIDGenerator();
        var first = new LongEntityID(1);
        var second = new LongEntityID(2);
        // the order the plan's set gives: the refused entity comes first
        var order = new ArrayList<>(new HashSet<>(List.of(first, second)));
        var refused = order.get(0);
        var taken = order.get(1);
        var source = new Octree<LongEntityID, String>(ids);
        var target = new Refusing(ids, refused);
        for (var id : order) {
            source.insert(id, AT, Movers.LEVEL, "content");
            source.setCollisionShape(id, new SphereShape(AT, 5));
        }
        var rebuilt = new ArrayList<Integer>();
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        Map<Integer, com.hellblazer.luciferase.lucien.SpatialIndex<MortonKey, LongEntityID, String>> trees =
        Map.of(0, source, 1, target);

        balancer.executeMigration(new ForestLoadBalancer.MigrationPlan<>(0, 1, new LinkedHashSet<>(order), 0), trees,
                                  (id, position) -> position.set(AT), () -> rebuilt.add(1));

        assertTrue(source.containsEntity(refused), "the refused entity stays");
        assertNotNull(source.getCollisionShape(refused), "with its shape");
        assertFalse(target.containsEntity(refused));
        assertTrue(target.containsEntity(taken), "the batch goes on");
        assertFalse(source.containsEntity(taken));
        assertEquals(1, rebuilt.size());

        balancer.executeMigration(new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(refused), 0), trees,
                                  (id, position) -> position.set(AT), () -> rebuilt.add(1));

        assertEquals(1, rebuilt.size(), "an entity that stays is not counted as migrated");
    }

    @Test
    void aChangeOfLevelWhoseShapeTheTargetRefusesLeavesTheEntityAtItsLevel() {
        var ids = new SequentialLongIDGenerator();
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        var source = new Octree<LongEntityID, String>(ids);
        var target = new Refusing(ids, E);
        var sourceId = forest.addTree(source, Movers.level(0));
        var targetId = forest.addTree(target, Movers.level(1));
        forest.getTree(sourceId).expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), AT));
        forest.getTree(targetId).expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), AT));
        forest.insertAtLevel(E, "content", AT, 0, null);
        var shape = new SphereShape(AT, 5);
        source.setCollisionShape(E, shape);
        var viewer = new Point3f(400, 100, 100);

        var thrown = assertThrows(IllegalStateException.class, () -> forest.updateViewerPosition(viewer));

        assertEquals("shape refused", thrown.getMessage());
        assertTrue(source.containsEntity(E), "the entity stays");
        assertSame(shape, source.getCollisionShape(E));
        assertFalse(target.containsEntity(E));
        // and at its level: a viewer near it asks no move of it
        forest.updateViewerPosition(AT);
        assertTrue(source.containsEntity(E));
    }
}
