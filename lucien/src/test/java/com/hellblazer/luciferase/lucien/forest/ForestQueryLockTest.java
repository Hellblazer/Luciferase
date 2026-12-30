package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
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
 * What a listener does from inside a write to one tree waits for no lock it need not. A region, within-distance,
 * hierarchical, ray or frustum query, and a k-nearest-neighbour search with a distance limit, take the lock of no tree
 * they can rule out without it; a tree removed there waits for no entity manager. Each case would hang otherwise; the
 * waits here are bounded, so that it fails.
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

    /** The queries that skip a tree their shape or distance limit cannot reach. */
    enum Reaching {
        NEAREST_WITHIN, WITHIN, RAY, RAY_FIRST, FRUSTUM, FRUSTUM_SORTED
    }

    /** Ask from {@link #NEAR_A} along x, no farther than 200. */
    private static List<LongEntityID> ask(Reaching query, ForestSpatialQueries<MortonKey, LongEntityID, String> queries) {
        var eye = new Point3f(10, 100, 100);
        var ray = new Ray3D(eye, new Vector3f(1, 0, 0), 200);
        var frustum = Frustum3D.createPerspective(eye, NEAR_A, new Vector3f(0, 1, 0), (float) Math.toRadians(20), 1, 1,
                                                  200);
        return switch (query) {
            case NEAREST_WITHIN -> queries.findKNearestNeighbors(NEAR_A, 5, 50);
            case WITHIN -> queries.findEntitiesWithinDistance(NEAR_A, 50);
            case RAY -> queries.rayIntersectAll(ray).stream().map(hit -> hit.entityId()).toList();
            case RAY_FIRST -> queries.rayIntersectFirst(ray).stream().map(hit -> hit.entityId()).toList();
            case FRUSTUM -> queries.frustumCullVisible(frustum);
            case FRUSTUM_SORTED -> queries.frustumCullVisibleSorted(frustum, eye);
        };
    }

    /**
     * A write is held inside a tree whose only positions are beyond the query: the query answers from the other tree
     * without waiting for it.
     */
    @ParameterizedTest
    @EnumSource(Reaching.class)
    void aQueryDoesNotWaitForATreeItCannotReach(Reaching query) throws Exception {
        answersWhileATreeIsWritten(query, new Point3f(900, 100, 100));
    }

    /** A position inside the cube round the query's sphere and outside the sphere: 78 away, against a limit of 50. */
    @ParameterizedTest
    @EnumSource(value = Reaching.class, names = { "NEAREST_WITHIN", "WITHIN" })
    void aDistanceQueryDoesNotWaitForATreeInACornerOfItsReach(Reaching query) throws Exception {
        answersWhileATreeIsWritten(query, new Point3f(NEAR_A.x + 45, NEAR_A.y + 45, NEAR_A.z + 45));
    }

    /** Hold a write inside a tree whose one position is at {@code beyond}, and ask. */
    private void answersWhileATreeIsWritten(Reaching query, Point3f beyond) throws Exception {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var ids = new SequentialLongIDGenerator();
        var near = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        var far = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        forest.addTree(near);
        forest.addTree(far);
        near.insert(IN_A, NEAR_A, (byte) 10, "content");
        far.insert(IN_B, beyond, (byte) 10, "content");
        var queries = new ForestSpatialQueries<>(forest);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        onNextWrite(far, NEW_B, () -> {
            writing.countDown();
            try {
                assertTrue(release.await(20, TimeUnit.SECONDS), "the writer was never released");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        var threads = threads(2);
        var writer = CompletableFuture.runAsync(
        () -> far.insert(NEW_B, new Point3f(beyond.x + 1, beyond.y, beyond.z), (byte) 10, "content"), threads);
        try {
            assertTrue(writing.await(10, TimeUnit.SECONDS), "the write is under way");
            assertEquals(List.of(IN_A), within(CompletableFuture.supplyAsync(() -> ask(query, queries), threads)));
        } finally {
            release.countDown();
        }
        within(writer);
        threads.shutdown();
        queries.shutdown();
    }

    /** A box reaches the ray or the frustum from a position beyond it: its tree is read. */
    @ParameterizedTest
    @EnumSource(value = Reaching.class, mode = EnumSource.Mode.EXCLUDE, names = { "NEAREST_WITHIN", "WITHIN" })
    void aBoxThatReachesInFromATreeBeyondTheQueryIsFound(Reaching query) {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var ids = new SequentialLongIDGenerator();
        var far = new Octree<LongEntityID, String>(ids, 10, (byte) 20);
        forest.addTree(far);
        far.insert(IN_B, new Point3f(900, 100, 100), (byte) 10, "content",
                   new EntityBounds(new Point3f(150, 90, 90), new Point3f(910, 110, 110)));
        var queries = new ForestSpatialQueries<>(forest);

        assertEquals(List.of(IN_B), ask(query, queries));
        queries.shutdown();
    }

    /** A position exactly as far as the limit is in the answer of a distance query. */
    @ParameterizedTest
    @EnumSource(value = Reaching.class, names = { "NEAREST_WITHIN", "WITHIN" })
    void aPositionAtTheDistanceLimitIsFound(Reaching query) {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var far = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);
        forest.addTree(far);
        far.insert(IN_B, new Point3f(150, 100, 100), (byte) 10, "content");
        var queries = new ForestSpatialQueries<>(forest);

        assertEquals(List.of(IN_B), ask(query, queries));
        queries.shutdown();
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
