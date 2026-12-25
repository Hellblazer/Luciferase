/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a write is refused: by an index that two forests hold, by the index of a split tree, and by a call made while the
 * thread holds the gate of any tree, of this forest or another.
 */
class ForestRefusalLockTest extends ForestLockFixture {

    private static final Point3f INSIDE = new Point3f(50, 50, 50);

    // ----- one index held by two forests -----

    @Test
    void anIndexHeldByTwoForestsTakesWritesUntilBothHaveLetItGo() {
        var shared = new Octree<LongEntityID, String>(idGenerator);
        var a = new Other();
        var b = new Other();
        var inA = a.forest.addTree(shared);
        var inB = b.forest.addTree(shared);

        assertTrue(a.forest.removeTree(inA));

        assertEquals(inB, b.manager.insert(idGenerator.generateID(), "m", INSIDE, null));
        shared.insert(idGenerator.generateID(), INSIDE, (byte) 10, "direct");

        assertTrue(b.forest.removeTree(inB));

        assertThrows(IllegalStateException.class,
                     () -> shared.insert(idGenerator.generateID(), INSIDE, (byte) 10, "late"));
        assertNull(b.manager.insert(idGenerator.generateID(), "m", INSIDE, null), "no tree to take it");
    }

    @Test
    void anIndexAnotherForestHoldsStaysWritableWhenAManagerMovesItsEntitiesAway() {
        create(10000, 1, false, false);
        var keeps = root("k", 0, 0, 0, 1024);
        var shared = new Octree<LongEntityID, String>(idGenerator);
        var leaving = forest.addTree(shared);
        var b = new Other();
        b.forest.addTree(shared);
        dynamic();

        assertTrue(dynamic.removeTree(leaving, keeps));

        shared.insert(idGenerator.generateID(), INSIDE, (byte) 10, "direct");
    }

    // ----- a split tree -----

    @Test
    void aDirectWriteThatWaitedThroughASplitThrows() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        var index = index(r);
        var id = idGenerator.generateID();
        var write = during(() -> {
            index.insert(id, new Point3f(100, 100, 100), (byte) 10, "direct");
            return true;
        });

        analyse();

