// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.lang.management.ManagementFactory;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Asks a query of a forest while an entity is between two of its trees, and waits for threads that must finish.
 *
 * @author hal.hildebrand
 */
final class MidMove {

    private MidMove() {
    }

    /** An octree that says when an entity has been taken out of it. */
    static class Hooked extends Octree<LongEntityID, String> {
        volatile Consumer<LongEntityID> taken = id -> {
        };

        Hooked() {
            super(new SequentialLongIDGenerator());
        }

        @Override
        public boolean removeEntity(LongEntityID id) {
            var removed = super.removeEntity(id);
            if (removed) {
                taken.accept(id);
            }
            return removed;
        }
    }

    enum Query {
        FOREST_REGION, FOREST_NEAREST, REGION, NEAREST, WITHIN_DISTANCE, RAY, RAY_FIRST, FRUSTUM, FRUSTUM_SORTED;

        /** The ids the query returns, aimed at an entity at {@code p}. */
        List<LongEntityID> ask(Forest<MortonKey, LongEntityID, String> forest,
                               ForestSpatialQueries<MortonKey, LongEntityID, String> queries, Point3f p) {
            var region = new Spatial.Cube(p.x - 0.5f, p.y - 0.5f, p.z - 0.5f, 1);
            var camera = new Point3f(p.x, p.y, p.z + 5000);
            var frustum = Frustum3D.createPerspective(camera, p, new Vector3f(0, 1, 0), (float) Math.toRadians(2), 1,
                                                      10, 20_000);
            return switch (this) {
                case FOREST_REGION -> forest.findEntitiesInRegion(region);
                case FOREST_NEAREST -> forest.findKNearestNeighbors(p, 1);
                case REGION -> queries.findEntitiesInRegion(region);
                case NEAREST -> queries.findKNearestNeighbors(p, 1, Float.MAX_VALUE);
                case WITHIN_DISTANCE -> queries.findEntitiesWithinDistance(p, 1);
                case RAY -> queries.rayIntersectAll(new Ray3D(new Point3f(p.x, p.y, 0.25f), new Vector3f(0, 0, 1)))
                                   .stream()
                                   .map(hit -> hit.entityId())
                                   .toList();
                case RAY_FIRST -> queries.rayIntersectFirst(new Ray3D(new Point3f(p.x, p.y, 0.25f),
                                                                      new Vector3f(0, 0, 1)))
                                         .stream()
                                         .map(hit -> hit.entityId())
                                         .toList();
                case FRUSTUM -> queries.frustumCullVisible(frustum);
                case FRUSTUM_SORTED -> queries.frustumCullVisibleSorted(frustum, camera);
            };
        }
    }

    /** Queries that look at one tree at a time on the calling thread. */
    static ForestSpatialQueries<MortonKey, LongEntityID, String> oneThread(
    Forest<MortonKey, LongEntityID, String> forest) {
        return new ForestSpatialQueries<>(forest, ForestSpatialQueries.QueryConfig.defaultConfig()
                                                                                  .withMinTreesForParallel(1000)
                                                                                  .withMinKForParallel(1000));
    }

    /**
     * Run {@code move}, which takes an entity out of {@code source}; when it has, ask {@code query} on another thread
     * about that entity and let it answer or block. The entity must be in the answer once.
     */
    static void foundOnce(Hooked source, Runnable move, Function<LongEntityID, List<LongEntityID>> query)
    throws InterruptedException {
        var moved = new AtomicReference<LongEntityID>();
        var found = new AtomicReference<List<LongEntityID>>();
        var asking = new AtomicReference<Thread>();
        source.taken = id -> {
            if (asking.get() != null) {
                return;
            }
            moved.set(id);
            var thread = new Thread(() -> found.set(query.apply(id)), "mid-move query");
            thread.setDaemon(true);
            asking.set(thread);
            thread.start();
            awaitDoneOrBlocked(thread);
        };
        try {
            move.run();
        } finally {
            source.taken = id -> {
            };
        }
        assertNotNull(asking.get(), "an entity was taken out of the source");
        finish(asking.get());
        assertNotNull(found.get(), "the query answered");
        assertEquals(1, Collections.frequency(found.get(), moved.get()), "times " + moved.get() + " is in "
        + found.get());
    }

    /** Wait until the thread has ended or is parked waiting for something. */
    static void awaitDoneOrBlocked(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.isAlive() && thread.getState() != Thread.State.WAITING) {
            assertTrue(System.nanoTime() < deadline, "the thread neither ended nor waited");
            Thread.onSpinWait();
        }
    }

    /** Wait until the thread is queued for a lock, parked or in a timed wait for it. */
    static void awaitQueued(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            var state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                for (var frame : thread.getStackTrace()) {
                    if (frame.getClassName().startsWith("java.util.concurrent.locks.AbstractQueued")) {
                        return;
                    }
                }
            }
            assertTrue(thread.isAlive() && System.nanoTime() < deadline, thread.getName() + " did not wait for a lock");
            Thread.onSpinWait();
        }
    }

    /** Wait for the threads; if any is still running after 60 seconds, fail with the stacks of all threads. */
    static void finish(Thread... threads) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        for (var thread : threads) {
            thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            if (thread.isAlive()) {
                var dump = new StringBuilder("'" + thread.getName() + "' did not finish; threads:\n");
                for (var info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
                    dump.append(info.getThreadName()).append(' ').append(info.getThreadState());
                    if (info.getLockName() != null) {
                        dump.append(" on ").append(info.getLockName()).append(" held by ")
                            .append(info.getLockOwnerName());
                    }
                    dump.append('\n');
                    for (var frame : info.getStackTrace()) {
                        dump.append("    at ").append(frame).append('\n');
                    }
                }
                fail(dump.toString());
            }
        }
    }

    /** Start a daemon thread, so that one left deadlocked does not keep the test JVM alive. */
    static Thread start(String name, Runnable body) {
        var thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
