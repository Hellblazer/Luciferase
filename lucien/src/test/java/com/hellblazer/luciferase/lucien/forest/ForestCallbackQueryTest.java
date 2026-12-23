// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.visitor.TraversalStrategy;
import com.hellblazer.luciferase.lucien.visitor.TreeVisitor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A traversal visitor runs under its index's read lock. It may query the forest the index is a tree of, whatever writers
 * and moves are waiting; and moves and queries of a busy forest each get their turn.
 *
 * @author hal.hildebrand
 */
@Timeout(90)
class ForestCallbackQueryTest {

    private static final Point3f       A          = new Point3f(100, 100, 100);
    private static final Point3f       B          = new Point3f(300, 300, 300);
    private static final Spatial.Cube  EVERYWHERE = new Spatial.Cube(0, 0, 0, 1000);
    private static final LongEntityID  FIRST      = new LongEntityID(1);
    private static final LongEntityID  SECOND     = new LongEntityID(2);

    @Test
    void aVisitorQueriesTheForestWhileAMoveOutOfItsTreeWaits() throws Exception {
        var two = new Two();
        var found = new AtomicReference<List<LongEntityID>>();
        var mover = new AtomicReference<Thread>();
        var reader = MidMove.start("visitor", () -> visit(two.a, () -> {
            mover.set(MidMove.start("mover", () -> two.manager.updatePosition(FIRST, B)));
            awaitQueued(mover.get());
            found.set(two.forest.findEntitiesInRegion(EVERYWHERE));
        }));

        MidMove.finish(reader);
        assertNotNull(mover.get(), "the visitor ran");
        MidMove.finish(mover.get());

        assertEquals(1, Collections.frequency(found.get(), FIRST), "the moving entity is in " + found.get());
        assertTrue(two.b.containsEntity(FIRST), "the move happened once the visitor was done");
    }

    @Test
    void aVisitorQueriesTheForestWhileASplitOfItsTreeWaits() throws Exception {
        var forest = AdaptiveForestMoveTest.forest();
        try {
            var index = new MidMove.Hooked();
            AdaptiveForestMoveTest.fill(forest, index, AdaptiveForestMoveTest.root(forest, index));
            var found = new AtomicReference<List<LongEntityID>>();
            var splitter = new AtomicReference<Thread>();
            var reader = MidMove.start("visitor", () -> visit(index, () -> {
                splitter.set(MidMove.start("splitter", forest::checkAndAdapt));
                awaitQueued(splitter.get());
                found.set(forest.findEntitiesInRegion(new Spatial.Cube(0, 0, 0, 2000)));
            }));

            MidMove.finish(reader);
            assertNotNull(splitter.get(), "the visitor ran");
            MidMove.finish(splitter.get());

            assertEquals(30, found.get().size(), "every entity once: " + found.get());
            assertEquals(30, Set.copyOf(found.get()).size());
            assertEquals(0, index.entityCount(), "the split happened once the visitor was done");
        } finally {
            forest.shutdown();
        }
    }

    @Test
    void aVisitorQueriesTheForestInParallelWhileAWriterWaitsForItsTree() throws Exception {
        var two = new Two();
        var queries = new ForestSpatialQueries<>(two.forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                             .withMinTreesForParallel(
                                                                                             1)
                                                                                             .withMinKForParallel(0));
        var found = new AtomicReference<List<LongEntityID>>();
        var writer = new AtomicReference<Thread>();
        var reader = MidMove.start("visitor", () -> visit(two.a, () -> {
            writer.set(MidMove.start("writer", () -> two.a.insert(new LongEntityID(9), A, (byte) 10, "late")));
            awaitQueued(writer.get());
            found.set(queries.findEntitiesWithinDistance(A, 1000));
        }));

        MidMove.finish(reader);
        MidMove.finish(writer.get());

        assertEquals(1, Collections.frequency(found.get(), FIRST));
        assertEquals(1, Collections.frequency(found.get(), SECOND));
        // not in a finally block: the threads of a deadlocked query would hold the shutdown, and the report with it
        queries.shutdown();
    }

    @Test
    void visitorsOfTwoTreesQueryTheForestWhileWritersWaitForBoth() throws Exception {
        var two = new Two();
        var inside = new CountDownLatch(2);
        var writersWaiting = new CountDownLatch(1);
        var foundByA = new AtomicReference<List<LongEntityID>>();
        var foundByB = new AtomicReference<List<LongEntityID>>();
        var readerA = MidMove.start("visitor of a", () -> visit(two.a, () -> {
            inside.countDown();
            await(writersWaiting);
            foundByA.set(two.forest.findEntitiesInRegion(EVERYWHERE));
        }));
        var readerB = MidMove.start("visitor of b", () -> visit(two.b, () -> {
            inside.countDown();
            await(writersWaiting);
            foundByB.set(two.forest.findEntitiesInRegion(EVERYWHERE));
        }));
        await(inside);
        var writerA = MidMove.start("writer of a", () -> two.a.insert(new LongEntityID(8), A, (byte) 10, "late"));
        var writerB = MidMove.start("writer of b", () -> two.b.insert(new LongEntityID(9), B, (byte) 10, "late"));
        awaitQueued(writerA);
        awaitQueued(writerB);
        writersWaiting.countDown();

        MidMove.finish(readerA, readerB, writerA, writerB);

        for (var found : List.of(foundByA.get(), foundByB.get())) {
            assertEquals(1, Collections.frequency(found, FIRST));
            assertEquals(1, Collections.frequency(found, SECOND));
        }
    }

