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

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.controllerOf;
import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.ids;
import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.tbvCount;
import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private static Point3f at(DsocOcclusionScene scene, float[] unit) {
        var s = scene.kind.scale();
        return new Point3f(unit[0] * s, unit[1] * s, unit[2] * s);
    }

    /** First grid position (unit scale) that the dense oracle classifies as {@code wanted}, from {@code zFrom} on. */
    private static float[] find(DsocOcclusionScene scene, int wanted, float zFrom, float h) {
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

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aHiddenEntityGetsATbvItsMovesAreDeferredAndItIsReturnedWhenAMoveTakesItOutFromBehindTheOccluder(
    DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 100, 5, 20_261_220L);
        var index = scene.index;
        index.enableDSOC(scene.configWithDeferral(), 512, 512);
        index.forceZBufferActivation();
        scene.applyCameraToIndex();
        var controller = controllerOf(index);
        final float h = 0.004f;

        var visibleSpot = find(scene, 2, 0.5f, h);
        var hiddenSpot = find(scene, 1, 0.5f, h);
        var hiddenSpot2 = new float[] { hiddenSpot[0], hiddenSpot[1], hiddenSpot[2] };
        // A second hidden spot a little to the side, found rather than assumed.
        for (float dx = 0.002f; dx < 0.02f; dx += 0.002f) {
            if (scene.classifyDense(hiddenSpot[0] + dx, hiddenSpot[1], hiddenSpot[2], h) == 1) {
                hiddenSpot2[0] = hiddenSpot[0] + dx;
                break;
            }
        }
        var e = scene.addExtra(visibleSpot[0], visibleSpot[1], visibleSpot[2], h);

        // Frame 1: the entity is visible.
        index.nextFrame();
        assertTrue(ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e),
                   kind + ": visible at the start");

        // It moves behind the occluder (an ordinary update: it was visible) and the next cull finds it hidden, which
        // is when it gets its TBV.
        scene.moveTo(e, at(scene, hiddenSpot));
        index.nextFrame();
        assertTrue(!ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e),
                   kind + ": hidden behind the occluder");
        assertEquals(1, tbvCount(controller), kind + ": the hidden entity has a TBV");

        // A move while hidden is deferred: the index keeps the old position.
        var stored = index.getEntityPosition(e);
        scene.moveTo(e, at(scene, hiddenSpot2));
        assertEquals(1, controller.deferredMoveCount(), kind + ": the move was deferred");
        assertEquals(stored, index.getEntityPosition(e), kind + ": the index still holds the old position");
        index.nextFrame();
        assertTrue(!ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e),
                   kind + ": still hidden at the deferred position");

        // The next move takes it out from behind the occluder; it is deferred too, and the cull returns it.
        scene.moveTo(e, at(scene, visibleSpot));
        assertEquals(1, controller.deferredMoveCount(), kind + ": the second move was deferred");
        assertEquals(stored, index.getEntityPosition(e), kind + ": the index still holds the old position");
        index.nextFrame();
        @SuppressWarnings("unchecked")
        java.util.List<com.hellblazer.luciferase.lucien.FrustumIntersection<LongEntityID, String>> result =
        controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye);
        assertTrue(ids(result).contains(e), kind + ": the entity is in the next frame's result at its new position");
        var hit = result.stream().filter(r -> r.entityId().equals(e)).findFirst().orElseThrow();
        assertEquals(at(scene, visibleSpot), hit.closestPoint(), kind + ": reported where it is going");
        assertTrue(index.getEntitiesNeedingUpdate().contains(e), kind + ": it is flagged for an update");

        // The update is applied and the deferral ends.
        scene.index.updateEntity(e, at(scene, visibleSpot), kind.level());
        assertEquals(0, controller.deferredMoveCount(), kind + ": nothing is pending");
        assertEquals(at(scene, visibleSpot), index.getEntityPosition(e), kind + ": the index holds the new position");
        index.nextFrame();
        assertTrue(ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye)).contains(e),
                   kind + ": and it stays in the result");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void anExpiredTbvEndsTheDeferral(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 100, 5, 20_261_220L);
        var index = scene.index;
        index.enableDSOC(scene.configWithDeferral(), 512, 512); // TBVs valid for 6 frames
        index.forceZBufferActivation();
        scene.applyCameraToIndex();
        var controller = controllerOf(index);
        final float h = 0.004f;
        var visibleSpot = find(scene, 2, 0.5f, h);
        var hiddenSpot = find(scene, 1, 0.5f, h);
        var e = scene.addExtra(visibleSpot[0], visibleSpot[1], visibleSpot[2], h);
        index.nextFrame();
        controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye);
        scene.moveTo(e, at(scene, hiddenSpot));
        for (int frame = 0; frame < 8; frame++) {
            index.nextFrame();
            controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye);
        }
        // Eight frames on, the 6-frame TBV is gone: this move is applied.
        scene.moveTo(e, at(scene, hiddenSpot));
        assertEquals(0, controller.deferredMoveCount(), kind + ": no move is deferred behind an expired TBV");
    }
}
