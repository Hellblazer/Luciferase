/**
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
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.controllerOf;
import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.ids;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a pending (deferred) move does when the index is used from several threads, and when its apply cannot run
 * (Luciferase-8znoq.71). A move is applied under the index's write lock with its check and its update in one critical
 * section; {@code enableDSOC} swaps the controller under the same lock; a thread that holds the read lock never waits
 * for the write lock.
 *
 * @author hal.hildebrand
 */
class DsocDeferralConcurrencyTest {

    private static final int ENTITIES = 4;

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.KINDS);
    }

    private static ReadWriteLock lockOf(AbstractSpatialIndex<?, ?, ?> index) throws Exception {
        var f = AbstractSpatialIndex.class.getDeclaredField("lock");
        f.setAccessible(true);
        return (ReadWriteLock) f.get(index);
    }

    /** Hidden spots (unit scale), from the dense oracle, each at least 0.012 from the others. */
    private static List<float[]> hiddenSpots(DsocOcclusionScene scene, int wanted) {
        var spots = new ArrayList<float[]>();
        for (float z = 0.5f; z < 0.95f && spots.size() < wanted; z += 0.05f) {
            for (float y = 0.07f; y < 0.24f && spots.size() < wanted; y += 0.03f) {
                for (float x = 0.32f; x < 0.69f && spots.size() < wanted; x += 0.03f) {
                    if (scene.classifyDense(x, y, z, DsocDeferredMoveTest.H) == 1) {
                        spots.add(new float[] { x, y, z });
                    }
                }
            }
        }
        assertTrue(spots.size() >= wanted, "the scene has " + wanted + " hidden spots");
        return spots;
    }

    /** The scene of the stress tests: {@link #ENTITIES} entities that can be hidden, DSOC on with deferral. */
    private static final class Stress {
        final DsocOcclusionScene               scene;
        final AbstractSpatialIndex<?, LongEntityID, String> index;
        final List<LongEntityID>               entities = new ArrayList<>();
        final List<Point3f>                    pool     = new ArrayList<>();
        final Map<LongEntityID, Point3f>       last     = new HashMap<>();
        final byte                             level;

        Stress(DsocOcclusionScene.Kind kind) {
            scene = new DsocOcclusionScene(kind, 100, 5, 20_261_220L);
            index = scene.index;
            level = kind.level();
            index.enableDSOC(scene.configWithDeferral(), 512, 512);
            index.forceZBufferActivation();
            scene.applyCameraToIndex();
            for (var spot : hiddenSpots(scene, 6)) {
                pool.add(DsocDeferredMoveTest.at(scene, spot));
            }
            var visible = DsocDeferredMoveTest.find(scene, 2, 0.5f, DsocDeferredMoveTest.H);
            for (int i = 0; i < ENTITIES; i++) {
                var e = scene.addExtra(visible[0], visible[1], visible[2], DsocDeferredMoveTest.H);
                entities.add(e);
                last.put(e, index.getEntityPosition(e));
            }
        }

        /** One updater thread per entity, a cull thread and a thread that applies what is pending. */
        void run(int updates, long seed, Runnable alongside) throws Exception {
            var done = new AtomicBoolean();
            var pool2 = Executors.newFixedThreadPool(ENTITIES + 3);
            try {
                var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < ENTITIES; i++) {
                    final var e = entities.get(i);
                    final var random = new Random(seed + i);
                    futures.add(pool2.submit(() -> {
                        for (int n = 0; n < updates; n++) {
                            var p = pool.get(random.nextInt(pool.size()));
                            index.updateEntity(e, p, level);
                            synchronized (last) {
                                last.put(e, p);
                            }
                        }
                    }));
                }
                var background = new ArrayList<Future<?>>();
                background.add(pool2.submit(() -> {
                    while (!done.get()) {
                        index.nextFrame();
                        index.frustumCullVisible(scene.frustum, scene.eye);
                    }
                }));
                background.add(pool2.submit(() -> {
                    while (!done.get()) {
                        controllerOf(index).applyAllDeferred();
                        Thread.onSpinWait();
                    }
                    return null;
                }));
                background.add(pool2.submit(() -> {
                    while (!done.get()) {
                        alongside.run();
                    }
                }));
                for (var f : futures) {
                    f.get(60, TimeUnit.SECONDS);
                }
                done.set(true);
                for (var f : background) {
                    f.get(60, TimeUnit.SECONDS);
                }
            } finally {
                done.set(true);
                pool2.shutdownNow();
            }
        }

        /** Every entity is where its last update put it, and nothing is pending. */
        void assertSettled(String where) throws Exception {
            controllerOf(index).applyAllDeferred();
            assertEquals(0, controllerOf(index).deferredMoveCount(), where + ": nothing is pending");
            var wrong = new ArrayList<String>();
            for (var e : entities) {
                if (!last.get(e).equals(index.getEntityPosition(e))) {
                    wrong.add(e + " is at " + index.getEntityPosition(e) + ", its last update was " + last.get(e));
                }
            }
            assertTrue(wrong.isEmpty(), where + ": " + wrong);
        }
    }

    /**
     * Updater threads against threads that cull, advance frames and apply what is pending. The pending move is checked
     * and applied under one write lock, so an older destination never lands after a newer update, and the newer
     * pending entry is never removed by the apply of the older one: each entity ends at its last update.
     * <p>
     * On the version that read the pending move outside the lock this fails: with the apply and the update racing it
     * ended at an older destination in most rounds.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aNewerUpdateIsNeverOvertakenByAnOlderPendingMove(DsocOcclusionScene.Kind kind) throws Exception {
        var s = new Stress(kind);
        for (int round = 0; round < 8; round++) {
            s.run(1_500, 20_261_222L + 100 * round, () -> { });
            s.assertSettled(kind + " round " + round);
        }
    }

    /**
     * An update racing {@code enableDSOC}: the entity is hidden with a TBV in the current controller, then one thread
     * moves it while another swaps the controller. An update runs under the write lock and so sees the previous
     * controller (whose pending moves are applied before it goes) or the new one, never one that is about to be
     * dropped. Each round ends with the entity at the move's destination and nothing pending in the dropped controller.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void anUpdateRacingEnableDsocIsNeverLost(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 100, 5, 20_261_220L);
        var index = scene.index;
        var config = scene.configWithDeferral();
        var spots = hiddenSpots(scene, 2);
        var visible = DsocDeferredMoveTest.find(scene, 2, 0.5f, DsocDeferredMoveTest.H);
        var e = scene.addExtra(visible[0], visible[1], visible[2], DsocDeferredMoveTest.H);
        var visiblePoint = DsocDeferredMoveTest.at(scene, visible);
        var executor = Executors.newSingleThreadExecutor();
        var random = new Random(20_261_223L);
        try {
            for (int round = 0; round < 400; round++) {
                index.enableDSOC(config, 512, 512);
                index.forceZBufferActivation();
                scene.applyCameraToIndex();
                var controller = controllerOf(index);
                // Visible, then hidden with a TBV in this controller.
                index.updateEntity(e, visiblePoint, kind.level());
                index.nextFrame();
                index.frustumCullVisible(scene.frustum, scene.eye);
                var hidden = DsocDeferredMoveTest.at(scene, spots.get(round % 2));
                index.updateEntity(e, hidden, kind.level());
                index.nextFrame();
                index.frustumCullVisible(scene.frustum, scene.eye);
                var target = DsocDeferredMoveTest.at(scene, spots.get((round + 1) % 2));
                var barrier = new java.util.concurrent.CyclicBarrier(2);
                var mover = executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    index.updateEntity(e, target, kind.level());
                    return null;
                });
                barrier.await(10, TimeUnit.SECONDS);
                if (random.nextBoolean()) {
                    Thread.onSpinWait(); // the swap is not always first
                }
                index.enableDSOC(config, 512, 512);
                mover.get(10, TimeUnit.SECONDS);
                assertEquals(0, controller.deferredMoveCount(), kind + " round " + round
                                                                + ": nothing is stranded in the controller that was dropped");
                controllerOf(index).applyAllDeferred();
                assertEquals(target, index.getEntityPosition(e), kind + " round " + round + ": the move was lost");
            }
        } finally {
            executor.shutdownNow();
        }
    }

    // ---- a thread that holds the read lock ---------------------------------------------------------------------

    /** Runs {@code body} on a thread that holds the index's read lock, with a 10 s deadline. */
    private static void underReadLock(AbstractSpatialIndex<?, ?, ?> index, Runnable body) throws Exception {
        var lock = lockOf(index);
        var executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                lock.readLock().lock();
                try {
                    body.run();
                } finally {
                    lock.readLock().unlock();
                }
            }).get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aThreadHoldingTheReadLockDoesNotBlockAndTheMoveIsAppliedByTheNextCallWithoutIt(
    DsocOcclusionScene.Kind kind) throws Exception {
        var t = new DsocDeferredMoveTest.Setup(kind, false);
        t.hideWithTbv();
        var stored = t.defer(t.farSpot);
        underReadLock(t.index, () -> {
            for (int frame = 0; frame < 8; frame++) {
                t.index.nextFrame(); // the TBV runs out: the move is due, and cannot be applied from here
            }
            t.index.frustumCullVisible(t.scene.frustum, t.scene.eye);
            assertThrows(IllegalStateException.class, () -> t.index.enableDSOC(t.scene.config(), 512, 512),
                         kind + ": enableDSOC cannot take the write lock on this thread");
            assertEquals(1, t.controller.deferredMoveCount(), kind + ": the move is still pending");
            assertEquals(stored, t.index.getEntityPosition(t.e), kind + ": the index still holds the old position");
        });
        assertEquals(1, t.controller.deferredMoveCount(), kind + ": pending after the thread let go");
        t.index.nextFrame();
        assertEquals(0, t.controller.deferredMoveCount(), kind + ": the next call without the lock applied it");
        assertEquals(t.at(t.farSpot), t.index.getEntityPosition(t.e), kind + ": at the destination");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aCullUnderTheReadLockLeavesTheEndedDeferralForTheNextCull(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new DsocDeferredMoveTest.Setup(kind, false);
        t.hideWithTbv();
        t.defer(t.visibleSpot);
        t.index.nextFrame();
        underReadLock(t.index, () -> {
            var result = ids(t.index.frustumCullVisible(t.scene.frustum, t.scene.eye));
            assertTrue(result.contains(t.e), kind + ": returned at its destination");
            assertEquals(1, t.controller.deferredMoveCount(), kind + ": not applied under the read lock");
        });
        t.index.nextFrame();
        t.index.frustumCullVisible(t.scene.frustum, t.scene.eye);
        assertEquals(0, t.controller.deferredMoveCount(), kind + ": the next cull without the lock applied it");
        assertEquals(t.at(t.visibleSpot), t.index.getEntityPosition(t.e), kind + ": at the destination");
    }

    // ---- an update that throws ---------------------------------------------------------------------------------

    /**
     * The update fails after it has moved the entity (its new position is rejected by the index) and before it clears
     * the pending entry. The pending move belongs to the entity as it was; the check of the stored position drops it.
     * Nothing else covers this path: no remove, insert or clear happened.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aMoveLeftPendingByAnUpdateThatThrewIsDropped(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new DsocDeferredMoveTest.Setup(kind, false);
        t.hideWithTbv();
        t.defer(t.visibleSpot); // pending, destination visible
        underReadLock(t.index, () -> {
            for (int frame = 0; frame < 8; frame++) {
                t.index.nextFrame(); // the TBV runs out, and the pending move is not applied (read lock)
            }
        });
        assertEquals(1, t.controller.deferredMoveCount());
        // A position the index rejects after the update has moved the entity's record: a negative one for Octree and
        // Prism; Tetree validates those first, so it gets one beyond its domain.
        Point3f moved = null;
        for (var bad : new Point3f[] { new Point3f(-5f, -5f, -5f), new Point3f(5e6f, 5e6f, 5e6f) }) {
            try {
                t.index.updateEntity(t.e, bad, kind.level());
                throw new AssertionError(kind + ": the index took " + bad);
            } catch (IllegalArgumentException | UnsupportedOperationException expected) {
                if (bad.equals(t.index.getEntityManager().getEntityPosition(t.e))) {
                    moved = bad;
                    break;
                }
            }
        }
        assertTrue(moved != null, kind + ": an update that throws after it moved the entity's record");
        var result = ids(t.controller.frustumCullVisibleWithDSOC(t.scene.frustum, t.scene.eye));
        assertFalse(result.contains(t.e), kind + ": not tested at the stale destination");
        assertEquals(0, t.controller.deferredMoveCount(), kind + ": the stale pending move was dropped");
    }

    // ---- bounds that change while a move is pending ------------------------------------------------------------

    /**
     * The box tested at a pending destination is the entity's box now, translated, not the box it had when the move
     * was deferred: an entity that grows while its move is pending and sticks out of its occluder is returned.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void theBoxTestedAtThePendingDestinationIsTheCurrentBox(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new DsocDeferredMoveTest.Setup(kind, false);
        t.hideWithTbv();
        t.defer(t.hiddenSpot2);
        t.index.nextFrame();
        assertFalse(ids(t.controller.frustumCullVisibleWithDSOC(t.scene.frustum, t.scene.eye)).contains(t.e),
                    kind + ": hidden at the destination with its small box");
        var stored = t.index.getEntityManager().getEntityPosition(t.e);
        float big = 0.15f * kind.scale();
        t.index.getEntityManager().setEntityBounds(t.e, new EntityBounds(stored, big, big, big));
        t.index.nextFrame();
        assertTrue(ids(t.controller.frustumCullVisibleWithDSOC(t.scene.frustum, t.scene.eye)).contains(t.e),
                   kind + ": returned once its box has grown, at the destination");
    }
}
