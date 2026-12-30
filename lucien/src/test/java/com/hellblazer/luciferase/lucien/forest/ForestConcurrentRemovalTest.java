// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A tree removed while a forest or its manager is between two looks at the same record. A removal drops the manager's
 * records and a hierarchy's level entries under no lock their other users hold, so each of those reads a record once.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestConcurrentRemovalTest {

    private static final Point3f AT = new Point3f(100, 100, 100);

    /** An id that can run something between two times one thread looks it up in a map. */
    private static final class HookedId implements EntityID {
        private final AtomicInteger lookups = new AtomicInteger();
        private volatile Thread   thread;
        private volatile Runnable beforeTheSecondLookup;

        void arm(Runnable then) {
            lookups.set(0);
            beforeTheSecondLookup = then;
            thread = Thread.currentThread();
        }

        @Override
        public int hashCode() {
            if (Thread.currentThread() == thread && lookups.incrementAndGet() == 2) {
                thread = null;
                beforeTheSecondLookup.run();
            }
            return 17;
        }

        @Override
        public boolean equals(Object other) {
            return other == this;
        }

        @Override
        public String toDebugString() {
            return "hooked";
        }

        @Override
        public int compareTo(EntityID other) {
            return toDebugString().compareTo(other.toDebugString());
        }
    }

    /** Remove the tree on another thread, and wait for it. */
    private static <I extends EntityID> void removeElsewhere(Forest<MortonKey, I, String> forest, String treeId) {
        var removal = new Thread(() -> forest.removeTree(treeId), "removal");
        removal.start();
        try {
            removal.join(10_000);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        assertFalse(removal.isAlive(), "the removal does not wait for the insert");
    }

    @Test
    void anInsertOfATrackedIdOutlivesTheRemovalOfItsTree() {
        var forest = new Forest<MortonKey, HookedId, String>();
        var treeId = forest.addTree(new Octree<HookedId, String>(HookedId::new, 10, (byte) 20));
        var manager = new ForestEntityManager<>(forest, HookedId::new);
        var id = new HookedId();
        assertEquals(treeId, manager.insert(id, "content", AT, null));
        id.arm(() -> removeElsewhere(forest, treeId));

        assertNull(manager.insert(id, "content", AT, null), "it was tracked when it was looked up");
    }

    @Test
    void anInsertByNameOfATrackedIdOutlivesTheRemovalOfItsTree() {
        var forest = new Forest<MortonKey, HookedId, String>();
        var treeId = forest.addTree(new Octree<HookedId, String>(HookedId::new, 10, (byte) 20));
        var manager = new ForestEntityManager<>(forest, HookedId::new);
        var id = new HookedId();
        assertEquals(treeId, manager.insertInto(treeId, id, "content", AT, null));
        id.arm(() -> removeElsewhere(forest, treeId));

        assertNull(manager.insertInto(treeId, id, "content", AT, null), "it was tracked when it was looked up");
    }

    /** The tree is published before its level lists it, so it can be gone by then. */
    @Test
    void aTreeRemovedWhileItIsAddedToAHierarchyIsNotListed() {
        var ids = new SequentialLongIDGenerator();
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(ids);
        var armed = new AtomicBoolean(true);
        var index = new Octree<LongEntityID, String>(ids, 10, (byte) 20) {
            @Override
            public int entityCount() {
                // addTree asks this once the tree can be seen
                if (armed.getAndSet(false)) {
                    forest.getAllTrees()
                          .stream()
                          .filter(tree -> tree.getSpatialIndex() == this)
                          .forEach(tree -> forest.removeTree(tree.getTreeId()));
                }
                return super.entityCount();
            }
        };

        forest.addTree(index, Movers.level(0));

        assertFalse(armed.get(), "the tree was removed while it was added");
        assertEquals(0, forest.getTreeCount());
        assertEquals(0, forest.getHierarchyStatistics().levelStats.getFirst().treeCount, "the level lists no tree");
    }

    /** A move within a tree of an entity density tracking does not count records nothing. */
    @Test
    void aMoveWithinATreeDoesNotTrackAnEntityThatIsNotCounted() {
        var ids = new SequentialLongIDGenerator();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(),
                                                                        AdaptiveForest.AdaptationConfig.builder()
                                                                                                       .build(),
                                                                        ids);
        try {
            var treeId = forest.addTree(new Octree<>(ids, 10, (byte) 20));
            var id = new LongEntityID(1);

            forest.trackEntityMovement(treeId, treeId, id, AT);

            assertNull(forest.trackedPosition(treeId, id));
            assertEquals(0, forest.trackedEntityCount(treeId));
        } finally {
            forest.shutdown();
        }
    }
}
