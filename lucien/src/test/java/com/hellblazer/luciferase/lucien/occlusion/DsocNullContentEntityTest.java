/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The occlusion cull answers with an entity that has no content, on each of the paths that reads it: from a node, from
 * a node nearest box first, after a direct write moved it, and while its move is deferred (Luciferase-nojc7).
 */
class DsocNullContentEntityTest {

    private static final DsocOcclusionScene.Kind KIND = DsocOcclusionScene.OCTREE;
    private static final LongEntityID            BARE = new LongEntityID(1_000_000);

    /** A scene with an active occlusion cull, and an entity without content at {@code position}. */
    private record Culled(DsocOcclusionScene scene, DsocController<?, LongEntityID, String> controller) {

        static Culled with(Point3f position) throws Exception {
            return with(KIND, position);
        }

        static Culled with(DsocOcclusionScene.Kind kind, Point3f position) throws Exception {
            var scene = new DsocOcclusionScene(kind, 200, 24, 20_261_222L);
            scene.index.enableDSOC(scene.configWithDeferral(), 512, 512);
            scene.index.forceZBufferActivation();
            scene.index.insert(BARE, position, KIND.level(), null);
            scene.applyCameraToIndex();
            return new Culled(scene, DsocOcclusionCorrectnessTest.controllerOf(scene.index));
        }

        boolean returnsTheEntity() {
            scene.index.nextFrame();
            var visible = DsocOcclusionCorrectnessTest.ids(
            controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye));
            return visible.contains(BARE);
        }
    }

    /** At the near face of the domain, in front of everything the scene holds. */
    private static Point3f inFront(DsocOcclusionScene scene) {
        return new Point3f(scene.eye.x, scene.eye.y, 0.001f * KIND.scale());
    }

    private static Point3f inFront() {
        return inFront(new DsocOcclusionScene(KIND, 200, 24, 20_261_222L));
    }

    @Test
    void returnedFromItsNode() throws Exception {
        assertTrue(Culled.with(inFront()).returnsTheEntity());
    }

    @Test
    void returnedWhenNodesAreTestedNearestBoxFirst() throws Exception {
        var culled = Culled.with(inFront());
        culled.controller().nearestBoxFirst = true;

        assertTrue(culled.returnsTheEntity());
    }

    @Test
    void returnedAfterADirectWriteMovedIt() throws Exception {
        var beside = new Point3f(0.2f * KIND.scale(), 0.7f * KIND.scale(), 0.5f * KIND.scale());
        var culled = Culled.with(beside);
        culled.scene().index.getEntityManager().updateEntityPosition(BARE, inFront());

        assertTrue(culled.returnsTheEntity());
    }

    // An entity removed between the cull's reading of where it is and its lookup is left out.

    @Test
    void leftOutWhenRemovedWhileItsNodeIsRead() throws Exception {
        var leaving = new Leaving();
        var culled = Culled.with(leaving.kind(), inFront());

        assertLeftOut(leaving, culled);
    }

    @Test
    void leftOutWhenRemovedBeforeItIsOrderedNearestBoxFirst() throws Exception {
        var leaving = new Leaving();
        var culled = Culled.with(leaving.kind(), inFront());
        culled.controller().nearestBoxFirst = true;

        assertLeftOut(leaving, culled);
    }

    @Test
    void leftOutWhenRemovedAfterADirectWriteMovedIt() throws Exception {
        var leaving = new Leaving();
        var culled = Culled.with(leaving.kind(), new Point3f(0.2f * KIND.scale(), 0.7f * KIND.scale(),
                                                            0.5f * KIND.scale()));
        culled.scene().index.getEntityManager().updateEntityPosition(BARE, inFront());

        assertLeftOut(leaving, culled);
    }

    private static void assertLeftOut(Leaving leaving, Culled culled) {
        leaving.armed = true;

        var returned = culled.returnsTheEntity();

        assertFalse(leaving.containsEntity(BARE), "the entity was removed during the cull");
        assertFalse(returned);
    }

    /** Once armed, removes {@link #BARE} as soon as its position has been read. */
    private static final class Leaving extends Octree<LongEntityID, String> {
        private boolean armed;

        Leaving() {
            super(new SequentialLongIDGenerator());
        }

        /** The octree scene kind, with this index. */
        DsocOcclusionScene.Kind kind() {
            return new DsocOcclusionScene.Kind("Octree", () -> this, KIND.scale(), KIND.level());
        }

        @Override
        protected Point3f getCachedEntityPosition(LongEntityID entityId) {
            var position = super.getCachedEntityPosition(entityId);
            if (armed && BARE.equals(entityId)) {
                getEntityManager().removeEntity(entityId);
            }
            return position;
        }
    }

    @Test
    void returnedWhereItsDeferredMoveTakesIt() throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(KIND, false);
        // the same entity, at the same place and with the same box, but with no content
        var position = setup.index.getEntityPosition(setup.e);
        var bounds = setup.index.getEntityBounds(setup.e);
        setup.index.removeEntity(setup.e);
        setup.index.insert(setup.e, position, KIND.level(), null, bounds);
        setup.hideWithTbv();
        setup.defer(setup.hiddenSpot2);
        setup.scene.moveTo(setup.e, setup.at(setup.visibleSpot));
        assertEquals(1, setup.controller.deferredMoveCount(), "the second move was deferred");

        setup.index.nextFrame();
        var visible = DsocOcclusionCorrectnessTest.ids(
        setup.controller.frustumCullVisibleWithDSOC(setup.scene.frustum, setup.scene.eye));

        assertTrue(visible.contains(setup.e));
    }
}
