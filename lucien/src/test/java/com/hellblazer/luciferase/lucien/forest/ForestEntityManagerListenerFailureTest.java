// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An index finishes a write whose change listener fails and then throws, so an insert that threw may have stored the
 * entity. {@link ForestEntityManager} tracks an entity where the index holds it, and moves it between trees without a
 * moment in which neither holds it.
 */
@Timeout(60)
class ForestEntityManagerListenerFailureTest {

    private static final Point3f AT    = new Point3f(100, 100, 100);
    private static final Point3f LATER = new Point3f(200, 200, 200);

    private final SequentialLongIDGenerator idGenerator = new SequentialLongIDGenerator();
    private final LongEntityID              id          = new LongEntityID(1);
    private final AssertionError            failure     = new AssertionError("listener");

    private Forest<MortonKey, LongEntityID, String>              forest;
    private ForestEntityManager<MortonKey, LongEntityID, String> manager;
    private String                                               first;
    private String                                               second;
    /** Where a move asked for next goes; null keeps the entity in its tree. */
    private String                                               migrateTo;

    /** An Octree that takes no insert while {@link #refusing}. */
    private final class RefusingOctree extends Octree<LongEntityID, String> {
        private boolean refusing;
        /** Takes the insert and then throws, as an index that fails after it has written. */
        private boolean failingAfter;

        private RefusingOctree() {
            super(idGenerator);
        }

        @Override
        public void insert(LongEntityID entityId, Point3f position, byte level, String content, EntityBounds bounds) {
            if (refusing) {
                throw new IllegalStateException("refused " + entityId);
            }
            super.insert(entityId, position, level, content, bounds);
            if (failingAfter) {
                throw new IllegalStateException("failed after " + entityId);
            }
        }
    }

    @BeforeEach
    void setUp() {
        forest = new Forest<>(ForestConfig.defaultConfig());
        manager = new ForestEntityManager<>(forest, idGenerator, new ForestEntityManager.RoundRobinStrategy<>() {
            @Override
            public String shouldMigrate(LongEntityID entityId, String currentTree, Point3f newPosition,
                                        Forest<MortonKey, LongEntityID, String> in) {
                return migrateTo;
            }
        });
        first = forest.addTree(new Octree<>(idGenerator), metadata("a"));
        second = forest.addTree(new RefusingOctree(), metadata("b"));
    }

    @Test
    void anInsertWhoseListenerThrowsIsTracked() {
        failOn(first);

        assertSame(failure, assertThrows(AssertionError.class, () -> manager.insertInto(first, id, "a", AT, null)));

        assertHeldAndTrackedIn(first, AT);
        assertNull(manager.insertInto(second, id, "again", AT, null), "it is there already");
    }

    @Test
    void anInsertTheStrategyPlacesIsTrackedWhenItsListenerThrows() {
        failOn(first);

        assertSame(failure, assertThrows(AssertionError.class, () -> manager.insert(id, "a", AT, null)));

        assertHeldAndTrackedIn(first, AT);
    }

    @Test
    void anUpdateWhoseListenerThrowsRecordsTheNewPosition() {
        manager.insertInto(first, id, "a", AT, null);
        failOn(first);

        assertSame(failure, assertThrows(AssertionError.class, () -> manager.updatePosition(id, LATER)));

        assertHeldAndTrackedIn(first, LATER);
    }

    @Test
    void aMigrationWhoseTargetListenerThrowsLeavesTheEntityInTheTargetAlone() {
        manager.insertInto(first, id, "a", AT, null);
        failOn(second);
        migrateTo = second;

        assertSame(failure, assertThrows(AssertionError.class, () -> manager.updatePosition(id, LATER)));

        assertHeldAndTrackedIn(second, LATER);
    }

    @Test
    void aMigrationWhoseSourceListenerThrowsDoesNotLoseTheEntity() {
        manager.insertInto(first, id, "a", AT, null);
        failOn(first);
        migrateTo = second;

        assertSame(failure, assertThrows(AssertionError.class, () -> manager.updatePosition(id, LATER)));

        assertHeldAndTrackedIn(second, LATER);
    }

    @Test
    void aMigrationTheTargetRefusesLeavesTheEntityWhereItWas() {
        manager.insertInto(first, id, "a", AT, null);
        ((RefusingOctree) forest.getTree(second).getSpatialIndex()).refusing = true;
        migrateTo = second;

        assertThrows(IllegalStateException.class, () -> manager.updatePosition(id, LATER));

        assertHeldAndTrackedIn(first, AT);
    }

    @Test
    void anInsertOfAnIdTheIndexAlreadyHoldsChangesNothing() {
        var index = forest.getTree(first).getSpatialIndex();
        index.insert(id, AT, (byte) 10, "direct");
        var locations = index.getEntityLocations(id);

        assertNull(manager.insertInto(first, id, "mine", LATER, null));

        assertEquals("direct", index.getEntity(id));
        assertEquals(AT, index.getEntityPosition(id));
        assertEquals(locations, index.getEntityLocations(id));
        assertFalse(manager.containsEntity(id));
        assertFalse(manager.remove(id), "not this manager's to remove");
        assertEquals("direct", index.getEntity(id));
    }

