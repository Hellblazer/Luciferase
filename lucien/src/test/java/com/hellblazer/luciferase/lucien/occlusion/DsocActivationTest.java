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

import java.util.HashSet;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How DSOC turns itself on (Luciferase-8znoq.71). With {@code enableDSOC} alone the Z-buffer used to stay inactive for
 * ever: the occlusion path returns the standard cull while it is inactive, and only that path counted occluders.
 * Now the standard cull's visible set is scanned for occluders while the Z-buffer is inactive, and the third one
 * allocates it. No test here calls {@code forceZBufferActivation}.
 *
 * @author hal.hildebrand
 */
class DsocActivationTest {

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.KINDS);
    }

    private static long stat(java.util.Map<String, Object> stats, String name) {
        var v = stats.get(name);
        return v == null ? 0L : ((Number) v).longValue();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void dsocActivatesItselfWhenTheSceneHasOccluders(DsocOcclusionScene.Kind kind) {
        var scene = new DsocOcclusionScene(kind, 600, 16, 20_261_220L);
        var index = scene.index;
        index.enableDSOC(scene.config(), 512, 512);
        scene.applyCameraToIndex();

        // Frame 1: the Z-buffer is inactive, so the standard cull runs, finds the occluders and allocates the buffer.
        index.nextFrame();
        index.frustumCullVisible(scene.frustum, scene.eye);
        assertEquals(0L, stat(index.getDSOCStatistics(), "dsocFrameCount"), "frame 1 is the standard cull");

        // Later frames take the occlusion path and cull.
        var truth = scene.truth();
        for (int frame = 2; frame <= 6; frame++) {
            index.nextFrame();
            var result = index.frustumCullVisible(scene.frustum, scene.eye);
            var ids = new HashSet<LongEntityID>();
            result.forEach(r -> ids.add(r.entityId()));
            assertTrue(ids.containsAll(truth.visible()), kind + " frame " + frame + ": a visible entity is missing");
        }
        var stats = index.getDSOCStatistics();
        assertTrue(stat(stats, "dsocFrameCount") > 0, kind + ": the occlusion path ran: " + stats);
        assertTrue(stat(stats, "occludersRendered") > 0, kind + ": occluders were rendered: " + stats);
        assertTrue(stat(stats, "entitiesOccluded") + stat(stats, "nodesOccluded") > 0,
                   kind + ": entities or nodes were occluded: " + stats);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void dsocStaysOffWithFewerThanThreeOccluders(DsocOcclusionScene.Kind kind) {
        var scene = new DsocOcclusionScene(kind, 600, 2, 20_261_220L);
        var index = scene.index;
        index.enableDSOC(scene.config(), 512, 512);
        scene.applyCameraToIndex();
        for (int frame = 1; frame <= 10; frame++) {
            index.nextFrame();
            index.frustumCullVisible(scene.frustum, scene.eye);
        }
        var stats = index.getDSOCStatistics();
        assertEquals(0L, stat(stats, "dsocFrameCount"), kind + ": two occluders do not turn DSOC on: " + stats);
        assertEquals(0L, stat(stats, "occludersRendered"), kind + ": " + stats);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void dsocStaysOffBelowTheEntityMinimum(DsocOcclusionScene.Kind kind) {
        // 8 occluders but 20 entities in all: below MIN_ENTITIES_FOR_DSOC (50), where DSOC costs more than it saves.
        var scene = new DsocOcclusionScene(kind, 12, 8, 20_261_220L);
        var index = scene.index;
        index.enableDSOC(scene.config(), 512, 512);
        scene.applyCameraToIndex();
        for (int frame = 1; frame <= 10; frame++) {
            index.nextFrame();
            index.frustumCullVisible(scene.frustum, scene.eye);
        }
        assertEquals(0L, stat(index.getDSOCStatistics(), "dsocFrameCount"), kind.toString());
    }

    /**
     * Without {@code updateCamera} there are no matrices: the occlusion path used to substitute identity matrices,
     * which on a unit-scale index (the Prism's) drop entities the real camera sees. It now takes the standard path,
     * does not activate the Z-buffer, and the direct call returns the standard cull.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void withoutACameraTheStandardCullRunsAndNothingActivates(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 100, 5, 20_261_220L);
        var plain = new DsocOcclusionScene(kind, 100, 5, 20_261_220L);
        scene.index.enableDSOC(scene.config(), 512, 512); // and no updateCamera
        var expected = DsocOcclusionCorrectnessTest.ids(plain.index.frustumCullVisible(plain.frustum, plain.eye));
        for (int frame = 1; frame <= 5; frame++) {
            scene.index.nextFrame();
            var got = DsocOcclusionCorrectnessTest.ids(scene.index.frustumCullVisible(scene.frustum, scene.eye));
            assertEquals(expected, got, kind + " frame " + frame + ": the standard cull's result");
        }
        var stats = scene.index.getDSOCStatistics();
        assertEquals(0L, stat(stats, "dsocFrameCount"), kind + ": the occlusion path did not run: " + stats);
        assertEquals(0L, stat(stats, "occludersRendered"), kind + ": " + stats);
        var controller = DsocOcclusionCorrectnessTest.controllerOf(scene.index);
        assertTrue(controller.zBufferConfig() == null, kind + ": the Z-buffer was not allocated");
        // Even forced active, the direct call has no camera to project with.
        scene.index.forceZBufferActivation();
        assertEquals(expected, DsocOcclusionCorrectnessTest.ids(controller.frustumCullVisibleWithDSOC(scene.frustum,
                                                                                                      scene.eye)),
                     kind + ": the direct call returns the standard cull");
    }

    /**
     * The safety valve switches DSOC off on a scene where the occlusion path costs more than the standard cull, and
     * the activation scan does not switch it back on: the scan runs only while DSOC is enabled.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void theValveTurnsAnActivatedDsocOffAndItDoesNotComeBack(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 600, 16, 20_261_220L);
        var plain = new DsocOcclusionScene(kind, 600, 16, 20_261_220L);
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.applyCameraToIndex();
        scene.index.nextFrame();
        scene.index.frustumCullVisible(scene.frustum, scene.eye); // the scan allocates the Z-buffer
        var controller = DsocOcclusionCorrectnessTest.controllerOf(scene.index);
        assertTrue(controller.zBufferConfig() != null, kind + ": activated");
        assertTrue(scene.index.isDSOCEnabled());

        // The shadow samples say the occlusion path takes three times what the standard cull does on the same query.
        controller.setCountersForTest(25, 25 * 100L, 25, 25 * 100L); // 50 frames: an evaluation is due
        controller.setShadowCountersForTest(10, 10 * 300L, 10 * 100L);
        scene.index.nextFrame();
        scene.index.frustumCullVisible(scene.frustum, scene.eye);
        assertTrue(!scene.index.isDSOCEnabled(), kind + ": the valve switched DSOC off");

        var expected = DsocOcclusionCorrectnessTest.ids(plain.index.frustumCullVisible(plain.frustum, plain.eye));
        for (int frame = 0; frame < 120; frame++) {
            scene.index.nextFrame();
            var got = DsocOcclusionCorrectnessTest.ids(scene.index.frustumCullVisible(scene.frustum, scene.eye));
            assertEquals(expected, got, kind + ": the standard cull's result");
            assertTrue(!scene.index.isDSOCEnabled(), kind + " frame " + frame + ": DSOC stayed off");
        }
    }
}
