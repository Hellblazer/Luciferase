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

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.controllerOf;
import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.ids;
import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.tbvCount;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deferred moves (Luciferase-8znoq.71): a hidden entity that has a temporal bounding volume keeps its place in the
 * index when it is moved, and the DSOC cull tests it where it is going. The broad check is the {@code MOVING} scenario
 * of {@link DsocOcclusionCorrectnessTest}; this is the step by step case: an entity turns hidden and gets a TBV, two
 * moves are deferred, the second takes it out from behind its occluder, and the next cull returns it.
 *
 * @author hal.hildebrand
 */
class DsocDeferredMoveTest {

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.KINDS);
    }

    static Point3f at(DsocOcclusionScene scene, float[] unit) {
        var s = scene.kind.scale();
        return new Point3f(unit[0] * s, unit[1] * s, unit[2] * s);
    }

    /** First grid position (unit scale) that the dense oracle classifies as {@code wanted}, from {@code zFrom} on. */
    static float[] find(DsocOcclusionScene scene, int wanted, float zFrom, float h) {
        for (float z = zFrom; z < 0.95f; z += 0.05f) {
            for (float y = 0.07f; y < 0.24f; y += 0.03f) {
                for (float x = 0.32f; x < 0.69f; x += 0.03f) {
                    if (scene.classifyDense(x, y, z, h) == wanted) {
                        return new float[] { x, y, z };
                    }
                }
            }
        }
        throw new AssertionError("no position of class " + wanted + " in the scene");
    }

    static final float H = 0.004f;

    /** One scene with entity {@code e} hidden behind an occluder and holding a TBV, and the spots used by the tests. */
    static final class Setup {
        final DsocOcclusionScene scene;
        final AbstractSpatialIndex<?, LongEntityID, String> index;
        final DsocController<?, LongEntityID, String> controller;
        final LongEntityID e;
        final float[] visibleSpot, hiddenSpot, hiddenSpot2, farSpot;

        Setup(DsocOcclusionScene.Kind kind, boolean thresholdZero) throws Exception {
            this(kind, thresholdZero, false);
        }

        Setup(DsocOcclusionScene.Kind kind, boolean thresholdZero, boolean autoDynamics) throws Exception {
            scene = new DsocOcclusionScene(kind, 100, 5, 20_261_220L);
            index = scene.index;
            var cfg = scene.configWithDeferral();
            if (thresholdZero) {
                cfg = cfg.withTBVRefreshThreshold(0f);
            }
            if (autoDynamics) {
                cfg = cfg.withAutoDynamicsEnabled(true);
            }
            index.enableDSOC(cfg, 512, 512);
            index.forceZBufferActivation();
            scene.applyCameraToIndex();
            controller = controllerOf(index);
            visibleSpot = find(scene, 2, 0.5f, H);
            hiddenSpot = find(scene, 1, 0.5f, H);
            // Another hidden spot, more than a box and a query radius away (k-NN measures to the entity's box).
            float[] second = null;
            for (float dx = 0.012f; dx < 0.08f && second == null; dx += 0.004f) {
                for (float sign : new float[] { 1f, -1f }) {
                    if (scene.classifyDense(hiddenSpot[0] + sign * dx, hiddenSpot[1], hiddenSpot[2], H) == 1) {
                        second = new float[] { hiddenSpot[0] + sign * dx, hiddenSpot[1], hiddenSpot[2] };
                        break;
                    }
                }
            }
            assertTrue(second != null, kind + ": a second hidden spot exists");
            hiddenSpot2 = second;
            // Far from the stored position (a node of the index is about 0.13 wide in the unit box): queries tell
            // the two apart. Not necessarily hidden: it is only a destination the deferral is indifferent to.
            farSpot = new float[] { hiddenSpot[0] < 0.5f ? hiddenSpot[0] + 0.2f : hiddenSpot[0] - 0.2f, hiddenSpot[1],
                                    hiddenSpot[2] };
            e = scene.addExtra(visibleSpot[0], visibleSpot[1], visibleSpot[2], H);
        }

        Point3f at(float[] unit) {
            return DsocDeferredMoveTest.at(scene, unit);
        }

        /** Visible, then moved behind the occluder and culled: hidden with a TBV. */
        void hideWithTbv() throws Exception {
            index.nextFrame();
            assertTrue(ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e));
            scene.moveTo(e, at(hiddenSpot));
            index.nextFrame();
            assertFalse(ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e));
            assertEquals(1, tbvCount(controller), "the hidden entity has a TBV");
        }

        /** Defers a move of {@code e} to {@code unit}; the index keeps the stored position. */
        Point3f defer(float[] unit) {
            var stored = index.getEntityPosition(e);
            scene.moveTo(e, at(unit));
            assertEquals(1, controller.deferredMoveCount(), "the move was deferred");
            assertEquals(stored, index.getEntityPosition(e), "the index keeps the old position");
            return stored;
        }

        boolean knnFinds(Point3f where) {
            return index.kNearestNeighbors(where, 8, 0.0008f * scene.kind.scale()).contains(e);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aHiddenEntityGetsATbvItsMovesAreDeferredAndItIsReturnedWhenAMoveTakesItOutFromBehindTheOccluder(
    DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, false);
        t.hideWithTbv();
        var index = t.index;
        var controller = t.controller;
        var scene = t.scene;
        var e = t.e;

        // A move while hidden is deferred: the index keeps the old position, and so do the queries.
        var stored = t.defer(t.hiddenSpot2);
        assertTrue(t.knnFinds(stored), kind + ": a k-NN query still finds it at the old position");
        index.nextFrame();
        assertFalse(ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e),
                    kind + ": still hidden at the deferred position");

        // The next move takes it out from behind the occluder; it is deferred too, and the cull returns it.
        scene.moveTo(e, t.at(t.visibleSpot));
        assertEquals(1, controller.deferredMoveCount(), kind + ": the second move was deferred");
        assertEquals(stored, index.getEntityPosition(e), kind + ": the index still holds the old position");
        index.nextFrame();
        @SuppressWarnings("unchecked")
        java.util.List<com.hellblazer.luciferase.lucien.FrustumIntersection<LongEntityID, String>> result =
        controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye);
        assertTrue(ids(result).contains(e), kind + ": the entity is in the next frame's result at its new position");
        var hit = result.stream().filter(r -> r.entityId().equals(e)).findFirst().orElseThrow();
        assertTrue(hit.bounds() != null && hit.bounds().getCenter().distance(t.at(t.visibleSpot)) < 1e-3f * kind.scale(),
                   kind + ": reported where it is going");
        assertTrue(index.getEntitiesNeedingUpdate().contains(e), kind + ": it is flagged for an update");

        // The update is applied and the deferral ends.
        index.updateEntity(e, t.at(t.visibleSpot), kind.level());
        assertEquals(0, controller.deferredMoveCount(), kind + ": nothing is pending");
        assertEquals(t.at(t.visibleSpot), index.getEntityPosition(e), kind + ": the index holds the new position");
        index.nextFrame();
        assertTrue(ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e),
                   kind + ": and it stays in the result");
    }

    // ---- an index whose tree has left its forest is read and not written ----------------------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aPendingMoveStaysPendingOnceTheIndexHasLeftItsForest(DsocOcclusionScene.Kind kind) throws Exception {
        var setup = new Setup(kind, true);
        setup.hideWithTbv();
        setup.defer(setup.hiddenSpot2);
        removeFromAForest(setup.index);

        setup.controller.applyAllDeferred(); // what a cull does before it reads

        assertEquals(1, setup.controller.deferredMoveCount());
    }

    /** The three places that apply a deferred move, each of which may wait for the index's write lock. */
    enum Waiter {
        /** What a cull does before it reads with DSOC off. */
        APPLY_ALL,
        /** A temporal bounding volume that has run out. */
        NEXT_FRAME,
        /** A cull that finds the entity visible where the deferred move takes it. */
        CULL
    }

    static Stream<org.junit.jupiter.params.provider.Arguments> kindsAndWaiters() {
        return Stream.of(DsocOcclusionScene.KINDS).flatMap(
        k -> Stream.of(Waiter.values()).map(w -> org.junit.jupiter.params.provider.Arguments.of(k, w)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("kindsAndWaiters")
    @org.junit.jupiter.api.Timeout(value = 60, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    void aQueryThatWaitedWhileItsTreeWasRemovedReturnsAndAppliesNothing(DsocOcclusionScene.Kind kind, Waiter waiter)
    throws Exception {
        var setup = new Setup(kind, true);
        setup.hideWithTbv();
        setup.defer(waiter == Waiter.CULL ? setup.visibleSpot : setup.hiddenSpot2);
        Runnable query = switch (waiter) {
            case APPLY_ALL -> setup.index::applyDeferredMoves;
            case NEXT_FRAME -> setup.index::nextFrame;
            case CULL -> () -> setup.index.frustumCullVisible(setup.scene.frustum, setup.scene.eye);
        };
        if (waiter == Waiter.CULL) {
            setup.index.nextFrame();
        }

        removeWhileWaitedFor(setup.index, query);

        assertEquals(1, setup.controller.deferredMoveCount(), "nothing was applied");
    }

    private static <K extends SpatialKey<K>> void removeWhileWaitedFor(AbstractSpatialIndex<K, LongEntityID, String> index,
                                                                       Runnable query) throws Exception {
        var forest = new Forest<K, LongEntityID, String>(ForestConfig.defaultConfig());
        var id = forest.addTree(index);
        var task = new java.util.concurrent.FutureTask<Void>(query, null);
        var gate = gate(index).writeLock();
        gate.lock();
        try {
            var thread = new Thread(task);
            thread.setDaemon(true);
            thread.start();
            var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (!gate(index).hasQueuedThreads()) {
                assertTrue(System.nanoTime() < deadline, "the query never came to apply its move");
                Thread.onSpinWait();
            }
            assertTrue(forest.removeTree(id));
        } finally {
            gate.unlock();
        }
        task.get(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static <K extends SpatialKey<K>> void removeFromAForest(AbstractSpatialIndex<K, LongEntityID, String> index) {
        var forest = new Forest<K, LongEntityID, String>(ForestConfig.defaultConfig());
        assertTrue(forest.removeTree(forest.addTree(index)));
    }

    // ---- B1: a pending move belongs to the entity as it was -----------------------------------------------------

    enum Replace { REMOVE_THEN_INSERT, INSERT_OVER, REINSERT_AT_STORED_POSITION }

    static Stream<org.junit.jupiter.params.provider.Arguments> kindsAndReplacements() {
        return Stream.of(DsocOcclusionScene.KINDS).flatMap(
        k -> Stream.of(Replace.values()).map(r -> org.junit.jupiter.params.provider.Arguments.of(k, r)));
    }

    /**
     * An entity hidden with a TBV has a move deferred; before any cull it is removed and inserted again (or inserted
     * over). The pending move is void: the next cull must test the entity where the index holds it now. Before the
     * fix the cull skipped it in the node walk and tested it at the stale destination.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("kindsAndReplacements")
    void aDeferredMoveDoesNotSurviveTheEntityBeingRemovedOrInsertedAgain(DsocOcclusionScene.Kind kind, Replace how)
    throws Exception {
        var t = new Setup(kind, false);
        t.hideWithTbv();
        var scene = t.scene;
        var index = t.index;
        var controller = t.controller;
        var e = t.e;
        var storedHidden = index.getEntityPosition(e);

        if (how == Replace.REINSERT_AT_STORED_POSITION) {
            // Pending destination visible, stored position hidden; the entity comes back at exactly the stored position.
            t.defer(t.visibleSpot);
            scene.reinsert(e, storedHidden, H, true);
        } else {
            // Pending destination hidden; the entity comes back at a visible place.
            t.defer(t.hiddenSpot2);
            scene.reinsert(e, t.at(t.visibleSpot), H, how == Replace.REMOVE_THEN_INSERT);
        }

        index.nextFrame();
        var result = ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye));
        if (how == Replace.REINSERT_AT_STORED_POSITION) {
            assertFalse(result.contains(e), kind + " " + how + ": hidden where the index holds it");
        } else {
            assertTrue(result.contains(e), kind + " " + how + ": visible where the index holds it");
        }
        assertEquals(0, controller.deferredMoveCount(), kind + " " + how + ": nothing is pending after the cull");
        assertEquals(how == Replace.REINSERT_AT_STORED_POSITION ? storedHidden : t.at(t.visibleSpot),
                     index.getEntityPosition(e), kind + " " + how + ": the entity is where it was put; stored hidden " + storedHidden + ", visible "
                                                                     + t.at(t.visibleSpot) + ", hidden2 " + t.at(t.hiddenSpot2));
    }

    // ---- a deferral ends: the move is applied --------------------------------------------------------------------

    private static void assertApplied(Setup t, Point3f stored, float[] unit, String why) {
        var kind = t.scene.kind;
        assertEquals(0, t.controller.deferredMoveCount(), kind + " " + why + ": nothing is pending");
        assertEquals(t.at(unit), t.index.getEntityPosition(t.e), kind + " " + why + ": getEntityPosition");
        assertTrue(t.knnFinds(t.at(unit)), kind + " " + why + ": a k-NN query finds it at the new position");
        assertFalse(t.knnFinds(stored), kind + " " + why + ": and not at the old one");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void theMoveIsAppliedWhenTheTbvExpires(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, false);
        t.hideWithTbv();
        var stored = t.defer(t.farSpot); // TBV valid for 6 frames
        assertTrue(t.knnFinds(stored), kind + ": still at the old position while the TBV holds");
        for (int frame = 0; frame < 8 && t.controller.deferredMoveCount() > 0; frame++) {
            t.index.nextFrame();
        }
        assertApplied(t, stored, t.farSpot, "after the TBV expired (nextFrame)");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void theMoveIsAppliedWhenDsocIsSwitchedOffByTheValve(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, false);
        t.hideWithTbv();
        var stored = t.defer(t.farSpot);
        t.controller.setCountersForTest(25, 25 * 100L, 25, 25 * 100L); // 50 frames: an evaluation is due
        t.controller.setShadowCountersForTest(10, 10 * 300L, 10 * 100L); // 3x the standard cull
        t.index.nextFrame();
        t.index.frustumCullVisible(t.scene.frustum, t.scene.eye);
        assertFalse(t.index.isDSOCEnabled(), kind + ": the valve switched DSOC off");
        assertApplied(t, stored, t.farSpot, "after the valve switched DSOC off");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void theMoveIsAppliedWhenTheCullTakesTheStandardPath(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, false);
        t.hideWithTbv();
        var stored = t.defer(t.farSpot);
        // Three times the standard cost on the shadow samples, no evaluation due: the skip rule sends the cull to the
        // standard path while DSOC stays enabled.
        t.controller.setCountersForTest(1, 100L, 1, 100L);
        t.controller.setShadowCountersForTest(10, 10 * 300L, 10 * 100L);
        // The TBV is still valid at this frame: only the skip decides.
        t.index.frustumCullVisible(t.scene.frustum, t.scene.eye);
        assertTrue(t.index.isDSOCEnabled(), kind + ": DSOC is still enabled");
        assertApplied(t, stored, t.farSpot, "after a standard-path cull");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void theMoveIsAppliedWhenTheShippedCullFindsTheEntityVisibleThere(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, false);
        t.hideWithTbv();
        var stored = t.defer(t.visibleSpot);
        t.index.nextFrame();
        var result = ids(t.index.frustumCullVisible(t.scene.frustum, t.scene.eye));
        assertTrue(result.contains(t.e), kind + ": returned at its destination");
        // The two spots can share a node, so only the exact queries tell them apart here.
        assertEquals(0, t.controller.deferredMoveCount(), kind + ": nothing is pending after the cull");
        assertEquals(t.at(t.visibleSpot), t.index.getEntityPosition(t.e), kind + ": the index holds the new position");
        assertTrue(t.knnFinds(t.at(t.visibleSpot)), kind + ": a k-NN query finds it at the new position");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void enablingDsocAgainAppliesThePendingMoves(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, false);
        t.hideWithTbv();
        var stored = t.defer(t.farSpot);
        t.index.enableDSOC(t.scene.config(), 512, 512);
        assertApplied(t, stored, t.farSpot, "after enableDSOC replaced the controller");
    }

    /**
     * The refresh threshold is 0, so the quality test passes for any TBV and only the TBV's own validity can refuse a
     * deferral. A move while the TBV holds is deferred (count 1); the same entity with the TBV run out (no cull in
     * between, so its state is still HIDDEN_WITH_TBV) is moved at once.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aMoveBehindAnExpiredTbvIsNotDeferred(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, true);
        t.hideWithTbv();
        assertEquals(1, tbvCount(t.controller), kind + ": the TBV exists");
        t.defer(t.hiddenSpot2); // deferred while the TBV holds
        t.controller.applyAllDeferred(); // applied; the entity is hidden again below
        t.index.nextFrame();
        assertFalse(ids(t.controller.frustumCullVisibleWithDSOC(t.scene.frustum, t.scene.eye)).contains(t.e));
        assertEquals(1, tbvCount(t.controller), kind + ": a fresh TBV");
        for (int frame = 0; frame < 8; frame++) {
            t.index.nextFrame(); // 6 frames of validity, no cull
        }
        t.scene.moveTo(t.e, t.at(t.hiddenSpot));
        assertEquals(0, t.controller.deferredMoveCount(), kind + ": no move is deferred behind an expired TBV");
        assertEquals(t.at(t.hiddenSpot), t.index.getEntityPosition(t.e), kind + ": it was applied");
    }

    // ---- dynamics see each deferred update at its own time ------------------------------------------------------

    /**
     * Two deferred updates, one second apart, applied much later: the entity's dynamics hold the two samples at their
     * own times (so the velocity is the speed between them) and nothing at the time of the application. Without that
     * the application is one step from the stored position over the whole deferral, with the application's time.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void deferredUpdatesGiveTheDynamicsTheirPositionsAtTheirOwnTimes(DsocOcclusionScene.Kind kind) throws Exception {
        var t = new Setup(kind, false, true);
        var clock = new com.hellblazer.luciferase.common.time.TestClock(1_000L);
        t.index.getEntityManager().setClock(clock);
        var dynamics = t.index.getEntityManager().getOrCreateDynamics(t.e);
        t.hideWithTbv();
        int before = dynamics.getHistoryCount();

        clock.setTime(2_000L);
        t.defer(t.hiddenSpot2);
        var p1 = t.at(t.hiddenSpot2);
        clock.setTime(3_000L);
        t.scene.moveTo(t.e, t.at(t.hiddenSpot));
        var p2 = t.at(t.hiddenSpot);
        assertEquals(1, t.controller.deferredMoveCount(), kind + ": both moves were deferred, one is pending");
        assertEquals(before + 2, dynamics.getHistoryCount(), kind + ": each deferred update is a sample");

        // Applied 6 seconds later (replacing the controller applies every pending move).
        clock.setTime(9_000L);
        t.index.enableDSOC(t.scene.configWithDeferral().withAutoDynamicsEnabled(true), 512, 512);
        assertEquals(p2, t.index.getEntityPosition(t.e), kind + ": the move is applied");
        assertEquals(before + 2, dynamics.getHistoryCount(), kind + ": the application gave the dynamics nothing");
        assertEquals(3_000L, dynamics.getCurrentTimestamp(), kind + ": the latest sample is the second update's");
        assertEquals(p2, dynamics.getCurrentPosition(), kind + ": at its destination");
        // Velocity: from p1 at 2 s to p2 at 3 s, per second.
        var expected = new javax.vecmath.Vector3f(p2.x - p1.x, p2.y - p1.y, p2.z - p1.z);
        var v = dynamics.getVelocity();
        assertEquals(expected.x, v.x, 1e-3f * kind.scale(), kind + ": velocity x");
        assertEquals(expected.y, v.y, 1e-3f * kind.scale(), kind + ": velocity y");
        assertEquals(expected.z, v.z, 1e-3f * kind.scale(), kind + ": velocity z");
    }

    /** The write gate of an index, which only the library can reach. */
    private static java.util.concurrent.locks.ReentrantReadWriteLock gate(AbstractSpatialIndex<?, ?, ?> index) {
        return com.hellblazer.luciferase.lucien.internal.GateAccess.forLibrary(java.lang.invoke.MethodHandles.lookup())
                                                                   .gate(index);
    }
}