    /** An insert would keep the target's content, and the move would then drop the source: it is not made. */
    @Test
    void aMigrationToATreeThatHoldsTheIdAlreadyIsRefused() {
        manager.insertInto(first, id, "a", AT, null);
        var target = forest.getTree(second).getSpatialIndex();
        target.insert(id, LATER, (byte) 0, "another", null);
        migrateTo = second;

        assertThrows(IllegalStateException.class, () -> manager.updatePosition(id, LATER));

        assertEquals("a", forest.getTree(first).getSpatialIndex().getEntity(id));
        assertEquals(AT, forest.getTree(first).getSpatialIndex().getEntityPosition(id));
        assertEquals("another", target.getEntity(id));
        assertEquals(first, manager.getEntityLocation(id).getTreeId());
        assertEquals(AT, manager.getEntityPosition(id));
    }

    private static TreeMetadata metadata(String name) {
        return TreeMetadata.builder().name(name).treeType(TreeMetadata.TreeType.OCTREE).build();
    }

    private void failOn(String treeId) {
        forest.getTree(treeId).getSpatialIndex().getEntityManager().addChangeListener(changed -> {
            if (id.equals(changed)) {
                throw failure;
            }
        });
    }

    private void assertHeldAndTrackedIn(String treeId, Point3f at) {
        var holders = forest.getAllTrees()
                            .stream()
                            .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                            .map(TreeNode::getTreeId)
                            .toList();
        assertEquals(List.of(treeId), holders, "the trees holding it");
        assertNotNull(manager.getEntityLocation(id), "tracked");
        assertEquals(treeId, manager.getEntityLocation(id).getTreeId());
        assertEquals(at, manager.getEntityPosition(id));
        assertEquals(at, forest.getTree(treeId).getSpatialIndex().getEntityPosition(id));
    }

    /** A record whose tree no longer holds the entity is dropped; nothing without content is filed in its place. */
    @Test
    void aMoveOfAnEntityItsTreeNoLongerHoldsDropsTheRecord() {
        manager.insertInto(first, id, "a", AT, null);
        forest.getTree(first).getSpatialIndex().removeEntity(id);
        migrateTo = second;

        assertFalse(manager.updatePosition(id, AT));

        assertFalse(forest.getTree(second).getSpatialIndex().containsEntity(id));
        assertNull(manager.getEntityLocation(id));
    }

    /** One instance thrown by both trees: the second of them must not fail as suppressing itself. */
    @Test
    void aMigrationWhoseTreesThrowTheSameFailureThrowsIt() {
        manager.insertInto(first, id, "a", AT, null);
        failOn(first);
        failOn(second);
        migrateTo = second;

        assertSame(failure, assertThrows(AssertionError.class, () -> manager.updatePosition(id, AT)));

        assertHeldAndTrackedIn(second, AT);
    }

    /** The write throws, and so does the listener it told: the first is thrown and carries the second. */
    @Test
    void aMigrationThatFailsAfterAListenerDidCarriesBothFailures() {
        manager.insertInto(first, id, "a", AT, null);
        failOn(second);
        ((RefusingOctree) forest.getTree(second).getSpatialIndex()).failingAfter = true;
        migrateTo = second;

        var thrown = assertThrows(IllegalStateException.class, () -> manager.updatePosition(id, AT));

        assertEquals(List.of(failure), java.util.Arrays.asList(thrown.getSuppressed()));
    }

    /** Within a tree as between two: a record of an entity the tree no longer holds is dropped. */
    @Test
    void anUpdateOfAnEntityItsTreeNoLongerHoldsDropsTheRecord() {
        manager.insertInto(first, id, "a", AT, null);
        forest.getTree(first).getSpatialIndex().removeEntity(id);

        assertFalse(manager.updatePosition(id, LATER));

        assertNull(manager.getEntityLocation(id));
    }

    /** Each clears the trees and then tells the other to forget: neither may do that holding its own lock. */
    @Test
    void twoManagersClearingAtOnceBothFinish() throws InterruptedException {
        var other = new ForestEntityManager<>(forest, idGenerator, new ForestEntityManager.RoundRobinStrategy<>());
        var start = new java.util.concurrent.CyclicBarrier(2);
        var clearers = java.util.stream.Stream.of(manager, other).map(clearer -> new Thread(() -> {
            try {
                for (int i = 0; i < 500; i++) {
                    start.await();
                    clearer.clear();
                }
            } catch (InterruptedException | java.util.concurrent.BrokenBarrierException e) {
                Thread.currentThread().interrupt();
            }
        })).toList();
        clearers.forEach(thread -> thread.setDaemon(true));
        clearers.forEach(Thread::start);
        for (var thread : clearers) {
            thread.join(java.time.Duration.ofSeconds(60).toMillis());
        }

        // Nothing is read from a manager unless both are done: a deadlocked one would hang the test here
        assertTrue(clearers.stream().noneMatch(Thread::isAlive), "both finished");
    }
}
