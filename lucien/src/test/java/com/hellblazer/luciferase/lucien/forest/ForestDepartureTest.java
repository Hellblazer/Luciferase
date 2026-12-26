package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hellblazer.luciferase.lucien.forest.Movers.AT;
import static com.hellblazer.luciferase.lucien.forest.Movers.E;
import static com.hellblazer.luciferase.lucien.forest.Movers.TO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A move is noted in every forest that holds both trees, and what each forest tracks follows it: the departure notes,
 * the records of its entity managers and the levels of a hierarchy.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestDepartureTest {

    private static final float SIDE = 1024;

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private Octree<LongEntityID, String> index() {
        return new Octree<>(ids, 10, (byte) 20);
    }

    private static <T> T elsewhere(FutureTask<T> task) {
        var thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the other thread did not finish", e);
        }
    }

    private static void elsewhere(Runnable task) {
        elsewhere(new FutureTask<>(task, null));
    }

    private static <Content> void balance(Octree<LongEntityID, Content> source, Octree<LongEntityID, Content> target,
                                          ForestLoadBalancer<MortonKey, LongEntityID, Content> balancer) {
        var plan = new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(E), 0);
        balancer.executeMigration(plan, Map.of(0, source, 1, target), (id, position) -> position.set(AT), () -> {
        });
    }

    /** The notes of a forest, oldest first, as "from to". */
    private static List<String> notes(DepartureLog.Note<LongEntityID> cursor) {
        var notes = new ArrayList<String>();
        for (var note = cursor.next; note != null; note = note.next) {
            notes.add(note.from + " " + note.to);
        }
        return notes;
    }

    /**
     * An update within a tree writes the record only if it still names that tree: a balancer that takes the entity on
     * between the index's update and the write of the record has moved the record with it.
     */
    @Test
    void anUpdateWithinATreeLeavesARecordAMoveHasTakenOn() {
        var moveOn = new AtomicBoolean();
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var target = index();
        var source = new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            @Override
            public void updateEntityFromRoot(LongEntityID entityId, Point3f newPosition, byte deepest) {
                super.updateEntityFromRoot(entityId, newPosition, deepest);
                if (moveOn.compareAndSet(true, false)) {
                    elsewhere(() -> balance(this, target, new ForestLoadBalancer<>()));
                }
            }
        };
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        var manager = new ForestEntityManager<>(forest, ids, Movers.to(from));
        manager.insertInto(from, E, "content", AT, null);
        moveOn.set(true);

        assertTrue(manager.updatePosition(E, AT));

        assertTrue(target.containsEntity(E), "the balancer took it");
        assertEquals(to, manager.getEntityLocation(E).getTreeId(), "and the record went with it");
    }

    /**
     * A tree's level is known before the tree is published: an entity moved into it as soon as a mover can see it takes
     * its level records with it. The mover looks for the tree where the level is about to be recorded, and moves there if
     * it can already see it, and otherwise while the forest, having published the tree, reads its count.
     */
    @Test
    void anEntityMovedIntoATreeBeingAddedTakesItsLevelWithIt() {
        var moveIn = new AtomicBoolean();
        var source = index();
        var into = new AtomicReference<Octree<LongEntityID, String>>();
        Runnable move = () -> {
            if (moveIn.compareAndSet(true, false)) {
                elsewhere(() -> balance(source, into.get(), new ForestLoadBalancer<>()));
            }
        };
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids) {
            @Override
            void treePublishing(String treeId, TreeMetadata metadata) {
                if (getTree(treeId) != null) {
                    move.run(); // published already: the mover is ahead of the level record
                }
                super.treePublishing(treeId, metadata);
            }
        };
        var sourceId = forest.addTree(source, Movers.level(0));
        forest.getTree(sourceId).expandGlobalBounds(new EntityBounds(AT, AT));
        forest.insertAtLevel(E, "content", AT, 0, null);
        assertTrue(source.containsEntity(E), "tracked at the first level, in the source");
        var target = new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            @Override
            public int entityCount() {
                move.run();
                return super.entityCount();
            }
        };
        into.set(target);
        moveIn.set(true);

        forest.addTree(target, Movers.level(1));

        assertTrue(target.containsEntity(E), "moved as the tree was added");
        var levels = forest.getHierarchyStatistics().levelStats;
        assertEquals(List.of(0, 1), List.of(levels.get(0).entityCount, levels.get(1).entityCount));
    }

    /** A query holds the note it began with only while it runs: the log itself links to nothing but its tail. */
    @Test
    void aNoteNoRunningQueryHoldsIsNotKept() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var tree = index();
        forest.addTree(tree);
        tree.insert(E, AT, (byte) 10, "content");
        forest.departures.add(E, "a", "b");
        var early = new WeakReference<>(forest.departures.tail());
        assertEquals(List.of(E), forest.findEntitiesInRegion(new Spatial.Cube(0, 0, 0, SIDE)),
                     "a query that began at that note");
        forest.departures.add(E, "b", "a");

        System.gc();

        assertNull(early.get());
    }

    /** A balancer tells no forest's hooks of its move; an adaptive forest's density counts follow by the note. */
    @Test
    void anAdaptiveForestsCountsFollowAMoveItDidNotMake() {
        var source = index();
        var target = index();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ids);
        try {
            var from = forest.addTree(source);
            var to = forest.addTree(target);
            source.insert(E, AT, (byte) 10, "content");
            forest.trackEntityInsertion(from, E, AT);

            balance(source, target, new ForestLoadBalancer<>());

            assertEquals(List.of(0, 1),
                         List.of(forest.trackedEntityCount(from), forest.trackedEntityCount(to)));
        } finally {
            forest.shutdown();
        }
    }

    /** U7: the forest that holds both trees notes the move; one that holds only the source has nothing to note. */
    @Test
    void theNoteGoesToTheForestThatHoldsBothTrees() {
        var source = index();
        var target = index();
        var both = new Forest<MortonKey, LongEntityID, String>();
        var sourceOnly = new Forest<MortonKey, LongEntityID, String>();
        var from = both.addTree(source);
        var to = both.addTree(target);
        sourceOnly.addTree(source);
        source.insert(E, AT, (byte) 10, "content");
        var cursorBoth = both.departures.tail();
        var cursorOne = sourceOnly.departures.tail();

        balance(source, target, new ForestLoadBalancer<>());

        assertTrue(target.containsEntity(E));
        assertEquals(List.of(from + " " + to), notes(cursorBoth));
        assertEquals(List.of(), notes(cursorOne));
    }

    /** U7: each forest that holds both notes the move, under its own names for the trees. */
    @Test
    void eachForestNotesTheMoveUnderItsOwnTreeNames() {
        var source = index();
        var target = index();
        var first = new Forest<MortonKey, LongEntityID, String>();
        var second = new Forest<MortonKey, LongEntityID, String>();
        var firstFrom = first.addTree(source);
        var firstTo = first.addTree(target);
        var secondTo = second.addTree(target);
        var secondFrom = second.addTree(source);
        source.insert(E, AT, (byte) 10, "content");
        var cursorFirst = first.departures.tail();
        var cursorSecond = second.departures.tail();

        balance(source, target, new ForestLoadBalancer<>());

        assertEquals(List.of(firstFrom + " " + firstTo), notes(cursorFirst));
        assertEquals(List.of(secondFrom + " " + secondTo), notes(cursorSecond));
    }

    /** U7: a tree a forest has removed is no longer one of the index's holders. */
    @Test
    void aRemovedTreeHearsNoMore() {
        var source = index();
        var target = index();
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var gone = new Forest<MortonKey, LongEntityID, String>();
        forest.addTree(source);
        forest.addTree(target);
        gone.addTree(source);
        var goneTarget = gone.addTree(target);
        assertTrue(gone.removeTree(goneTarget));
        source.insert(E, AT, (byte) 10, "content");
        var cursor = gone.departures.tail();

        balance(source, target, new ForestLoadBalancer<>());

        assertEquals(List.of(), notes(cursor));
    }

    /**
     * U11: a tree can be added from a listener that a move's write calls, and from another thread while a move into the
     * index is under way. Adding a tree takes no gate and no index lock that a mover holds.
     */
    @Test
    void addTreeTakesNothingAMoverHolds() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var other = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        forest.addTree(source);
        forest.addTree(target);
        source.insert(E, AT, (byte) 10, "content");
        var added = new AtomicInteger();
        var once = new AtomicBoolean();
        target.getEntityManager().addChangeListener(id -> {
            if (once.compareAndSet(false, true)) {
                assertNotNull(other.addTree(target));
                added.incrementAndGet();
            }
        });
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.probe = new MoveProbe() {
            @Override
            public void noted() {
                elsewhere(() -> {
                    assertNotNull(other.addTree(target));
                    added.incrementAndGet();
                });
            }
        };

        balance(source, target, balancer);

        assertEquals(2, added.get());
        assertTrue(target.containsEntity(E));
        assertFalse(source.containsEntity(E));
    }

    /**
     * U16: indexes held by two forests, an entity manager in each. A merge and a split that one forest makes are noted
     * in the other, whose manager follows.
     */
    @Test
    void aMoveByOneForestIsNotedByEveryForestThatHoldsBothTrees() {
        var s = index();
        var t = index();
        var pieces = new ArrayList<Octree<LongEntityID, String>>();
        for (var i = 0; i < 8; i++) {
            pieces.add(index());
        }
        var moving = new Forest<MortonKey, LongEntityID, String>();
        var watching = new Forest<MortonKey, LongEntityID, String>();
        var movingS = moving.addTree(s);
        var movingT = moving.addTree(t);
        var watchingS = watching.addTree(s);
        var watchingT = watching.addTree(t);
        var watchingPieces = new ArrayList<String>();
        pieces.forEach(piece -> watchingPieces.add(watching.addTree(piece)));
        var movingManager = new ForestEntityManager<>(moving, ids, Movers.to(movingS));
        var watchingManager = new ForestEntityManager<>(watching, ids, Movers.to(watchingS));
        var other = new LongEntityID(77);
        movingManager.insertInto(movingS, other, "other", new Point3f(700, 700, 700), null);
        watchingManager.insertInto(watchingS, E, "content", AT, null);
        var next = pieces.iterator();
        var dynamic = new DynamicForestManager<>(moving, movingManager, next::next);
        var cursor = watching.departures.tail();

        assertTrue(dynamic.mergeTrees(new DynamicForestManager.MergeGroup(List.of(movingT, movingS), movingT)));

        assertEquals(List.of(watchingS + " " + watchingT, watchingS + " " + watchingT), notes(cursor));
        assertEquals(watchingT, watchingManager.getEntityLocation(E).getTreeId());
        assertEquals("content", watchingManager.getEntityContent(E));
        assertEquals(movingT, movingManager.getEntityLocation(other).getTreeId());

        for (var point : Movers.spread(0, 0, 0, SIDE)) {
            t.insert(new LongEntityID(1000 + t.entityCount()), point, (byte) 10, "c");
        }
        assertTrue(dynamic.splitTree(moving.getTree(movingT)));

        var holder = pieces.stream().filter(piece -> piece.containsEntity(E)).findFirst().orElseThrow();
        var expected = watchingPieces.get(pieces.indexOf(holder));
        assertEquals(expected, watchingManager.getEntityLocation(E).getTreeId());
        assertEquals("content", watchingManager.getEntityContent(E));
        assertTrue(watchingManager.remove(E));
        assertFalse(holder.containsEntity(E));
    }

    /** What a manager is asked to do to an entity, after or while a mover takes it to another tree. */
    enum Write {
        REMOVE, UPDATE, CONTENT
    }

    private void write(Write write, ForestEntityManager<MortonKey, LongEntityID, String> manager,
                       List<Octree<LongEntityID, String>> indexes) {
        switch (write) {
            case REMOVE -> {
                assertTrue(manager.remove(E), "removed");
                assertTrue(indexes.stream().noneMatch(index -> index.containsEntity(E)), "no tree holds it");
                assertNull(manager.getEntityLocation(E));
            }
            case UPDATE -> {
                var position = new Point3f(AT.x + 10, AT.y, AT.z);
                assertTrue(manager.updatePosition(E, position), "updated");
                var holding = indexes.stream().filter(index -> index.containsEntity(E)).toList();
                assertEquals(1, holding.size(), "one tree holds it");
                assertEquals(position, holding.getFirst().getEntityPosition(E));
                assertEquals(position, manager.getEntityPosition(E));
            }
            case CONTENT -> assertEquals("content", manager.getEntityContent(E));
        }
    }

    /** U17: after the balancer has moved a managed entity, the manager's record is with it. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void theRecordFollowsTheBalancer(Write write) {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        var manager = new ForestEntityManager<>(forest, ids, Movers.to(to));
        manager.insertInto(from, E, "content", AT, null);

        balance(source, target, new ForestLoadBalancer<>());

        assertEquals(to, manager.getEntityLocation(E).getTreeId());
        write(write, manager, List.of(source, target));
    }

    /** U17: after a change of level has moved a managed entity, the manager's record is with it. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void theRecordFollowsAChangeOfLevel(Write write) {
        var hierarchy = new Hierarchy();
        var manager = new ForestEntityManager<>(hierarchy.forest, ids, Movers.to(hierarchy.otherLevel));
        hierarchy.insert(manager);

        hierarchy.forest.updateViewerPosition(new Point3f(400, 100, 100));

        hierarchy.assertAt(1, hierarchy.otherLevel);
        assertEquals(hierarchy.otherLevel, manager.getEntityLocation(E).getTreeId());
        write(write, manager, List.of(hierarchy.a, hierarchy.b, hierarchy.c));
    }

    /** The movers that take an entity of a hierarchy to the tree they are told. */
    enum HierarchyMover {
        BALANCER, MANAGER_UPDATE, REMOVE_TREE, MERGE
    }

    /** U18: the levels and their counts follow every mover, within a level and across, and a level change then works. */
    @ParameterizedTest
    @CsvSource({ "BALANCER, false", "BALANCER, true", "MANAGER_UPDATE, false", "MANAGER_UPDATE, true",
                 "REMOVE_TREE, false", "REMOVE_TREE, true", "MERGE, false", "MERGE, true" })
    void theLevelsFollowEveryMover(HierarchyMover mover, boolean across) {
        var hierarchy = new Hierarchy();
        var target = across ? hierarchy.otherLevel : hierarchy.sameLevel;
        var targetIndex = across ? hierarchy.c : hierarchy.b;
        var manager = new ForestEntityManager<>(hierarchy.forest, ids, Movers.to(target));
        hierarchy.insert(manager);
        var dynamic = new DynamicForestManager<>(hierarchy.forest, manager, this::index);

        switch (mover) {
            case BALANCER -> balance(hierarchy.a, targetIndex, new ForestLoadBalancer<>());
            case MANAGER_UPDATE -> assertTrue(manager.updatePosition(E, AT));
            case REMOVE_TREE -> assertTrue(dynamic.removeTree(hierarchy.start, target));
            case MERGE -> assertTrue(dynamic.mergeTrees(
            new DynamicForestManager.MergeGroup(List.of(target, hierarchy.start), target)));
        }

        var level = across ? 1 : 0;
        hierarchy.assertAt(level, target);
        assertTrue(targetIndex.containsEntity(E));

        // and a change of level moves it on from there
        hierarchy.forest.updateViewerPosition(level == 0 ? new Point3f(400, 100, 100) : new Point3f(AT));
        var next = 1 - level;
        var tree = hierarchy.treeOf(next);
        assertNotNull(tree, "the level change moved it");
        hierarchy.assertAt(next, tree);
        assertEquals(tree, manager.getEntityLocation(E).getTreeId());
    }

    /** U18: a split's pieces are of the split tree's level, and the level records follow the entity into one. */
    @Test
    void theLevelsFollowASplit() {
        var hierarchy = new Hierarchy();
        var manager = new ForestEntityManager<>(hierarchy.forest, ids, Movers.to(hierarchy.start));
        hierarchy.insert(manager);
        for (var point : Movers.spread(0, 0, 0, SIDE)) {
            hierarchy.a.insert(new LongEntityID(2000 + hierarchy.a.entityCount()), point, (byte) 10, "c");
        }
        hierarchy.forest.getTree(hierarchy.start)
                        .expandGlobalBounds(new com.hellblazer.luciferase.lucien.entity.EntityBounds(
                        new Point3f(0, 0, 0), new Point3f(SIDE, SIDE, SIDE)));
        var dynamic = new DynamicForestManager<>(hierarchy.forest, manager, this::index);

        assertTrue(dynamic.splitTree(hierarchy.forest.getTree(hierarchy.start)), "split");

        var piece = hierarchy.treeOf(0);
        assertFalse(hierarchy.start.equals(piece), "the entity is recorded in a piece");
        assertTrue(hierarchy.forest.getTree(piece).getSpatialIndex().containsEntity(E));
        hierarchy.assertAt(0, piece);
        assertEquals(piece, manager.getEntityLocation(E).getTreeId());
    }

    /**
     * A hierarchy with two trees of the first level and one of the second, and an entity that both the levels and an
     * entity manager track, in the first.
     */
    private final class Hierarchy {
        final HierarchicalForest<MortonKey, LongEntityID, String> forest = new HierarchicalForest<>(ids);
        final Octree<LongEntityID, String>                        a      = index();
        final Octree<LongEntityID, String>                        b      = index();
        final Octree<LongEntityID, String>                        c      = index();
        final String                                              start  = forest.addTree(a, Movers.level(0));
        final String                                              sameLevel  = forest.addTree(b, Movers.level(0));
        final String                                              otherLevel = forest.addTree(c, Movers.level(1));

        void insert(ForestEntityManager<MortonKey, LongEntityID, String> manager) {
            // a level takes its entities into the tree whose bounds hold them
            var bounds = new com.hellblazer.luciferase.lucien.entity.EntityBounds(new Point3f(0, 0, 0), AT);
            forest.getTree(start).expandGlobalBounds(bounds);
            forest.getTree(otherLevel).expandGlobalBounds(bounds);
            manager.insertInto(start, E, "content", AT, null);
            forest.insertAtLevel(E, "content", AT, 0, null);
            assertAt(0, start);
        }

        /** Each level's map and count, and the level the forest has the entity at. */
        void assertAt(int level, String treeId) {
            var levels = (List<?>) field(forest, "levels");
            for (var i = 0; i < levels.size(); i++) {
                var map = (Map<?, ?>) field(levels.get(i), "entityToTree");
                var count = ((AtomicInteger) field(levels.get(i), "entityCount")).get();
                assertEquals(i == level ? treeId : null, map.get(E), "tree at level " + i);
                assertEquals(i == level ? 1 : 0, count, "count of level " + i);
            }
            assertEquals(level, ((Map<?, ?>) field(forest, "entityLevels")).get(E), "the entity's level");
        }

        String treeOf(int level) {
            var levels = (List<?>) field(forest, "levels");
            return (String) ((Map<?, ?>) field(levels.get(level), "entityToTree")).get(E);
        }
    }

    private static Object field(Object target, String name) {
        try {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * U19: an adaptive forest splits the entity's tree between the manager's read of the record and its write. The write
     * looks again and finds the entity where it went; the split does not wait for the manager.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteWhoseEntityMovedUnderItLooksAgain(Write write) {
        var set = new Movers().set(Movers.Way.ADAPTIVE_SPLIT);
        var manager = set.manager();
        var once = new AtomicBoolean();
        set.probe().accept(new MoveProbe() {
            @Override
            public void recorded() {
                if (once.compareAndSet(false, true)) {
                    elsewhere(set.move());
                }
            }
        });

        write(write, manager, set.indexes());

        assertTrue(once.get(), "the split ran inside the write");
    }

    /**
     * U19: the balancer takes the entity to another tree between the manager's read of the record and its write, and an
     * update of the position would have stayed within its tree. The write looks again.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteWhoseEntityTheBalancerTookLooksAgain(Write write) {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var from = forest.addTree(source);
        forest.addTree(target);
        var manager = new ForestEntityManager<>(forest, ids);
        manager.insertInto(from, E, "content", AT, null);
        var once = new AtomicBoolean();
        forest.probe = new MoveProbe() {
            @Override
            public void recorded() {
                if (once.compareAndSet(false, true)) {
                    elsewhere(() -> balance(source, target, new ForestLoadBalancer<>()));
                }
            }
        };

        write(write, manager, List.of(source, target));

        assertTrue(once.get(), "the balancer ran inside the write");
    }
}
