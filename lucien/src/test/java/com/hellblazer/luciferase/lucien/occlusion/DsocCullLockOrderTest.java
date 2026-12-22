/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.ids;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * An occlusion cull and the index's lock (Luciferase-8znoq.71). The cull must not wait for anything while it holds
 * something another thread needs to make progress.
 * <p>
 * The cycle these tests build: a writer is queued behind a thread that holds the read lock; a second thread's cull
 * queues for the read lock behind the writer; the thread that holds the read lock then culls. If the cull holds a
 * resource before it takes the read lock, the second thread holds it while it waits for the read lock, the first
 * waits for the resource, and the writer waits for the first: no thread moves. Every wait here has a 10 second
 * deadline, so a cycle shows as a failure and not as a hung build (the stuck threads are daemons).
 *
 * @author hal.hildebrand
 */
class DsocCullLockOrderTest {

    private static final long DEADLINE_SECONDS = 10;

    private record Cam(DsocOcclusionScene scene) {
        java.util.Set<?> cull(AbstractSpatialIndex<?, ?, ?> index) {
            return ids(index.frustumCullVisible(scene.frustum, scene.eye, scene.viewMatrix.clone(),
                                                scene.projectionMatrix.clone()));
        }
    }

    private static ExecutorService daemons(int threads) {
        return Executors.newFixedThreadPool(threads, r -> {
            var t = new Thread(r, "dsoc-lock-order");
            t.setDaemon(true);
            return t;
        });
    }

    private static ReentrantReadWriteLock lockOf(AbstractSpatialIndex<?, ?, ?> index) throws Exception {
        var f = AbstractSpatialIndex.class.getDeclaredField("lock");
        f.setAccessible(true);
        return (ReentrantReadWriteLock) f.get(index);
    }

    private static DsocOcclusionScene sceneWithActiveBuffer(DsocOcclusionScene.Kind kind, int maxFrames)
    throws Exception {
        var scene = new DsocOcclusionScene(kind, 400, 14, 20_261_222L, DsocOcclusionScene.Profile.SLABS,
                                           DsocOcclusionScene.Rig.ORBIT);
        scene.setCamera(0f);
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.index.forceZBufferActivation(); // the cull takes the occlusion path
        if (maxFrames > 0) {
            DsocOcclusionCorrectnessTest.controllerOf(scene.index).setMaxFrames(maxFrames);
        }
        return scene;
    }

    /** Polls until {@code condition} holds, up to the deadline, without a fixed sleep. */
    private static void await(String what, BooleanSupplier condition) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                fail("timed out waiting for " + what);
            }
            LockSupport.parkNanos(200_000L);
        }
    }

    private static void get(String who, Future<?> f) throws Exception {
        try {
            f.get(DEADLINE_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            fail(who + " did not finish in " + DEADLINE_SECONDS + " s: the cull and the index lock wait for each other");
        } catch (ExecutionException e) {
            throw new AssertionError(who + " failed", e.getCause());
        }
    }

    /**
     * T2 holds the read lock and culls; a writer is queued behind T2; T1's cull is queued behind the writer. All
     * three finish, and both culls hold what the oracle sees.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aCullByAThreadHoldingTheReadLockDoesNotWaitForACullQueuedBehindAWriter(DsocOcclusionScene.Kind kind)
    throws Exception {
        holderCulls(kind, 0);
    }

    /** The same with one frame for all the culls: the cull that holds the frame is the one that holds the read lock. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aPoolOfOneFrameDoesNotMakeTheHolderOfTheReadLockWait(DsocOcclusionScene.Kind kind) throws Exception {
        holderCulls(kind, 1);
    }

    private static void holderCulls(DsocOcclusionScene.Kind kind, int maxFrames) throws Exception {
        for (int round = 0; round < 3; round++) {
            var scene = sceneWithActiveBuffer(kind, maxFrames);
            var cam = new Cam(scene);
            var truth = scene.truth().visible();
            var lock = lockOf(scene.index);
            var pool = daemons(3);
            try {
                var holding = new CountDownLatch(1);
                var released = new CountDownLatch(1);
                var t2Result = new java.util.concurrent.atomic.AtomicReference<java.util.Set<?>>();
                var t1Result = new java.util.concurrent.atomic.AtomicReference<java.util.Set<?>>();

                Future<?> t2 = pool.submit(() -> {
                    lock.readLock().lock();
                    try {
                        holding.countDown();
                        assertTrue(released.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "released");
                        t2Result.set(cam.cull(scene.index)); // under its own read lock
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    } finally {
                        lock.readLock().unlock();
                    }
                });
                assertTrue(holding.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "T2 holds the read lock");

                Future<?> writer = pool.submit(() -> {
                    lock.writeLock().lock();
                    lock.writeLock().unlock();
                });
                await("the writer to queue", lock::hasQueuedThreads);

                Future<?> t1 = pool.submit(() -> t1Result.set(cam.cull(scene.index)));
                await("T1's cull to queue behind the writer", () -> lock.getQueueLength() >= 2);

                released.countDown(); // T2 culls now, with the writer and T1 queued
                get("the thread that holds the read lock", t2);
                get("the writer", writer);
                get("the queued cull", t1);

                for (var got : new java.util.Set<?>[] { t1Result.get(), t2Result.get() }) {
                    var missing = new HashSet<Object>(truth);
                    missing.removeAll(got);
                    assertTrue(missing.isEmpty(), kind + ": a cull dropped " + missing.size() + " visible entities");
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /** A thread that holds the write lock culls while another thread's cull is queued for the read lock. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aWriterThatCullsDoesNotWaitForACullQueuedForTheReadLock(DsocOcclusionScene.Kind kind) throws Exception {
        writerCulls(kind, 0);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aPoolOfOneFrameDoesNotMakeAWriterThatCullsWait(DsocOcclusionScene.Kind kind) throws Exception {
        writerCulls(kind, 1);
    }

    private static void writerCulls(DsocOcclusionScene.Kind kind, int maxFrames) throws Exception {
        for (int round = 0; round < 3; round++) {
            var scene = sceneWithActiveBuffer(kind, maxFrames);
            var cam = new Cam(scene);
            var truth = scene.truth().visible();
            var lock = lockOf(scene.index);
            var pool = daemons(2);
            try {
                var writing = new CountDownLatch(1);
                var released = new CountDownLatch(1);
                var writerResult = new java.util.concurrent.atomic.AtomicReference<java.util.Set<?>>();
                var readerResult = new java.util.concurrent.atomic.AtomicReference<java.util.Set<?>>();

                Future<?> writer = pool.submit(() -> {
                    lock.writeLock().lock();
                    try {
                        writing.countDown();
                        assertTrue(released.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "released");
                        writerResult.set(cam.cull(scene.index)); // nested read lock under the write lock
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    } finally {
                        lock.writeLock().unlock();
                    }
                });
                assertTrue(writing.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "the writer holds the write lock");

                Future<?> reader = pool.submit(() -> readerResult.set(cam.cull(scene.index)));
                await("the reader's cull to queue for the read lock", lock::hasQueuedThreads);

                released.countDown();
                get("the writer that culls", writer);
                get("the queued cull", reader);

                for (var got : new java.util.Set<?>[] { writerResult.get(), readerResult.get() }) {
                    var missing = new HashSet<Object>(truth);
                    missing.removeAll(got);
                    assertTrue(missing.isEmpty(), kind + ": a cull dropped " + missing.size() + " visible entities");
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
