package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a listener does from inside a write to one tree waits for no lock it need not. A forest query takes the lock of no
 * tree that has nothing to answer it with, and a tree removed there waits for no entity manager. Each case would hang
 * otherwise; the waits here are bounded, so that it fails.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestQueryLockTest {

    private static final Point3f      NEAR_A = new Point3f(100, 100, 100);
    private static final Point3f      NEAR_B = new Point3f(900, 900, 900);
    private static final LongEntityID IN_A   = new LongEntityID(1);
    private static final LongEntityID IN_B   = new LongEntityID(2);
    private static final LongEntityID NEW_A  = new LongEntityID(11);
    private static final LongEntityID NEW_B  = new LongEntityID(12);

    /** The queries that skip a tree with no position in their reach. */
    enum Query {
        REGION, HIERARCHICAL, HIERARCHICAL_NEAREST
    }

    private static List<LongEntityID> ask(Query query, Forest<MortonKey, LongEntityID, String> forest, Point3f at) {
        return switch (query) {
            case REGION -> forest.findEntitiesInRegion(new Spatial.Cube(at.x - 50, at.y - 50, at.z - 50, 100));
            case HIERARCHICAL -> ((HierarchicalForest<MortonKey, LongEntityID, String>) forest).hierarchicalQuery(at, 50,
                    HierarchicalForest.QueryMode.ALL_LEVELS);
            // once one is found, a tree with nothing nearer is skipped
            case HIERARCHICAL_NEAREST -> ((HierarchicalForest<MortonKey, LongEntityID, String>) forest).hierarchicalKNN(
            at, 1);
        };
    }

    /** A thread for a task that may hang, which must not hold up the end of the run. */
    private static ExecutorService threads(int count) {
        return Executors.newFixedThreadPool(count, task -> {
            var thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static <T> T within(CompletableFuture<T> future) {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("still waiting: a lock was waited for that a listener must not wait for", e);
        }
    }

    /**
     * Run {@code query} from inside the next write of this entity to the index, once: its change listener is told with the
     * write lock held, and more than once by one write.
     */
    private static void onNextWrite(Octree<LongEntityID, String> index, LongEntityID id, Runnable query) {
        var run = new AtomicBoolean();
        index.getEntityManager().addChangeListener(changed -> {
            if (changed.equals(id) && run.compareAndSet(false, true)) {
                query.run();
            }
        });
    }

    /**
     * Two writers at once, one to each of two trees, each with a listener that queries round its own tree's data: the
     * other tree has nothing there, and is not waited for.
     */
    @ParameterizedTest
    @EnumSource(Query.class)
    void twoListenersEachQueryingItsOwnTreeDoNotWaitForEachOther(Query query) {
        var ids = new SequentialLongIDGenerator();
        Forest<MortonKey, LongEntityID, String> forest = query == Query.REGION ? new Forest<>()
                                                                               : new HierarchicalForest<>(ids);
        var a = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        var b = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        forest.addTree(a, Movers.level(0));
        forest.addTree(b, Movers.level(1));
        a.insert(IN_A, NEAR_A, (byte) 10, "content");
        b.insert(IN_B, NEAR_B, (byte) 10, "content");
        var bothWriting = new CountDownLatch(2);
        var fromA = new AtomicReference<List<LongEntityID>>();
        var fromB = new AtomicReference<List<LongEntityID>>();
        Supplier<Void> meet = () -> {
            bothWriting.countDown();
            try {
                assertTrue(bothWriting.await(10, TimeUnit.SECONDS), "both writes are under way");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return null;
        };
        onNextWrite(a, NEW_A, () -> {
            meet.get();
            fromA.set(ask(query, forest, NEAR_A));
        });
        onNextWrite(b, NEW_B, () -> {
            meet.get();
            fromB.set(ask(query, forest, NEAR_B));
        });
        // not closed: a close would wait for a writer that hangs
        var writers = threads(2);
        var first = CompletableFuture.runAsync(() -> a.insert(NEW_A, new Point3f(NEAR_A.x + 1, NEAR_A.y, NEAR_A.z),
                                                              (byte) 10, "content"), writers);
        var second = CompletableFuture.runAsync(() -> b.insert(NEW_B, new Point3f(NEAR_B.x + 1, NEAR_B.y, NEAR_B.z),
                                                               (byte) 10, "content"), writers);
        within(first);
        within(second);
        writers.shutdown();

        assertTrue(fromA.get().contains(IN_A) || fromA.get().contains(NEW_A), "A's listener: " + fromA.get());
        assertTrue(fromB.get().contains(IN_B) || fromB.get().contains(NEW_B), "B's listener: " + fromB.get());
    }

    /**
     * One writer, and a query that reads its trees on other threads: the listener queries round the other tree's data,
     * and the tree being written has nothing there, so no thread of the query waits for the writer that waits for them.
     */
    @Test
    void aPooledQueryFromAListenerDoesNotWaitForTheTreeBeingWritten() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var ids = new SequentialLongIDGenerator();
        var x = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        var y = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        forest.addTree(x);
        forest.addTree(y);
        x.insert(IN_A, NEAR_A, (byte) 10, "content");
        y.insert(IN_B, NEAR_B, (byte) 10, "content");
        var queries = new ForestSpatialQueries<>(forest);
        var found = new AtomicReference<List<LongEntityID>>();
        onNextWrite(y, NEW_B, () -> found.set(queries.findEntitiesWithinDistance(NEAR_A, 50)));

        var writers = threads(1);
        within(CompletableFuture.runAsync(
        () -> y.insert(NEW_B, new Point3f(NEAR_B.x + 1, NEAR_B.y, NEAR_B.z), (byte) 10, "content"), writers));
        writers.shutdown();
        // only once the write is done: a shut down of the queries would wait for a thread that hangs
        queries.shutdown();

        assertEquals(List.of(IN_A), found.get());
    }

    /**
     * A listener inside a write to one tree removes another, while a manager's insert, which holds the manager's lock,
     * waits to write the first: forgetting what the removed tree held waits for no lock, so neither waits for the other.
     */
    @Test
    void aTreeRemovedFromAListenerDoesNotWaitForAManagerThatWaitsForTheListenersTree() throws Exception {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var ids = new SequentialLongIDGenerator();
        var x = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        var xId = forest.addTree(x);
        var goneId = forest.addTree(new Octree<LongEntityID, String>(ids, 10, (byte) 20));
        var manager = new ForestEntityManager<>(forest, ids, Movers.to(xId));
        manager.insertInto(goneId, IN_A, "content", NEAR_A, null);
        var inserter = new AtomicReference<Thread>();
        var removed = new AtomicReference<Boolean>();
        onNextWrite(x, NEW_A, () -> {
            inserter.set(MidMove.start("inserter", () -> manager.insertInto(xId, NEW_B, "content", NEAR_B, null)));
            MidMove.awaitQueued(inserter.get());
            removed.set(forest.removeTree(goneId));
        });

        var writers = threads(1);
        within(CompletableFuture.runAsync(() -> x.insert(NEW_A, NEAR_A, (byte) 10, "content"), writers));
        writers.shutdown();
        MidMove.finish(inserter.get());

        assertEquals(Boolean.TRUE, removed.get());
        assertNull(manager.getEntityLocation(IN_A), "forgotten with its tree");
        assertNotNull(manager.getEntityLocation(NEW_B), "and the insert was made");
    }
}