    /** A visitor may not move an entity out of the tree it is visiting: that is refused, not left to hang. */
    @Test
    void aMoveFromAVisitorOfItsOwnTreeIsRefused() throws Exception {
        var two = new Two();
        var thrown = new AtomicReference<Throwable>();
        var reader = MidMove.start("visitor", () -> visit(two.a, () -> {
            try {
                two.manager.updatePosition(FIRST, B);
            } catch (RuntimeException e) {
                thrown.set(e);
            }
        }));

        MidMove.finish(reader);

        assertInstanceOf(IllegalStateException.class, thrown.get());
        assertTrue(two.a.containsEntity(FIRST), "nothing moved");
        assertEquals(List.of(FIRST), two.forest.findEntitiesInRegion(new Spatial.Cube(99, 99, 99, 2)));
    }

    @Test
    void queriesAreAnsweredWhileAnEntityKeepsMoving() throws Exception {
        var two = new Two();
        var stop = new AtomicBoolean();
        var wrong = new ArrayList<List<LongEntityID>>();
        var mover = MidMove.start("mover", () -> {
            for (var i = 0; !stop.get(); i++) {
                two.manager.updatePosition(FIRST, i % 2 == 0 ? B : A);
            }
        });
        var asker = MidMove.start("asker", () -> {
            for (var i = 0; i < 500; i++) {
                var found = two.forest.findEntitiesInRegion(EVERYWHERE);
                if (Collections.frequency(found, FIRST) != 1) {
                    wrong.add(found);
                }
            }
        });
        try {
            MidMove.finish(asker);
        } finally {
            stop.set(true);
        }
        MidMove.finish(mover);
        assertEquals(List.of(), wrong, "queries that did not find the moving entity once");
    }

    @Test
    void anEntityMovesWhileQueriesKeepComing() throws Exception {
        var two = new Two();
        var stop = new AtomicBoolean();
        var started = new CountDownLatch(3);
        var askers = new ArrayList<Thread>();
        for (var t = 0; t < 3; t++) {
            askers.add(MidMove.start("asker " + t, () -> {
                started.countDown();
                while (!stop.get()) {
                    two.forest.findEntitiesInRegion(EVERYWHERE);
                }
            }));
        }
        await(started);
        var mover = MidMove.start("mover", () -> {
            for (var i = 0; i < 500; i++) {
                two.manager.updatePosition(FIRST, i % 2 == 0 ? B : A);
            }
        });
        try {
            MidMove.finish(mover);
        } finally {
            stop.set(true);
        }
        MidMove.finish(askers.toArray(Thread[]::new));
    }

    /** Two trees with one entity each, and a manager that moves an entity to the other tree whenever it is moved. */
    private static final class Two {
        final Forest<MortonKey, LongEntityID, String>              forest = new Forest<>();
        final MidMove.Hooked                                       a      = new MidMove.Hooked();
        final MidMove.Hooked                                       b      = new MidMove.Hooked();
        final ForestEntityManager<MortonKey, LongEntityID, String> manager;

        Two() {
            var aId = forest.addTree(a);
            var bId = forest.addTree(b);
            manager = new ForestEntityManager<>(forest, new SequentialLongIDGenerator(),
                                                new ForestEntityManager.TreeAssignmentStrategy<>() {
                @Override
                public String selectTree(LongEntityID id, Point3f position, EntityBounds bounds,
                                         Forest<MortonKey, LongEntityID, String> trees) {
                    return aId;
                }

                @Override
                public String shouldMigrate(LongEntityID id, String current, Point3f position,
                                            Forest<MortonKey, LongEntityID, String> trees) {
                    return current.equals(aId) ? bId : aId;
                }
            });
            manager.insertInto(aId, FIRST, "first", A, null);
            manager.insertInto(bId, SECOND, "second", B, null);
        }
    }

    /** Run {@code body} once, under the tree's read lock. */
    private static void visit(MidMove.Hooked tree, Runnable body) {
        tree.traverse(new TreeVisitor<MortonKey, LongEntityID, String>() {
            @Override
            public void beginTraversal(int totalNodes, int totalEntities) {
                body.run();
            }

            @Override
            public boolean visitNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                     MortonKey parent) {
                return false;
            }
        }, TraversalStrategy.DEPTH_FIRST);
    }

    /** Wait until the thread is queued for a lock. */
    private static void awaitQueued(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            for (var frame : thread.getStackTrace()) {
                if (frame.getClassName().startsWith("java.util.concurrent.locks.AbstractQueued")
                && thread.getState() != Thread.State.RUNNABLE) {
                    return;
                }
            }
            assertTrue(thread.isAlive() && System.nanoTime() < deadline, thread.getName() + " did not wait for a lock");
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "latch");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
