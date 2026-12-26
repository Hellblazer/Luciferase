// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the DSOC scenes report is printed and recorded ({@code lucien/doc/DSOC_CURRENT_STATUS.md}), so a scene on the
 * frame clock must give the same results every time it is run.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class DsocSceneDeterminismTest {

    private record Frame(Set<LongEntityID> result, int temporalVolumes) {
    }

    @Test
    void aSpeedIsTheDistanceMovedOverTheFramesBetween() {
        var scene = new DsocOcclusionScene(DsocOcclusionScene.PRISM, 30, 2, 20_261_220L).useFrameClock();
        scene.index.enableDSOC(scene.config(), 512, 512);
        var id = scene.smallIds.get(1);
        var dynamics = scene.index.getEntityManager().getOrCreateDynamics(id);
        var from = new Point3f(scene.truthPosition.get(id));
        var to = new Point3f(from.x + 0.001f, from.y, from.z);

        scene.step(0, 0, 0);
        scene.move(id, from);
        scene.step(1, 0, 0);
        scene.step(2, 0, 0);
        scene.move(id, to);

        var seconds = 2 * DsocOcclusionScene.FRAME_MILLIS / 1000f;
        assertEquals((to.x - from.x) / seconds, dynamics.getVelocity().x, 1e-4f);
    }

    @Test
    void thePrismSlabsSceneGivesTheSameResultsWhenItIsRunAgain() throws Exception {
        var first = run();
        assertTrue(first.stream().anyMatch(frame -> frame.temporalVolumes() > 0), "the moves make temporal volumes");
        assertEquals(first, run());
        assertEquals(first, run());
    }

    /** The first seed of the arc-camera slab scene, the one whose culled count varied. */
    private static List<Frame> run() throws Exception {
        var scene = new DsocOcclusionScene(DsocOcclusionScene.PRISM, 300, 12, 20_261_220L).useFrameClock();
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.index.forceZBufferActivation();
        var controller = DsocOcclusionCorrectnessTest.controllerOf(scene.index);
        var frames = new ArrayList<Frame>();
        for (int frame = 0; frame < 24; frame++) {
            scene.step(frame, 15, 1);
            var result = DsocOcclusionCorrectnessTest.ids(controller.frustumCullVisibleWithDSOC(scene.frustum, scene.eye));
            scene.flushRequestedUpdates();
            frames.add(new Frame(new HashSet<>(result), DsocOcclusionCorrectnessTest.tbvCount(controller)));
        }
        // the runs are compared only for what they give on this clock: on the system's they differ only by chance
        scene.assertOnFrameClock(24);
        return frames;
    }
}
