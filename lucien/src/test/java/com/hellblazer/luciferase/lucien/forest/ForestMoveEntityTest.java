// SPDX-License-Identifier: AGPL-3.0-or-later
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.lucien.forest.Movers.AT;
import static com.hellblazer.luciferase.lucien.forest.Movers.E;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Forest#moveEntity}, the move a caller makes between two trees. That it moves an entity whole and that a query
 * made meanwhile finds it once is pinned with the other movers ({@link Movers}); here, what it refuses and what follows
 * it.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestMoveEntityTest {

    private final SequentialLongIDGenerator ids = new SequentialLongIDGenerator();

    private Octree<LongEntityID, String> index() {
        return new Octree<>(ids, 10, (byte) 20);
    }

    @Test
    void aMoveTheForestCannotMakeChangesNothing() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        source.insert(E, AT, (byte) 10, "content");
        var taken = new LongEntityID(7);
        source.insert(taken, AT, (byte) 10, "one");
        target.insert(taken, AT, (byte) 10, "another");
        var cursor = forest.departures.tail();

        assertFalse(forest.moveEntity(E, from, "no such tree"));
        assertFalse(forest.moveEntity(E, "no such tree", to));
        assertFalse(forest.moveEntity(E, from, from), "one tree");
        assertFalse(forest.moveEntity(E, to, from), "the source does not hold it");
        assertFalse(forest.moveEntity(taken, from, to), "the destination holds the ID");

        assertTrue(source.containsEntity(E));
        assertEquals("one", source.getEntity(taken));
        assertEquals("another", target.getEntity(taken));
        assertEquals(cursor, forest.departures.tail(), "nothing is noted");
    }

    /**
     * Another writer takes the entity out of its source after a mover has decided to move it and before the copy has read
     * it: nothing is copied, so no tree is given an entity with no content.
     */
    @ParameterizedTest
    @EnumSource(Movers.Way.class)
    void anEntityRemovedBeforeItIsReadIsNotCopied(Movers.Way way) {
        var movers = new Movers().removingAsItIsCopied();
        var move = movers.set(way);
        movers.arm();

        move.move().run();

        assertTrue(movers.removed(), way + ": the removal happened");
        assertEquals(List.of(), move.indexes().stream().filter(index -> index.containsEntity(E)).toList(),
                     way + ": no tree holds it");
    }

    /** The same, with the removal as soon as the move has read where the entity is. */
    @Test
    void aRemovalAfterThePositionIsReadRefusesTheMove() {
        var armed = new AtomicBoolean();
        var source = new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            @Override
            public Point3f getEntityPosition(LongEntityID id) {
                var position = super.getEntityPosition(id);
                if (id.equals(E) && armed.getAndSet(false)) {
                    assertTrue(removeEntity(E), "removed");
                }
                return position;
            }
        };
        var target = index();
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        source.insert(E, AT, (byte) 10, "content");
        var cursor = forest.departures.tail();
        armed.set(true);

        assertFalse(forest.moveEntity(E, from, to));

        assertFalse(armed.get(), "the removal happened");
        assertFalse(target.containsEntity(E), "nothing is copied");
        assertEquals(cursor, forest.departures.tail(), "nothing is noted");
    }

    /** A destination that fails to say the box of what it has just taken: the move is noted all the same. */
    @Test
    void aMoveIsNotedThoughTheDestinationCannotSayTheBoxOfWhatItTook() {
        var source = index();
        var target = new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            @Override
            public EntityBounds getEntityBounds(LongEntityID id) {
                throw new IllegalStateException("no box");
            }
        };
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        var manager = new ForestEntityManager<>(forest, ids, Movers.to(from));
        manager.insertInto(from, E, "content", AT, null);

        assertTrue(forest.moveEntity(E, from, to));

        assertEquals(to, manager.getEntityLocation(E).getTreeId(), "the manager follows the noted move");
        assertFalse(source.containsEntity(E));
    }

    /** A tree can be moved into as soon as it can be seen: an adaptive forest counts what arrives from then on. */
    @Test
    void anEntityMovedIntoATreeBeingAddedIsCounted() {
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ids);
        var source = index();
        var from = forest.addTree(source);
        source.insert(E, AT, (byte) 10, "content");
        forest.trackEntityInsertion(from, E, AT);
        var moved = new AtomicBoolean();
        var target = new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            /** Read as the forest counts what the tree it has just published holds. */
            @Override
            public int entityCount() {
                for (var tree : forest.getAllTrees()) {
                    if (tree.getSpatialIndex() == this && moved.compareAndSet(false, true)) {
                        assertTrue(forest.moveEntity(E, from, tree.getTreeId()), "moved");
                    }
                }
                return super.entityCount();
            }
        };

        var to = forest.addTree(target);

        assertTrue(moved.get(), "the move ran while the tree was being added");
        assertEquals(1, forest.trackedEntityCount(to), "counted where it went");
        assertEquals(0, forest.trackedEntityCount(from), "not where it was");
    }

    /** A tree can be moved into as soon as it can be seen: its level lists it by then. */
    @Test
    void anEntityMovedIntoATreeBeingAddedIsFoundByALevelQuery() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        var source = index();
        var from = forest.addTree(source);
        source.insert(E, AT, (byte) 10, "content");
        var found = new ArrayList<List<LongEntityID>>();
        var moved = new AtomicBoolean();
        var target = new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            /** Read as the forest counts what the tree it has just published holds. */
            @Override
            public int entityCount() {
                for (var tree : forest.getAllTrees()) {
                    if (tree.getSpatialIndex() == this && moved.compareAndSet(false, true)) {
                        assertTrue(forest.moveEntity(E, from, tree.getTreeId()), "moved");
                        found.add(forest.hierarchicalKNN(AT, 1));
                        found.add(forest.hierarchicalQuery(AT, 5, HierarchicalForest.QueryMode.ALL_LEVELS));
                    }
                }
                return super.entityCount();
            }
        };

        forest.addTree(target);

        assertEquals(List.of(List.of(E), List.of(E)), found);
    }

    /**
     * The destination is removed while the move waits for it: a second forest still holds the index, so it takes writes,
     * and only the move's own look at the forest's trees keeps a copy out of the removed one.
     */
    @Test
    void aDestinationRemovedWhileTheMoveWaitsTakesNoCopy() throws Exception {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        new Forest<MortonKey, LongEntityID, String>().addTree(target);
        source.insert(E, AT, (byte) 10, "content");
        var moved = new AtomicReference<Boolean>();
        var cursor = forest.departures.tail();
        var gate = ForestLockFixture.gate(target).writeLock();
        Thread mover;
        gate.lock();
        try {
            mover = MidMove.start("mover", () -> moved.set(forest.moveEntity(E, from, to)));
            MidMove.awaitQueued(mover);
            assertTrue(forest.removeTree(to), "removed while the move waits");
        } finally {
            gate.unlock();
        }
        MidMove.finish(mover);

        assertEquals(Boolean.FALSE, moved.get());
        assertTrue(source.containsEntity(E));
        assertFalse(target.containsEntity(E), "no copy in the removed tree");
        assertEquals(cursor, forest.departures.tail(), "nothing is noted");
    }

    @Test
    void aSplitTreeTakesNoMove() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        source.insert(E, AT, (byte) 10, "content");
        TreeGates.split(target, "it has been split");

        assertFalse(forest.moveEntity(E, from, to));

        assertTrue(source.containsEntity(E));
        assertFalse(target.containsEntity(E));
    }

    /** A thread inside a write to a tree must not wait for one, so the move is refused there. */
    @Test
    void aMoveFromInsideAWriteIsRefused() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var other = index();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        forest.addTree(other);
        source.insert(E, AT, (byte) 10, "content");
        var inside = new AtomicReference<Boolean>();
        other.getEntityManager()
             .addChangeListener(id -> inside.compareAndSet(null, forest.moveEntity(E, from, to)));

        other.insert(new LongEntityID(8), AT, (byte) 10, "written");

        assertEquals(Boolean.FALSE, inside.get());
        assertTrue(source.containsEntity(E));
        assertFalse(target.containsEntity(E));
    }

    @Test
    void theDestinationGrowsToHoldWhatItTakes() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        source.insert(E, AT, (byte) 10, "content", new EntityBounds(AT, new Point3f(600, 110, 110)));

        assertTrue(forest.moveEntity(E, from, to));

        var bounds = forest.getTree(to).getGlobalBounds();
        assertTrue(bounds.getMaxX() >= 600, "the far end of its box: " + bounds);
        assertEquals(List.of(E), forest.findEntitiesInRegion(new Spatial.Cube(598, 99, 99, 4)));
    }

    /** Every forest that holds both trees grows the bounds of the one the entity went to. */
    @Test
    void anotherForestOfTheTreesGrowsItsBoundsToo() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var other = new Forest<MortonKey, LongEntityID, String>();
        var source = index();
        var target = index();
        var from = forest.addTree(source);
        var to = forest.addTree(target);
        other.addTree(source);
        var seen = other.addTree(target);
        source.insert(E, AT, (byte) 10, "content", new EntityBounds(AT, new Point3f(600, 110, 110)));

        assertTrue(forest.moveEntity(E, from, to));

        var bounds = other.getTree(seen).getGlobalBounds();
        assertTrue(bounds != null && bounds.getMaxX() >= 600, "the far end of its box: " + bounds);
    }

    /**
     * The same for every mover, those that copy a whole tree included: each index is in a second forest from the time it
     * is made, the ones a split makes too.
     */
    @ParameterizedTest
    @MethodSource("moversWithAndWithoutABox")
    void anotherForestGrowsItsBoundsAfterAnyMover(Movers.Way way, boolean boxed) {
        var other = new Forest<MortonKey, LongEntityID, String>();
        var move = new Movers(10, other::addTree).set(way);
        if (boxed) {
            move.source().getEntityManager().setEntityBounds(E, new EntityBounds(AT, new Point3f(600, 110, 110)));
        }

        move.move().run();

        var destination = move.destination();
        var seen = other.getAllTrees().stream().filter(tree -> tree.getSpatialIndex() == destination).findFirst();
        var expected = boxed ? destination.getEntityBounds(E) : new EntityBounds(move.arrives(), move.arrives());
        var bounds = seen.orElseThrow().getGlobalBounds();
        assertTrue(bounds != null && covers(bounds, expected), "holds " + expected + ": " + bounds);
        assertTrue(other.routeQuery(expected).anyMatch(tree -> tree == seen.get()), "a query of it is routed there");
    }

    static Stream<Arguments> moversWithAndWithoutABox() {
        return Arrays.stream(Movers.Way.values())
                     .flatMap(way -> Stream.of(Arguments.of(way, false), Arguments.of(way, true)));
    }

    private static boolean covers(EntityBounds outer, EntityBounds inner) {
        return outer.getMinX() <= inner.getMinX() && outer.getMinY() <= inner.getMinY()
        && outer.getMinZ() <= inner.getMinZ() && outer.getMaxX() >= inner.getMaxX()
        && outer.getMaxY() >= inner.getMaxY() && outer.getMaxZ() >= inner.getMaxZ();
    }

    @Test
    void aRemovalThroughAManagerLowersItsLevelsCount() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        var source = index();
        var from = forest.addTree(source, Movers.level(0));
        forest.getTree(from).expandGlobalBounds(new EntityBounds(AT, AT));
        var manager = new ForestEntityManager<>(forest, ids, Movers.to(from));
        manager.insertInto(from, E, "content", AT, null);
        forest.insertAtLevel(E, "content", AT, 0, null);
        assertEquals(1, forest.getHierarchyStatistics().levelStats.get(0).entityCount);

        assertTrue(manager.remove(E));

        assertEquals(0, forest.getHierarchyStatistics().levelStats.get(0).entityCount);
        assertEquals(-1, forest.getEntityLevel(E));
    }

    @Test
    void theLevelsFollowAMoveAcrossThem() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        var source = index();
        var target = index();
        var from = forest.addTree(source, Movers.level(0));
        var to = forest.addTree(target, Movers.level(1));
        forest.getTree(from).expandGlobalBounds(new EntityBounds(AT, AT));
        forest.insertAtLevel(E, "content", AT, 0, null);

        assertTrue(forest.moveEntity(E, from, to));

        var levels = forest.getHierarchyStatistics().levelStats;
        assertEquals(List.of(0, 1), List.of(levels.get(0).entityCount, levels.get(1).entityCount));
    }
}
