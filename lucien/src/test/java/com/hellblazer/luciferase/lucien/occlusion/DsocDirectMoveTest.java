package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The occlusion cull walks nodes too: an entity a direct write moved into view from a node out of view is still found.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class DsocDirectMoveTest {

    static Stream<DsocOcclusionScene.Kind> kinds() {
        return Stream.of(DsocOcclusionScene.KINDS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void anEntityMovedIntoViewByADirectWriteIsNotDropped(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 200, 24, 20_261_222L);
        scene.index.enableDSOC(scene.configWithDeferral(), 512, 512);
        var controller = DsocOcclusionCorrectnessTest.controllerOf(scene.index);
        var id = new LongEntityID(1_000_000);
        var eye = scene.eye;
        // the camera looks into the domain from outside it. Beside the view, and then at the near face of the domain,
        // in front of everything the scene holds
        var behind = new Point3f(0.2f * kind.scale(), 0.7f * kind.scale(), 0.5f * kind.scale());
        var ahead = new Point3f(eye.x, eye.y, 0.001f * kind.scale());
        assertFalse(scene.frustum.containsPoint(behind));
        assertTrue(scene.frustum.containsPoint(ahead));
        scene.index.insert(id, behind, kind.level(), "mover");
        scene.index.updateCamera(scene.viewMatrix, scene.projectionMatrix, eye);
        scene.index.frustumCullVisible(scene.frustum, eye);
        assertTrue(activated(controller), "the occlusion cull is not running: this shows nothing");

        scene.index.getEntityManager().updateEntityPosition(id, ahead);

        var visible = DsocOcclusionCorrectnessTest.ids(scene.index.frustumCullVisible(scene.frustum, eye));
        assertTrue(visible.contains(id), kind + ": moved into view and dropped");
    }

    /** A direct write overtakes a move DSOC deferred before it, even one that writes the position the entity had. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void aDeferredMoveThatALaterWriteOvertookIsDropped(DsocOcclusionScene.Kind kind) throws Exception {
        var setup = new DsocDeferredMoveTest.Setup(kind, true);
        setup.hideWithTbv();
        var stored = setup.defer(setup.hiddenSpot2);
        var entities = setup.index.getEntityManager();

        entities.updateEntityPosition(setup.e, setup.at(setup.farSpot));
        entities.updateEntityPosition(setup.e, stored);
        setup.controller.applyAllDeferred();

        assertEquals(stored, setup.index.getEntityPosition(setup.e), "the older move was applied over the write");
        assertTrue(entities.entitiesAwayFromNodes().contains(setup.e));
        assertEquals(0, setup.controller.deferredMoveCount());
    }

    private static boolean activated(Object controller) throws Exception {
        Field f = DsocController.class.getDeclaredField("occlusionCuller");
        f.setAccessible(true);
        return ((HierarchicalOcclusionCuller<?, ?, ?>) f.get(controller)).isActivated();
    }
}