        var thrown = assertThrows(AssertionError.class, () -> finished(write));
        assertInstanceOf(ExecutionException.class, thrown.getCause());
        var cause = thrown.getCause().getCause();
        assertInstanceOf(IllegalStateException.class, cause);
        assertTrue(cause.getMessage().contains("takes no writes while its tree is split"), cause.getMessage());
        assertTrue(holders(id).isEmpty(), "not written anywhere");
        assertThrows(IllegalStateException.class,
                     () -> index.insert(id, new Point3f(100, 100, 100), (byte) 10, "direct"));
        assertNotNull(manager.insertInto(r, id, "m", new Point3f(100, 100, 100), null));
        assertHeldOnceInALeaf(id);
    }

    @Test
    void aSplitParentTakesWritesAgainOnceItsChildrenHaveMergedBack() {
        var r = splitAndThinned();
        var index = index(r);
        var id = idGenerator.generateID();
        assertThrows(IllegalStateException.class,
                     () -> index.insert(id, new Point3f(100, 100, 100), (byte) 10, "direct"));

        analyse();

        assertFalse(forest.getTree(r).isSubdivided(), "merged back");
        index.insert(id, new Point3f(100, 100, 100), (byte) 10, "direct");
    }

    @Test
    void aTreeWhoseChildrenHaveAllBeenRemovedTakesABalancerMove() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var other = root("o", 4096, 0, 0, 1024);
        eight(r);
        var moving = put(other, 4200, 100, 100);
        analyse();
        assertTrue(forest.getTree(r).isSubdivided(), "split");
        for (var child : Set.copyOf(forest.getTree(r).getChildTreeIds())) {
            assertTrue(forest.removeTree(child));
        }
        assertFalse(forest.getTree(r).isSubdivided(), "a leaf again");
        var from = index(other);
        var to = index(r);

        balance(moving, Map.of(0, from, 1, to));

        assertTrue(to.containsEntity(moving), "moved into the former parent");
        assertFalse(from.containsEntity(moving));
    }

    /** A record can name a split tree only when its entity was taken out of the index behind the manager's back. */
    @Test
    void removingAnEntityASplitTreeNoLongerHoldsReturnsFalseAndDropsTheRecord() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var id = eight(r).get(0);
        assertTrue(index(r).removeEntity(id));
        analyse();
        assertTrue(forest.getTree(r).isSubdivided(), "split");

        assertFalse(manager.remove(id));

        assertNull(manager.getEntityLocation(id));
    }

    @Test
    void aRemovalASplitTreeRefusesReturnsFalseAndKeepsTheRecord() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var id = eight(r).get(0);
        var parent = index(r);
        assertTrue(parent.removeEntity(id));
        analyse();
        holding(gate(parent).writeLock(), () -> parent.insert(id, INSIDE, (byte) 10, "left behind"));

        assertFalse(manager.remove(id));

        assertNotNull(manager.getEntityLocation(id));
        assertTrue(parent.containsEntity(id));
    }

    @Test
    void clearTakesWhatASplitTreeStillHolds() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        analyse();
        var parent = index(r);
        assertTrue(forest.getTree(r).isSubdivided(), "split");
        // Only the holder of the gate can put anything into a split tree
        holding(gate(parent).writeLock(),
                () -> parent.insert(idGenerator.generateID(), INSIDE, (byte) 10, "left behind"));

        manager.clear();

        forest.getAllTrees().forEach(tree -> assertEquals(0, tree.getSpatialIndex().entityCount(), tree.getTreeId()));
    }

    @Test
    void clearWaitsForTheHoldersOfASplitTreeThatStillHoldsSomething() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        eight(r);
        analyse();
        var parent = index(r);
        holding(gate(parent).writeLock(),
                () -> parent.insert(idGenerator.generateID(), INSIDE, (byte) 10, "left behind"));
        var busy = gate(parent).readLock();
        FutureTask<Boolean> clear;
        busy.lock();
        try {
            // returns only once that thread has finished or is parked, so it must not spin
            clear = elsewhere(() -> {
                manager.clear();
                return true;
            });
            assertFalse(clear.isDone(), "it waits for the holder");
        } finally {
            busy.unlock();
        }

        finished(clear);

        assertEquals(0, parent.entityCount());
    }

    @Test
    void clearEmptiesAForestWithASplitTree() {
        create(5, 1, true, false);
        var r = root("r", 0, 0, 0, 1024);
        var ids = eight(r);
        analyse();
        assertTrue(forest.getTree(r).isSubdivided(), "split");

        manager.clear();

        ids.forEach(id -> assertTrue(holders(id).isEmpty()));
    }

    // ----- a thread that holds a gate does not wait for another, whichever forest it belongs to -----

    @Test
    void aManagerInsertMadeWhileHoldingAnotherForestsGateIsRefused() {
        var a = new Other();
        var b = new Other();
        var mine = a.tree();
        var theirs = b.tree();
        for (var hold : new Lock[] { gate(mine).readLock(), gate(mine).writeLock() }) {
            var busy = gate(theirs).writeLock();
            busy.lock();
            try {
                var insert = elsewhere(() -> holding(hold, () -> {
                    b.manager.insert(idGenerator.generateID(), "m", INSIDE, null);
                }));
                assertRefused(insert);
            } finally {
                busy.unlock();
            }
        }
    }

    @Test
    void twoThreadsEachHoldingOneForestsGateDoNotDeadlock() {
        var a = new Other();
        var b = new Other();
        var first = a.tree();
        var second = b.tree();
        var bothHold = new CountDownLatch(2);
        var one = new FutureTask<>(() -> holding(gate(first).writeLock(), () -> {
            bothHold.countDown();
            await(bothHold);
            b.manager.insert(idGenerator.generateID(), "m", INSIDE, null);
        }), true);
        var two = new FutureTask<>(() -> holding(gate(second).writeLock(), () -> {
            bothHold.countDown();
            await(bothHold);
            a.manager.insert(idGenerator.generateID(), "m", INSIDE, null);
        }), true);
        for (var task : new FutureTask<?>[] { one, two }) {
            var thread = new Thread(task);
            thread.setDaemon(true);
            thread.start();
        }

        // whichever asks first is refused while the other still holds its gate; the other may then get in
        var refused = 0;
        for (var task : new FutureTask<?>[] { one, two }) {
            try {
                finished(task);
            } catch (AssertionError e) {
                assertInstanceOf(ExecutionException.class, e.getCause(), "it must not hang");
                refused++;
            }
        }
        assertTrue(refused > 0, "one of them could not have the other's tree");
    }

    @Test
    void aRemovalMadeWhileHoldingAnotherForestsGateDoesNotWait() {
        var a = new Other();
        var b = new Other();
        var mine = a.tree();
        var theirs = b.tree();
        var id = b.forest.getAllTrees().getFirst().getTreeId();
        var busy = gate(theirs).readLock();
        busy.lock();
        try {
            var removal = elsewhere(() -> {
                var lock = gate(mine).readLock();
                lock.lock();
                try {
                    return b.forest.removeTree(id);
                } finally {
                    lock.unlock();
                }
            });

            assertTrue(removal.isDone(), "it does not wait");
            assertEquals(Boolean.FALSE, finished(removal));
        } finally {
            busy.unlock();
        }
    }

    @Test
    void aThreadThatHasLetItsGatesGoWaitsAgain() {
        var a = new Other();
        var b = new Other();
        var mine = a.tree();
        var theirs = b.tree();
        var busy = gate(theirs).writeLock();
        FutureTask<String> insert;
        busy.lock();
        try {
            insert = elsewhere(() -> {
                // every way of taking a gate, and letting it go
                mine.insert(idGenerator.generateID(), INSIDE, (byte) 10, "direct");
                holding(gate(mine).readLock(), () -> {
                });
                holding(gate(mine).writeLock(), () -> {
                });
                var read = gate(mine).readLock();
                assertTrue(read.tryLock());
                read.unlock();
                var write = gate(mine).writeLock();
                write.lockInterruptibly();
                write.unlock();
                assertNotNull(a.manager.insert(idGenerator.generateID(), "m", INSIDE, null));
                return b.manager.insert(idGenerator.generateID(), "m", INSIDE, null);
            });

            assertFalse(insert.isDone(), "it waits for the other forest's tree");
        } finally {
            busy.unlock();
        }
        assertNotNull(finished(insert));
    }

    // ----- the bound on trees that have gone -----

    @Test
    void aStrategyThatNamesAnotherMissingTreeEachTimeIsRefusedAfterEight() {
        create(100, 1, false, false);
        root("r", 0, 0, 0, 1024);
        var asked = new AtomicInteger();
        choose = () -> "gone-" + asked.incrementAndGet();

        assertNull(manager.insert(idGenerator.generateID(), "m", INSIDE, null));

        assertEquals(9, asked.get(), "eight trees looked past, and the ninth refused");
    }

    // ----- fixtures -----

    /** A forest of its own, with a manager. */
    private final class Other {
        final Forest<MortonKey, LongEntityID, String>              forest  = new Forest<>(ForestConfig.defaultConfig());
        final ForestEntityManager<MortonKey, LongEntityID, String> manager = new ForestEntityManager<>(forest,
                                                                                                       idGenerator);

        Octree<LongEntityID, String> tree() {
            var index = new Octree<LongEntityID, String>(idGenerator);
            forest.addTree(index);
            return index;
        }
    }

    private AbstractSpatialIndex<MortonKey, LongEntityID, String> index(String treeId) {
        return forest.getTree(treeId).getSpatialIndex();
    }

    private void balance(LongEntityID id, Map<Integer, SpatialIndex<MortonKey, LongEntityID, String>> trees) {
        new ForestLoadBalancer<MortonKey, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(id), 0.5), trees,
        (entity, point) -> point.set(trees.get(0).getEntityPosition(entity)), () -> {
        });
    }

    private static boolean holding(Lock lock, Runnable work) {
        lock.lock();
        try {
            work.run();
            return true;
        } finally {
            lock.unlock();
        }
    }

    private static void assertRefused(FutureTask<?> task) {
        var thrown = assertThrows(AssertionError.class, () -> finished(task));
        assertInstanceOf(ExecutionException.class, thrown.getCause(), "it must not hang");
        assertInstanceOf(IllegalStateException.class, thrown.getCause().getCause());
    }
}
